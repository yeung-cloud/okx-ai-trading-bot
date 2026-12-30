package com.example.quant.okxtrade;

import com.example.quant.agent.execution.TradeOrderEntity;
import com.example.quant.agent.execution.TradeOrderRepository;
import com.example.quant.account.OkxCredentialStore;
import com.example.quant.auth.AuthUserContext;
import com.example.quant.config.TradingMode;
import com.example.quant.ledger.TradeFillLedgerService;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionOperations;
import org.springframework.transaction.support.TransactionTemplate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.beans.factory.annotation.Autowired;

@Service
public class OkxCurrentOrderSyncService {
    private static final Logger log = LoggerFactory.getLogger(OkxCurrentOrderSyncService.class);
    private static final List<String> ACTIVE_ENTRY_STATUSES = List.of(
            "SUBMITTED", "PROTECTION_SUBMITTED", "PARTIALLY_FILLED", "OPEN", "RECONCILING",
            "ALGO_EFFECTIVE", "ALGO_PARTIALLY_EFFECTIVE"
    );
    private static final List<String> TERMINAL_FILL_STATUSES = List.of("FILLED", "PARTIALLY_FILLED_CANCELED");
    private static final Set<String> TERMINAL_STATUSES = Set.of(
            "FILLED", "CANCELED", "PARTIALLY_FILLED_CANCELED", "REJECTED", "ALGO_EFFECTIVE");
    private static final String RECONCILIATION_PENDING = "ORDER_RECONCILIATION_PENDING: ";
    private static final Duration TERMINAL_FILL_LOOKBACK = Duration.ofHours(24);

    private static final ConcurrentHashMap<String, ReentrantLock> OWNER_LOCKS = new ConcurrentHashMap<>();
    private final TransactionOperations orderTransaction;
    private final TransactionOperations readScope;
    @Value("${quant.okx.reconcile-missing-delay-ms:120}")
    private long reconcileMissingDelayMs;
    @Value("${trading.mode:DISABLED}")
    private TradingMode tradingMode;

    private final OkxCurrentOrderService currentOrderService;
    private final TradeOrderRepository tradeOrderRepository;
    private record FillKey(String owner, String mode, String symbol, String order) {
        static FillKey of(TradeOrderEntity order) {
            return new FillKey(order.getUserName(),order.getExchangeMode(),order.getInstId(),order.getOkxOrdId());
        }
    }
    private final Set<FillKey> reconciledTerminalFillOrderIds = ConcurrentHashMap.newKeySet();
    private TradeFillLedgerService fillLedgerService;
    @Autowired
    private com.example.quant.agent.platform.SingleSymbolTradeRecordRepository singleSymbolTrades;

    public OkxCurrentOrderSyncService(OkxCurrentOrderService currentOrderService,
                                      TradeOrderRepository tradeOrderRepository) {
        this.currentOrderService = currentOrderService;
        this.tradeOrderRepository = tradeOrderRepository;
        this.orderTransaction = TransactionOperations.withoutTransaction();
        this.readScope = TransactionOperations.withoutTransaction();
    }

    @Autowired
    public OkxCurrentOrderSyncService(OkxCurrentOrderService currentOrderService,
                                      TradeOrderRepository tradeOrderRepository,
                                      PlatformTransactionManager transactionManager) {
        var template = new TransactionTemplate(transactionManager);
        template.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.currentOrderService = currentOrderService;
        this.tradeOrderRepository = tradeOrderRepository;
        this.orderTransaction = template;
        var outside = new TransactionTemplate(transactionManager);
        outside.setPropagationBehavior(TransactionDefinition.PROPAGATION_NOT_SUPPORTED);
        this.readScope = outside;
    }

    @Autowired
    void configureFillLedger(TradeFillLedgerService fillLedgerService) {
        this.fillLedgerService = fillLedgerService;
    }

    public static <T> T withOwnerLock(String owner, Supplier<T> action) {
        ReentrantLock lock = OWNER_LOCKS.computeIfAbsent(owner.trim(), key -> new ReentrantLock());
        lock.lock();
        try {
            return action.get();
        } finally {
            lock.unlock();
        }
    }

    public SyncResult syncOnce() {
        // Run every completion callback inside the owner lease, including synchronizations
        // registered outside a physical transaction. Suspend a caller's transaction for IO.
        return withOwnerLock(currentUsername(), () -> readScope.execute(tx -> syncCurrentOwner()));
    }

    private SyncResult syncCurrentOwner() {
        if (currentOrderService == null || tradeOrderRepository == null) {
            return new SyncResult(0, 0, 0, false, null, List.of());
        }
        if (!currentOrderService.hasCredentials()) {
            return new SyncResult(0, 0, 0, false, "OKX_ACCOUNT_UNBOUND", List.of());
        }
        try {
            List<OkxCurrentOrderView> normalOrders = currentOrderService.currentOrders();
            List<OkxCurrentOrderView> algoOrders = currentOrderService.currentAlgoOrders();
            Set<String> activeInstIds = new LinkedHashSet<>();
            Set<String> activeOkxOrderIds = new LinkedHashSet<>();
            Set<String> activeClientOrderIds = new LinkedHashSet<>();
            List<com.example.quant.account.dto.PositionSummary> activeEntryExposures = new ArrayList<>();
            int upserted = 0;
            for (OkxCurrentOrderView order : normalOrders) {
                if (!isSingleSymbolOrderView(order) && upsertCurrent(order)) upserted++;
                addInstId(activeInstIds, order.instId());
                addText(activeOkxOrderIds, order.ordId());
                addText(activeClientOrderIds, order.clOrdId());
                if (!isSingleSymbolOrderView(order)) {
                    addEntryExposure(activeEntryExposures, order);
                }
            }
            for (OkxCurrentOrderView order : algoOrders) {
                if (!isSingleSymbolOrderView(order) && upsertCurrent(order)) upserted++;
                addInstId(activeInstIds, order.instId());
                addText(activeOkxOrderIds, order.algoId());
                addText(activeClientOrderIds, order.algoClOrdId());
            }
            Set<Long> pendingOrders = reconcileMissingActiveOrders(activeOkxOrderIds, activeClientOrderIds);
            int incompleteTerminalFills = reconcilePendingFills() + reconcileTerminalFills();
            int reconciliationRequired = reconciliationRequired(pendingOrders);
            String reconciliationError = reconciliationRequired > 0
                    ? "ORDER_RECONCILIATION_REQUIRED:" + reconciliationRequired
                    : incompleteTerminalFills > 0
                    ? "FILL_RECONCILIATION_REQUIRED:" + incompleteTerminalFills : null;
            return new SyncResult(normalOrders.size(), algoOrders.size(), upserted, false, reconciliationError,
                    new ArrayList<>(activeInstIds), activeEntryExposures);
        } catch (RuntimeException ex) {
            log.error("OKX current order sync failed: {}", ex.getMessage(), ex);
            return new SyncResult(0, 0, 0, true, compact(ex.getMessage()), List.of());
        }
    }

