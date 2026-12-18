package com.example.quant.agent.platform;

import com.example.quant.account.AccountSnapshotService;
import com.example.quant.account.PositionSnapshotService;
import com.example.quant.account.ClosePositionRecordRepository;
import com.example.quant.account.ClosePositionRecordEntity;
import com.example.quant.account.PositionSideMatcher;
import com.example.quant.auth.AuthUserContext;
import com.example.quant.config.SingleSymbolProperties;
import com.example.quant.crypto.OkxRestClient;
import com.example.quant.okxtrade.OkxInstrumentRules;
import com.example.quant.okxtrade.OkxInstrumentRulesProvider;
import com.example.quant.okxtrade.OkxOrderGateway;
import com.example.quant.okxtrade.OkxPositionMode;
import com.example.quant.okxtrade.OkxPositionModeProvider;
import com.example.quant.okxtrade.TradingOperationContext;
import com.example.quant.okxtrade.TradingOperationType;
import com.example.quant.realtime.event.MarketEvent;
import com.example.quant.realtime.exit.SingleSymbolExitPlanner;
import com.example.quant.realtime.state.InMemoryMarketStateStore;
import com.example.quant.risk.AccountRiskGuardService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * 单币实时连续交易引擎：
 * <ul>
 *   <li>AUTO 启动后至少预热 1 分钟，行情、方向与风险检查通过后才可开仓</li>
 *   <li>固定保证金本金模型：每次开仓保证金 {@code min(B, equity)}，盈利不复利、亏损递减、亏完自动暂停</li>
 *   <li>交易所开仓同时受保证金、净值、深度及含交易成本的预计止损金额约束</li>
 *   <li>平仓结算后保留冷却时间，已有开仓意图优先对账</li>
 * </ul>
 */
@Service
public class SingleSymbolRealtimeTradingEngine {
    private static final Logger log = LoggerFactory.getLogger(SingleSymbolRealtimeTradingEngine.class);
    private static final BigDecimal FEE_BUFFER_FACTOR = new BigDecimal("0.98");
    private static final BigDecimal DEFAULT_TAKER_FEE_RATE = new BigDecimal("0.0005");
    private static final BigDecimal DEFAULT_TP_PCT = new BigDecimal("0.80");
    private static final BigDecimal DEFAULT_SL_PCT = new BigDecimal("0.40");
    static final List<Integer> LEVERAGE_TIERS = List.of(100, 75, 50, 20, 10, 5, 3);
    private static final long REVERSAL_MIN_HOLD_MINUTES = 20L;
    private static final long REVERSAL_DEEP_HOLD_MINUTES = 15L;
    private static final long REVERSAL_REVIEW_COOLDOWN_SECONDS = 900L; // 15 分钟冷却
    private static final double REVERSAL_LOSS_R_THRESHOLD = -0.50;
    private static final double REVERSAL_DEEP_LOSS_R_THRESHOLD = -0.70;
    private static final long POST_TRADE_COOLDOWN_SECONDS = 600L;
    private static final long LOSS_STREAK_COOLDOWN_SECONDS = 3600L;
    private static final long MAKER_CANCEL_COOLDOWN_SECONDS = 30L; // Maker 挂单 10s 未成交撤单后冷却 30 秒
    private static final long TIME_STOP_MAJOR_MINUTES = 90L;
    private static final long TIME_STOP_ALT_MEME_MINUTES = 60L;
    private static final double TIME_STOP_LOSS_R_THRESHOLD = -0.10;

    private final TradingAgentRepository agentRepository;
    private final AgentRunRepository runRepository;
    private final InMemoryMarketStateStore marketStateStore;
    private final OkxOrderGateway okxOrderGateway;
    private final OkxInstrumentRulesProvider instrumentRulesProvider;
    private final OkxPositionModeProvider positionModeProvider;
    private final PositionSnapshotService positionSnapshotService;
    private final OkxRestClient okxRestClient;
    private final SingleSymbolProperties singleSymbolProperties;
    private final AccountRiskGuardService accountRiskGuardService;
    private final ObjectMapper objectMapper;
    private final SingleSymbolLiveEntry liveEntry;

    @Autowired
    void configureEntryLimit(com.example.quant.config.ContractProperties contracts,
                             com.example.quant.config.AgentProperties agents) {
        liveEntry.configureSingleLossRate(SingleSymbolEntryRisk.lossRate(contracts, agents));
    }
    private final Map<Long, Object> agentLocks = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, Instant> lastReversalReviewAt = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, String> systemClosedTrades = new ConcurrentHashMap<>();
    private SingleSymbolAiAdvisor aiAdvisor;
    private SingleSymbolTradeRecordRepository tradeRecordRepository;
    private AccountSnapshotService accountSnapshotService;
    @Autowired private ClosePositionRecordRepository closeReceipts;
    @Autowired(required = false) AutoCloseReflectionService autoReflection;
    @Autowired(required = false) private DirectionCandles directionCandles;
    @Autowired private SingleSymbolExitAudit exitAudit;
    @Autowired SingleSymbolYellowLight yellowLight;
    private SingleSymbolProtectionService protection;
    private SingleSymbolAccountLock accountLock;
    private org.springframework.transaction.support.TransactionTemplate ledgerTransaction;

    @Autowired
    void configureProtection(SingleSymbolProtectionService protection, SingleSymbolAccountLock accountLock,
                             org.springframework.transaction.support.TransactionTemplate ledgerTransaction) {
        this.ledgerTransaction = ledgerTransaction;
        this.protection = protection;
        this.accountLock = accountLock;
    }

    @Autowired(required = false)
    void configureAccountSnapshot(AccountSnapshotService accountSnapshotService) {
        this.accountSnapshotService = accountSnapshotService;
    }

    @Autowired(required = false)
    void configureAiAndLedger(
            SingleSymbolAiAdvisor aiAdvisor,
            SingleSymbolTradeRecordRepository tradeRecordRepository
    ) {
        this.aiAdvisor = aiAdvisor;
        this.tradeRecordRepository = tradeRecordRepository;
    }

    @Autowired
    public SingleSymbolRealtimeTradingEngine(
            TradingAgentRepository agentRepository,
            AgentRunRepository runRepository,
            InMemoryMarketStateStore marketStateStore,
            OkxOrderGateway okxOrderGateway,
            OkxInstrumentRulesProvider instrumentRulesProvider,
            OkxPositionModeProvider positionModeProvider,
            PositionSnapshotService positionSnapshotService,
            OkxRestClient okxRestClient,
            SingleSymbolProperties singleSymbolProperties,
            @Autowired(required = false) AccountRiskGuardService accountRiskGuardService,
            ObjectMapper objectMapper, ExitPolicyResolver exitPolicies
    ) {
        this.agentRepository = agentRepository;
        this.runRepository = runRepository;
        this.marketStateStore = marketStateStore;
        this.okxOrderGateway = okxOrderGateway;
        this.instrumentRulesProvider = instrumentRulesProvider;
        this.positionModeProvider = positionModeProvider;
        this.positionSnapshotService = positionSnapshotService;
        this.okxRestClient = okxRestClient;
        this.singleSymbolProperties = singleSymbolProperties == null ? new SingleSymbolProperties() : singleSymbolProperties;
        this.accountRiskGuardService = accountRiskGuardService;
        this.objectMapper = objectMapper;
        this.liveEntry = new SingleSymbolLiveEntry(okxRestClient, okxOrderGateway, positionModeProvider, agentRepository, objectMapper, exitPolicies);
    }

    @EventListener(ApplicationReadyEvent.class)
    public void backfillMissingFeesOnStartup() {
        if (tradeRecordRepository == null) {
            return;
        }
        try {
            List<TradingAgentEntity> agents = agentRepository.findByModeAndActiveSymbolIsNotNull(TradingAgentMode.SINGLE_SYMBOL);
            for (TradingAgentEntity candidate : agents) {
                Object lock = agentLocks.computeIfAbsent(candidate.getId(), k -> new Object());
                synchronized (lock) {
                    TradingAgentEntity agent = agentRepository.findById(candidate.getId()).orElse(null);
                    if (agent == null) {
                        continue;
                    }
                    List<SingleSymbolTradeRecordEntity> records = tradeRecordRepository.findByAgentIdOrderByOpenedAtAsc(agent.getId());
                    if (records.isEmpty()) {
                        continue;
                    }
                    BigDecimal totalFee = BigDecimal.ZERO;
                    boolean anyRecordUpdated = false;
                    for (SingleSymbolTradeRecordEntity rec : records) {
                        BigDecimal fee = rec.getFeeUsdt();
                        if (rec.getExitPolicyJson() == null && fee.signum() <= 0 && rec.getMarginUsdt() != null && rec.getMarginUsdt().signum() > 0 && rec.getLeverage() > 0) {
                            BigDecimal notional = rec.getMarginUsdt().multiply(BigDecimal.valueOf(rec.getLeverage()));
                            BigDecimal multiplier = "CLOSED".equalsIgnoreCase(rec.getStatus())
                                    ? BigDecimal.valueOf(2)
                                    : BigDecimal.ONE;
                            fee = notional.multiply(DEFAULT_TAKER_FEE_RATE).multiply(multiplier)
                                    .setScale(4, RoundingMode.HALF_UP);
                            rec.setFeeUsdt(fee);
                            tradeRecordRepository.save(rec);
                            anyRecordUpdated = true;
                        }
                        totalFee = totalFee.add(fee);
                    }
                    BigDecimal scaledTotal = totalFee.setScale(4, RoundingMode.HALF_UP);
                    if (anyRecordUpdated || scaledTotal.compareTo(agent.getCumulativeFeeUsdt()) > 0) {
                        agent.setCumulativeFeeUsdt(scaledTotal);
                        agentRepository.save(agent);
                        log.info("Backfilled fees for SingleSymbol agentId={} symbol={} cumulativeFeeUsdt={}",
                                agent.getId(), agent.getActiveSymbol(), scaledTotal);
                    }
                }
            }
        } catch (Exception ex) {
            log.warn("SingleSymbol startup fee backfill skipped: {}", ex.getMessage());
        }
    }

    @Scheduled(fixedDelay = 2000L)
    public void tick() {
        List<TradingAgentEntity> agents = agentRepository.findByModeAndActiveSymbolIsNotNull(TradingAgentMode.SINGLE_SYMBOL)
                .stream()
                .filter(a -> (singleSymbolProperties.enabled() && a.getStatus() == TradingAgentStatus.RUNNING)
                        || a.getActivePositionSide() != null || a.getPendingEntryJson() != null)
                .filter(a -> a.getActiveSymbol() != null && !a.getActiveSymbol().isBlank())
                .toList();
        for (TradingAgentEntity agent : agents) {
            try {
                processAgent(agent.getId(), false);
            } catch (Exception ex) {
                log.warn("SingleSymbolRealtimeTradingEngine tick error agentId={} symbol={}: {}",
                        agent.getId(), agent.getActiveSymbol(), ex.getMessage());
            }
        }
    }

    /**
     * 手动执行一次单币引擎。AUTO 仍须遵守预热和冷却时间。
     */
    public AgentRunView runNowForAgent(Long agentId) {
        AgentRunEntity run = processAgent(agentId, true);
        if (run != null) {
            return toView(run);
        }
        TradingAgentEntity agent = agentRepository.findById(agentId)
                .orElseThrow(() -> new IllegalArgumentException("交易 Agent 不存在: " + agentId));
        return new AgentRunView(
                0L, agent.getId(), agent.getVersionNo(), "realtime-noop",
                agent.getRunMode().name(),
                agent.getLastDecision() == null ? "HOLDING" : agent.getLastDecision(),
                agent.getActiveSymbol(), agent.getActivePositionSide(), "REALTIME_RULE",
                agent.getLastSummary() == null ? "当前持仓运行中，等待止盈/止损触发" : agent.getLastSummary(),
                List.of(), 0L, Instant.now()
        );
    }

