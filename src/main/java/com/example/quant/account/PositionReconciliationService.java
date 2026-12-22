package com.example.quant.account;

import com.example.quant.account.dto.PositionSummary;
import com.example.quant.agent.platform.TradingAgentEntity;
import com.example.quant.agent.platform.TradingAgentMode;
import com.example.quant.agent.platform.TradingAgentRepository;
import com.example.quant.auth.AuthUserContext;
import com.example.quant.ledger.TradeFillEntity;
import com.example.quant.ledger.FillAttribution;
import com.example.quant.ledger.TradeFillRepository;
import com.example.quant.order.PendingOrderService;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class PositionReconciliationService {
    private String exchangeMode = "UNKNOWN";

    @org.springframework.beans.factory.annotation.Autowired
    void configureExchangeMode(com.example.quant.config.TradingProperties properties) {
        exchangeMode = properties.mode().name();
    }

    private final PositionSnapshotService snapshots;
    private final TradeFillRepository fills;
    private final ExchangePositionRepository positions;
    private final PendingOrderService pendingOrders;
    private TradingAgentRepository tradingAgents;
    @Autowired
    private com.example.quant.agent.platform.SingleSymbolTradeRecordRepository fixedTrades;

    @Autowired(required = false)
    void configureTradingAgents(TradingAgentRepository tradingAgents) {
        this.tradingAgents = tradingAgents;
    }

    public PositionReconciliationService(PositionSnapshotService snapshots, TradeFillRepository fills,
                                         ExchangePositionRepository positions) {
        this(snapshots, fills, positions, null);
    }

    @Autowired
    public PositionReconciliationService(PositionSnapshotService snapshots, TradeFillRepository fills,
                                         ExchangePositionRepository positions,
                                         PendingOrderService pendingOrders) {
        this.snapshots = snapshots;
        this.fills = fills;
        this.positions = positions;
        this.pendingOrders = pendingOrders;
    }

    @Transactional
    public Result reconcile() {
        String owner = AuthUserContext.currentUsername().orElse(OkxCredentialStore.SYSTEM_USER);
        List<PositionSummary> exchange = snapshots.positions();
        List<TradeFillEntity> localFills = FillAttribution.forOwner(fills, owner, exchangeMode);
        Set<String> activePendingOrderIds = activePendingOrderIds();
        Set<String> activeKeys = new HashSet<>();
        int active = 0;
        int unmanaged = 0;
        for (PositionSummary position : exchange) {
            BigDecimal exchangeSize = decimal(position.size());
            if (exchangeSize.signum() == 0) {
                continue;
            }
            active++;
            String posSide = normalizedSide(position.posSide());
            activeKeys.add(key(position.instId(), posSide));
            BigDecimal localSize = localExposure(localFills, activePendingOrderIds, position.instId(), posSide);
            boolean traceable = hasTraceableFill(localFills, activePendingOrderIds, position.instId(), posSide);
            boolean singleSymbolManaged = isManagedBySingleSymbolAgent(owner, position.instId(), posSide);
            boolean managed = (traceable && localSize.compareTo(exchangeSize) == 0) || singleSymbolManaged;
            if (!managed) {
                unmanaged++;
            }
            ExchangePositionEntity row = positions.findByUserNameAndInstIdAndPosSideAndExchangeMode(
                    owner, position.instId(), posSide, exchangeMode).orElseGet(ExchangePositionEntity::new);
            row.setUserName(owner);
            row.setExchangeMode(exchangeMode);
            row.setInstId(position.instId());
            row.setPosSide(posSide);
            row.setSize(exchangeSize);
            row.setAveragePrice(position.avgPrice());
            row.setUnrealizedPnl(position.unrealizedPnl());
            row.setOwnership(managed ? "MANAGED" : "UNMANAGED");
            row.setReason(singleSymbolManaged ? "SINGLE_SYMBOL_AGENT_MANAGED"
                    : managed ? pendingOrders == null ? "LOCAL_FILL_CHAIN_MATCHED" : "ACTIVE_LOCAL_FILL_CHAIN_MATCHED"
                    : traceable ? "EXCHANGE_LOCAL_SIZE_MISMATCH" : "NO_TRACEABLE_LOCAL_FILL_CHAIN");
            row.setUpdatedAt(Instant.now());
            positions.save(row);
        }
        for (ExchangePositionEntity row : positions.findByUserName(owner)) {
            if (!exchangeMode.equals(row.getExchangeMode())) continue;
            if (row.getSize() != null && row.getSize().signum() != 0
                    && !activeKeys.contains(key(row.getInstId(), row.getPosSide()))) {
                row.setSize(BigDecimal.ZERO);
                row.setOwnership("CLOSED");
                row.setReason("EXCHANGE_POSITION_ABSENT");
                row.setUpdatedAt(Instant.now());
                positions.save(row);
            }
        }
        return new Result(active, unmanaged, false, null);
    }

    private boolean isManagedBySingleSymbolAgent(String owner, String instId, String posSide) {
        if (tradingAgents == null || instId == null) {
            return false;
        }
        return tradingAgents.findByUserNameAndActiveSymbol(owner, instId.trim().toUpperCase())
                .filter(a -> a.getMode() == TradingAgentMode.SINGLE_SYMBOL)
                .filter(a -> fixedTrades == null || fixedTrades.findFirstByAgentIdAndStatusOrderByOpenedAtDesc(
                        a.getId(), "OPEN").filter(t -> owner.equals(t.getUserName()) && exchangeMode.equals(t.getExchangeMode())
                        && instId.equalsIgnoreCase(t.getSymbol()) && t.getOrderId() != null
                        && t.getOrderId().equals(a.getActiveOrderId())).isPresent())
                .filter(a -> a.getActivePositionSide() != null && !a.getActivePositionSide().isBlank())
                .filter(a -> "net".equalsIgnoreCase(posSide)
                        || a.getActivePositionSide().equalsIgnoreCase(posSide))
                .isPresent();
    }

    /** A just-filled fixed-symbol entry may precede the general position sync. Bind only that row. */
    @Transactional
    public PositionSummary confirmSingleSymbolEntry(String owner, Long agentId, String orderId, String direction,
                                         PositionSummary position) {
        if (tradingAgents == null || owner == null || orderId == null
                || !AuthUserContext.currentUsername().filter(owner::equals).isPresent()
                || !"isolated".equalsIgnoreCase(position.marginMode())
                || !PositionSideMatcher.matches(position.instId(),direction,null,position))
            throw new IllegalStateException("Single-symbol position ownership unconfirmed");
        tradingAgents.findByUserNameAndActiveSymbol(owner,position.instId())
                .filter(a -> agentId.equals(a.getId()) && owner.equals(a.getUserName())
                        && a.getMode() == TradingAgentMode.SINGLE_SYMBOL
                        && a.getRunMode() == com.example.quant.agent.platform.TradingAgentRunMode.AUTO
                        && direction.equalsIgnoreCase(a.getActivePositionSide())
                        && orderId.equals(a.getActiveOrderId()))
                .orElseThrow(() -> new IllegalStateException("Single-symbol owner entry binding changed"));
        String side = normalizedSide(position.posSide());
        var row = positions.findByUserNameAndInstIdAndPosSideAndExchangeMode(owner,position.instId(),side,exchangeMode)
                .orElseGet(ExchangePositionEntity::new);
        if (row.getOwnership() != null && !Set.of("NOT_RECONCILED","CLOSED","MANAGED").contains(row.getOwnership()))
            throw new IllegalStateException("Position has conflicting ownership");
        row.setUserName(owner);
        row.setExchangeMode(exchangeMode);
        row.setInstId(position.instId());
        row.setPosSide(side);
        row.setSize(decimal(position.size()));
        row.setAveragePrice(position.avgPrice());
        row.setUnrealizedPnl(position.unrealizedPnl());
        row.setOwnership("MANAGED");
        row.setReason("VERIFIED_SINGLE_SYMBOL_ENTRY");
        row.setUpdatedAt(Instant.now());
        positions.saveAndFlush(row);
        // The owner-scoped snapshot reads the flushed ownership in this transaction. Any change
        // of side/size/cost, or another margin mode sharing the same ledger key, rolls it back.
        var fresh = snapshots.verifiedPositions().stream()
                .filter(p -> position.instId().equals(p.instId()) && side.equalsIgnoreCase(p.posSide())
                        && decimal(p.size()).signum() != 0).toList();
        if (fresh.size() != 1) throw new IllegalStateException("Position key changed during ownership confirmation");
        var current = fresh.get(0);
        if (!"MANAGED".equals(current.ownership()) || !position.mode().equals(current.mode())
                || !"isolated".equalsIgnoreCase(current.marginMode()) || position.avgPrice() == null || current.avgPrice() == null
                || current.avgPrice().compareTo(position.avgPrice()) != 0
                || decimal(current.size()).compareTo(decimal(position.size())) != 0
                || !PositionSideMatcher.matches(position.instId(),direction,null,current))
            throw new IllegalStateException("Exchange position changed during ownership confirmation");
        return current;
    }

    public long unmanagedCount() {
        String owner = AuthUserContext.currentUsername().orElse(OkxCredentialStore.SYSTEM_USER);
        return positions.countByUserNameAndOwnershipAndExchangeMode(owner, "UNMANAGED", exchangeMode);
    }

    private Set<String> activePendingOrderIds() {
        if (pendingOrders == null) {
            return Set.of();
        }
        return pendingOrders.allOrders().stream()
                .map(order -> order.id().toString())
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
    }

    private BigDecimal localExposure(List<TradeFillEntity> fills, Set<String> activePendingOrderIds,
                                     String instId, String posSide) {
        return fills.stream()
                .filter(fill -> instId.equals(fill.getInstId()))
                .filter(fill -> normalizedSide(fill.getPosSide()).equals(posSide))
                .filter(fill -> traceable(fill, activePendingOrderIds))
                .map(fill -> signedSize(fill, posSide))
                .reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    private boolean hasTraceableFill(List<TradeFillEntity> fills, Set<String> activePendingOrderIds,
                                     String instId, String posSide) {
        return fills.stream().anyMatch(fill -> instId.equals(fill.getInstId())
                && normalizedSide(fill.getPosSide()).equals(posSide)
                && traceable(fill, activePendingOrderIds));
    }

    private boolean traceable(TradeFillEntity fill, Set<String> activePendingOrderIds) {
        if (pendingOrders != null) {
            return hasText(fill.getPendingOrderId()) && activePendingOrderIds.contains(fill.getPendingOrderId());
        }
        return hasText(fill.getTradePlanId()) || hasText(fill.getPendingOrderId());
    }

    private static BigDecimal signedSize(TradeFillEntity fill, String posSide) {
        BigDecimal size = fill.getFillSize() == null ? BigDecimal.ZERO : fill.getFillSize();
        boolean positive = "short".equals(posSide)
                ? "sell".equalsIgnoreCase(fill.getSide())
                : "buy".equalsIgnoreCase(fill.getSide());
        return positive ? size : size.negate();
    }

    private static BigDecimal decimal(String value) {
        try {
            return value == null || value.isBlank() ? BigDecimal.ZERO : new BigDecimal(value);
        } catch (NumberFormatException ex) {
            throw new IllegalStateException("INVALID_EXCHANGE_POSITION_SIZE");
        }
    }

    private static String normalizedSide(String value) {
        return value == null || value.isBlank() ? "net" : value.trim().toLowerCase();
    }

    private static String key(String instId, String posSide) {
        return instId + "|" + posSide;
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    public record Result(int activePositions, int unmanagedPositions, boolean failed, String errorMessage) {
    }
}