    private static boolean isSingleSymbolOrderView(OkxCurrentOrderView order) {
        if (order == null) return false;
        return isSingleSymbolClientId(order.clOrdId()) || isSingleSymbolClientId(order.algoClOrdId());
    }

    private static boolean isSingleSymbolClientId(String cid) {
        if (!hasText(cid)) return false;
        String upper = cid.trim().toUpperCase();
        return upper.startsWith("SS") || upper.startsWith("ASS")
                || upper.startsWith("SP") || upper.startsWith("CLOSE");
    }

    private List<TradeOrderEntity> ordersWithStatus(String status) {
        // Read in a fresh persistence context so earlier scans cannot hide newly committed fills or statuses.
        return orderTransaction.execute(tx -> tradeOrderRepository.findByStatus(status).stream()
                .filter(row -> exchangeMode().equals(row.getExchangeMode())).toList());
    }

    private int reconcilePendingFills() {
        if (fillLedgerService == null) return 0;
        int pending = 0;
        var flagged = tradeOrderRepository.findByUserNameAndExchangeModeAndFillFactsPendingTrue(
                currentUsername(),exchangeMode());
        for (var order : flagged) {
            if (!ownedByCurrentUser(order) || !exchangeMode().equals(order.getExchangeMode())) continue;
            if (!hasText(order.getOkxOrdId()) || nonNull(order.getFilledSize()).signum() <= 0) {
                pending++;
                continue;
            }
            var identity = FillKey.of(order);
            var facts = currentOrderService.fills(order.getInstId(),order.getOkxOrdId());
            var summary = AlgoFillReconciliation.summarize(order.getFilledSize(),facts);
            if (summary.completeness() != LedgerCompleteness.COMPLETE) {
                pending++;
                continue;
            }
            var evidence = facts.stream().anyMatch(f -> !matchesSide(order, f))
                    ? currentOrderService.orderDetail(order.getInstId(),order.getOkxOrdId(),order.getClOrdId()) : null;
            // Do not retain a DB transaction over the private request. A newer WS update
            // invalidates the expected total and requires a new reconciliation cycle.
            boolean verified = writeOrderWithRetry(() -> {
                var latest = tradeOrderRepository.findById(order.getId()).orElse(null);
                if (latest == null || !identity.equals(FillKey.of(latest)) || latest.getFilledSize() == null
                        || summary.totalSize().compareTo(latest.getFilledSize()) != 0) return false;
                if (provesLegacyNet(latest, evidence, facts)) latest.setPosSide("net");
                if (facts.stream().anyMatch(f -> !matchesSide(latest, f))) return false;
                for (var fill : facts) fillLedgerService.record(latest, fill);
                if (!fillLedgerService.confirmed(latest, facts)) return false;
                latest.setFillFactsPending(false);
                if ("FILL_FACTS_INCOMPLETE".equals(latest.getErrorMessage())) latest.setErrorMessage(null);
                tradeOrderRepository.save(latest);
                if (isTerminalStatus(latest.getStatus())) reconciledTerminalFillOrderIds.add(identity);
                return true;
            });
            if (!verified) pending++;
        }
        return pending;
    }

    private int reconcileTerminalFills() {
        if (fillLedgerService == null) {
            return 0;
        }
        Instant cutoff = Instant.now().minus(TERMINAL_FILL_LOOKBACK);
        int incomplete = 0;
        for (String status : TERMINAL_FILL_STATUSES) {
            List<TradeOrderEntity> rows = ordersWithStatus(status);
            if (rows == null) {
                continue;
            }
            for (TradeOrderEntity entry : rows) {
                if (entry == null || !ownedByCurrentUser(entry) || entry.isReduceOnly()
                        || isSingleSymbolAgentOrder(entry)
                        || !hasText(entry.getOkxOrdId()) || nonNull(entry.getFilledSize()).signum() <= 0
                        || entry.getUpdatedAt() == null || entry.getUpdatedAt().isBefore(cutoff)
                        || entry.isFillFactsPending() || reconciledTerminalFillOrderIds.contains(FillKey.of(entry))) {
                    continue;
                }
                List<OkxCurrentOrderService.Fill> exchangeFills = currentOrderService.fills(
                        entry.getInstId(), entry.getOkxOrdId());
                for (OkxCurrentOrderService.Fill fill : exchangeFills) fillLedgerService.record(entry, fill);
                if (AlgoFillReconciliation.summarize(entry.getFilledSize(),exchangeFills).completeness()
                        == LedgerCompleteness.COMPLETE) {
                    reconciledTerminalFillOrderIds.add(FillKey.of(entry));
                } else {
                    incomplete++;
                }
            }
        }
        return incomplete;
    }

    private int reconciliationRequired(Set<Long> pendingOrders) {
        for (String status : List.of("RECONCILING", "ALGO_EFFECTIVE", "ALGO_PARTIALLY_EFFECTIVE")) {
            List<TradeOrderEntity> rows = ordersWithStatus(status);
            if (rows == null) continue;
            for (TradeOrderEntity row : rows) {
                if (!ownedByCurrentUser(row) || isSingleSymbolAgentOrder(row)) continue;
                if ("RECONCILING".equals(status) || hasPendingDetail(row)
                        || !LedgerCompleteness.COMPLETE.name().equals(row.getPnlCompleteness())) {
                    pendingOrders.add(row.getId());
                }
            }
        }
        return pendingOrders.size();
    }