    AgentRunEntity processAgent(Long agentId, boolean ignoreWarmup) {
        Object lock = agentLocks.computeIfAbsent(agentId, k -> new Object());
        synchronized (lock) {
            TradingAgentEntity initial = agentRepository.findById(agentId).orElse(null);
            if (initial == null) return null;
            if (accountLock == null || initial.getRunMode() == TradingAgentRunMode.PAPER) {
                return processCurrent(initial, ignoreWarmup);
            }
            return accountLock.run(initial.getUserName(), () -> agentRepository.findById(agentId)
                    .map(agent -> processCurrent(agent, ignoreWarmup)).orElse(null));
        }
    }

    private AgentRunEntity processCurrent(TradingAgentEntity agent, boolean ignoreWarmup) {
        if (agent.getArchivedAt() != null || agent.getMode() != TradingAgentMode.SINGLE_SYMBOL
                || agent.getActiveSymbol() == null || agent.getActiveSymbol().isBlank()) return null;
        if (agent.getRunMode() == TradingAgentRunMode.AUTO) {
            return AuthUserContext.withBoundOkxAccount(agent.getUserName(), () -> processAgentAsUser(agent, ignoreWarmup));
        }
        return AuthUserContext.callAs(agent.getUserName(), () -> processAgentAsUser(agent, ignoreWarmup));
    }

    /** Deletion may refresh a known order but must never place, amend or cancel an order. */
    String verifyRetiredForDelete(TradingAgentEntity agent, String symbol) {
        if (protection == null || protection.retire(agent, symbol, false) == SingleSymbolProtectionService.ExitResult.WAITING)
            throw new IllegalArgumentException("开仓、保护单或其触发子单仍待交易所确认");
        return FixedSymbolExchangeScope.capture(okxRestClient.tradingMode());
    }

    @Scheduled(fixedDelay = 60000L, initialDelay = 60000L)
    public void reconcileArchivedTrades() {
        for (TradingAgentEntity candidate : agentRepository.findByArchivedAtIsNotNullAndActivePositionSideIsNotNull()) {
            try {
                accountLock.run(candidate.getUserName(), () -> AuthUserContext.withBoundOkxAccount(candidate.getUserName(), () -> {
                    agentRepository.findById(candidate.getId()).ifPresent(this::settleArchivedTrade);
                    return true;
                }));
            } catch (RuntimeException ex) {
                log.warn("Archived fixed-agent settlement pending agentId={}: {}", candidate.getId(), ex.getMessage());
            }
        }
    }

    void settleArchivedTrade(TradingAgentEntity agent) {
        if (agent.getArchivedAt() == null || agent.getActivePositionSide() == null) return;
        FixedSymbolExchangeScope.requireMode(agent.getArchivedExchangeMode(), okxRestClient.tradingMode());
        var trade = tradeRecordRepository.findFirstByAgentIdAndStatusOrderByOpenedAtDesc(agent.getId(), "OPEN").orElse(null);
        if (trade == null || !agent.getUserName().equals(trade.getUserName())
                || !agent.getActiveOrderId().equals(trade.getOrderId())
                || !agent.getActivePositionSide().equalsIgnoreCase(trade.getDirection())) return;
        var settlement = resolveClosedPositionSettlement(agent, trade.getSymbol());
        if (settlement == null || settlement.closedAt().isAfter(agent.getArchivedAt())) return;
        var closed = persistLedger(agent, () -> {
            var result = closeLatestTradeRecord(agent.getId(), settlement);
            agent.setCumulativeFeeUsdt(agent.getCumulativeFeeUsdt().add(result.incrementalFee()));
            agent.setCumulativeRealizedPnlUsdt(agent.getCumulativeRealizedPnlUsdt().add(settlement.realizedPnl()));
            agent.clearActivePosition();
            agent.setUpdatedAt(Instant.now());
            return result.trade();
        });
        reflectAfterCommit(agent, closed, "归档后核实已平仓，按平仓成交结算");
        clearExitState(trade.getId());
    }

    private void clearExitState(Long tradeId) {
        if (tradeId == null) return;
        if (yellowLight != null) yellowLight.clear(tradeId);
        lastReversalReviewAt.remove(tradeId);
        systemClosedTrades.remove(tradeId);
    }

