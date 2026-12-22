package com.example.quant.agent.platform;
import com.example.quant.agent.journal.DecisionTrace;
import com.example.quant.agent.journal.DecisionJournal;


import com.example.quant.account.OkxCredentialStore;
import com.example.quant.account.PositionSnapshotService;
import com.example.quant.account.dto.PositionSummary;
import com.example.quant.agent.budget.AutoTradeBudgetService;
import com.example.quant.agent.budget.BudgetReservation;
import com.example.quant.agent.execution.AutoTradeRecordService;
import com.example.quant.agent.gate.ContractTradeGate;
import com.example.quant.config.AgentProperties;
import com.example.quant.crypto.selection.V2SelectionScoreCalculator;
import com.example.quant.auth.AuthUserContext;
import com.example.quant.config.TradingProperties;
import com.example.quant.crypto.ContractAnalysisService;
import com.example.quant.crypto.dto.ContractCandidate;
import com.example.quant.crypto.selection.V2SelectionScoreResult;
import com.example.quant.market.DirectionBias;
import com.example.quant.market.MarketType;
import com.example.quant.okxtrade.OkxCurrentOrderService;
import com.example.quant.okxtrade.OkxCurrentOrderView;
import com.example.quant.order.OrderConfirmService;
import com.example.quant.order.OrderExecutionResult;
import com.example.quant.order.OrderStatus;
import com.example.quant.order.PendingOrder;
import com.example.quant.order.PendingOrderService;
import com.example.quant.system.SystemControlService;
import com.example.quant.tradeplan.TradePlan;
import com.example.quant.tradeplan.TradePlanService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

@Service
public class TradingAgentOrchestrator {
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.example.quant.latency.ExecutionPulse pulse;
    @org.springframework.beans.factory.annotation.Autowired private DecisionJournal journal;
    private static final Logger log = LoggerFactory.getLogger(TradingAgentOrchestrator.class);

    private final TradingAgentRepository agentRepository;
    private final AgentRunRepository runRepository;
    private final TradingAgentService agentService;
    private final AgentProperties agentProperties;
    private final OkxCredentialStore okxCredentialStore;
    private final ContractAnalysisService contractAnalysisService;
    private final TradePlanService tradePlanService;
    private final PendingOrderService pendingOrderService;
    private final ObjectMapper objectMapper;
    private OrderConfirmService orderConfirmService;
    private TradingProperties tradingProperties;
    private SystemControlService systemControlService;
    private AutoTradeRecordService autoTradeRecordService;
    private PositionSnapshotService positionSnapshotService;
    private OkxCurrentOrderService okxCurrentOrderService;
    private AutoTradeBudgetService budgetService;

    private static final Set<OrderStatus> ACTIVE_LOCAL_ORDER_STATUSES = Set.of(
            OrderStatus.PENDING_CONFIRM,
            OrderStatus.BUDGET_RESERVED,
            OrderStatus.CONFIRMING,
            OrderStatus.CONFIRMED,
            OrderStatus.SUBMITTING,
            OrderStatus.UNKNOWN_SUBMIT_STATUS,
            OrderStatus.SUBMITTED,
            OrderStatus.PROTECTION_SUBMITTED,
            OrderStatus.ACTIVE,
            OrderStatus.ACTIVE_WITH_TP_WARNING,
            OrderStatus.SIDEWAYS_TIMEOUT_TP_ADJUSTED
    );

    @org.springframework.beans.factory.annotation.Autowired
    private SingleSymbolAccountLock entryLock;

    private final MultiAgentDispatch decisions = new MultiAgentDispatch(6,256);
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.example.quant.account.JpaOkxCredentialRepository bindingVersions;