    private boolean isSingleSymbolAgentOrder(TradeOrderEntity row) {
        if (row == null) {
            return false;
        }
        String cid = row.getClOrdId();
        if (!hasText(cid)) {
            return ownedByClosedSingleSymbolTrade(row);
        }
        String upper = cid.trim().toUpperCase();
        // 手动平仓单（无论是否带 MANUAL_CLOSE 计划号）均由平仓服务自行结算，不参与旧生命周期对账
        if (upper.startsWith("CLOSE")) {
            return true;
        }
        if (row.getTradePlanId() != null) {
            return false;
        }
        if (upper.startsWith("SP") && singleSymbolTrades != null) {
            return singleSymbolTrades.countOwnedProtection(cid, currentUsername(), row.getInstId(), row.getPosSide(),
                    row.getSide(), exchangeMode()) == 1;
        }
        return upper.startsWith("ASS") || upper.startsWith("SS") || upper.startsWith("CLOSE");
    }

    private boolean ownedByClosedSingleSymbolTrade(TradeOrderEntity row) {
        if (singleSymbolTrades == null || row.getTradePlanId() != null || row.getPendingOrderId() != null
                || !hasText(row.getOkxOrdId()) || !hasText(row.getInstId())) return false;
        boolean reduceOnly = row.isReduceOnly();
        if (!reduceOnly && !"ENTRY".equals(row.getOrderRole())) return false;
        if (!"buy".equalsIgnoreCase(row.getSide()) && !"sell".equalsIgnoreCase(row.getSide())) return false;
        String longOrderSide = reduceOnly ? "sell" : "buy";
        String direction = longOrderSide.equalsIgnoreCase(row.getSide()) ? "LONG" : "SHORT";
        if (hasText(row.getPosSide()) && !"net".equalsIgnoreCase(row.getPosSide())
                && !direction.equalsIgnoreCase(row.getPosSide())) return false;
        return singleSymbolTrades.countClosedTradesOwningOrder(currentUsername(), row.getInstId(), direction,
                tradingMode.name(), reduceOnly, row.getOkxOrdId()) == 1;
    }

    private <T> T writeOrderWithRetry(Supplier<T> write) {
        try {
            return orderTransaction.execute(tx -> write.get());
        } catch (ObjectOptimisticLockingFailureException conflict) {
            // The failed transaction has rolled back, including failures raised during commit.
            pauseBetweenMissingOrders();
            return orderTransaction.execute(tx -> write.get());
        }
    }

    private boolean upsertCurrent(OkxCurrentOrderView order) {
        return writeOrderWithRetry(() -> upsert(order));
    }

    private boolean upsert(OkxCurrentOrderView order) {
        TradeOrderEntity entity = findExisting(order).orElseGet(TradeOrderEntity::new);
        // The lifecycle owns pending send/cancel transitions. A display row must never replace
        // the committed quantity, trigger, owner or side used for exact readback.
        if (managedProtection(entity)) return false;
        boolean algo = hasText(order.algoId());
        String status = algo ? localAlgoStatus(order.status()) : localStatus(order.status(), order.filledSize());
        if (!canMergeFacts(entity, status, order.filledSize(), order.updatedAt())) return false;
        entity.setUserName(currentUsername());
        entity.setExchangeMode(exchangeMode());
        Instant now = Instant.now();
        if (!hasText(entity.getOrderRole())) {
            entity.setOrderRole(defaultText(order.role(), order.reduceOnly() ? "TAKE_PROFIT" : "ENTRY"));
        }
        entity.setInstId(defaultText(order.instId(), entity.getInstId()));
        entity.setSide(defaultText(order.side(), entity.getSide()));
        entity.setPosSide(defaultText(order.posSide(), entity.getPosSide()));
        entity.setOrdType(defaultText(order.ordType(), entity.getOrdType()));
        entity.setTdMode(defaultText(entity.getTdMode(), "cross"));
        entity.setSize(nonNull(order.size()));
        if (!algo && nonNull(order.filledSize()).compareTo(nonNull(entity.getFilledSize())) > 0)
            entity.setFillFactsPending(true);
        entity.setFilledSize(nonNull(order.filledSize()));
        entity.setRemainingSize(remaining(order.size(), order.filledSize()));
        entity.setPrice(algo ? nonNull(order.triggerPrice()) : nonNull(order.price()));
        entity.setAverageFillPrice(nonNull(order.averageFillPrice()));
        entity.setOkxUpdatedAt(order.updatedAt());
        entity.setReduceOnly(order.reduceOnly());
        entity.setClOrdId(defaultText(algo ? order.algoClOrdId() : order.clOrdId(), entity.getClOrdId()));
        entity.setOkxOrdId(defaultText(algo ? order.algoId() : order.ordId(), entity.getOkxOrdId()));
        entity.setOkxState(order.status());
        entity.setStatus(status);
        if (hasPendingDetail(entity)) entity.setErrorMessage(null);
        if (!hasText(entity.getPnlCompleteness())) {
            entity.setPnlCompleteness(LedgerCompleteness.UNKNOWN.name());
        }
        if (entity.getCreatedAt() == null) {
            entity.setCreatedAt(order.createdAt() == null ? now : order.createdAt());
        }
        entity.setUpdatedAt(now);
        tradeOrderRepository.save(entity);
        return true;
    }

    private Set<Long> reconcileMissingActiveOrders(Set<String> activeOkxOrderIds, Set<String> activeClientOrderIds) {
        Set<Long> pendingOrders = new HashSet<>();
        boolean queried = false;
        Set<String> reconciledOrderIds = new HashSet<>();
        for (String status : ACTIVE_ENTRY_STATUSES) {
            List<TradeOrderEntity> rows = ordersWithStatus(status);
            if (rows == null) continue;
            for (TradeOrderEntity entry : rows) {
                if (!ownedByCurrentUser(entry) || (isCompleteEffectiveAlgo(entry) && !hasPendingDetail(entry))) continue;
                String key = defaultText(entry.getOkxOrdId(), entry.getClOrdId());
                if (key == null || !reconciledOrderIds.add(key)) continue;
                if (listedOnExchange(entry, activeOkxOrderIds, activeClientOrderIds)) {
                    if (pendingOutsideStatusCount(entry)) pendingOrders.add(entry.getId());
                    continue;
                }
                if (isSingleSymbolAgentOrder(entry)) continue;
                if (queried) pauseBetweenMissingOrders();
                queried = true;
                try {
                    if (reconcileWithRetry(entry, activeOkxOrderIds, activeClientOrderIds)) {
                        pendingOrders.add(entry.getId());
                    }
                } catch (ObjectOptimisticLockingFailureException conflict) {
                    log.warn("Order reconciliation still conflicted after retry: orderId={}", entry.getId());
                    pendingOrders.add(entry.getId());
                }
            }
        }
        return pendingOrders;
    }