    private AgentRunEntity processAgentAsUser(TradingAgentEntity agent, boolean ignoreWarmup) {
        Instant now = Instant.now();
        String symbol = agent.getActiveSymbol().trim().toUpperCase(Locale.ROOT);

        // 1. 若当前记录有持仓，先检查是否已被止盈/止损平仓；若仍在持仓，执行逐级移动止损
        if (agent.getActivePositionSide() != null && !agent.getActivePositionSide().isBlank()) {
            SingleSymbolTradeRecordEntity activeTrade = tradeRecordRepository != null
                    ? tradeRecordRepository.findFirstByAgentIdAndStatusOrderByOpenedAtDesc(agent.getId(), "OPEN").orElse(null) : null;
            if (activeTrade != null && activeTrade.getExitPolicyJson() != null) {
                FixedSymbolExchangeScope.requireMatch(activeTrade.getExitPolicyJson(), activeTrade.getExchangeMode(), okxRestClient.tradingMode());
            }
            boolean entryFinal = refreshPartialEntry(agent, symbol);
            if (isPositionStillOpen(agent, symbol, activeTrade)) {
                if (agent.getRunMode() != TradingAgentRunMode.PAPER && protection != null) {
                    protection.reconcile(agent, symbol);
                }
                if (activeTrade != null
                        && agent.getPendingEntryJson() == null && agent.getStatus() == TradingAgentStatus.RUNNING) {
                    evaluateActivePositionExit(agent, activeTrade, symbol, now);
                }
                if (agent.getRunMode() != TradingAgentRunMode.PAPER || activeTrade == null
                        || !systemClosedTrades.containsKey(activeTrade.getId())) return null;
            }
            if (!entryFinal) return null;
            // Once a position is confirmed flat, retire its owned exchange orders even
            // when OKX has not published the final P&L / positions-history row yet.
            boolean exchange = agent.getRunMode() != TradingAgentRunMode.PAPER && protection != null;
            SingleSymbolProtectionService.ExitResult exit = null;
            if (exchange && activeTrade != null) {
                exit = protection.retire(agent, symbol);
                if (exit == SingleSymbolProtectionService.ExitResult.WAITING) return null;
            }
            SingleSymbolClosedPosition settlement = resolveClosedPositionSettlement(agent, symbol);
            if (settlement == null) return null;
            if (exchange && exit == null) exit = protection.retire(agent, symbol);
            if (exit == SingleSymbolProtectionService.ExitResult.WAITING) return null;
            String systemExitReason = activeTrade != null ? systemClosedTrades.get(activeTrade.getId()) : null;
            boolean externalClose = systemExitReason == null
                    && exit == SingleSymbolProtectionService.ExitResult.EXTERNAL_OR_UNATTRIBUTED;
            BigDecimal realizedPnl = settlement.realizedPnl();
            BigDecimal newCumPnl = agent.getCumulativeRealizedPnlUsdt().add(realizedPnl).setScale(4, RoundingMode.HALF_UP);
            agent.setCumulativeRealizedPnlUsdt(newCumPnl);
            String closedSide = agent.getActivePositionSide();
            agent.clearActivePosition();
            agent.setLastRunAt(now);
            agent.setUpdatedAt(now);

            BigDecimal equity = exchange && tradeRecordRepository != null && okxRestClient.tradingMode() != null
                    && okxRestClient.tradingMode().writesEnabled()
                    ? SingleSymbolEntryRisk.exchangeEquity(agent, tradeRecordRepository, okxRestClient.tradingMode())
                            .add(realizedPnl)
                    : agent.currentEquityUsdt();
            String closeSummary = String.format(
                    "持仓已平仓(%s %s)，本笔已实现盈亏=%s USDT，累计盈亏=%s USDT，当前净值=%s USDT",
                    symbol, closedSide, fmt(realizedPnl), fmt(newCumPnl), fmt(equity));
            if (systemExitReason != null) {
                closeSummary += "；" + systemExitReason;
            }

            boolean exhausted = equity.signum() <= 0;
            String closeDecision = exhausted ? "PAUSED_BUDGET_EXHAUSTED" : "CLOSED";
            if (externalClose && !exhausted) {
                closeDecision = "PAUSED_EXTERNAL_CLOSE";
                closeSummary += "；平仓成交包含手动或来源未确认的退出，已暂停新开仓";
            }
            if (exhausted || externalClose) agent.setStatus(TradingAgentStatus.PAUSED);
            boolean lossCooldown = !exhausted && !externalClose && realizedPnl.signum() < 0;
            boolean profitCooldown = !exhausted && !externalClose
                    && realizedPnl.signum() >= 0
                    && (agent.getRunMode() != TradingAgentRunMode.PAPER || systemExitReason != null);
            if (lossCooldown) {
                // The current loss is still OPEN in the ledger until settlement below.
                if (recentClosedLosses(agent.getId()) >= 2) {
                    agent.setNextTradeAt(now.plusSeconds(LOSS_STREAK_COOLDOWN_SECONDS));
                    closeSummary += "；连续亏损 3 笔，自动冷却 60 分钟并减半仓位";
                } else {
                    agent.setNextTradeAt(now.plusSeconds(POST_TRADE_COOLDOWN_SECONDS));
                    closeSummary += "；本笔亏损，自动冷却 " + POST_TRADE_COOLDOWN_SECONDS / 60 + " 分钟后再评估开仓";
                }
            } else if (profitCooldown) {
                agent.setNextTradeAt(now.plusSeconds(POST_TRADE_COOLDOWN_SECONDS));
                closeSummary += "；止盈冷却 " + POST_TRADE_COOLDOWN_SECONDS / 60 + " 分钟后再评估开仓";
            } else {
                agent.setNextTradeAt(now);
            }
            agent.setLastDecision(closeDecision);
            agent.setLastSummary(exhausted ? closeSummary + "；本金已亏完，自动暂停" : closeSummary);
            var closed = persistLedger(agent, () -> {
                var result = closeLatestTradeRecord(agent.getId(), settlement);
                agent.setCumulativeFeeUsdt(agent.getCumulativeFeeUsdt().add(result.incrementalFee()).setScale(4, RoundingMode.HALF_UP));
                return result.trade();
            });
            if (lossCooldown && aiAdvisor != null && closedSide != null && closed != null
                    && closed.getClosedAt() != null && closed.getSettlementReceivedAt() != null) {
                Instant received = closed.getSettlementReceivedAt();
                Instant visibleAt = received.isAfter(closed.getClosedAt()) ? received : closed.getClosedAt();
                String direction = "long".equalsIgnoreCase(closedSide) ? "LONG" : "SHORT";
                afterLedgerCommit(() -> aiAdvisor.recordRecentLoss(agent.getId(), direction, visibleAt));
            }
            reflectAfterCommit(agent, closed, agent.getLastSummary());
            if (activeTrade != null) clearExitState(activeTrade.getId());
            AgentRunEntity closeRun = saveRun(agent, closeDecision, symbol, closedSide, agent.getLastSummary(), List.of());
            if (exhausted || externalClose || lossCooldown || profitCooldown) return closeRun;
            log.info("SingleSymbol agentId={} closed position, continuing immediately: {}", agent.getId(), closeSummary);
        }

        if (agent.getPendingEntryJson() == null && (agent.getStatus() != TradingAgentStatus.RUNNING
                || agent.isExitOnly() || agent.getRunMode() == TradingAgentRunMode.MANUAL_CONFIRM
                || (accountRiskGuardService != null && accountRiskGuardService.isKillSwitchActive()))) return null;

        // 2. 启动后 1 分钟准时开首单检查
        boolean exchangeEntry = agent.getPendingEntryJson() == null && agent.getRunMode() == TradingAgentRunMode.AUTO;
        if (exchangeEntry && (!singleSymbolProperties.enabled()
                || !singleSymbolProperties.allowedTradingMode().writesEnabled()
                || singleSymbolProperties.allowedTradingMode() != okxRestClient.tradingMode())) {
            if (ignoreWarmup) throw new IllegalStateException("单币交易未启用或当前交易环境未获授权");
            return null;
        }
        if (agent.getPendingEntryJson() == null && (!ignoreWarmup || exchangeEntry)
                && agent.getNextTradeAt() != null && now.isBefore(agent.getNextTradeAt())) {
            return null;
        }

        // 3. 优先对账已有意图
        SingleSymbolLiveEntry.Intent pending = liveEntry.pending(agent);
        if (pending != null && (!symbol.equals(pending.symbol()) || agent.getRunMode() == TradingAgentRunMode.PAPER)) {
            throw new IllegalStateException("待对账开仓意图与当前 Agent 模式或合约不匹配");
        }
        // 4. 获取实时价格与行情视图（WS 优先，REST 兜底）+ 预热硬门槛（至少 5 根 1m K 线且买卖五档深度齐全）
        InMemoryMarketStateStore.SymbolMarketView view = marketStateStore.snapshot(symbol);
        BigDecimal entryPrice = pending == null ? resolveLivePrice(symbol, view) : pending.price();
        if (entryPrice == null || entryPrice.signum() <= 0) {
            log.warn("SingleSymbol agentId={} symbol={} live price unavailable, retry next tick", agent.getId(), symbol);
            return null;
        }
        if (pending == null && agent.getRunMode() != TradingAgentRunMode.PAPER) {
            int candleCount = (view == null || view.candles1m() == null) ? 0 : view.candles1m().size();
            boolean hasDepth = view != null
                    && view.top5BidDepthUsdt() != null && view.top5BidDepthUsdt().signum() > 0
                    && view.top5AskDepthUsdt() != null && view.top5AskDepthUsdt().signum() > 0;
            if (candleCount < 5 || !hasDepth) {
                log.info("SingleSymbol agentId={} symbol={} warmup gate waiting (candles1m={}, hasDepth={})",
                        agent.getId(), symbol, candleCount, hasDepth);
                agent.setLastDecision("WARMUP_WAITING");
                agent.setLastSummary(String.format("行情预热中（当前 1m K线=%d/5，盘口深度=%s），暂不开仓",
                        candleCount, hasDepth ? "就绪" : "等待中"));
                agent.setUpdatedAt(now);
                agentRepository.save(agent);
                return null;
            }
        }

        // 5. 生成方向与本笔退出方案。待对账订单沿用已冻结的计划。
        BigDecimal atr14 = view == null ? null : computeAtr14(view.candles1m());
        String direction;
        String aiModel;
        String decisionReason;
        SingleSymbolAiAdvisor.Signal signal;
        JsonNode exitProposal = null;
        ExitPolicy policyForEntry = pending == null && agent.getRunMode() == TradingAgentRunMode.AUTO
                ? liveEntry.policyFor(agent, symbol) : null;
        BigDecimal rawTp;
        BigDecimal rawSl;
        boolean preferMaker = false;
        double confidenceMultiplier = 1.0;
        boolean rangeMode = false;
        if (pending != null) {
            signal = pending.signal();
            direction = pending.side().toUpperCase(Locale.ROOT);
            aiModel = pending.model();
            decisionReason = pending.reason();
            rawTp = pending.tp();
            rawSl = pending.sl();
        } else if (aiAdvisor != null) {
            SingleSymbolAiAdvisor.AiTradePlan aiPlan = aiAdvisor.analyze(agent, symbol, entryPrice, view, atr14, policyForEntry);
            signal = aiPlan.signal();
            direction = aiPlan.direction();
            if (direction == null) {
                String skip = aiPlan.skipReason();
                return skipAnalysis(agent, symbol, null, skip == null || skip.isBlank() ? "SKIP_DIRECTION_CONFLICT" : skip,
                        aiPlan.reason(), now);
            }
            exitProposal = aiPlan.exitPlan();
            aiModel = aiPlan.modelName();
            decisionReason = aiPlan.reason();
            rawTp = aiPlan.tpPrice();
            rawSl = aiPlan.slPrice();
            preferMaker = aiPlan.preferMaker();
            confidenceMultiplier = aiPlan.riskMultiplier();
            rangeMode = aiPlan.rangeMode();
        } else {
            signal = new SingleSymbolAiAdvisor.Signal("RULE", null, null);
            SymbolProfile ruleProfile = SymbolProfile.classify(symbol, entryPrice, view, atr14);
            DirectionDecision decision = ruleProfile.decideRuleDirection(agent.getDirectionPreference(), entryPrice, view);
            direction = decision.direction();
            aiModel = "REALTIME_SINGLE_SYMBOL";
            decisionReason = decision.reason();
            rawTp = null;
            rawSl = null;
        }
        if (policyForEntry != null) {
            var selected = ExitPolicyResolver.forTrade(agent, policyForEntry, exitProposal);
            if (selected.policy() == null) {
                return skipAnalysis(agent, symbol, direction, "SKIP_EXIT_PLAN", selected.reason() + "；" + decisionReason, now);
            }
            policyForEntry = selected.policy();
            if (directionCandles != null) {
                double atr15mPct = DirectionalStructureAnalyzer.atrPct(directionCandles.get(symbol, "15m", now), 14);
                policyForEntry = ExitPolicyResolver.adaptVolatilityStop(agent, policyForEntry, atr15mPct);
            }
            try {
                policyForEntry = ExitPolicyResolver.adaptRangeReversionTargets(agent, policyForEntry, rangeMode);
            } catch (IllegalArgumentException invalid) {
                return skipAnalysis(agent, symbol, direction, "SKIP_EXIT_PLAN",
                        "震荡止盈方案未通过校验（" + invalid.getMessage() + "）；" + decisionReason, now);
            }
            // LiveEntry sizes and attaches the stop from the frozen R percentage at the executable quote.
            rawSl = null;
            decisionReason = selected.reason() + "；" + decisionReason;
        }
        String posSide = "LONG".equals(direction) ? "long" : "short";

        // 新仓按当前交易环境的已结算盈亏折算可用保证金。
        BigDecimal entryEquity = exchangeEntry && tradeRecordRepository != null
                ? SingleSymbolEntryRisk.exchangeEquity(agent, tradeRecordRepository, okxRestClient.tradingMode())
                : agent.currentEquityUsdt();
        BigDecimal orderMargin = entryEquity.signum() <= 0 ? BigDecimal.ZERO
                : entryEquity.min(agent.getAllocatedBudgetUsdt());
        boolean cappedByAccountAvail = false;
        if (pending == null && orderMargin.signum() > 0 && agent.getRunMode() != TradingAgentRunMode.PAPER
                && accountSnapshotService != null) {
            try {
                var acc = accountSnapshotService.summary();
                BigDecimal avail = acc == null ? null : acc.availableBalance();
                if (avail != null && avail.signum() > 0 && avail.compareTo(orderMargin) < 0) {
                    BigDecimal maxUsable = avail.multiply(new BigDecimal("0.95")).setScale(4, RoundingMode.DOWN);
                    if (maxUsable.signum() > 0) {
                        log.info("SingleSymbol agentId={} symbol={} capping orderMargin from {} to max available {} (account avail={})",
                                agent.getId(), symbol, fmt(orderMargin), fmt(maxUsable), fmt(avail));
                        orderMargin = maxUsable;
                        cappedByAccountAvail = true;
                    }
                }
            } catch (Exception ex) {
                log.debug("SingleSymbol agentId={} account balance check skipped: {}", agent.getId(), ex.getMessage());
            }
        }
        if (pending == null && orderMargin.signum() <= 0) {
            agent.setStatus(TradingAgentStatus.PAUSED);
            agent.setLastDecision("PAUSED_BUDGET_EXHAUSTED");
            agent.setLastSummary("剩余保证金已耗尽(" + fmt(entryEquity) + " USDT)，自动暂停");
            agent.setUpdatedAt(now);
            agentRepository.save(agent);
            return saveRun(agent, "PAUSED_BUDGET_EXHAUSTED", symbol, null, agent.getLastSummary(), List.of());
        }

        // 6. 读取合约规则 + 按固定梯度 [100, 75, 50, 20, 10, 5, 3] 预降级杠杆
        OkxInstrumentRules rules;
        try {
            rules = instrumentRulesProvider.rules(symbol);
        } catch (Exception ex) {
            if (pending == null && isPermanentSymbolUnavailableError(ex.getMessage())) {
                return handlePermanentSymbolError(agent, symbol, direction, ex.getMessage(), now);
            }
            throw ex;
        }
        SymbolProfile symbolProfile = SymbolProfile.classify(symbol, entryPrice, view, atr14);
        int profiledRequestedLeverage = Math.min(Math.max(1, agent.getMaxLeverage()), symbolProfile.maxLeverageCap());
        List<Integer> leverageCandidates = buildLeverageCandidates(profiledRequestedLeverage, rules.maxLeverage());
        int leverage = leverageCandidates.get(0);
        double throttle = pending == null && recentClosedLosses(agent.getId()) >= 2 ? 0.5 : 1.0;
        double riskMultiplier = confidenceMultiplier * throttle;
        boolean paper = agent.getRunMode() == TradingAgentRunMode.PAPER;
        BigDecimal unscaledMargin = orderMargin;
        if (paper) orderMargin = orderMargin.multiply(BigDecimal.valueOf(riskMultiplier));
        BigDecimal effectiveMargin = orderMargin.multiply(FEE_BUFFER_FACTOR);
        BigDecimal notionalUsdt = effectiveMargin.multiply(BigDecimal.valueOf(leverage));
        BigDecimal baseQty = notionalUsdt.divide(entryPrice, 12, RoundingMode.DOWN);
        BigDecimal rawContractSize = rules.normalizeEntrySize(baseQty, entryPrice);
        BigDecimal contractSize = rules.capToMaxMarketSize(rawContractSize);
        boolean cappedByMaxMktSz = rawContractSize.signum() > 0 && contractSize.compareTo(rawContractSize) < 0;

        if (pending == null && contractSize.signum() <= 0) {
            BigDecimal minNotional = rules.contractValueInQuoteCurrencyForAudit()
                    ? rules.minSize().multiply(rules.contractValue())
                    : rules.minSize().multiply(rules.contractValue()).multiply(entryPrice);
            BigDecimal minMargin = minNotional.divide(
                    BigDecimal.valueOf(leverage).multiply(FEE_BUFFER_FACTOR), 2, RoundingMode.UP);
            if (paper && riskMultiplier < 1 && unscaledMargin.compareTo(minMargin) >= 0) {
                return skipAnalysis(agent, symbol, direction, "SKIP_RISK_MIN_SIZE", "风险倍率调整后不足最小下单张数", now);
            }
            agent.setStatus(TradingAgentStatus.PAUSED);
            agent.setLastDecision("PAUSED_BELOW_MIN_SIZE");
            agent.setLastSummary(String.format(
                    "可用保证金 %s USDT × %dx 不足 %s 最小下单张数(minSz=%s，约需保证金 %s USDT)，自动暂停",
                    fmt(orderMargin), leverage, symbol, rules.minSize().toPlainString(), fmt(minMargin)));
            agent.setUpdatedAt(now);
            agentRepository.save(agent);
            return saveRun(agent, "PAUSED_BELOW_MIN_SIZE", symbol, direction, agent.getLastSummary(), List.of());
        }

        if (paper && (rawTp == null || rawSl == null)) {
            TradingAgentEntity exitConfig = ensureExitDefaults(agent);
            SingleSymbolExitPlanner.AgentExitPlan exitPlan = SingleSymbolExitPlanner.plan(
                    exitConfig, direction, entryPrice, atr14, contractSize, rules.minSize(), false);
            rawTp = exitPlan.takeProfitLegs().get(0).price();
            rawSl = exitPlan.stopLossPrice();
        }
        BigDecimal tpPrice = paper ? rules.normalizePrice(rawTp) : null;
        BigDecimal slPrice = paper ? rules.normalizePrice(rawSl) : null;

        long startMs = System.currentTimeMillis();
        List<AgentRunStep> steps = new ArrayList<>();
        steps.add(new AgentRunStep(1, "AI_ANALYSIS", "PASSED",
                paper ? String.format("[%s] %s | TP=%s SL=%s | %s", aiModel, direction, fmtPrice(tpPrice), fmtPrice(slPrice), decisionReason)
                        : String.format("[%s] %s | %s", aiModel, direction, decisionReason), 1L));

        // 开仓附初始止损，分档止盈按实际成交量建立。
        SingleSymbolLiveEntry.Intent appliedIntent = null;
        String entryClientId = null;
        String orderId = null;
        int effectiveLeverage = leverage;
        if (agent.getRunMode() == TradingAgentRunMode.PAPER) {
            orderId = "PAPER-" + agent.getId() + "-" + now.toEpochMilli();
            steps.add(new AgentRunStep(2, "SIZING", "PASSED",
                    String.format("margin=%s USDT, lever=%dx, sz=%s%s, entry=%s",
                            fmt(orderMargin), effectiveLeverage, contractSize.toPlainString(),
                            cappedByMaxMktSz ? "(maxMktSz封顶)" : "", fmtPrice(entryPrice)), 1L));
            steps.add(new AgentRunStep(3, "ORDER", "PASSED", "PAPER 模拟开仓成功 ordId=" + orderId,
                    System.currentTimeMillis() - startMs));
        } else {
            try {
                SingleSymbolLiveEntry.Fill fill;
                if (pending == null) {
                    try (var sizing = SingleSymbolEntryRisk.forEntry(agent, riskMultiplier, entryEquity)) {
                        fill = liveEntry.open(agent, symbol, posSide, orderMargin, entryPrice, rawSl, policyForEntry,
                                aiModel, decisionReason, signal, rules, leverageCandidates, preferMaker);
                    }
                } else {
                    fill = liveEntry.reconcile(pending);
                }
                if (fill.quantity().signum() == 0) {
                    if (fill.terminal()) agent.setPendingEntryJson(null);
                    if (pending == null && preferMaker && fill.terminal()) {
                        String msg = String.format("震荡/过渡市 Maker 限价挂单(%s %s) 10 秒未成交已撤单，30 秒后重新评估", symbol, direction);
                        log.info("SingleSymbol agentId={} {}", agent.getId(), msg);
                        agent.setLastErrorCode(null);
                        agent.setLastDecision("MAKER_TIMEOUT_CANCELLED");
                        agent.setLastSummary(msg);
                        agent.setLastRunAt(now);
                        agent.setNextTradeAt(now.plusSeconds(MAKER_CANCEL_COOLDOWN_SECONDS));
                        agent.setUpdatedAt(now);
                        agentRepository.save(agent);
                        steps.add(new AgentRunStep(3, "ORDER", "SKIPPED", msg, System.currentTimeMillis() - startMs));
                        return saveRun(agent, "MAKER_TIMEOUT_CANCELLED", symbol, direction, msg, steps);
                    }
                    throw new IllegalStateException("开仓订单已终止且无成交");
                }
                appliedIntent = fill.intent();
                decisionReason = appliedIntent.reason();
                entryClientId = fill.intent().id();
                orderId = fill.orderId();
                effectiveLeverage = fill.intent().leverage();
                contractSize = fill.quantity();
                BigDecimal priceShift = fill.price().subtract(fill.intent().price());
                entryPrice = fill.price();
                tpPrice = rules.normalizePrice(fill.intent().tp().add(priceShift));
                if (appliedIntent.exitPolicyJson() != null) {
                    slPrice = appliedIntent.sl();
                    BigDecimal risk = entryPrice.subtract(slPrice).abs();
                    var policy = ExitPolicy.fromJson(appliedIntent.exitPolicyJson());
                    tpPrice = rules.normalizePrice(entryPrice.add(risk.multiply(policy.tp1R())
                            .multiply("long".equals(posSide) ? BigDecimal.ONE : BigDecimal.ONE.negate())));
                } else {
                    slPrice = rules.normalizePrice(fill.intent().sl().add(priceShift));
                }
                cappedByMaxMktSz = rules.maxMarketSize().signum() > 0
                        && contractSize.compareTo(rules.floorToLot(rules.maxMarketSize())) == 0;
                if (fill.terminal()) agent.setPendingEntryJson(null);
            } catch (SingleSymbolLiveEntry.EntryRiskException ex) {
                String reason = truncate(ex.getMessage(), 500);
                log.info("Single-symbol entry filtered agent={} symbol={} reason={}", agent.getId(), symbol, reason);
                agent.setLastDecision("SKIP_ENTRY_RISK");
                agent.setLastSummary(reason);
                agent.setLastRunAt(now);
                agent.setNextTradeAt(now.plusSeconds(60));
                agent.setUpdatedAt(now);
                agentRepository.save(agent);
                steps.add(new AgentRunStep(2, "SIZING", "SKIPPED", reason, System.currentTimeMillis() - startMs));
                return saveRun(agent, "SKIP_ENTRY_RISK", symbol, direction, reason, steps);
            } catch (SingleSymbolLiveEntry.IntentPersistenceException ex) {
                throw ex;
            } catch (RuntimeException ex) {
                String rawMsg = ex.getMessage() == null ? "开仓或对账未完成" : ex.getMessage();
                if (agent.getPendingEntryJson() == null && isPermanentSymbolUnavailableError(rawMsg)) {
                    return handlePermanentSymbolError(agent, symbol, direction, rawMsg, now);
                }
                String errMsg = formatHumanOrderError(rawMsg);
                log.error("SingleSymbol agentId={} symbol={} order failed: {}", agent.getId(), symbol, rawMsg);
                agent.setLastErrorCode(classifyOrderErrorCode(rawMsg));
                String outcome = agent.getPendingEntryJson() == null ? "ORDER_ERROR" : "ENTRY_PENDING";
                agent.setLastDecision(outcome);
                agent.setLastSummary(truncate(errMsg, 500));
                agent.setLastRunAt(now);
                agent.setNextTradeAt(now.plusSeconds(10));
                agent.setUpdatedAt(now);
                agentRepository.save(agent);
                steps.add(new AgentRunStep(3, "ORDER", "FAILED", errMsg, System.currentTimeMillis() - startMs));
                return saveRun(agent, outcome, symbol, direction, agent.getLastSummary(), steps);
            }
            steps.add(new AgentRunStep(2, "SIZING", "PASSED",
                    String.format("budget=%s USDT, lever=%dx%s, filled=%s%s, avgPx=%s",
                            fmt(orderMargin), effectiveLeverage,
                            effectiveLeverage < agent.getMaxLeverage() ? "(目标" + agent.getMaxLeverage() + "x降级)" : "",
                            contractSize.toPlainString(),
                            cappedByMaxMktSz ? "(maxMktSz封顶)" : "", fmtPrice(entryPrice)), 1L));
            steps.add(new AgentRunStep(3, "ORDER", "PASSED", "OKX 市价开仓成交，已请求附带初始止损 ordId=" + orderId,
                    System.currentTimeMillis() - startMs));
        }

        // 若因 maxMktSz 封顶导致实际张数小于预算，按实际占用保证金记账
        BigDecimal actualUsedMargin = orderMargin;
        if ((entryClientId != null || cappedByMaxMktSz) && effectiveLeverage > 0) {
            BigDecimal actualNotional = rules.contractValueInQuoteCurrencyForAudit()
                    ? contractSize.multiply(rules.contractValue())
                    : contractSize.multiply(rules.contractValue()).multiply(entryPrice);
            actualUsedMargin = actualNotional.divide(BigDecimal.valueOf(effectiveLeverage), 4, RoundingMode.HALF_UP);
        }

        String leverTag = effectiveLeverage < agent.getMaxLeverage()
                ? String.format("目标%dx→降级%dx", agent.getMaxLeverage(), effectiveLeverage)
                : effectiveLeverage + "x";
        String capTag = (cappedByMaxMktSz ? " [maxMktSz封顶]" : "")
                + (cappedByAccountAvail ? " [按账户最大可用余额封顶]" : "");

        BigDecimal openNotional = rules.contractValueInQuoteCurrencyForAudit()
                ? contractSize.multiply(rules.contractValue())
                : contractSize.multiply(rules.contractValue()).multiply(entryPrice);
        boolean staged = appliedIntent != null && appliedIntent.exitPolicyJson() != null;
        BigDecimal actualFee = staged ? confirmedEntryFee(symbol, orderId, contractSize) : null;
        BigDecimal openFeeUsdt = staged ? java.util.Objects.requireNonNullElse(actualFee, BigDecimal.ZERO)
                : resolveOpenOrderFee(agent, symbol, orderId, openNotional);

        agent.setActiveOrderId(orderId);
        agent.setActivePositionSide(posSide);
        agent.setActiveEntryPrice(entryPrice);
        agent.setActiveContractSize(contractSize);
        agent.setActiveMarginUsdt(actualUsedMargin.setScale(4, RoundingMode.HALF_UP));
        agent.setCumulativeFeeUsdt(agent.getCumulativeFeeUsdt().add(openFeeUsdt).setScale(4, RoundingMode.HALF_UP));
        agent.setLastErrorCode(null);
        agent.setLastDecision("OPEN_" + direction);
        agent.setLastSummary(truncate(String.format(
                "实时开仓 %s %s | 预算上限=%s U | 本次保证金=%s U (%s)%s | 成交=%s 张 | 手续费=%s U | 入场=%s | 计划 TP=%s | 初始 SL=%s | 依据=%s",
                symbol, direction, fmt(orderMargin), fmt(actualUsedMargin), leverTag, capTag, contractSize.toPlainString(),
                staged && actualFee == null ? "待回读" : fmt(openFeeUsdt), fmtPrice(entryPrice), fmtPrice(tpPrice), fmtPrice(slPrice), decisionReason), 500));
        agent.setLastRunAt(now);
        agent.setUpdatedAt(now);
        recordOpenedTrade(agent, symbol, direction, orderId, entryClientId, actualUsedMargin, effectiveLeverage, contractSize,
                entryPrice, tpPrice, slPrice, openFeeUsdt, aiModel, decisionReason, signal, now, appliedIntent, rules, actualFee);
        if (agent.getRunMode() != TradingAgentRunMode.PAPER && protection != null) {
            protection.reconcile(agent, symbol);
        }

        log.info("SingleSymbol agentId={} opened {} {} sz={} margin={} lever={}x tp={} sl={} ordId={}",
                agent.getId(), symbol, direction, contractSize, fmt(actualUsedMargin), effectiveLeverage,
                fmtPrice(tpPrice), fmtPrice(slPrice), orderId);
        return saveRun(agent, "OPEN_" + direction, symbol, direction, agent.getLastSummary(), steps);
    }