    @jakarta.annotation.PreDestroy
    void shutdown() { decisions.close(); }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void configureAutoExecution(
            OrderConfirmService orderConfirmService,
            TradingProperties tradingProperties,
            SystemControlService systemControlService
    ) {
        this.orderConfirmService = orderConfirmService;
        this.tradingProperties = tradingProperties;
        this.systemControlService = systemControlService;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void configureAutoTradeRecordService(AutoTradeRecordService autoTradeRecordService) {
        this.autoTradeRecordService = autoTradeRecordService;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void configurePositionAndBudgetGuards(
            PositionSnapshotService positionSnapshotService,
            OkxCurrentOrderService okxCurrentOrderService,
            AutoTradeBudgetService budgetService
    ) {
        this.positionSnapshotService = positionSnapshotService;
        this.okxCurrentOrderService = okxCurrentOrderService;
        this.budgetService = budgetService;
    }

    public TradingAgentOrchestrator(
            TradingAgentRepository agentRepository,
            AgentRunRepository runRepository,
            TradingAgentService agentService,
            AgentProperties agentProperties,
            OkxCredentialStore okxCredentialStore,
            ContractAnalysisService contractAnalysisService,
            TradePlanService tradePlanService,
            PendingOrderService pendingOrderService,
            ObjectMapper objectMapper
    ) {
        this.agentRepository = agentRepository;
        this.runRepository = runRepository;
        this.agentService = agentService;
        this.agentProperties = agentProperties;
        this.okxCredentialStore = okxCredentialStore;
        this.contractAnalysisService = contractAnalysisService;
        this.tradePlanService = tradePlanService;
        this.pendingOrderService = pendingOrderService;
        this.objectMapper = objectMapper;
    }

    public int dispatchScan(
            String scanId,
            List<ContractCandidate> candidates,
            Map<String, V2SelectionScoreResult> v2Scores
    ) {
        return dispatch(scanId,candidates,v2Scores,true);
    }

    public int scheduleScan(String scanId,List<ContractCandidate> candidates,Map<String,V2SelectionScoreResult> scores) {
        return dispatch(scanId,candidates,scores,false);
    }

    private int dispatch(String scanId,List<ContractCandidate> candidates,Map<String,V2SelectionScoreResult> v2Scores,
                         boolean await) {
        List<TradingAgentEntity> runningAgents = agentRepository.findByStatusOrderByUpdatedAtAsc(TradingAgentStatus.RUNNING)
                .stream()
                // P3: 单币模式 Agent 由快层事件驱动，不再参与全量候选筛选
                .filter(agent -> agent.getMode() != TradingAgentMode.SINGLE_SYMBOL)
                .toList();
        if (runningAgents.isEmpty()) {
            return 0;
        }
        Instant now = Instant.now();
        List<TradingAgentEntity> dueAgents = runningAgents.stream()
                .filter(agent -> !isWithinEvalCooldown(agent, now))
                .toList();
        if (dueAgents.isEmpty()) {
            return 0;
        }
        List<ContractCandidate> safeCandidates = candidates == null ? List.of() : List.copyOf(candidates);
        Map<String, V2SelectionScoreResult> safeV2Scores = v2Scores == null ? Map.of() : Map.copyOf(v2Scores);
        // 同一账户按上次更新顺序领取候选，同一时间用主键打破并列。账户间可并行。
        Map<String, List<TradingAgentEntity>> byOwner = dueAgents.stream()
                .sorted(Comparator.comparing(TradingAgentEntity::getUpdatedAt, Comparator.nullsFirst(Comparator.naturalOrder()))
                        .thenComparing(TradingAgentEntity::getId))
                .collect(Collectors.groupingBy(TradingAgentEntity::getUserName, LinkedHashMap::new, Collectors.toList()));
        decisions.observe(pulse);
        Map<String,List<Long>> versions = new LinkedHashMap<>();
        if (bindingVersions != null) {
            for (var row : bindingVersions.activeBindingsFor(byOwner.keySet())) {
                if (byOwner.containsKey(row[0]))
                    versions.computeIfAbsent((String)row[0], key -> new ArrayList<>()).add((Long)row[1]);
            }
        }
        int accepted = 0;
        var futures = new ArrayList<CompletableFuture<Integer>>();
        for (var entry:byOwner.entrySet()) {
            var owner = entry.getKey();
            var group = entry.getValue().stream().map(agent -> new QueuedAgent(agent,
                    AgentEntryGuard.capture(agent,false).queued(bindingVersions==null ? null
                            : versions.getOrDefault(owner,List.of()),decisions))).toList();
            long queued = System.nanoTime();
            try {
                var future = decisions.submit(owner,() -> dispatchOwner(group,scanId,safeCandidates,safeV2Scores,queued));
                futures.add(future);
                accepted += group.size();
            } catch (RejectedExecutionException full) {
                for (var row:group) discarded(row.agent(),scanId,"MULTI_AGENT_QUEUE_FULL");
            }
        }
        return await ? futures.stream().mapToInt(CompletableFuture::join).sum() : accepted;
    }

    private record QueuedAgent(TradingAgentEntity agent,AgentEntryGuard guard) {}

    private int dispatchOwner(List<QueuedAgent> agents, String scanId, List<ContractCandidate> candidates,
                              Map<String, V2SelectionScoreResult> scores,long queued) {
        Set<String> claimed = new HashSet<>();
        int executed = 0;
        for (var row : agents) {
            var agent = row.agent();
            try {
                if (decisions.closed() || !current(row)) {
                    discarded(agent,scanId,"AGENT_AUTHORIZATION_CHANGED");
                    continue;
                }
                executeGuarded(agent,scanId,candidates,scores,claimed,row.guard(),queued);
                executed++;
            } catch (Exception ex) {
                discarded(agent,scanId,"AGENT_EXECUTION_UNAVAILABLE");
                log.warn("Agent dispatch failed agentId={} scanId={} error={}",
                        agent.getId(), scanId, ex.getClass().getSimpleName());
            }
        }
        return executed;
    }

    private boolean current(QueuedAgent row) {
        var token = row.guard();
        if (token.mode()==TradingAgentRunMode.PAPER || bindingVersions==null) return true;
        return token.binding().equals(bindingVersions.activeBindingIds(token.owner())) && token.revisionMatches(agentRepository);
    }

    private void discarded(TradingAgentEntity agent,String scanId,String reason) {
        if (pulse != null) pulse.count("multi_agent_rejected");
        if (journal != null) journal.observe(agent.getUserName(),null,scanId,agent.getId(),null,null,
                "REJECTED",reason,null,Map.of("runMode",agent.getRunMode().name(),"agentRevision",agent.getRevision()));
    }

    private static boolean isWithinEvalCooldown(TradingAgentEntity agent, Instant now) {
        int intervalMinutes = Math.max(1, agent.getEvalIntervalMinutes());
        Instant lastRun = agent.getLastRunAt();
        if (lastRun == null) {
            return false;
        }
        long cooldownSeconds = Math.max(30L, intervalMinutes * 60L - 20L);
        return Duration.between(lastRun, now).toSeconds() < cooldownSeconds;
    }

    public AgentRunView runSingleAgentNow(Long agentId) {
        String owner = AuthUserContext.currentUsername().orElse(OkxCredentialStore.SYSTEM_USER);
        TradingAgentEntity agent = agentService.requireOwned(owner, agentId);
        var snapshot = contractAnalysisService.executionSnapshot();
        String scanId = snapshot.scanId() == null ? "manual-" + UUID.randomUUID() : snapshot.scanId();
        var guard = AgentEntryGuard.capture(agent,true).queued(
                bindingVersions==null ? null : bindingVersions.activeBindingIds(owner),decisions);
        long queued = System.nanoTime();
        AgentRunEntity run = decisions.submit(owner,() -> executeGuarded(agent,scanId,snapshot.candidates(),
                snapshot.v2Scores(),new HashSet<>(),guard,queued)).join();
        return agentService.toRunView(run);
    }

    AgentRunEntity executeAgentRound(
            TradingAgentEntity agent,
            String scanId,
            List<ContractCandidate> candidates,
            Map<String, V2SelectionScoreResult> v2Scores,
            Set<String> userClaimedSymbols
    ) {
        return executeAgentRound(agent, scanId, candidates, v2Scores, userClaimedSymbols, false);
    }

    private AgentRunEntity executeAgentRound(TradingAgentEntity agent, String scanId, List<ContractCandidate> candidates,
            Map<String, V2SelectionScoreResult> v2Scores, Set<String> userClaimedSymbols, boolean manual) {
        return executeGuarded(agent,scanId,candidates,v2Scores,userClaimedSymbols,
                AgentEntryGuard.capture(agent,manual),System.nanoTime());
    }

    private AgentRunEntity executeGuarded(TradingAgentEntity agent,String scanId,List<ContractCandidate> candidates,
            Map<String,V2SelectionScoreResult> v2Scores,Set<String> userClaimedSymbols,AgentEntryGuard guard,long queued) {
        try (var timing = com.example.quant.latency.ExecutionSpan.enter(pulse,
                agent.getUserName(),agent.getId(),null,"SCAN",queued);
             var scope = DecisionTrace.begin(scanId, agent.getId())) {
            com.example.quant.latency.ExecutionSpan.roundStarted();
            if (agent.getRunMode()==TradingAgentRunMode.PAPER) com.example.quant.latency.ExecutionSpan.paper();
            return executeTraced(agent, scanId, candidates, v2Scores, userClaimedSymbols, guard);
        }
    }

    private AgentRunEntity executeTraced(TradingAgentEntity agent, String scanId, List<ContractCandidate> candidates,
            Map<String, V2SelectionScoreResult> v2Scores, Set<String> userClaimedSymbols, AgentEntryGuard authorization) {
        long startedAt = System.nanoTime();
        List<AgentRunStep> steps = new ArrayList<>();
        int stepNo = 1;
        String decision = "SKIP";
        String selectedInstId = null;
        String selectedDirection = null;
        String summaryReason = "";
        String errorCode = null;
        ContractCandidate chosenCandidate = null;
        BigDecimal recordedMargin = null;
        Integer recordedLeverage = null;
        String recordedOkxOrderId = null;

        try {
            // Step 1: Deterministic Filter + Symbol Exclusivity Lock
            long filterStart = System.nanoTime();
            List<ContractCandidate> filtered = filterCandidates(agent, candidates, userClaimedSymbols, v2Scores);
            com.example.quant.latency.ExecutionSpan.stage("selection",System.nanoTime()-filterStart);
            steps.add(new AgentRunStep(
                    stepNo++,
                    "FILTER",
                    filtered.isEmpty() ? "SKIPPED" : "PASSED",
                    filtered.isEmpty()
                            ? "共享候选池共 " + candidates.size() + " 个，按该 Agent 评分/方向/白黑名单与同账户币种排他锁过滤后无合格标的"
                            : "从 " + candidates.size() + " 个共享候选中筛出 " + filtered.size() + " 个标的: "
                                    + filtered.stream().map(ContractCandidate::instId).collect(Collectors.joining(", ")),
                    elapsedMs(filterStart)
            ));

            if (filtered.isEmpty()) {
                summaryReason = "本轮无满足该 Agent 过滤门槛的候选合约";
                return persistRun(agent, scanId, decision, null, null, null, summaryReason, null, steps, elapsedMs(startedAt));
            }

            long gateStart = System.nanoTime();
            ContractCandidate chosen = claimFirstAvailable(filtered, userClaimedSymbols, Set.of());
            if (chosen == null) {
                decision = "BLOCKED";
                errorCode = "SKIPPED_SYMBOL_OWNED_BY_OTHER_AGENT";
                summaryReason = "同账户其他 Agent 已占用全部合格候选";
                steps.add(new AgentRunStep(stepNo++, "RISK_GATE", "BLOCKED", summaryReason, elapsedMs(gateStart)));
                return persistRun(agent, scanId, decision, null, null, null, summaryReason, errorCode, steps, elapsedMs(startedAt));
            }
            chosenCandidate = chosen;
            selectedInstId = chosen.instId();
            DecisionTrace.candidate(chosen);
            selectedDirection = chosen.trendDirection() == DirectionBias.BEARISH ? "SHORT" : "LONG";
            steps.add(new AgentRunStep(stepNo++, "RULE_DECISION", "PASSED",
                    "按扫描快照排序选择 " + selectedInstId + " (" + selectedDirection + ")，评分 " + chosen.score(),
                    elapsedMs(gateStart)));

            if (agent.getRunMode() != TradingAgentRunMode.PAPER
                    && okxCredentialStore.findActive(agent.getUserName()).isEmpty()) {
                decision = "BLOCKED";
                errorCode = "OKX_CREDENTIAL_UNBOUND";
                summaryReason = "未绑定个人 OKX 密钥，无法进入 " + agent.getRunMode() + " 执行";
                steps.add(new AgentRunStep(stepNo++, "RISK_GATE", "BLOCKED", summaryReason, elapsedMs(gateStart)));
                return persistRun(agent, scanId, decision, selectedInstId, selectedDirection, null, summaryReason, errorCode, steps, elapsedMs(startedAt));
            }

            // P0: 非 PAPER 模式跨轮持仓/挂单同币种去重 + maxOpenPositions 硬校验
            if (agent.getRunMode() != TradingAgentRunMode.PAPER) {
                if (positionSnapshotService == null || okxCurrentOrderService == null || pendingOrderService == null
                        || (agent.getRunMode() == TradingAgentRunMode.AUTO && budgetService == null)) {
                    errorCode = "POSITION_ORDER_OR_BUDGET_GUARD_UNAVAILABLE";
                    summaryReason = "持仓、挂单或预算检查不可用，拒绝开仓";
                    steps.add(new AgentRunStep(stepNo++, "RISK_GATE", "BLOCKED", summaryReason, elapsedMs(gateStart)));
                    return persistRun(agent, scanId, "BLOCKED", selectedInstId, selectedDirection, null,
                            summaryReason, errorCode, steps, elapsedMs(startedAt));
                }
                Set<String> heldOrPendingSymbols;
                try {
                    heldOrPendingSymbols = collectHeldOrPendingSymbols(agent.getUserName());
                } catch (RuntimeException ex) {
                    decision = "BLOCKED";
                    errorCode = "POSITION_OR_ORDER_SNAPSHOT_UNAVAILABLE";
                    summaryReason = "下单前查询持仓/挂单失败，已拒绝开仓：" + truncate(ex.getMessage(), 200);
                    steps.add(new AgentRunStep(stepNo++, "RISK_GATE", "BLOCKED", summaryReason, elapsedMs(gateStart)));
                    return persistRun(agent, scanId, decision, selectedInstId, selectedDirection, null, summaryReason, errorCode, steps, elapsedMs(startedAt));
                }

                int maxOpen = Math.max(1, agent.getMaxOpenPositions());
                if (heldOrPendingSymbols.size() >= maxOpen) {
                    decision = "BLOCKED";
                    errorCode = "AGENT_MAX_OPEN_POSITIONS_REACHED";
                    summaryReason = "当前活跃持仓/挂单数 (" + heldOrPendingSymbols.size()
                            + ") 已达该 Agent 上限 (" + maxOpen + ")，禁止继续开仓";
                    steps.add(new AgentRunStep(stepNo++, "RISK_GATE", "BLOCKED", summaryReason, elapsedMs(gateStart)));
                    return persistRun(agent, scanId, decision, selectedInstId, selectedDirection, null, summaryReason, errorCode, steps, elapsedMs(startedAt));
                }

                if (heldOrPendingSymbols.contains(selectedInstId.toUpperCase(Locale.ROOT))) {
                    ContractCandidate backupCandidate = claimFirstAvailable(filtered, userClaimedSymbols, heldOrPendingSymbols);
                    if (backupCandidate != null) {
                        String originalInstId = selectedInstId;
                        if (journal != null) journal.filters(agent.getUserName(), scanId, agent.getId(), agent.getRunMode().name(),
                                Map.of(chosen, "SYMBOL_ALREADY_HELD_OR_PENDING"));
                        chosen = backupCandidate;
                        chosenCandidate = backupCandidate;
                        selectedInstId = backupCandidate.instId();
                        DecisionTrace.candidate(backupCandidate);
                        selectedDirection = backupCandidate.trendDirection() == DirectionBias.BEARISH ? "SHORT" : "LONG";
                        steps.add(new AgentRunStep(stepNo++, "RISK_GATE", "PASSED",
                                "首选标的 " + originalInstId + " 已有持仓或活跃挂单，已切换至备选标的 "
                                        + selectedInstId + " (" + selectedDirection + ")",
                                elapsedMs(gateStart)));
                    } else {
                        decision = "BLOCKED";
                        errorCode = "SYMBOL_ALREADY_HELD_OR_PENDING";
                        summaryReason = "账户已持有 " + selectedInstId + " 仓位或存在活跃挂单，禁止跨轮重复开仓/合仓";
                        steps.add(new AgentRunStep(stepNo++, "RISK_GATE", "BLOCKED", summaryReason, elapsedMs(gateStart)));
                        return persistRun(agent, scanId, decision, selectedInstId, selectedDirection, null, summaryReason, errorCode, steps, elapsedMs(startedAt));
                    }
                }
            }

            steps.add(new AgentRunStep(stepNo++, "RISK_GATE", "PASSED",
                    "通过硬风控校验（预算 " + agent.getAllocatedBudgetUsdt().stripTrailingZeros().toPlainString()
                            + " USDT / 杠杆 ≤ " + agent.getMaxLeverage()
                            + "x / 币种排他锁已获取）",
                    elapsedMs(gateStart)));

            // Step 4: Execution Mode Routing
            long execStart = System.nanoTime();
            if (agent.getRunMode() == TradingAgentRunMode.PAPER) {
                decision = "PAPER_TRADE";
                summaryReason = "[PAPER 模拟] " + selectedInstId + " " + selectedDirection
                        + " @ " + formatNum(chosen.entryPrice())
                        + " (SL " + formatNum(chosen.stopLossPrice()) + " / TP " + formatNum(chosen.takeProfitPrice()) + ") · "
                        + "程序评分 " + chosen.score();
                steps.add(new AgentRunStep(stepNo++, "EXECUTION", "PASSED", summaryReason, elapsedMs(execStart)));
            } else if (agent.getRunMode() == TradingAgentRunMode.MANUAL_CONFIRM) {
                ContractCandidate candidateForPlan = chosen;
                var planOverrides = new com.example.quant.tradeplan.ContractTradePlanBuilder.AgentPlanOverrides(
                        agent.getMaxLeverage(), agent.getMinTotalScore());
                TradePlan plan = AuthUserContext.withBoundOkxAccount(agent.getUserName(),
                        () -> tradePlanService.createAgentContractPlan(candidateForPlan, planOverrides));
                if (plan == null || plan.action() == com.example.quant.tradeplan.TradePlanType.WATCH) {
                    decision = "BLOCKED";
                    errorCode = "PLAN_DOWNGRADED_TO_WATCH";
                    summaryReason = "交易计划未通过实时风控校验（降级为观察）：" + summarizeWatchPlan(plan);
                    steps.add(new AgentRunStep(stepNo++, "EXECUTION", "BLOCKED", summaryReason, elapsedMs(execStart)));
                } else if (!matchesAgentPlan(agent, chosen, plan)) {
                    decision = "BLOCKED";
                    errorCode = "PROGRAM_PLAN_MISMATCH";
                    summaryReason = "待确认计划与程序候选或风险限额不符，拒绝创建订单";
                    steps.add(new AgentRunStep(stepNo++, "EXECUTION", "BLOCKED", summaryReason, elapsedMs(execStart)));
                } else {
                    PendingOrder pending = authorization.withCapacity(this::checkExposure).execute(agentRepository,
                            () -> createUnderOwner(authorization,plan.instId(),true,
                                    () -> pendingOrderService.createPendingOrder(MarketType.OKX_SWAP,plan)));
                    DecisionTrace.linkPending(pending.clientOrderId(), pending.id().toString());
                    decision = "MANUAL_ORDER_CREATED";
                    summaryReason = "已生成待确认订单 " + pending.id() + " (" + selectedInstId + " " + selectedDirection + ")，请前往「待确认订单」复核下单";
                    steps.add(new AgentRunStep(stepNo++, "EXECUTION", "PASSED", summaryReason, elapsedMs(execStart)));
                }
            } else {
                if (systemControlService == null) {
                    decision = "BLOCKED";
                    errorCode = "PLATFORM_CONTROL_UNAVAILABLE";
                    summaryReason = "无法确认平台紧急停止状态，拒绝自动下单";
                    steps.add(new AgentRunStep(stepNo++, "EXECUTION", "BLOCKED", summaryReason, elapsedMs(execStart)));
                } else if (systemControlService.emergencyStopEnabled()) {
                    decision = "BLOCKED";
                    errorCode = "PLATFORM_EMERGENCY_STOPPED";
                    summaryReason = "平台已触发全局紧急停止，所有 AUTO 自动下单已暂停";
                    steps.add(new AgentRunStep(stepNo++, "EXECUTION", "BLOCKED", summaryReason, elapsedMs(execStart)));
                } else if (tradingProperties == null || !tradingProperties.mode().writesEnabled()) {
                    decision = "BLOCKED";
                    errorCode = "TRADING_MODE_DISABLED";
                    summaryReason = "当前环境交易模式为 DISABLED，AUTO 模式仅在 DEMO 或 LIVE 环境允许下单";
                    steps.add(new AgentRunStep(stepNo++, "EXECUTION", "BLOCKED", summaryReason, elapsedMs(execStart)));
                } else if (orderConfirmService == null) {
                    decision = "BLOCKED";
                    errorCode = "ORDER_CONFIRM_SERVICE_UNAVAILABLE";
                    summaryReason = "自动下单执行器不可用";
                    steps.add(new AgentRunStep(stepNo++, "EXECUTION", "BLOCKED", summaryReason, elapsedMs(execStart)));
                } else {
                    ContractCandidate candidateForPlan = chosen;
                    var planOverrides = new com.example.quant.tradeplan.ContractTradePlanBuilder.AgentPlanOverrides(
                            agent.getMaxLeverage(), agent.getMinTotalScore());
                    TradePlan plan = AuthUserContext.withBoundOkxAccount(agent.getUserName(),
                            () -> tradePlanService.createAgentContractPlan(candidateForPlan, planOverrides));
                    if (plan == null || plan.action() == com.example.quant.tradeplan.TradePlanType.WATCH) {
                        decision = "BLOCKED";
                        errorCode = "PLAN_DOWNGRADED_TO_WATCH";
                        summaryReason = "AUTO 交易计划被风控拦截（降级为观察）：" + summarizeWatchPlan(plan);
                        steps.add(new AgentRunStep(stepNo++, "EXECUTION", "BLOCKED", summaryReason, elapsedMs(execStart)));
                    } else if (!matchesAgentPlan(agent, chosen, plan)) {
                        decision = "BLOCKED";
                        errorCode = "PROGRAM_PLAN_MISMATCH";
                        summaryReason = "自动交易计划与程序候选或风险限额不符，拒绝创建订单";
                        steps.add(new AgentRunStep(stepNo++, "EXECUTION", "BLOCKED", summaryReason, elapsedMs(execStart)));
                    } else {
                        BigDecimal perTradeMargin = agent.getAllocatedBudgetUsdt()
                                .divide(BigDecimal.valueOf(agent.getMaxOpenPositions()), 2, RoundingMode.DOWN)
                                .min(plan.suggestedMargin());
                        PendingOrder[] createdOrderRef = new PendingOrder[1];
                        String[] budgetBlockReasonRef = new String[1];
                        String finalSelectedInstId = selectedInstId;
                        Instant decisionBar = chosen.klineAnalysis()==null ? null
                                : chosen.klineAnalysis().decisionCandleTimestamp();
                        String intent = com.example.quant.strategydecision.StrategyDecisionService.multiAgentClientId(
                                agent.getUserName(),tradingProperties.mode().name(),selectedInstId,
                                decisionBar,chosen.createdAt());
                        OrderExecutionResult execResult = authorization.withCapacity(this::checkExposure).execute(agentRepository, () -> {
                            UUID pendingOrderId = UUID.randomUUID();
                            BudgetReservation reservation = budgetService.reserveAgentBudget(
                                    agent.getId(), plan.id(), pendingOrderId, finalSelectedInstId,
                                    perTradeMargin, agent.getAllocatedBudgetUsdt(), agent.getMaxOpenPositions());
                            if (!reservation.reserved()) {
                                budgetBlockReasonRef[0] = reservation.reason();
                                return OrderExecutionResult.rejected("Agent 预算不足：" + reservation.reason());
                            }
                            PendingOrder pending;
                            try {
                                pending = createUnderOwner(authorization,finalSelectedInstId,false,
                                        () -> pendingOrderService.createAutoPendingOrder(MarketType.OKX_SWAP, plan,
                                                pendingOrderId,perTradeMargin,reservation.reservationId(),null,intent));
                            } catch (RuntimeException ex) {
                                budgetService.release(reservation.reservationId(), "AGENT_ORDER_CREATE_FAILED");
                                throw ex;
                            }
                            // After creation only the order lifecycle can release this reservation.
                            // A timeout or a lost local ACK may still represent a live exchange order.
                            createdOrderRef[0] = pending;
                            DecisionTrace.linkPending(pending.clientOrderId(), pending.id().toString());
                            return orderConfirmService.confirmAgentAuto(
                                    pending.id(), perTradeMargin, agent.getMaxLeverage(),
                                    null, agent.getMaxDailyLossPct());
                        });
                        if (budgetBlockReasonRef[0] != null) {
                            errorCode = budgetBlockReasonRef[0];
                        }
                        PendingOrder createdOrder = createdOrderRef[0];
                        BigDecimal actualMargin = createdOrder != null && createdOrder.marginAmount() != null
                                && createdOrder.marginAmount().signum() > 0
                                ? createdOrder.marginAmount().setScale(2, RoundingMode.HALF_UP)
                                : perTradeMargin;
                        int actualLeverage = createdOrder != null && createdOrder.leverage() > 0
                                ? createdOrder.leverage()
                                : plan.suggestedLeverage();
                        recordedMargin = actualMargin;
                        recordedLeverage = actualLeverage;
                        recordedOkxOrderId = execResult.externalOrderId();
                        decision = execResult.executed() ? "AUTO_ORDER_EXECUTED" : "BLOCKED";
                        summaryReason = (execResult.executed() ? "AUTO 自动下单已提交" : "AUTO 下单被风控/网关拦截")
                                + " (" + selectedInstId + " " + selectedDirection
                                + ", 实际保证金 " + actualMargin.toPlainString() + " USDT"
                                + ", " + actualLeverage + "x"
                                + (execResult.message() != null ? ", " + truncate(execResult.message(), 160) : "") + ")";
                        steps.add(new AgentRunStep(stepNo++, "EXECUTION", execResult.executed() ? "PASSED" : "BLOCKED",
                                summaryReason, elapsedMs(execStart)));
                    }
                }
            }

            if (autoTradeRecordService != null) {
                autoTradeRecordService.recordAgentExecution(
                        agent, scanId, decision, selectedInstId, selectedDirection,
                        candidates.size(), chosenCandidate, recordedMargin, recordedLeverage,
                        recordedOkxOrderId, null, summaryReason, errorCode
                );
            }
            return persistRun(agent, scanId, decision, selectedInstId, selectedDirection, null, summaryReason, errorCode, steps, elapsedMs(startedAt));
        } catch (Exception ex) {
            decision = "ERROR";
            errorCode = ex.getClass().getSimpleName();
            summaryReason = "本轮运行异常：" + truncate(ex.getMessage() == null ? errorCode : ex.getMessage(), 400);
            steps.add(new AgentRunStep(stepNo, "EXECUTION", "ERROR", summaryReason, 0L));
            if (autoTradeRecordService != null) {
                autoTradeRecordService.recordAgentExecution(
                        agent, scanId, decision, selectedInstId, selectedDirection,
                        candidates.size(), chosenCandidate, recordedMargin, recordedLeverage,
                        recordedOkxOrderId, null, summaryReason, errorCode
                );
            }
            return persistRun(agent, scanId, decision, selectedInstId, selectedDirection, null, summaryReason, errorCode, steps, elapsedMs(startedAt));
        }
    }

    private static ContractCandidate claimFirstAvailable(List<ContractCandidate> ranked, Set<String> claimed, Set<String> held) {
        for (ContractCandidate candidate : ranked) {
            String symbol = safeUpper(candidate.instId());
            if (!held.contains(symbol) && claimed.add(symbol)) return candidate;
        }
        return null;
    }

    private List<ContractCandidate> filterCandidates(
            TradingAgentEntity agent,
            List<ContractCandidate> candidates,
            Set<String> userClaimedSymbols,
            Map<String, V2SelectionScoreResult> scores
    ) {
        Set<String> whitelist = parseSymbols(agent.getSymbolWhitelist());
        Set<String> blacklist = parseSymbols(agent.getSymbolBlacklist());
        BigDecimal minRank = BigDecimal.valueOf(agent.getMinFinalRankScore());

        var accepted = new ArrayList<ContractCandidate>();
        var rejected = new LinkedHashMap<ContractCandidate, String>();
        for (var c : candidates) {
            if (c == null || c.instId() == null) continue;
            String symbol = c.instId().toUpperCase(Locale.ROOT);
            String base = safeUpper(c.baseCurrency());
            String reason;
            if (userClaimedSymbols.contains(symbol)) reason = "SYMBOL_CLAIMED";
            else if (!whitelist.isEmpty() && !(whitelist.contains(symbol) || whitelist.contains(base))) reason = "NOT_WHITELISTED";
            else if (blacklist.contains(symbol) || blacklist.contains(base)) reason = "BLACKLIST";
            else if (c.score() < agent.getMinTotalScore()) reason = "SCORE_TOO_LOW";
            else if (c.finalRankScore() != null && c.finalRankScore().compareTo(minRank) < 0) reason = "RANK_TOO_LOW";
            else if (!matchesDirection(agent.getDirectionPreference(), c.trendDirection())) reason = "DIRECTION_RESTRICTED";
            else reason = ContractTradeGate.agentPlanDenyReasons(c, agentProperties, agent.getMinTotalScore())
                        .stream().findFirst().orElse(null);
            if (reason == null) accepted.add(c);
            else rejected.put(c, reason);
        }
        if (journal != null && !rejected.isEmpty() && DecisionTrace.current() != null)
            journal.filters(agent.getUserName(), DecisionTrace.current().scan(), agent.getId(), agent.getRunMode().name(), rejected);
        accepted.sort((left, right) -> V2SelectionScoreCalculator.compareForRanking(left, right, scores));
        return accepted;
    }

    private static boolean matchesDirection(TradingAgentDirection pref, DirectionBias bias) {
        if (pref == null || pref == TradingAgentDirection.BOTH) {
            return bias == DirectionBias.BULLISH || bias == DirectionBias.BEARISH;
        }
        if (pref == TradingAgentDirection.LONG_ONLY) {
            return bias == DirectionBias.BULLISH;
        }
        return bias == DirectionBias.BEARISH;
    }

    private AgentRunEntity persistRun(
            TradingAgentEntity agent,
            String scanId,
            String decision,
            String selectedInstId,
            String selectedDirection,
            String llmModel,
            String summaryReason,
            String errorCode,
            List<AgentRunStep> steps,
            long elapsedMs
    ) {
        Instant now = Instant.now();
        AgentRunEntity run = new AgentRunEntity();
        run.setAgentId(agent.getId());
        run.setUserName(agent.getUserName());
        run.setAgentVersionNo(agent.getVersionNo());
        run.setScanRunId(scanId);
        run.setRunMode(agent.getRunMode().name());
        run.setDecision(decision);
        run.setSelectedInstId(selectedInstId);
        run.setSelectedDirection(selectedDirection);
        run.setLlmModel(llmModel);
        run.setSummaryReason(truncate(summaryReason, 500));
        run.setElapsedMs(elapsedMs);
        run.setCreatedAt(now);
        try {
            run.setStepsJson(objectMapper.writeValueAsString(steps));
        } catch (Exception ex) {
            run.setStepsJson("[]");
        }
        AgentRunEntity savedRun = runRepository.save(run);
        if (journal != null) journal.agentRun(run, errorCode, steps);

        agent.setLastDecision(decision);
        agent.setLastSummary(truncate(summaryReason, 500));
        agent.setLastErrorCode(errorCode);
        agent.setLastRunAt(now);
        agent.setUpdatedAt(now);
        agentRepository.save(agent);

        return savedRun;
    }

    private static Set<String> parseSymbols(String raw) {
        if (raw == null || raw.isBlank()) {
            return Set.of();
        }
        return Arrays.stream(raw.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .map(TradingAgentOrchestrator::safeUpper)
                .collect(Collectors.toSet());
    }

    private static boolean matchesAgentPlan(TradingAgentEntity agent, ContractCandidate candidate, TradePlan plan) {
        return ContractTradeGate.matchesProgramPlan(candidate, plan, Instant.now())
                && plan.suggestedLeverage() <= agent.getMaxLeverage() && agent.getMaxOpenPositions() > 0
                && plan.suggestedMargin() != null && plan.suggestedMargin().signum() > 0;
    }

    private PendingOrder createUnderOwner(AgentEntryGuard token,String symbol,boolean manual,
                                          java.util.function.Supplier<PendingOrder> create) {
        java.util.function.Supplier<PendingOrder> task=() -> {
            if (manual) checkExposure(token.owner(),symbol,token.maximum(),null,positionSnapshotService.verifiedPositions());
            else requireCapacity(localSymbols(null),symbol,token.maximum());
            if (bindingVersions!=null && !AgentEntryGuard.matchesBinding(token.owner(),bindingVersions.activeBindingIds(token.owner())))
                throw new IllegalStateException("ENTRY_BINDING_CHANGED");
            AgentEntryGuard.requireUnchanged(agentRepository);
            return create.get();
        };
        PendingOrder created = entryLock == null ? task.get() : entryLock.runWaiting(token.owner(),1,task);
        if (created==null) throw new IllegalStateException("ACCOUNT_ENTRY_BUSY");
        return created;
    }

    private Set<String> localSymbols(String exclude) {
        return pendingOrderService.activeSymbols(ACTIVE_LOCAL_ORDER_STATUSES,exclude);
    }

    private static void requireCapacity(Set<String> active,String symbol,int maximum) {
        if (active.contains(safeUpper(symbol))) throw new IllegalStateException("SYMBOL_ALREADY_HELD_OR_PENDING");
        if (active.size()>=maximum) throw new IllegalStateException("AGENT_MAX_OPEN_POSITIONS_REACHED");
    }

    // Called under the owner lock, reusing the exact positions verified in the final risk round.
    private void checkExposure(String owner,String symbol,int maximum,String exclude,List<PositionSummary> positions) {
        if (AuthUserContext.currentUsername().filter(owner::equals).isEmpty())
            throw new IllegalStateException("ENTRY_OWNER_CHANGED");
        Set<String> active=new HashSet<>(okxCurrentOrderService.verifiedOpenSymbols());
        for (var pos:positions) {
            if (pos==null || pos.instId()==null || pos.instId().isBlank() || pos.size()==null)
                throw new IllegalStateException("ENTRY_POSITION_UNVERIFIED");
            if (new BigDecimal(pos.size().trim()).signum()!=0) active.add(safeUpper(pos.instId().trim()));
        }
        active.addAll(localSymbols(exclude));
        requireCapacity(active,symbol,maximum);
    }

    private Set<String> collectHeldOrPendingSymbols(String userName) {
        return AuthUserContext.withBoundOkxAccount(userName, () -> {
            Set<String> symbols = new HashSet<>();
            List<PositionSummary> positions = positionSnapshotService.positions();
            if (positions == null) throw new IllegalStateException("持仓快照缺失");
            for (PositionSummary pos : positions) {
                if (pos == null || pos.instId() == null || pos.instId().isBlank() || pos.size() == null
                        || pos.size().isBlank()) throw new IllegalStateException("持仓币种或数量缺失");
                if (new BigDecimal(pos.size().trim()).signum() != 0) symbols.add(safeUpper(pos.instId().trim()));
            }
            List<OkxCurrentOrderView> openOrders = okxCurrentOrderService.currentOrders();
            if (openOrders == null) throw new IllegalStateException("交易所挂单快照缺失");
            for (OkxCurrentOrderView order : openOrders) {
                if (order == null || order.instId() == null || order.instId().isBlank())
                    throw new IllegalStateException("交易所挂单币种缺失");
                symbols.add(safeUpper(order.instId().trim()));
            }
            if (entryLock!=null) {
                symbols.addAll(localSymbols(null));
                return symbols;
            }
            List<PendingOrder> localOrders = pendingOrderService.allOrders();
            if (localOrders == null) throw new IllegalStateException("本地订单快照缺失");
            for (PendingOrder order : localOrders) {
                if (order == null || order.status() == null) throw new IllegalStateException("本地订单状态缺失");
                if (!ACTIVE_LOCAL_ORDER_STATUSES.contains(order.status())) continue;
                if (order.instId() == null || order.instId().isBlank()) throw new IllegalStateException("活跃订单币种缺失");
                symbols.add(safeUpper(order.instId().trim()));
            }
            return symbols;
        });
    }

    private static boolean containsCandleChangedReason(TradePlan plan) {
        if (plan == null) {
            return false;
        }
        if (plan.riskList() != null && plan.riskList().stream()
                .anyMatch(r -> r != null && r.contains("LIVE_REFRESH_CANDLE_CHANGED_REANALYZE_REQUIRED"))) {
            return true;
        }
        return plan.reasonList() != null && plan.reasonList().stream()
                .anyMatch(r -> r != null && r.contains("LIVE_REFRESH_CANDLE_CHANGED_REANALYZE_REQUIRED"));
    }

    private static String summarizeWatchPlan(TradePlan plan) {
        if (plan == null) {
            return "未生成有效交易计划";
        }
        if (plan.riskList() != null && !plan.riskList().isEmpty()) {
            return truncate(String.join("；", plan.riskList()), 220);
        }
        if (plan.reasonList() != null && !plan.reasonList().isEmpty()) {
            return truncate(String.join("；", plan.reasonList()), 220);
        }
        return "计划为观察状态";
    }

    private static String safeUpper(String value) {
        return value == null ? "" : value.trim().toUpperCase(Locale.ROOT);
    }

    private static String formatNum(BigDecimal value) {
        return value == null ? "-" : value.stripTrailingZeros().toPlainString();
    }

    private static String truncate(String value, int maxLen) {
        if (value == null) return "";
        return value.length() <= maxLen ? value : value.substring(0, maxLen);
    }

    private static long elapsedMs(long startedAtNanos) {
        return Duration.ofNanos(System.nanoTime() - startedAtNanos).toMillis();
    }
}