    private boolean reconcileWithRetry(TradeOrderEntity entry, Set<String> orders, Set<String> clients) {
        var id = entry.getId();
        var evidence = readMissing(entry);
        try {
            return Boolean.TRUE.equals(orderTransaction.execute(tx -> reconcileLatest(id, orders, clients, evidence)));
        } catch (ObjectOptimisticLockingFailureException conflict) {
            // Never replay the same exchange response against a changed local revision.
            pauseBetweenMissingOrders();
            var current = orderTransaction.execute(tx -> tradeOrderRepository.findById(id).orElse(null));
            if (current == null || !ownedByCurrentUser(current) || !exchangeMode().equals(current.getExchangeMode())
                    || !ACTIVE_ENTRY_STATUSES.contains(current.getStatus()) || isSingleSymbolAgentOrder(current)
                    || isCompleteEffectiveAlgo(current) && !hasPendingDetail(current)) return false;
            if (listedOnExchange(current, orders, clients)) return pendingOutsideStatusCount(current);
            var refreshed = readMissing(current);
            return Boolean.TRUE.equals(orderTransaction.execute(tx -> reconcileLatest(id, orders, clients, refreshed)));
        }
    }

    private record NormalRead(OkxCurrentOrderService.OrderDetail detail,List<OkxCurrentOrderService.Fill> fills) {}
    private record Readback(FillKey key, String client, Long revision, NormalRead normal,
                            OkxCurrentOrderService.AlgoOrderDetail algo, Map<String,NormalRead> children, String failure) {}

    // Complete all exchange calls (including child orders) before acquiring a write transaction.
    // A newer local revision invalidates the complete batch, including every child fill.
    private Readback readMissing(TradeOrderEntity entry) {
        var key = FillKey.of(entry);
        var client = entry.getClOrdId();
        var revision = entry.stateVersion();
        try {
            if (entry.isReduceOnly() && !hasText(entry.getParentAlgoId()) && !"REDUCE_ONLY".equals(entry.getOrderRole())) {
                var detail=currentOrderService.algoOrderDetail(key.order(),client);
                Map<String,NormalRead> children=new java.util.LinkedHashMap<>();
                if (detail!=null && isEffective(detail.state()) && detail.childOrderIds()!=null
                        && (!managedProtection(entry) || matchedExecution(entry,detail))
                        && (!hasText(key.order()) || key.order().equals(detail.algoId()))) {
                    for (String id:detail.childOrderIds()) {
                        if (!hasText(id) || children.containsKey(id)) continue;
                        pauseBetweenMissingOrders();
                        var child=currentOrderService.orderDetail(key.symbol(),id,"");
                        children.put(id,new NormalRead(child,child!=null && id.equals(child.ordId())
                                ? currentOrderService.fills(key.symbol(),id) : List.of()));
                    }
                }
                return new Readback(key,client,revision,null,detail,Map.copyOf(children),null);
            }
            var detail=currentOrderService.orderDetail(key.symbol(),key.order(),client);
            boolean needed=detail!=null && fillLedgerService!=null && nonNull(detail.filledSize()).signum()>0
                    && !isSingleSymbolAgentOrder(entry);
            var normal=new NormalRead(detail,needed ? currentOrderService.fills(key.symbol(),key.order()) : List.of());
            return new Readback(key,client,revision,normal,null,Map.of(),null);
        } catch (RuntimeException incomplete) {
            String message = java.util.Objects.toString(incomplete.getMessage(), "");
            String failure = incomplete instanceof OkxApiRejectedException.RateLimit
                    || message.contains("HTTP 429") || message.contains("50011")
                    ? "OKX HTTP 429 / 50011" : "EXCHANGE_READ_FAILED";
            return new Readback(key,client,revision,null,null,Map.of(),failure);
        }
    }

    private boolean reconcileLatest(Long id, Set<String> activeOkxOrderIds, Set<String> activeClientOrderIds,
                                    Readback evidence) {
        TradeOrderEntity latest = tradeOrderRepository.findById(id).orElse(null);
        if (!ownedByCurrentUser(latest) || !exchangeMode().equals(latest.getExchangeMode())
                || !ACTIVE_ENTRY_STATUSES.contains(latest.getStatus())
                || (isCompleteEffectiveAlgo(latest) && !hasPendingDetail(latest))
                || isSingleSymbolAgentOrder(latest)) return false;
        if (!listedOnExchange(latest, activeOkxOrderIds, activeClientOrderIds)) {
            if (!evidence.key().equals(FillKey.of(latest)) || !Objects.equals(evidence.client(),latest.getClOrdId())
                    || !Objects.equals(evidence.revision(),latest.stateVersion()))
                throw new ObjectOptimisticLockingFailureException(TradeOrderEntity.class,id);
            reconcileMissing(latest,evidence);
            latest.setUpdatedAt(Instant.now());
            tradeOrderRepository.save(latest);
        }
        return pendingOutsideStatusCount(latest);
    }

    private static boolean listedOnExchange(TradeOrderEntity entry, Set<String> okxIds, Set<String> clientIds) {
        return okxIds.contains(entry.getOkxOrdId()) || clientIds.contains(entry.getClOrdId());
    }

    private boolean pendingOutsideStatusCount(TradeOrderEntity entry) {
        return hasPendingDetail(entry) && !"RECONCILING".equals(entry.getStatus())
                && !isEffective(entry.getOkxState()) && !isSingleSymbolAgentOrder(entry);
    }