    /**
     * 持仓中主动风控离场检查（仅对未锁利的 stage=0 持仓生效）：
     * 1) 防线 2（零成本规则）：持仓超时（主流 90m / 山寨与 Meme 60m）且浮盈 < 0.15R → 超时死盘平仓；
     * 2) 防线 1（硬指标先筛 + AI 终审）：持仓 >= 20m、浮亏 <= -0.50R、5m EMA20 与 15m 双双反转且 AI 判 CLOSE → 趋势反转平仓。
     */
    void evaluateActivePositionExit(
            TradingAgentEntity agent,
            SingleSymbolTradeRecordEntity activeTrade,
            String symbol,
            Instant now
    ) {
        if (activeTrade == null || activeTrade.getId() == null || activeTrade.getOpenedAt() == null) return;
        if (systemClosedTrades.containsKey(activeTrade.getId())) return; // 已提交主动平仓，等待成交对账

        BigDecimal entryPrice = activeTrade.getEntryPrice();
        if (entryPrice == null || entryPrice.signum() <= 0) return;
        BigDecimal initialRisk = activeTrade.getInitialRisk();
        BigDecimal initialStop = activeTrade.getInitialStopPrice() == null ? activeTrade.getSlPrice() : activeTrade.getInitialStopPrice();
        if ((initialRisk == null || initialRisk.signum() <= 0) && initialStop != null) {
            initialRisk = entryPrice.subtract(initialStop).abs();
        }
        if (initialRisk == null || initialRisk.signum() <= 0) return;

        InMemoryMarketStateStore.SymbolMarketView view = marketStateStore.snapshot(symbol);
        BigDecimal livePrice = resolveLivePrice(symbol, view);
        if (livePrice == null || livePrice.signum() <= 0) return;

        long heldMinutes = Duration.between(activeTrade.getOpenedAt(), now).toMinutes();
        boolean isLong = "long".equalsIgnoreCase(agent.getActivePositionSide());
        BigDecimal favorable = isLong ? livePrice.subtract(entryPrice) : entryPrice.subtract(livePrice);
        if (yellowLight != null) {
            var action = yellowLight.evaluate(agent, activeTrade, symbol, livePrice, view, now, isLong, favorable, initialRisk);
            if (action != null) {
                log.info("黄灯预警 tradeId={} symbol={} side={} oppositeLead={} livePrice={} netMove={} stop={} action={}",
                        activeTrade.getId(), symbol, agent.getActivePositionSide(), action.lead(), livePrice,
                        action.netMove(), action.stop(), action.closeReason() == null ? "收紧止损" : action.closeReason());
                if (action.closeReason() != null) {
                    triggerSystemClose(agent, activeTrade, symbol, action.closeReason() + "，反向领先 " + action.lead(), now);
                    return;
                }
                if (agent.getRunMode() == TradingAgentRunMode.PAPER) {
                    activeTrade.setInitialRisk(initialRisk);
                    activeTrade.setSlPrice(action.stop());
                    tradeRecordRepository.saveAndFlush(activeTrade);
                } else {
                    protection.reconcile(agent, symbol);
                }
            }
        }
        if (activeTrade.getProtectionStage() > 0 || agent.getRunMode() == TradingAgentRunMode.PAPER) return;
        double pnlR = favorable.divide(initialRisk, 4, RoundingMode.HALF_UP).doubleValue();

        BigDecimal atr14 = view == null ? null : computeAtr14(view.candles1m());
        SymbolProfile profile = SymbolProfile.classify(symbol, livePrice, view, atr14);

        // 防线 2：超时无起色自动平仓（零 AI 成本；仅在已浮亏 < -0.10R 或 5m/15m 趋势已转反时平仓，避免持平状态白交双边换手费）
        long timeStopMinutes = (profile == SymbolProfile.MAJOR) ? TIME_STOP_MAJOR_MINUTES : TIME_STOP_ALT_MEME_MINUTES;
        if (heldMinutes >= timeStopMinutes && pnlR < 0.15) {
            boolean shouldTimeStop = pnlR < TIME_STOP_LOSS_R_THRESHOLD;
            if (!shouldTimeStop && view != null && view.candles1m() != null && !view.candles1m().isEmpty()) {
                List<double[]> bars5m = SingleSymbolAiAdvisor.merge5mBars(List.of(), view.candles1m());
                shouldTimeStop = SingleSymbolAiAdvisor.hasReversalTrigger(
                        agent.getActivePositionSide(), livePrice, view.candles1m(), bars5m);
            }
            if (shouldTimeStop) {
                String reason = String.format("超时无起色自动平仓(持仓%d分钟, 浮盈=%.2fR)", heldMinutes, pnlR);
                triggerSystemClose(agent, activeTrade, symbol, reason, now);
                return;
            }
        }

        // 防线 1：趋势反转 AI 终审平仓（深度浮亏 <= -0.70R 满 15m 即可复审；中度浮亏 <= -0.50R 满 20m 复审，15m 冷却）
        long minHoldForReview = pnlR <= REVERSAL_DEEP_LOSS_R_THRESHOLD ? REVERSAL_DEEP_HOLD_MINUTES : REVERSAL_MIN_HOLD_MINUTES;
        if (aiAdvisor != null && heldMinutes >= minHoldForReview && pnlR <= REVERSAL_LOSS_R_THRESHOLD) {
            Instant lastReview = lastReversalReviewAt.get(activeTrade.getId());
            if (lastReview != null && Duration.between(lastReview, now).getSeconds() < REVERSAL_REVIEW_COOLDOWN_SECONDS) {
                return;
            }
            lastReversalReviewAt.put(activeTrade.getId(), now);
            SingleSymbolAiAdvisor.HoldingReviewDecision review = aiAdvisor.reviewOpenPosition(
                    agent, symbol, agent.getActivePositionSide(), entryPrice, livePrice,
                    activeTrade.getSlPrice(), activeTrade.getTpPrice(), pnlR, heldMinutes, view, atr14);
            log.info("SingleSymbol reversal review agentId={} tradeId={} symbol={} held={}m pnlR={} close={} reason={}",
                    agent.getId(), activeTrade.getId(), symbol, heldMinutes, String.format("%.2f", pnlR),
                    review.shouldClose(), review.reason());
            if (review.shouldClose()) {
                String reason = String.format("趋势反转AI复判平仓(持仓%d分钟, %.2fR): %s", heldMinutes, pnlR, review.reason());
                triggerSystemClose(agent, activeTrade, symbol, reason, now);
            }
        }
    }