    private void pauseBetweenMissingOrders() {
        if (reconcileMissingDelayMs <= 0) return;
        try {
            Thread.sleep(reconcileMissingDelayMs);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Order reconciliation interrupted", ex);
        }
    }

    // Pre-V90 ENTRY records sometimes held the strategy's long/short direction even though
    // the original NET request omitted posSide. A single net fill cannot prove the order mode.
    private static boolean provesLegacyNet(TradeOrderEntity entry, OkxCurrentOrderService.OrderDetail detail,
                                           List<OkxCurrentOrderService.Fill> facts) {
        if (detail == null || detail.identity() == null || !"ENTRY".equals(entry.getOrderRole())
                || entry.isReduceOnly() || !hasText(entry.getClOrdId()) || !hasText(entry.getOkxOrdId())
                || !entry.getClOrdId().equals(detail.clOrdId()) || !entry.getOkxOrdId().equals(detail.ordId())
                || entry.getSize() == null || detail.requestedSize() == null || detail.requestedSize().signum() <= 0
                || entry.getSize().compareTo(detail.requestedSize()) != 0 || detail.updatedAt() == null
                || detail.filledSize() == null || detail.filledSize().signum() <= 0
                || detail.filledSize().compareTo(entry.getSize()) > 0
                || !canMergeFacts(entry, localStatus(detail.state(),detail.filledSize()), detail.filledSize(), detail.updatedAt()))
            return false;
        var proof = detail.identity();
        return ("buy".equals(entry.getSide()) && "long".equals(entry.getPosSide())
                || "sell".equals(entry.getSide()) && "short".equals(entry.getPosSide()))
                && entry.getInstId().equals(proof.symbol()) && entry.getSide().equals(proof.side())
                && "net".equals(proof.posSide()) && "false".equals(proof.reduceOnly())
                && AlgoFillReconciliation.summarize(detail.filledSize(),facts).completeness() == LedgerCompleteness.COMPLETE
                && facts.stream().allMatch(f -> "net".equals(f.posSide()) && entry.getSide().equals(f.side()));
    }

    private void reconcileMissing(TradeOrderEntity entry,Readback evidence) {
        if (evidence.failure() != null) {
            markReconciling(entry, "ORDER_DETAILS_UNAVAILABLE: " + evidence.failure());
            return;
        }
        if (entry.isReduceOnly() && !hasText(entry.getParentAlgoId()) && !"REDUCE_ONLY".equals(entry.getOrderRole())) {
            reconcileMissingAlgo(entry,evidence);
            return;
        }
        try {
            var detail = evidence.normal()==null ? null : evidence.normal().detail();
            if (detail == null) {
                markReconciling(entry, "ORDER_DETAILS_UNAVAILABLE");
                return;
            }
            boolean needsFills = fillLedgerService != null && nonNull(detail.filledSize()).signum() > 0
                    && !isSingleSymbolAgentOrder(entry);
            var facts = evidence.normal().fills();
            boolean legacyNet = needsFills && provesLegacyNet(entry, detail, facts);
            if ("ENTRY".equals(entry.getOrderRole()) && entry.getSize() != null && entry.getSize().signum() > 0
                    && detail.requestedSize() != null && entry.getSize().compareTo(detail.requestedSize()) != 0) {
                // Never let a conflicting response overwrite the expected size and then confirm itself on retry.
                if (needsFills) entry.setFillFactsPending(true);
                markReconciling(entry,"ORDER_REQUESTED_SIZE_CONFLICT");
            } else if (!applyDetail(entry, detail)) {
                markReconciling(entry, "ORDER_DETAILS_STALE_OR_INCONSISTENT");
            } else if (needsFills) {
                if (legacyNet) entry.setPosSide("net");
                entry.setFillFactsPending(true);
                if (facts.stream().anyMatch(f -> !matchesSide(entry, f))) return;
                facts.forEach(fill -> fillLedgerService.record(entry, fill));
                if (AlgoFillReconciliation.summarize(detail.filledSize(), facts).completeness() == LedgerCompleteness.COMPLETE
                        && fillLedgerService.confirmed(entry, facts)) entry.setFillFactsPending(false);
            } else if (entry.isFillFactsPending() && fillLedgerService != null
                    && ("CANCELED".equals(entry.getStatus()) || "REJECTED".equals(entry.getStatus()))
                    && detail.filledSize().signum() == 0 && detail.updatedAt() != null
                    && fillLedgerService.noRecordedExecution(entry)) {
                entry.setFillFactsPending(false);
            }
        } catch (ObjectOptimisticLockingFailureException conflict) {
            throw conflict;
        } catch (RuntimeException ex) {
            markReconciling(entry, "ORDER_DETAILS_UNAVAILABLE: " + compact(ex.getMessage()));
        }
    }

    private static boolean managedProtection(TradeOrderEntity entry) {
        return entry.isReduceOnly() && hasText(entry.getPendingOrderId()) && !hasText(entry.getParentAlgoId())
                && hasText(entry.getClOrdId()) && "conditional".equalsIgnoreCase(entry.getOrdType())
                && entry.getProtectionTriggerPrice()!=null;
    }

    private static boolean matchedExecution(TradeOrderEntity entry, OkxCurrentOrderService.AlgoOrderDetail detail) {
        var key=detail.identity();
        return isEffective(detail.state()) && key!=null && hasText(detail.algoId())
                && entry.getClOrdId().equals(key.client()) && key.symbol().equals(entry.getInstId())
                && key.side().equalsIgnoreCase(entry.getSide()) && key.positionSide().equalsIgnoreCase(entry.getPosSide())
                && entry.getSize()!=null && detail.requestedSize()!=null && entry.getSize().compareTo(detail.requestedSize())==0
                && detail.actualSize()!=null && detail.actualSize().signum()>0
                && detail.actualSize().compareTo(entry.getSize())<=0;
    }

    private void reconcileMissingAlgo(TradeOrderEntity entry,Readback evidence) {
        try {
            var detail = evidence.algo();
            if (detail == null) {
                markReconciling(entry, "ALGO_ORDER_DETAILS_UNAVAILABLE");
                return;
            }
            if (hasText(detail.algoId()) && hasText(entry.getOkxOrdId())
                    && !entry.getOkxOrdId().equals(detail.algoId())) {
                markReconciling(entry, "ALGO_ID_MISMATCH");
                return;
            }
            if (managedProtection(entry) && !matchedExecution(entry,detail)) {
                markReconciling(entry,"PROTECTION_DETAIL_REQUIRES_LIFECYCLE");
                return;
            }
            if (detail.actualSize()==null || detail.actualSize().signum()<0 || detail.requestedSize()==null
                    || detail.requestedSize().signum()<=0 || detail.actualSize().compareTo(detail.requestedSize())>0) {
                markReconciling(entry,"ALGO_QUANTITY_INVALID");
                return;
            }
            if (!hasText(entry.getOkxOrdId()) && hasText(detail.algoId())) entry.setOkxOrdId(detail.algoId());
            BigDecimal requested = detail.requestedSize();
            BigDecimal actual = nonNull(detail.actualSize());
            String status = localAlgoStatus(detail.state());
            if (isCompleteEffectiveAlgo(entry) && "ALGO_EFFECTIVE".equals(status)
                    && actual.compareTo(nonNull(entry.getFilledSize())) >= 0) {
                // Confirmation of a settled order does not require a newer exchange timestamp.
                entry.setErrorMessage(null);
                if (detail.updatedAt() != null && (entry.getOkxUpdatedAt() == null
                        || detail.updatedAt().isAfter(entry.getOkxUpdatedAt()))) {
                    entry.setOkxUpdatedAt(detail.updatedAt());
                }
                return;
            }
            if (!canMergeFacts(entry, status, actual, detail.updatedAt())) {
                markReconciling(entry, "ALGO_ORDER_DETAILS_STALE_OR_INCONSISTENT");
                return;
            }
            entry.setSize(requested);
            entry.setFilledSize(actual);
            entry.setRemainingSize(remaining(requested, actual));
            entry.setAverageFillPrice(nonNull(detail.actualPrice()));
            entry.setOkxUpdatedAt(detail.updatedAt());
            entry.setOkxState(detail.state());
            entry.setStatus(status);
            if (!isEffective(detail.state())) {
                entry.setPnlCompleteness(LedgerCompleteness.UNKNOWN.name());
                entry.setErrorMessage(hasText(detail.failCode()) ? "OKX_ALGO_FAIL_CODE:" + detail.failCode() : null);
                return;
            }
            if (isSingleSymbolAgentOrder(entry)) {
                entry.setPnlCompleteness(LedgerCompleteness.COMPLETE.name());
                entry.setErrorMessage(null);
                return;
            }
            reconcileAlgoChildren(entry, detail, evidence.children());
        } catch (ObjectOptimisticLockingFailureException conflict) {
            throw conflict;
        } catch (RuntimeException ex) {
            markReconciling(entry, "ALGO_ORDER_DETAILS_UNAVAILABLE: " + compact(ex.getMessage()));
        }
    }

    private void reconcileAlgoChildren(TradeOrderEntity parent, OkxCurrentOrderService.AlgoOrderDetail algo,
                                       Map<String,NormalRead> children) {
        if (algo.childOrderIds() == null || algo.childOrderIds().isEmpty()) {
            parent.setPnlCompleteness(LedgerCompleteness.PARTIAL.name());
            parent.setErrorMessage("ALGO_CHILD_ORDER_PENDING");
            return;
        }
        BigDecimal totalChildFilled = BigDecimal.ZERO;
        BigDecimal totalLedgerFilled = BigDecimal.ZERO;
        boolean allChildrenComplete = true;
        for (String childOrderId : new java.util.LinkedHashSet<>(algo.childOrderIds())) {
            ChildReconciliation child = reconcileAlgoChild(parent, childOrderId,children.get(childOrderId));
            totalChildFilled = totalChildFilled.add(child.orderFilledSize());
            totalLedgerFilled = totalLedgerFilled.add(child.ledgerFilledSize());
            allChildrenComplete &= child.complete();
        }
        BigDecimal expected = nonNull(algo.actualSize()).abs();
        boolean complete = expected.signum() > 0
                && totalChildFilled.compareTo(expected) == 0
                && totalLedgerFilled.compareTo(expected) == 0
                && allChildrenComplete;
        parent.setPnlCompleteness(complete
                ? LedgerCompleteness.COMPLETE.name() : LedgerCompleteness.PARTIAL.name());
        parent.setErrorMessage(complete ? null : "ALGO_CHILD_FILL_RECONCILIATION_PENDING");
    }

    private ChildReconciliation reconcileAlgoChild(TradeOrderEntity parent, String childOrderId,NormalRead evidence) {
        if (!hasText(childOrderId) || evidence==null) {
            return ChildReconciliation.incomplete();
        }
        var detail=evidence.detail();
        var existing = tradeOrderRepository.findFirstByUserNameAndOkxOrdIdAndExchangeMode(
                parent.getUserName(), childOrderId, exchangeMode());
        if (existing.isPresent() && !canBindChild(parent, existing.get(), childOrderId))
            return ChildReconciliation.incomplete();
        TradeOrderEntity child = existing.orElseGet(TradeOrderEntity::new);
        if (detail == null || !hasText(detail.ordId()) || !childOrderId.equals(detail.ordId())) {
            if (existing.isPresent()) return ChildReconciliation.incomplete();
            copyChildIdentity(parent, child, childOrderId);
            markReconciling(child, "ALGO_CHILD_ORDER_DETAILS_UNAVAILABLE");
            child.setUpdatedAt(Instant.now());
            tradeOrderRepository.save(child);
            return ChildReconciliation.incomplete();
        }
        var fills=evidence.fills();
        if (fills.stream().anyMatch(f -> !matchesSide(parent, f))) return ChildReconciliation.incomplete();
        copyChildIdentity(parent, child, childOrderId);
        if (!applyDetail(child, detail)) {
            markReconciling(child, "CHILD_ORDER_DETAILS_STALE_OR_INCONSISTENT");
            tradeOrderRepository.save(child);
            return ChildReconciliation.incomplete();
        }
        if (fillLedgerService != null) {
            fills.forEach(fill -> fillLedgerService.record(child, fill));
        }
        AlgoFillReconciliation summary = AlgoFillReconciliation.summarize(detail.filledSize(), fills);
        if (nonNull(detail.filledSize()).signum() > 0 && summary.completeness() != LedgerCompleteness.COMPLETE)
            child.setFillFactsPending(true);
        boolean terminal = isTerminalNormalOrder(detail.state());
        boolean complete = fillLedgerService != null && terminal
                && summary.completeness() == LedgerCompleteness.COMPLETE;
        child.setPnlCompleteness(complete
                ? LedgerCompleteness.COMPLETE.name() : LedgerCompleteness.PARTIAL.name());
        child.setErrorMessage(complete ? null : "CHILD_FILL_RECONCILIATION_PENDING");
        child.setUpdatedAt(Instant.now());
        tradeOrderRepository.save(child);
        return new ChildReconciliation(nonNull(detail.filledSize()), summary.totalSize(), complete);
    }