    private void triggerSystemClose(
            TradingAgentEntity agent,
            SingleSymbolTradeRecordEntity activeTrade,
            String symbol,
            String reason,
            Instant now
    ) {
        if (agent.getRunMode() == TradingAgentRunMode.PAPER) {
            systemClosedTrades.put(activeTrade.getId(), reason);
            agent.setLastSummary(reason);
            return;
        }
        if (okxOrderGateway == null) return;
        try {
            OkxPositionMode mode = positionModeProvider == null ? OkxPositionMode.NET : positionModeProvider.positionMode();
            String clOrdId = "CLOSE" + activeTrade.getId() + "T" + (now.toEpochMilli() % 1000000L);
            Map<String, String> payload = new LinkedHashMap<>();
            payload.put("instId", symbol);
            payload.put("mgnMode", "isolated");
            payload.put("autoCxl", "true");
            payload.put("clOrdId", clOrdId);
            String posSide = agent.getActivePositionSide();
            if (mode == OkxPositionMode.LONG_SHORT && posSide != null && !posSide.isBlank() && !"net".equalsIgnoreCase(posSide)) {
                payload.put("posSide", posSide);
            }
            okxOrderGateway.closePosition(payload, TradingOperationContext.of(
                    TradingOperationType.CLOSE_POSITION, agent.getUserName(), clOrdId, "MANUAL_CLOSE")
                    .withDirection(posSide));
            systemClosedTrades.put(activeTrade.getId(), reason);
            agent.setLastSummary(truncate("主动风控平仓中(" + symbol + "): " + reason, 500));
            agent.setUpdatedAt(now);
            agentRepository.save(agent);
            log.info("SingleSymbol system close submitted agentId={} tradeId={} symbol={} posSide={} reason={}",
                    agent.getId(), activeTrade.getId(), symbol, posSide, reason);
        } catch (RuntimeException ex) {
            log.warn("SingleSymbol system close failed agentId={} tradeId={} symbol={}: {}",
                    agent.getId(), activeTrade.getId(), symbol, ex.getMessage());
        }
    }

    /**
     * 按固定降级梯度 {@code 100 → 75 → 50 → 20 → 10 → 5 → 3} 生成候选杠杆列表。
     */
    static List<Integer> buildLeverageCandidates(int requestedLeverage, int contractMaxLeverage) {
        int safeReq = Math.max(1, requestedLeverage);
        int cap = contractMaxLeverage > 0 ? Math.min(safeReq, contractMaxLeverage) : safeReq;
        List<Integer> candidates = new ArrayList<>();
        if (cap < 3) {
            candidates.add(Math.max(1, cap));
            return candidates;
        }
        if (!LEVERAGE_TIERS.contains(cap)) {
            candidates.add(cap);
        }
        for (int tier : LEVERAGE_TIERS) {
            if (tier <= cap) {
                candidates.add(tier);
            }
        }
        if (candidates.isEmpty()) {
            candidates.add(3);
        }
        return candidates;
    }

    /**
     * 结合强平缓冲预估实际生效杠杆，供 AI 决策参考（避免把会被自动降级的 100x 传给 AI）。
     */
    static int estimateEffectiveLeverage(List<Integer> leverageCandidates, ExitPolicy policy) {
        if (leverageCandidates == null || leverageCandidates.isEmpty()) {
            return 3;
        }
        if (policy == null) {
            return leverageCandidates.get(0);
        }
        BigDecimal minRisk = policy.minimumRiskFraction();
        BigDecimal liqBuffer = policy.liquidationBufferPct() == null
                ? BigDecimal.ZERO : policy.liquidationBufferPct().movePointLeft(2);
        BigDecimal approxMmr = new BigDecimal("0.0040");
        BigDecimal minMarginFraction = minRisk.add(liqBuffer).add(approxMmr);
        if (minMarginFraction.signum() <= 0) {
            return leverageCandidates.get(0);
        }
        for (int lever : leverageCandidates) {
            if (lever <= 0) continue;
            BigDecimal initialMarginFraction = BigDecimal.ONE.divide(BigDecimal.valueOf(lever), 6, RoundingMode.HALF_UP);
            if (initialMarginFraction.compareTo(minMarginFraction) >= 0) {
                return lever;
            }
        }
        return leverageCandidates.get(leverageCandidates.size() - 1);
    }

    static boolean isPermanentSymbolUnavailableError(String msg) {
        if (msg == null || msg.isBlank()) return false;
        String lower = msg.toLowerCase(Locale.ROOT);
        return lower.contains("51087")
                || lower.contains("51001")
                || lower.contains("51121")
                || lower.contains("51122")
                || lower.contains("listing canceled")
                || lower.contains("instrument id does not exist")
                || lower.contains("无法加载okx合约规则");
    }