    private static boolean canBindChild(TradeOrderEntity parent, TradeOrderEntity child, String ordId) {
        return child.isReduceOnly() && parent.getUserName().equals(child.getUserName())
                && parent.getExchangeMode().equals(child.getExchangeMode()) && ordId.equals(child.getOkxOrdId())
                && parent.getInstId().equals(child.getInstId()) && parent.getSide().equals(child.getSide())
                && (!hasText(child.getPosSide()) || child.getPosSide().equalsIgnoreCase(parent.getPosSide()))
                && (!hasText(child.getParentAlgoId()) || child.getParentAlgoId().equals(parent.getOkxOrdId()))
                && (!hasText(child.getPendingOrderId()) || child.getPendingOrderId().equals(parent.getPendingOrderId()))
                && (!hasText(child.getTradePlanId()) || child.getTradePlanId().equals(parent.getTradePlanId()));
    }

    private static boolean matchesSide(TradeOrderEntity order, OkxCurrentOrderService.Fill fill) {
        return hasText(order.getSide()) && order.getSide().equalsIgnoreCase(fill.side())
                && (!hasText(order.getPosSide()) || !hasText(fill.posSide())
                    || order.getPosSide().equalsIgnoreCase(fill.posSide()));
    }

    private static void copyChildIdentity(TradeOrderEntity parent, TradeOrderEntity child, String childOrderId) {
        Instant now = Instant.now();
        child.setUserName(parent.getUserName());
        child.setExchangeMode(parent.getExchangeMode());
        child.setTradePlanId(parent.getTradePlanId());
        child.setPendingOrderId(parent.getPendingOrderId());
        child.setOrderRole(parent.getOrderRole());
        child.setInstId(parent.getInstId());
        child.setSide(parent.getSide());
        child.setPosSide(parent.getPosSide());
        child.setOrdType("market");
        child.setTdMode(parent.getTdMode());
        child.setReduceOnly(true);
        child.setOkxOrdId(childOrderId);
        child.setParentAlgoId(parent.getOkxOrdId());
        if (parent.getPrice() != null && parent.getPrice().signum() > 0 && child.getProtectionTriggerPrice() == null)
            child.setProtectionTriggerPrice(parent.getPrice());
        if (child.getCreatedAt() == null) {
            child.setCreatedAt(now);
        }
        child.setUpdatedAt(now);
    }

    private static boolean isEffective(String state) {
        return "effective".equalsIgnoreCase(state) || "partially_effective".equalsIgnoreCase(state);
    }

    private static boolean isTerminalNormalOrder(String state) {
        return "filled".equalsIgnoreCase(state)
                || "canceled".equalsIgnoreCase(state)
                || "mmp_canceled".equalsIgnoreCase(state);
    }

    /** The caller has verified side, type, price and size against the original request. */
    public static void applyRecoveredEntry(TradeOrderEntity entry, OkxCurrentOrderService.OrderDetail detail) {
        if (!"ENTRY".equals(entry.getOrderRole()) || entry.isReduceOnly()
                || !detail.ordId().equals(entry.getOkxOrdId()) || !detail.clOrdId().equals(entry.getClOrdId())
                || detail.requestedSize().compareTo(entry.getSize()) != 0 || !applyDetail(entry, detail))
            throw new IllegalStateException("RECOVERED_ORDER_FACTS_CONFLICT");
        if (nonNull(detail.filledSize()).signum() > 0) entry.setFillFactsPending(true);
        if (detail.averageFillPrice() == null || detail.averageFillPrice().signum() <= 0)
            entry.setAverageFillPrice(null);
    }

    private static boolean applyDetail(TradeOrderEntity entry, OkxCurrentOrderService.OrderDetail detail) {
        BigDecimal requested = detail.requestedSize();
        BigDecimal filled = detail.filledSize();
        if (requested == null || requested.signum() <= 0 || filled == null
                || filled.signum() < 0 || filled.compareTo(requested) > 0) return false;
        String status = localStatus(detail.state(), filled);
        if (!canMergeFacts(entry, status, filled, detail.updatedAt())) return false;
        entry.setSize(requested);
        entry.setFilledSize(filled);
        entry.setRemainingSize(remaining(requested, filled));
        entry.setAverageFillPrice(nonNull(detail.averageFillPrice()));
        entry.setOkxUpdatedAt(detail.updatedAt());
        entry.setOkxState(detail.state());
        entry.setStatus(status);
        entry.setErrorMessage(null);
        return true;
    }

    static boolean canMergeFacts(TradeOrderEntity entry, String status, BigDecimal filled, Instant updatedAt) {
        Instant previousTime = entry.getOkxUpdatedAt();
        if (previousTime != null && (updatedAt == null || updatedAt.isBefore(previousTime))) return false;
        if (nonNull(filled).compareTo(nonNull(entry.getFilledSize())) < 0) return false;
        String previousStatus = entry.getStatus();
        if ("RECONCILING".equals(previousStatus) && isTerminalNormalOrder(entry.getOkxState())) {
            // The WS order fact can be terminal while its fill ledger is still incomplete.
            previousStatus = localStatus(entry.getOkxState(), entry.getFilledSize());
        }
        if (previousStatus == null || previousStatus.equals(status)) return true;
        return !isTerminalStatus(previousStatus)
                && !"RECONCILING".equals(status)
                && !("PARTIALLY_FILLED".equals(previousStatus) && "SUBMITTED".equals(status))
                && !("ALGO_PARTIALLY_EFFECTIVE".equals(previousStatus) && "PROTECTION_SUBMITTED".equals(status));
    }

    static boolean isTerminalStatus(String status) {
        return status != null && TERMINAL_STATUSES.contains(status);
    }

    private static void markReconciling(TradeOrderEntity entry, String reason) {
        if (!hasText(entry.getStatus())) entry.setStatus("RECONCILING");
        entry.setErrorMessage(RECONCILIATION_PENDING + reason);
    }

    private static boolean hasPendingDetail(TradeOrderEntity entry) {
        return entry.getErrorMessage() != null && entry.getErrorMessage().startsWith(RECONCILIATION_PENDING);
    }

    private static boolean isCompleteEffectiveAlgo(TradeOrderEntity entry) {
        return "ALGO_EFFECTIVE".equals(entry.getStatus())
                && LedgerCompleteness.COMPLETE.name().equals(entry.getPnlCompleteness());
    }

    static String localStatus(String okxState, BigDecimal filledSize) {
        String state = okxState == null ? "" : okxState.trim().toLowerCase();
        BigDecimal filled = nonNull(filledSize);
        return switch (state) {
            case "live" -> filled.signum() > 0 ? "PARTIALLY_FILLED" : "SUBMITTED";
            case "partially_filled" -> "PARTIALLY_FILLED";
            case "filled" -> "FILLED";
            case "canceled", "mmp_canceled" -> filled.signum() > 0
                    ? "PARTIALLY_FILLED_CANCELED" : "CANCELED";
            case "rejected" -> "REJECTED";
            default -> "RECONCILING";
        };
    }

    private static String localAlgoStatus(String okxState) {
        String state = okxState == null ? "" : okxState.trim().toLowerCase();
        return switch (state) {
            case "live" -> "PROTECTION_SUBMITTED";
            case "effective" -> "ALGO_EFFECTIVE";
            case "partially_effective" -> "ALGO_PARTIALLY_EFFECTIVE";
            case "canceled" -> "CANCELED";
            case "order_failed" -> "REJECTED";
            case "partially_failed" -> "RECONCILING";
            default -> "RECONCILING";
        };
    }

    static BigDecimal remaining(BigDecimal requested, BigDecimal filled) {
        BigDecimal value = nonNull(requested).subtract(nonNull(filled));
        return value.signum() < 0 ? BigDecimal.ZERO : value;
    }

    private Optional<TradeOrderEntity> findExisting(OkxCurrentOrderView order) {
        String okxOrderId = defaultText(order.ordId(), order.algoId());
        if (hasText(okxOrderId)) {
            Optional<TradeOrderEntity> byOkxId = tradeOrderRepository.findFirstByUserNameAndOkxOrdIdAndExchangeMode(
                    currentUsername(), okxOrderId, exchangeMode());
            if (byOkxId.isPresent()) {
                return byOkxId;
            }
        }
        String clientOrderId = defaultText(order.clOrdId(), order.algoClOrdId());
        if (hasText(clientOrderId)) {
            return tradeOrderRepository.findFirstByUserNameAndClOrdIdAndExchangeMode(currentUsername(), clientOrderId, exchangeMode());
        }
        return Optional.empty();
    }

    private static String currentUsername() {
        return AuthUserContext.currentUsername().orElse(OkxCredentialStore.SYSTEM_USER);
    }

    private static boolean ownedByCurrentUser(TradeOrderEntity row) {
        return row != null && currentUsername().equals(row.getUserName());
    }

    private static void addInstId(Set<String> activeInstIds, String instId) {
        if (hasText(instId)) {
            activeInstIds.add(instId);
        }
    }

    private static void addText(Set<String> values, String value) {
        if (hasText(value)) {
            values.add(value);
        }
    }

    private static BigDecimal nonNull(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }

    private static String defaultText(String value, String fallback) {
        if (hasText(value)) {
            return value;
        }
        return hasText(fallback) ? fallback : null;
    }

    private static boolean hasText(String value) {
        return value != null && !value.trim().isEmpty();
    }

    private static String compact(String message) {
        if (!hasText(message)) {
            return "unknown";
        }
        String compact = message.replaceAll("\\s+", " ").trim();
        return compact.length() > 240 ? compact.substring(0, 240) : compact;
    }

    private static void addEntryExposure(List<com.example.quant.account.dto.PositionSummary> exposures,
                                         OkxCurrentOrderView order) {
        if (order == null || order.reduceOnly() || !hasText(order.instId())) {
            return;
        }
        String posSide = hasText(order.posSide()) && !"net".equalsIgnoreCase(order.posSide())
                ? order.posSide().toLowerCase()
                : ("sell".equalsIgnoreCase(order.side()) ? "short" : "long");
        BigDecimal price = order.price() != null ? order.price()
                : (order.averageFillPrice() != null ? order.averageFillPrice() : BigDecimal.ZERO);
        exposures.add(new com.example.quant.account.dto.PositionSummary(
                order.instId(), posSide, "1", price, BigDecimal.ZERO, "OKX_CURRENT_ENTRY"));
    }

    public record SyncResult(
            int normalOrders,
            int algoOrders,
            int upserted,
            boolean failed,
            String errorMessage,
            List<String> activeInstIds,
            List<com.example.quant.account.dto.PositionSummary> activeEntryExposures
    ) {
        public SyncResult(int normalOrders, int algoOrders, int upserted, boolean failed,
                          String errorMessage, List<String> activeInstIds) {
            this(normalOrders, algoOrders, upserted, failed, errorMessage, activeInstIds, List.of());
        }

        public List<com.example.quant.account.dto.PositionSummary> activeEntryExposures() {
            return activeEntryExposures == null ? List.of() : activeEntryExposures;
        }
    }

    private record ChildReconciliation(BigDecimal orderFilledSize, BigDecimal ledgerFilledSize, boolean complete) {
        private static ChildReconciliation incomplete() {
            return new ChildReconciliation(BigDecimal.ZERO, BigDecimal.ZERO, false);
        }
    }

    private String exchangeMode() {
        return tradingMode == null ? "UNKNOWN" : tradingMode.name();
    }
}