    static boolean isLeverageOrSizeRetryableError(String msg) {
        if (msg == null || msg.isBlank()) return false;
        String lower = msg.toLowerCase(Locale.ROOT);
        // 账户余额拒单走重新读取限额并缩量的分支。
        if (lower.contains("51008") || lower.contains("insufficient")) {
            return false;
        }
        return lower.contains("51202")
                || lower.contains("51108")
                || lower.contains("51023")
                || lower.contains("59000")
                || lower.contains("leverage")
                || lower.contains("exceeds the maximum")
                || lower.contains("position tier");
    }

    static String classifyOrderErrorCode(String rawMsg) {
        if (rawMsg == null || rawMsg.isBlank()) return "ORDER_SUBMIT_FAILED";
        String lower = rawMsg.toLowerCase(Locale.ROOT);
        if (lower.contains("51008") || lower.contains("insufficient")) return "INSUFFICIENT_BALANCE";
        if (lower.contains("51202")) return "EXCEEDS_MAX_MARKET_SIZE";
        if (lower.contains("51020")) return "BELOW_MIN_SIZE";
        if (lower.contains("51108") || lower.contains("51023") || lower.contains("position tier")) return "LEVERAGE_EXCEEDED";
        if (lower.contains("交易引擎尚未完成启动对账")) return "ENGINE_NOT_READY";
        if (lower.contains("50111") || lower.contains("50113") || lower.contains("50119")) return "API_AUTH_FAILED";
        return "ORDER_SUBMIT_FAILED";
    }

    static String formatHumanOrderError(String rawMsg) {
        if (rawMsg == null || rawMsg.isBlank()) {
            return "OKX 下单失败：未知异常";
        }
        String cleaned = rawMsg.replace("PRE_ORDER_SETUP_FAILED:", "").trim();
        String lower = cleaned.toLowerCase(Locale.ROOT);
        if (lower.contains("51008") || lower.contains("insufficient")) {
            return "OKX 当次可用额度不足（51008），等待下一次刷新账户余额与方向限额";
        }
        if (lower.contains("51202")) {
            return "单笔张数超限：市价下单数量超过该合约最大限制（OKX 51202）";
        }
        if (lower.contains("51020")) {
            return "下单量过小：低于该合约最小下单张数（OKX 51020），请适当提高保证金";
        }
        if (lower.contains("51004")) {
            return "委托金额或张数超出单笔限制（OKX 51004）";
        }
        if (lower.contains("51006")) {
            return "委托价格超出限价范围（OKX 51006）";
        }
        if (lower.contains("51108") || lower.contains("51023") || lower.contains("59000") || lower.contains("position tier")) {
            return "杠杆超限：该合约仓位档位不支持当前杠杆，已沿 100/75/50/20/10/5/3 降级仍被交易所拒绝";
        }
        if (lower.contains("50111") || lower.contains("50113") || lower.contains("50119") || lower.contains("invalid sign")) {
            return "OKX API 鉴权失败：请检查 API Key、Secret、Passphrase 及交易权限";
        }
        if (lower.contains("50011") || lower.contains("too many requests")) {
            return "OKX 请求频率超限（50011），稍后自动重试";
        }
        if (cleaned.contains("交易引擎尚未完成启动对账")) {
            return cleaned;
        }
        return "OKX 下单失败：" + cleaned;
    }

    private AgentRunEntity handlePermanentSymbolError(
            TradingAgentEntity agent, String symbol, String direction, String rawMsg, Instant now
    ) {
        String reason = String.format("OKX 已下架或禁止交易该合约(%s)：%s；已自动停止，请更换其他在架合约",
                symbol, rawMsg == null ? "合约不可交易" : rawMsg);
        log.error("SingleSymbol agentId={} symbol={} permanently unavailable, stopping agent: {}",
                agent.getId(), symbol, rawMsg);
        agent.setStatus(TradingAgentStatus.ERROR_STOPPED);
        agent.setLastErrorCode("SYMBOL_DELISTED_OR_RESTRICTED");
        agent.setLastDecision("SYMBOL_UNAVAILABLE");
        agent.setLastSummary(truncate(reason, 500));
        agent.setLastRunAt(now);
        agent.setUpdatedAt(now);
        agentRepository.save(agent);
        List<AgentRunStep> steps = List.of(new AgentRunStep(1, "SYMBOL_CHECK", "FAILED", reason, 1L));
        return saveRun(agent, "SYMBOL_UNAVAILABLE", symbol, direction, agent.getLastSummary(), steps);
    }

    private BigDecimal resolveOpenOrderFee(TradingAgentEntity agent, String symbol, String orderId, BigDecimal notionalUsdt) {
        if (agent.getRunMode() != TradingAgentRunMode.PAPER && orderId != null && !orderId.isBlank()) {
            try {
                JsonNode resp = okxOrderGateway.queryOrder(Map.of("instId", symbol, "ordId", orderId));
                JsonNode data = resp == null ? null : resp.path("data");
                if (data != null && data.isArray() && !data.isEmpty()) {
                    BigDecimal rawFee = parseDecimal(data.get(0).path("fee").asText("0")).abs();
                    if (rawFee.signum() > 0) {
                        return rawFee.setScale(4, RoundingMode.HALF_UP);
                    }
                }
            } catch (Exception ignored) {
                // fallback to taker fee estimate
            }
        }
        return notionalUsdt == null || notionalUsdt.signum() <= 0
                ? BigDecimal.ZERO
                : notionalUsdt.multiply(DEFAULT_TAKER_FEE_RATE).setScale(4, RoundingMode.HALF_UP);
    }

    private BigDecimal confirmedEntryFee(String symbol, String orderId, BigDecimal size) {
        try {
            JsonNode response = okxOrderGateway.queryOrder(Map.of("instId", symbol, "ordId", orderId));
            if (response == null || !"0".equals(response.path("code").asText()) || response.path("data").size() != 1)
                return null;
            JsonNode order = response.path("data").get(0);
            if (!symbol.equals(order.path("instId").asText()) || !orderId.equals(order.path("ordId").asText())
                    || !"USDT".equals(order.path("feeCcy").asText())
                    || size.compareTo(new BigDecimal(order.path("accFillSz").asText())) != 0) return null;
            return new BigDecimal(order.path("fee").asText()).negate();
        } catch (RuntimeException ex) {
            log.warn("Entry fee pending reconciliation instId={} orderId={}", symbol, orderId);
            return null;
        }
    }

    private AgentRunEntity skipAnalysis(TradingAgentEntity agent, String symbol, String direction, String decision,
                                        String reason, Instant now) {
        String summary = truncate(reason, 500);
        agent.setLastDecision(decision);
        agent.setLastSummary(summary);
        agent.setLastRunAt(now);
        agent.setNextTradeAt(now.plusSeconds(60));
        agent.setUpdatedAt(now);
        agentRepository.save(agent);
        return saveRun(agent, decision, symbol, direction, summary,
                List.of(new AgentRunStep(1, "AI_ANALYSIS", "SKIPPED", summary, 0L)));
    }

    static boolean applyExchangeFill(SingleSymbolTradeRecordEntity trade, OkxInstrumentRules rules) {
        BigDecimal entry = trade.getEntryPrice();
        BigDecimal notional = trade.getContractSize().multiply(rules.contractValue());
        trade.setInitialNotionalUsdt(rules.contractValueInQuoteCurrencyForAudit() ? notional : notional.multiply(entry));
        BigDecimal distance = entry.subtract(trade.getInitialStopPrice()).abs();
        trade.setInitialRisk(distance);
        // A gap across the stop still needs a durable position record and a protection pass.

        ExitPolicy policy = ExitPolicy.fromJson(trade.getExitPolicyJson());
        boolean isLong = "LONG".equals(trade.getDirection());
        ExitLadder.Targets targets;
        try {
            targets = ExitLadder.targets(entry, distance, isLong, policy, rules);
        } catch (IllegalArgumentException gap) {
            trade.setTpPrice(null);
            trade.setTp2Price(null);
            trade.setTp3Price(null);
            return false;
        }
        trade.setTpPrice(targets.tp1());
        trade.setTp2Price(targets.tp2());
        trade.setTp3Price(targets.tp3());
        return true;
    }

    private void recordOpenedTrade(
            TradingAgentEntity agent,
            String symbol,
            String direction,
            String orderId,
            String entryClientId,
            BigDecimal marginUsdt,
            int leverage,
            BigDecimal contractSize,
            BigDecimal entryPrice,
            BigDecimal tpPrice,
            BigDecimal slPrice,
            BigDecimal openFeeUsdt,
            String aiModel,
            String reason,
            SingleSymbolAiAdvisor.Signal signal,
            Instant openedAt, SingleSymbolLiveEntry.Intent intent, OkxInstrumentRules rules, BigDecimal actualFee
    ) {
        SingleSymbolTradeRecordEntity rec = new SingleSymbolTradeRecordEntity();
        rec.setAgentId(agent.getId());
        rec.setUserName(agent.getUserName());
        rec.setSymbol(symbol);
        rec.setDirection(direction);
        rec.setOrderId(orderId);
        rec.setEntryClientId(entryClientId);
        rec.setMarginUsdt(marginUsdt.setScale(4, RoundingMode.HALF_UP));
        rec.setLeverage(leverage);
        rec.setContractSize(contractSize);
        rec.setEntryPrice(entryPrice);
        if (agent.getRunMode() == TradingAgentRunMode.PAPER) rec.setReferenceEntryPrice(entryPrice);
        rec.setTpPrice(tpPrice);
        rec.setSlPrice(slPrice);
        rec.setFeeUsdt(openFeeUsdt == null ? BigDecimal.ZERO : openFeeUsdt.setScale(4, RoundingMode.HALF_UP));
        rec.setStatus("OPEN");
        rec.setSignal(signal);
        rec.setAiModel(truncate(aiModel, 64));
        rec.setAnalysisReason(truncate(reason, 500));
        rec.setOpenedAt(openedAt);
        if (intent != null && intent.exitPolicyJson() != null) {
            rec.setExitPolicyJson(intent.exitPolicyJson());
            rec.setExchangeMode(intent.exchangeMode());
            rec.setReferenceEntryPrice(intent.price());
            rec.setInitialStopPrice(intent.sl());
            rec.setActualEntryFeeUsdt(actualFee);
            applyExchangeFill(rec, rules);
        }
        persistLedger(agent, () -> {
            if (tradeRecordRepository != null) tradeRecordRepository.save(rec);
        });
    }

    private void persistLedger(TradingAgentEntity agent, Runnable updateLedger) {
        persistLedger(agent, () -> {
            updateLedger.run();
            return null;
        });
    }

    private record LedgerUpdate<T>(T result, long revision) {}

    private <T> T persistLedger(TradingAgentEntity agent, Supplier<T> updateLedger) {
        Supplier<LedgerUpdate<T>> work = () -> new LedgerUpdate<>(updateLedger.get(), agentRepository.flushRevision(agent));
        var committed = ledgerTransaction == null ? work.get() : ledgerTransaction.execute(status -> work.get());
        agent.setRevision(committed.revision());
        return committed.result();
    }

    private static void afterLedgerCommit(Runnable action) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            // The ledger may have joined a caller's still-open transaction.
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void afterCommit() { action.run(); }
            });
        } else {
            action.run();
        }
    }

    private void reflectAfterCommit(TradingAgentEntity agent, SingleSymbolTradeRecordEntity trade, String reason) {
        if (autoReflection == null || trade == null) return;
        try {
            String mode = agent.getRunMode() == TradingAgentRunMode.PAPER ? "PAPER" : trade.getExchangeMode();
            if (mode == null || mode.isBlank()) mode = okxRestClient.tradingMode().name();
            String tradeMode = mode;
            afterLedgerCommit(() -> autoReflection.submit(agent, trade, reason, tradeMode));
        } catch (RuntimeException ex) {
            log.warn("Could not schedule close reflection tradeId={}", trade.getId(), ex);
        }
    }

    private record ClosedRecord(SingleSymbolTradeRecordEntity trade, BigDecimal incrementalFee) {}

    private int recentClosedLosses(Long agentId) {
        if (tradeRecordRepository == null || agentId == null) return 0;
        return (int) tradeRecordRepository.findTop6ByAgentIdAndStatusOrderByClosedAtDesc(agentId, "CLOSED").stream()
                .limit(3)
                .takeWhile(t -> t.getRealizedPnlUsdt() != null && t.getRealizedPnlUsdt().signum() < 0)
                .count();
    }

    private ClosedRecord closeLatestTradeRecord(Long agentId, SingleSymbolClosedPosition settlement) {
        if (tradeRecordRepository == null) return new ClosedRecord(null, BigDecimal.ZERO);
        var opt = tradeRecordRepository.findFirstByAgentIdAndStatusOrderByOpenedAtDesc(agentId, "OPEN");
        if (opt.isEmpty()) return new ClosedRecord(null, BigDecimal.ZERO);
        BigDecimal exchangeTotalFeeUsdt = settlement.totalFeeUsdt();
        BigDecimal realizedPnl = settlement.realizedPnl();
        SingleSymbolTradeRecordEntity rec = opt.get();
        BigDecimal prevFee = rec.getFeeUsdt();
        BigDecimal finalTotalFee = exchangeTotalFeeUsdt != null
                ? exchangeTotalFeeUsdt.setScale(4, RoundingMode.HALF_UP)
                : prevFee.multiply(BigDecimal.valueOf(2)).setScale(4, RoundingMode.HALF_UP);
        BigDecimal incrementalFee = finalTotalFee.subtract(prevFee);
        rec.setStatus("CLOSED");
        rec.setExitPrice(settlement.closePrice());
        rec.setRealizedPnlUsdt(realizedPnl == null ? BigDecimal.ZERO : realizedPnl.setScale(4, RoundingMode.HALF_UP));
        rec.setFeeUsdt(finalTotalFee);
        rec.setClosedAt(settlement.closedAt());
        // Round up to TIMESTAMP(6) so database precision cannot make receipt visible early.
        rec.recordSettlementReceipt(Instant.now().plusNanos(999).truncatedTo(java.time.temporal.ChronoUnit.MICROS));
        rec.setFundingFeeUsdt(settlement.fundingFeeUsdt());
        if (exitAudit != null && rec.getExitPolicyJson() != null) {
            exitAudit.settle(rec);
            log.info("Fixed-symbol settlement tradeId={} actualNet={} theoreticalNet={} fee={} funding={}",
                    rec.getId(), realizedPnl, rec.getTheoreticalNetUsdt(), finalTotalFee, settlement.fundingFeeUsdt());
        }
        tradeRecordRepository.save(rec);
        return new ClosedRecord(rec, incrementalFee);
    }

    boolean refreshPartialEntry(TradingAgentEntity agent, String symbol) {
        if (agent.getPendingEntryJson() == null) return true;
        boolean applyingFill = false;
        try {
            var intent = liveEntry.pending(agent);
            if (!symbol.equals(intent.symbol())) return false;
            var fill = liveEntry.reconcile(intent);
            if (!fill.orderId().equals(agent.getActiveOrderId()) || fill.quantity().signum() <= 0
                    || fill.quantity().compareTo(agent.getActiveContractSize()) < 0) return false;
            var record = tradeRecordRepository.findFirstByAgentIdAndStatusOrderByOpenedAtDesc(agent.getId(), "OPEN")
                    .filter(rec -> fill.orderId().equals(rec.getOrderId())).orElseThrow();
            OkxInstrumentRules rules = instrumentRulesProvider.rules(symbol);
            BigDecimal notional = fill.quantity().multiply(rules.contractValue());
            if (!rules.contractValueInQuoteCurrencyForAudit()) notional = notional.multiply(fill.price());
            BigDecimal margin = notional.divide(BigDecimal.valueOf(intent.leverage()), 4, RoundingMode.HALF_UP);
            BigDecimal fee;
            applyingFill = true;
            if (record.getExitPolicyJson() != null) {
                BigDecimal actual = confirmedEntryFee(symbol, fill.orderId(), fill.quantity());
                record.setActualEntryFeeUsdt(actual);
                fee = actual == null ? record.getFeeUsdt() : actual;
            } else {
                fee = resolveOpenOrderFee(agent, symbol, fill.orderId(), notional);
                BigDecimal shift = fill.price().subtract(record.getEntryPrice());
                record.setSlPrice(rules.normalizePrice(record.getSlPrice().add(shift)));
                record.setTpPrice(rules.normalizePrice(record.getTpPrice().add(shift)));
                if (record.getTp2Price() != null) record.setTp2Price(rules.normalizePrice(record.getTp2Price().add(shift)));
            }
            agent.setCumulativeFeeUsdt(agent.getCumulativeFeeUsdt().add(fee.subtract(record.getFeeUsdt())));
            record.setFeeUsdt(fee);
            record.setMarginUsdt(margin);
            record.setContractSize(fill.quantity());
            record.setEntryPrice(fill.price());
            if (record.getExitPolicyJson() != null) applyExchangeFill(record, rules);
            agent.setActiveMarginUsdt(margin);
            agent.setActiveContractSize(fill.quantity());
            agent.setActiveEntryPrice(fill.price());
            if (fill.terminal()) agent.setPendingEntryJson(null);
            persistLedger(agent, () -> {
                tradeRecordRepository.save(record);
            });
            return fill.terminal();
        } catch (RuntimeException ex) {
            if (applyingFill) throw ex;
            log.warn("SingleSymbol 部分成交待对账 agentId={} symbol={}: {}", agent.getId(), symbol, ex.getMessage());
            return false;
        }
    }

    private boolean isPositionStillOpen(TradingAgentEntity agent, String symbol, SingleSymbolTradeRecordEntity trade) {
        if (agent.getRunMode() == TradingAgentRunMode.PAPER) {
            // PAPER 模式下基于实时行情检查是否触及 TP/SL
            InMemoryMarketStateStore.SymbolMarketView view = marketStateStore.snapshot(symbol);
            BigDecimal price = resolveLivePrice(symbol, view);
            if (price == null || agent.getActiveEntryPrice() == null) {
                return true;
            }
            BigDecimal tpPct = agent.getTpPct() != null && agent.getTpPct().signum() > 0 ? agent.getTpPct() : DEFAULT_TP_PCT;
            BigDecimal slPct = agent.getSlPct() != null && agent.getSlPct().signum() > 0 ? agent.getSlPct() : DEFAULT_SL_PCT;
            boolean isLong = "long".equalsIgnoreCase(agent.getActivePositionSide());
            if (trade != null && trade.getInitialRisk() != null && trade.getSlPrice() != null
                    && (isLong ? price.compareTo(trade.getSlPrice()) <= 0 : price.compareTo(trade.getSlPrice()) >= 0)) {
                systemClosedTrades.putIfAbsent(trade.getId(), "触及黄灯保护止损");
                return false;
            }
            BigDecimal pctMove = price.subtract(agent.getActiveEntryPrice())
                    .divide(agent.getActiveEntryPrice(), 6, RoundingMode.HALF_UP)
                    .multiply(BigDecimal.valueOf(100));
            if (!isLong) {
                pctMove = pctMove.negate();
            }
            return pctMove.compareTo(tpPct) < 0 && pctMove.compareTo(slPct.negate()) > 0;
        }
        return positionSnapshotService.verifiedPositions().stream()
                .filter(position -> "isolated".equalsIgnoreCase(position.marginMode()))
                .anyMatch(position -> PositionSideMatcher.matches(symbol, agent.getActivePositionSide(), null, position));
    }

    private SingleSymbolClosedPosition resolveClosedPositionSettlement(TradingAgentEntity agent, String symbol) {
        if (agent.getRunMode() != TradingAgentRunMode.PAPER) {
            SingleSymbolTradeRecordEntity trade = tradeRecordRepository == null ? null : tradeRecordRepository
                    .findFirstByAgentIdAndStatusOrderByOpenedAtDesc(agent.getId(), "OPEN").orElse(null);
            Instant opened = trade == null ? agent.getLastRunAt() : trade.getOpenedAt();
            if (opened == null || agent.getActiveContractSize() == null || agent.getActiveOrderId() == null) return null;
            String ref = agent.getActiveOrderId();
            String key = ref.startsWith("SS") ? "clOrdId" : "ordId";
            JsonNode entry = null;
            try {
                JsonNode response = okxOrderGateway.queryOrder(Map.of("instId", symbol, key, ref));
                if (response != null && "0".equals(response.path("code").asText())) {
                    JsonNode candidate = response.path("data").path(0);
                    if (ref.equals(candidate.path(key).asText()) && symbol.equals(candidate.path("instId").asText())
                            && ("long".equalsIgnoreCase(agent.getActivePositionSide()) ? "buy" : "sell")
                                    .equals(candidate.path("side").asText())) entry = candidate;
                }
            } catch (RuntimeException ignored) {
                // An older entry may have aged out of current orders. Its close receipt can still identify it.
            }
            BigDecimal size = agent.getActiveContractSize();
            ClosePositionRecordEntity receipt = null;
            if (closeReceipts != null) {
                var matches = closeReceipts.findByUserNameAndInstIdAndStatusAndCreatedAtGreaterThanEqual(
                        agent.getUserName(), symbol, "CLOSED", opened.minusSeconds(1)).stream()
                        .filter(r -> okxRestClient.tradingMode() != null && okxRestClient.tradingMode().name().equals(
                                r.getFixedSymbolExchangeMode() == null ? r.getExchangeMode() : r.getFixedSymbolExchangeMode()))
                        .filter(r -> (r.getSingleSymbolAgentId() == null || agent.getId().equals(r.getSingleSymbolAgentId()))
                                && (agent.getArchivedAt() == null || agent.getId().equals(r.getSingleSymbolAgentId())
                                    && r.getCreatedAt() != null && !r.getCreatedAt().isAfter(agent.getArchivedAt()))
                                && "MANUAL".equals(r.getSource()) && r.getPendingOrderId() == null
                                && "isolated".equalsIgnoreCase(r.getMarginMode()) && agent.getActivePositionSide().equalsIgnoreCase(r.getPosSide())
                                && "COMPLETE".equals(r.getPnlCompleteness()) && r.getSize() != null && r.getSize().compareTo(size) == 0
                                && r.getAvgPx() != null && r.getAvgPx().signum() > 0 && r.getCreatedAt() != null && r.getUpdatedAt() != null)
                        .toList();
                if (matches.size() == 1) receipt = matches.get(0);
            }
            long start = entry == null ? 0 : entry.path("cTime").asLong();
            long fill = entry == null ? 0 : entry.path("fillTime").asLong();
            if (fill <= 0 && entry != null) fill = entry.path("uTime").asLong();
            boolean verifiedEntryWindow = start > 0 && fill >= start;
            if (!verifiedEntryWindow) {
                if (receipt == null) return null;
                start = opened.toEpochMilli();
                fill = receipt.getCreatedAt().toEpochMilli();
            }
            try {
                JsonNode history = okxRestClient.privateGet("/api/v5/account/positions-history?instType=SWAP&instId="
                        + OkxRestClient.encode(symbol) + "&limit=100");
                var settled = SingleSymbolClosedPosition.fromHistory(history, agent, symbol, size, start - 1000, fill + 1000, verifiedEntryWindow ? null : receipt);
                if (settled != null) return settled;
            } catch (RuntimeException ex) {
                log.warn("SingleSymbol awaiting close history agentId={}: {}", agent.getId(), ex.getMessage());
            }
            // A complete, full-size manual close plus a verified entry and funding also proves the whole round trip.
            if (receipt != null && receipt.getRealizedPnl() != null && receipt.getFee() != null
                    && receipt.getFundingFee() != null && entry != null && "USDT".equals(entry.path("feeCcy").asText())
                    && "filled".equals(entry.path("state").asText())) {
                BigDecimal entryFee = SingleSymbolClosedPosition.number(entry, "fee");
                BigDecimal entrySize = SingleSymbolClosedPosition.number(entry, "accFillSz");
                if (entryFee != null && size.compareTo(entrySize == null ? BigDecimal.ZERO : entrySize) == 0) {
                    BigDecimal signedFees = entryFee.add(receipt.getFee());
                    String closeId = receipt.getCloseOrderId();
                    if (closeId == null || receipt.getCloseClOrdId() == null) return null;
                    JsonNode response = okxOrderGateway.queryOrder(Map.of("instId", symbol, "ordId", closeId));
                    if (response == null || !"0".equals(response.path("code").asText())) return null;
                    JsonNode exact = response.path("data").path(0);
                    long closed = exact.path("fillTime").asLong();
                    if (closed <= 0) closed = exact.path("uTime").asLong();
                    if (closed < start || !closeId.equals(exact.path("ordId").asText()) || !symbol.equals(exact.path("instId").asText())
                            || !receipt.getCloseClOrdId().equals(exact.path("clOrdId").asText())) return null;
                    return new SingleSymbolClosedPosition(receipt.getRealizedPnl().add(signedFees).add(receipt.getFundingFee()),
                            signedFees.negate(), receipt.getAvgPx(), Instant.ofEpochMilli(closed), receipt.getFundingFee());
                }
            }
            return null;
        }
        // PAPER closes are valued at the observed market price.
        InMemoryMarketStateStore.SymbolMarketView view = marketStateStore.snapshot(symbol);
        BigDecimal exitPrice = resolveLivePrice(symbol, view);
        if (exitPrice == null || agent.getActiveEntryPrice() == null || agent.getActiveContractSize() == null) {
            return null;
        }
        OkxInstrumentRules rules = instrumentRulesProvider.rules(symbol);
        BigDecimal delta = exitPrice.subtract(agent.getActiveEntryPrice());
        if ("short".equalsIgnoreCase(agent.getActivePositionSide())) {
            delta = delta.negate();
        }
        BigDecimal baseUnits = agent.getActiveContractSize().multiply(rules.contractValue());
        return new SingleSymbolClosedPosition(delta.multiply(baseUnits).setScale(4, RoundingMode.HALF_UP), null, exitPrice, Instant.now());
    }

    private BigDecimal resolveLivePrice(String symbol, InMemoryMarketStateStore.SymbolMarketView view) {
        if (view != null && view.lastPrice() != null && view.lastPrice().signum() > 0) {
            return view.lastPrice();
        }
        try {
            JsonNode data = okxRestClient.publicGet("/api/v5/market/ticker?instId=" + OkxRestClient.encode(symbol)).path("data");
            if (data != null && data.isArray() && !data.isEmpty()) {
                BigDecimal last = parseDecimal(data.get(0).path("last").asText("0"));
                if (last.signum() > 0) {
                    return last;
                }
            }
        } catch (Exception ex) {
            log.warn("SingleSymbol REST ticker fallback failed symbol={}: {}", symbol, ex.getMessage());
        }
        return null;
    }

    private OkxPositionMode resolvePositionMode() {
        try {
            OkxPositionMode mode = positionModeProvider.positionMode();
            return mode == null ? OkxPositionMode.LONG_SHORT : mode;
        } catch (Exception ex) {
            return OkxPositionMode.LONG_SHORT;
        }
    }

    private static TradingAgentEntity ensureExitDefaults(TradingAgentEntity agent) {
        if ((agent.getTpPct() != null && agent.getTpPct().signum() > 0)
                && (agent.getSlPct() != null && agent.getSlPct().signum() > 0)) {
            return agent;
        }
        TradingAgentEntity copy = new TradingAgentEntity();
        copy.setTpPct(agent.getTpPct() != null && agent.getTpPct().signum() > 0 ? agent.getTpPct() : DEFAULT_TP_PCT);
        copy.setSlPct(agent.getSlPct() != null && agent.getSlPct().signum() > 0 ? agent.getSlPct() : DEFAULT_SL_PCT);
        copy.setTpAtrMult(agent.getTpAtrMult());
        copy.setSlAtrMult(agent.getSlAtrMult());
        copy.setMaxHoldMinutes(agent.getMaxHoldMinutes());
        return copy;
    }

    public record DirectionDecision(String direction, String reason) {
    }

    /**
     * 实时方向判定：绝不返回观望，必定返回 {@code LONG} 或 {@code SHORT}。
     */
    public static DirectionDecision decideDirection(
            TradingAgentDirection preference,
            InMemoryMarketStateStore.SymbolMarketView view
    ) {
        if (preference == TradingAgentDirection.LONG_ONLY) {
            return new DirectionDecision("LONG", "方向偏好=只做多");
        }
        if (preference == TradingAgentDirection.SHORT_ONLY) {
            return new DirectionDecision("SHORT", "方向偏好=只做空");
        }
        if (view == null) {
            return new DirectionDecision("LONG", "行情预热默认顺势做多");
        }

        double score = 0.0;
        List<String> parts = new ArrayList<>();

        // 1. 1m K线短线动量
        List<MarketEvent.CandleEvent> candles = view.candles1m();
        if (candles != null && !candles.isEmpty()) {
            MarketEvent.CandleEvent last = candles.get(candles.size() - 1);
            BigDecimal refOpen = candles.size() >= 3 ? candles.get(candles.size() - 3).open() : last.open();
            BigDecimal curClose = view.lastPrice() != null ? view.lastPrice() : last.close();
            if (refOpen != null && refOpen.signum() > 0 && curClose != null) {
                double pct = curClose.subtract(refOpen).divide(refOpen, 6, RoundingMode.HALF_UP).doubleValue() * 100.0;
                score += Math.max(-1.0, Math.min(1.0, pct * 4.0)) * 0.50;
                parts.add(String.format("1m动量=%.3f%%", pct));
            }
        }

        // 2. 60s 主动成交买卖失衡
        BigDecimal buyRatio = view.tradeBuyImbalance();
        if (buyRatio != null) {
            double imb = (buyRatio.doubleValue() - 0.5) * 2.0; // -1..+1
            score += imb * 0.30;
            parts.add(String.format("买盘占比=%.1f%%", buyRatio.doubleValue() * 100.0));
        }

        // 3. 盘口前 5 档深度差
        BigDecimal bidD = view.top5BidDepthUsdt();
        BigDecimal askD = view.top5AskDepthUsdt();
        if (bidD != null && askD != null && bidD.add(askD).signum() > 0) {
            double bookImb = bidD.subtract(askD).divide(bidD.add(askD), 4, RoundingMode.HALF_UP).doubleValue();
            score += bookImb * 0.20;
            parts.add(String.format("盘口失衡=%.2f", bookImb));
        }

        String dir = score >= 0.0 ? "LONG" : "SHORT";
        String reason = parts.isEmpty() ? "实时评分=" + String.format("%.3f", score)
                : String.join(", ", parts) + String.format(" (score=%.3f)", score);
        return new DirectionDecision(dir, reason);
    }

    private static BigDecimal computeAtr14(List<MarketEvent.CandleEvent> bars) {
        if (bars == null || bars.size() < 2) {
            return null;
        }
        int period = Math.min(14, bars.size() - 1);
        BigDecimal sum = BigDecimal.ZERO;
        int start = bars.size() - period;
        for (int i = start; i < bars.size(); i++) {
            MarketEvent.CandleEvent curr = bars.get(i);
            MarketEvent.CandleEvent prev = bars.get(i - 1);
            BigDecimal tr1 = curr.high().subtract(curr.low()).abs();
            BigDecimal tr2 = curr.high().subtract(prev.close()).abs();
            BigDecimal tr3 = curr.low().subtract(prev.close()).abs();
            sum = sum.add(tr1.max(tr2).max(tr3));
        }
        return sum.divide(BigDecimal.valueOf(period), 12, RoundingMode.HALF_UP);
    }

    private AgentRunEntity saveRun(
            TradingAgentEntity agent,
            String decision,
            String symbol,
            String direction,
            String summary,
            List<AgentRunStep> steps
    ) {
        AgentRunEntity run = new AgentRunEntity();
        run.setAgentId(agent.getId());
        run.setUserName(agent.getUserName());
        run.setAgentVersionNo(agent.getVersionNo());
        run.setScanRunId("rt-" + Instant.now().toEpochMilli());
        run.setRunMode(agent.getRunMode().name());
        run.setDecision(decision);
        run.setSelectedInstId(symbol);
        run.setSelectedDirection(direction);
        run.setLlmModel("REALTIME_SINGLE_SYMBOL");
        run.setSummaryReason(truncate(summary, 500));
        try {
            run.setStepsJson(objectMapper.writeValueAsString(steps));
        } catch (Exception ignored) {
            run.setStepsJson("[]");
        }
        run.setElapsedMs(0L);
        run.setCreatedAt(Instant.now());
        return runRepository.save(run);
    }

    private AgentRunView toView(AgentRunEntity run) {
        return new AgentRunView(
                run.getId(),
                run.getAgentId(),
                run.getAgentVersionNo(),
                run.getScanRunId(),
                run.getRunMode(),
                run.getDecision(),
                run.getSelectedInstId(),
                run.getSelectedDirection(),
                run.getLlmModel(),
                run.getSummaryReason(),
                List.of(),
                run.getElapsedMs(),
                run.getCreatedAt()
        );
    }

    private static BigDecimal parseDecimal(String raw) {
        if (raw == null || raw.isBlank()) {
            return BigDecimal.ZERO;
        }
        try {
            return new BigDecimal(raw.trim());
        } catch (NumberFormatException ex) {
            return BigDecimal.ZERO;
        }
    }

    private static String fmt(BigDecimal v) {
        if (v == null) {
            return "0";
        }
        return v.setScale(2, RoundingMode.HALF_UP).toPlainString();
    }

    static String fmtPrice(BigDecimal v) {
        if (v == null || v.signum() == 0) {
            return "0";
        }
        BigDecimal abs = v.abs();
        if (abs.compareTo(new BigDecimal("100")) >= 0) {
            return v.setScale(2, RoundingMode.HALF_UP).toPlainString();
        }
        if (abs.compareTo(BigDecimal.ONE) >= 0) {
            return v.setScale(4, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString();
        }
        if (abs.compareTo(new BigDecimal("0.01")) >= 0) {
            return v.setScale(5, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString();
        }
        return v.round(new java.math.MathContext(5, RoundingMode.HALF_UP)).stripTrailingZeros().toPlainString();
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max);
    }
}
