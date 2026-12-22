package com.example.quant.tradeplan;

import com.example.quant.account.AccountSnapshotService;
import com.example.quant.account.dto.AccountSummary;
import com.example.quant.agent.entry.SmartEntryMode;
import com.example.quant.agent.entry.SmartEntryModeDecision;
import com.example.quant.agent.entry.SmartEntryModeResolver;
import com.example.quant.agent.execution.LiveMarketRefreshService;
import com.example.quant.agent.gate.ContractTradeGate;
import com.example.quant.agent.plan.TradePlanRecordService;
import com.example.quant.agent.selection.ContractSelectionDecision;
import com.example.quant.config.AgentProperties;
import com.example.quant.crypto.ContractAnalysisService;
import com.example.quant.crypto.dto.ContractCandidate;
import com.example.quant.crypto.dto.ContractScoreBreakdown;
import com.example.quant.leverage.LeverageDecisionRequest;
import com.example.quant.leverage.LeverageDecisionResult;
import com.example.quant.leverage.LeverageDecisionService;
import com.example.quant.market.DirectionBias;
import com.example.quant.position.PositionSizingRequest;
import com.example.quant.position.PositionSizingResult;
import com.example.quant.position.PositionSizingService;
import com.example.quant.risk.ContractRiskRequest;
import com.example.quant.risk.RiskCheckResult;
import com.example.quant.risk.RiskLevel;
import com.example.quant.risk.RiskService;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

@Service
public class ContractTradePlanBuilder {
    private static final BigDecimal MIN_RISK_REWARD = BigDecimal.valueOf(1.5);
    private static final BigDecimal MIN_AGENT_WEIGHTED_NET_RISK_REWARD = new BigDecimal("1.20");
    private static final String STRATEGY_VERSION = "contract-analysis-s1s2-v2";

    private final ContractAnalysisService analysisService;
    private final AccountSnapshotService accountSnapshotService;
    private final PositionSizingService positionSizingService;
    private final LeverageDecisionService leverageDecisionService;
    private final RiskService riskService;
    private final AgentProperties agentProperties;
    private final TradePlanRecordService tradePlanRecordService;
    private LiveMarketRefreshService marketRefresh;
    private PlanExecutionRisk executionRisk;

    public ContractTradePlanBuilder(
            ContractAnalysisService analysisService,
            AccountSnapshotService accountSnapshotService,
            PositionSizingService positionSizingService,
            LeverageDecisionService leverageDecisionService,
            RiskService riskService,
            AgentProperties agentProperties,
            TradePlanRecordService tradePlanRecordService
    ) {
        this.analysisService = analysisService;
        this.accountSnapshotService = accountSnapshotService;
        this.positionSizingService = positionSizingService;
        this.leverageDecisionService = leverageDecisionService;
        this.riskService = riskService;
        this.agentProperties = agentProperties;
        this.tradePlanRecordService = tradePlanRecordService;
    }

    @Autowired
    void configureExecutionPreview(LiveMarketRefreshService marketRefresh, PlanExecutionRisk executionRisk) {
        this.marketRefresh = marketRefresh;
        this.executionRisk = executionRisk;
    }

    public TradePlan buildPlan(String instId) {
        return buildRefreshedPlan(requireRequestedCandidate(instId, analysisService.executionSnapshot().candidates()));
    }

    private TradePlan buildRefreshedPlan(ContractCandidate candidate) {
        if (marketRefresh == null || watchOnlyCandidate(candidate)) {
            return buildPlan(candidate);
        }
        var refreshed = marketRefresh.refresh(candidate);
        if (!refreshed.passed()) {
            return rejectPlan(candidate, ContractTradeGate.planDenyReasons(candidate, agentProperties),
                    watchDraft(candidate), String.join("；", refreshed.reasons()));
        }
        return buildPlan(refreshed.candidate());
    }

    /**
     * 未指定标的时按已发布候选的顺序选择第一个可交易候选。
     */
    public TradePlan buildTopCandidatePlan() {
        List<ContractCandidate> candidates = analysisService.executionSnapshot().candidates();
        ContractCandidate top = candidates.stream()
                .filter(candidate -> !watchOnlyCandidate(candidate))
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("当前扫描没有可生成交易方案的候选"));
        return buildRefreshedPlan(top);
    }

    static ContractCandidate requireRequestedCandidate(String instId, List<ContractCandidate> candidates) {
        if (instId == null || instId.isBlank()) {
            throw new IllegalArgumentException("requested_inst_id_required");
        }
        List<ContractCandidate> safe = candidates == null ? List.of() : candidates;
        return safe.stream()
                .filter(item -> instId.equals(item.instId()))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException(
                        "requested_inst_id_not_in_candidates:" + instId));
    }

    public record AgentPlanOverrides(
            int maxLeverage,
            int minTotalScore
    ) {
    }

    public TradePlan buildPlan(ContractCandidate candidate) {
        return buildPlan(candidate, false, false, null);
    }

    public TradePlan buildAutomaticPlan(ContractCandidate candidate) {
        return buildPlan(candidate, false, true, null);
    }

    public TradePlan buildAgentPlan(ContractCandidate candidate, AgentPlanOverrides overrides) {
        if (marketRefresh == null || watchOnlyCandidate(candidate)) return buildPlan(candidate, false, true, overrides);
        var refresh = marketRefresh.refresh(candidate);
        var next = refresh.candidate();
        if (!refresh.passed() || next == null || !candidate.instId().equals(next.instId())
                || candidate.trendDirection() != next.trendDirection()
                || !java.util.Objects.equals(candidate.stopLossPrice(), next.stopLossPrice())
                || !java.util.Objects.equals(candidate.takeProfitPrice(), next.takeProfitPrice())) {
            return rejectPlan(candidate, ContractTradeGate.agentPlanDenyReasons(candidate, agentProperties,
                    overrides.minTotalScore()), watchDraft(candidate),
                    refresh.passed() ? "LIVE_REFRESH_PLAN_CHANGED" : String.join("；", refresh.reasons()));
        }
        return buildPlan(next, false, true, overrides);
    }

    public TradePlan buildNoRiskPlan(ContractCandidate candidate) {
        return buildPlan(candidate, true, false, null);
    }

    /** 仅兼容历史选币记录的复核。永远不生成可执行计划，不读取账户，也不写下单记录。 */
    @Deprecated
    public TradePlan buildSelectedPlan(ContractCandidate candidate, ContractSelectionDecision selection) {
        if (selection == null || selection.source() != ContractSelectionDecision.DecisionSource.AI_PRIMARY
                || !candidate.instId().equals(selection.selectedInstId())) {
            throw new IllegalArgumentException("AI selection does not match candidate");
        }
        PlanDraft observation = selectedDraft(candidate, selection);
        BigDecimal stopRate = observation.entryPrice().subtract(observation.stopLossPrice()).abs()
                .divide(observation.entryPrice(), 8, RoundingMode.HALF_UP);
        List<String> warnings = finalJavaHardDenyReasons(candidate, observation, stopRate, agentProperties, null);
        return watchTradePlan(candidate, warnings, "RESEARCH_ONLY", observation);
    }

    public TradePlan buildRuleFallbackPlan(ContractCandidate candidate) {
        return buildAutomaticPlan(candidate);
    }

    private TradePlan buildPlan(ContractCandidate candidate, boolean noRiskMode, boolean automatic,
                                AgentPlanOverrides overrides) {
        List<String> gateWarnings = overrides == null
                ? ContractTradeGate.planDenyReasons(candidate, agentProperties)
                : ContractTradeGate.agentPlanDenyReasons(candidate, agentProperties, overrides.minTotalScore());
        if (noRiskMode) {
            PlanDraft draft = rulePlan(candidate, true);
            TradePlan shadowPlan = shadowTradePlan(candidate, gateWarnings, draft);
            tradePlanRecordService.record(shadowPlan, TradePlanStatus.CREATED, "SHADOW_ONLY",
                    auditPayload(candidate, gateWarnings, draft));
            return shadowPlan;
        }
        if (watchOnlyCandidate(candidate)) {
            String reason = gateWarnings.isEmpty()
                    ? "候选动作或信号不允许生成交易方案"
                    : String.join("；", gateWarnings);
            TradePlan watchPlan = watchTradePlan(candidate, gateWarnings, reason);
            tradePlanRecordService.record(watchPlan, TradePlanStatus.CREATED, String.join(",", gateWarnings),
                    auditPayload(candidate, gateWarnings, watchDraft(candidate)));
            return watchPlan;
        }
        // 个人 Agent 沿用自己的分数门槛。所有执行路径均须通过候选动作、方向和最终硬风控。
        SmartEntryModeDecision entryDecision = overrides != null
                ? new SmartEntryModeDecision(SmartEntryMode.MARKET, true, List.of("按个人交易规则确认入场"))
                : new SmartEntryModeResolver(agentProperties).resolve(candidate);
        if (entryDecision.mode() != SmartEntryMode.MARKET) {
            TradePlan watchPlan = watchTradePlan(candidate, gateWarnings,
                    "智能入场模式" + entryDecision.mode() + "：" + String.join("；", entryDecision.reasons()));
            tradePlanRecordService.record(watchPlan, TradePlanStatus.CREATED, String.join(",", gateWarnings),
                    auditPayload(candidate, gateWarnings, watchDraft(candidate)));
            return watchPlan;
        }
        List<String> entryReasons = entryDecision.reasons();
        PlanDraft draft = rulePlan(candidate, false);
        if (draft.action() == TradePlanType.WATCH) {
            TradePlan watchPlan = watchTradePlan(candidate, gateWarnings,
                    draft.riskList().stream().findFirst().orElse("程序规则将候选降级为观察"), draft);
            tradePlanRecordService.record(watchPlan, TradePlanStatus.CREATED, String.join(",", gateWarnings),
                    auditPayload(candidate, gateWarnings, draft));
            return watchPlan;
        }
        BigDecimal stopDistanceRate = draft.entryPrice().subtract(draft.stopLossPrice()).abs()
                .divide(draft.entryPrice(), 8, RoundingMode.HALF_UP);
        List<String> finalHardDenyReasons = finalJavaHardDenyReasons(candidate, draft, stopDistanceRate,
                agentProperties, overrides);
        if (!finalHardDenyReasons.isEmpty()) {
            TradePlan watchPlan = watchTradePlan(candidate, gateWarnings,
                    "FINAL_JAVA_HARD_GUARD: " + String.join(",", finalHardDenyReasons), draft);
            tradePlanRecordService.record(watchPlan, TradePlanStatus.CREATED,
                    String.join(",", finalHardDenyReasons), auditPayload(candidate, gateWarnings, draft));
            return watchPlan;
        }
        AccountSummary account = safeAccount();
        if (!verifiedAccount(account)) {
            TradePlan watchPlan = watchTradePlan(candidate, gateWarnings,
                    "OKX账户权益或可用余额不可用，禁止生成可执行计划：" + (account == null ? "" : account.message()));
            tradePlanRecordService.record(watchPlan, TradePlanStatus.CREATED, "ACCOUNT_UNAVAILABLE",
                    auditPayload(candidate, gateWarnings, draft));
            return watchPlan;
        }
        int effectiveMaxLeverage = overrides != null && overrides.maxLeverage() > 0
                ? overrides.maxLeverage()
                : agentProperties.risk().maxLeverage();
        LeverageDecisionResult leverageDecision = leverageDecisionService.decide(new LeverageDecisionRequest(
                candidate.instId(),
                candidate.factorScore().trendScore(),
                candidate.volatility(),
                candidate.fundingRate(),
                candidate.openInterestChange(),
                stopDistanceRate,
                usableEquity(account),
                effectiveMaxLeverage,
                safeRiskLevel(candidate.marketRiskLevel()),
                draft.confidence()
        ));
        int leverage = overrides != null
                ? Math.max(1, Math.min(effectiveMaxLeverage, leverageDecision.suggestedLeverage()))
                : analyzedLeverage(candidate, draft.suggestedLeverage(), leverageDecision);
        PositionSizingResult sizing = sizing(candidate, draft, account, leverage, leverageDecision.riskLevel());
        if (!sizing.accepted()) {
            TradePlan watchPlan = watchTradePlan(candidate, gateWarnings,
                    "仓位计算失败关闭：" + sizing.rejectReason());
            tradePlanRecordService.record(watchPlan, TradePlanStatus.CREATED, sizing.rejectReason(),
                    auditPayload(candidate, gateWarnings, draft));
            return watchPlan;
        }
        List<String> reasons = Stream.concat(
                        Stream.concat(mergedPlanReasons(draft, candidate, leverageDecision, sizing).stream(),
                                entryReasons.stream()),
                        Stream.of("finalPlanTimestamp=" + Instant.now()))
                .distinct()
                .toList();
        List<String> risks = mergedPlanRisks(draft, candidate, leverageDecision, sizing, account, gateWarnings);

        TradePlan tradePlan = new TradePlan(
                UUID.randomUUID(),
                candidate.instId(),
                draft.action(),
                draft.orderType(),
                draft.direction(),
                draft.confidence(),
                draft.entryPrice(),
                draft.stopLossPrice(),
                draft.takeProfitPrice(),
                leverage,
                sizing.suggestedSize(),
                sizing.suggestedMargin(),
                sizing.maxLossAmount(),
                sizing.riskRewardRatio().signum() > 0
                        ? sizing.riskRewardRatio().setScale(2, RoundingMode.HALF_UP)
                        : draft.riskRewardRatio(),
                candidate.score(),
                candidate.fundingRate(),
                candidate.volatility(),
                candidate.volume24h(),
                "cross",
                reasons,
                risks,
                draft.invalidCondition(),
                true,
                Instant.now().plusSeconds(300)
        );

        ContractRiskRequest riskRequest = riskRequestFor(tradePlan, account, leverageDecision.riskLevel(),
                candidate.createdAt(), executionRisk != null && "MARKET".equalsIgnoreCase(draft.orderType()),
                overrides);
        RiskCheckResult risk = riskService.check(executionRisk == null
                ? riskRequest : riskRequest.withSuggestedMargin(BigDecimal.ZERO));
        if (!risk.passed() && "LEVERAGE_ABOVE_DYNAMIC_CAP".equals(risk.rejectCode())
                && risk.adjustedLeverage() != null && risk.adjustedLeverage() >= 1
                && risk.adjustedLeverage() < tradePlan.suggestedLeverage()) {
            int cappedLeverage = risk.adjustedLeverage();
            PositionSizingResult cappedSizing = sizing(candidate, draft, account, cappedLeverage, leverageDecision.riskLevel());
            if (cappedSizing.accepted()) {
                tradePlan = new TradePlan(
                        tradePlan.id(), tradePlan.instId(), tradePlan.action(), tradePlan.orderType(),
                        tradePlan.directionBias(), tradePlan.confidence(), tradePlan.entryPrice(),
                        tradePlan.stopLossPrice(), tradePlan.takeProfitPrice(),
                        cappedLeverage, cappedSizing.suggestedSize(), cappedSizing.suggestedMargin(),
                        cappedSizing.maxLossAmount(),
                        cappedSizing.riskRewardRatio().signum() > 0
                                ? cappedSizing.riskRewardRatio().setScale(2, RoundingMode.HALF_UP)
                                : draft.riskRewardRatio(),
                        tradePlan.signalScore(), tradePlan.fundingRate(), tradePlan.volatility(),
                        tradePlan.volume24h(), tradePlan.tdMode(), tradePlan.reasonList(),
                        Stream.concat(tradePlan.riskList().stream(),
                                Stream.of("动态风控已自动将杠杆降档至 " + cappedLeverage + "x")).distinct().toList(),
                        tradePlan.invalidCondition(), tradePlan.needUserConfirm(), tradePlan.expireTime()
                );
                riskRequest = riskRequestFor(tradePlan, account, leverageDecision.riskLevel(),
                        candidate.createdAt(), executionRisk != null && "MARKET".equalsIgnoreCase(draft.orderType()),
                        overrides);
                risk = riskService.check(executionRisk == null
                        ? riskRequest : riskRequest.withSuggestedMargin(BigDecimal.ZERO));
            }
        }
        if (!risk.passed()) {
            return rejectPlan(candidate, gateWarnings, draft, risk.rejectCode() + ": " + risk.rejectReason());
        }
        if (executionRisk != null) {
            var intent = TradeIntent.fromPlan(tradePlan, agentProperties.takeProfit().tp1Ratio(),
                    agentProperties.takeProfit().tp2Ratio(), agentProperties.takeProfit().tp3Ratio(), "trade-plan-v1");
            BigDecimal minNetRatio = overrides != null ? MIN_AGENT_WEIGHTED_NET_RISK_REWARD : MIN_RISK_REWARD;
            var limits = new PlanExecutionRisk.Limits(risk.maxLossAmount(), tradePlan.suggestedMargin(),
                    usableBalance(account), tradePlan.suggestedLeverage(), minNetRatio, riskRequest, overrides != null);
            var estimate = executionRisk.estimate(intent, limits, automatic);
            if (!estimate.accepted()) {
                return rejectPlan(candidate, gateWarnings, draft, estimate.denial());
            }
            tradePlan = tradePlan.withExecutionPreview(estimate);
        }
        tradePlanRecordService.record(tradePlan, TradePlanStatus.CREATED, null, auditPayload(candidate, gateWarnings, draft));
        return tradePlan;
    }

    private TradePlan rejectPlan(ContractCandidate candidate, List<String> gateWarnings, PlanDraft draft, String reason) {
        TradePlan plan = watchTradePlan(candidate, gateWarnings, reason, draft);
        tradePlanRecordService.record(plan, TradePlanStatus.CREATED, reason, auditPayload(candidate, gateWarnings, draft));
        return plan;
    }

    private PlanDraft rulePlan(ContractCandidate candidate, boolean ignoreWatchOnly) {
        if (!ignoreWatchOnly && watchOnlyCandidate(candidate)) {
            return watchDraft(candidate);
        }
        DirectionBias direction = candidate.trendDirection() == DirectionBias.BEARISH
                ? DirectionBias.BEARISH
                : DirectionBias.BULLISH;
        TradePlanType action = direction == DirectionBias.BEARISH ? TradePlanType.OPEN_SHORT : TradePlanType.OPEN_LONG;
        BigDecimal entry = positive(candidate.entryPrice(), candidate.lastPrice());
        BigDecimal stopLoss = positive(candidate.stopLossPrice(), fallbackStop(entry, direction));
        BigDecimal takeProfit = positive(candidate.takeProfitPrice(), fallbackTakeProfit(entry, stopLoss, direction));
        if (!validGeometry(action, entry, stopLoss, takeProfit)) {
            return watchDraft(candidate);
        }
        BigDecimal riskReward = safeRiskReward(action, entry, stopLoss, takeProfit);
        if (riskReward.compareTo(MIN_RISK_REWARD) < 0) {
            BigDecimal riskDistance = entry.subtract(stopLoss).abs();
            takeProfit = direction == DirectionBias.BEARISH
                    ? entry.subtract(riskDistance.multiply(MIN_RISK_REWARD))
                    : entry.add(riskDistance.multiply(MIN_RISK_REWARD));
            riskReward = safeRiskReward(action, entry, stopLoss, takeProfit);
        }
        if (riskReward.compareTo(MIN_RISK_REWARD) < 0) {
            return watchDraft(candidate);
        }
        BigDecimal confidence = BigDecimal.valueOf(Math.max(35, Math.min(90, candidate.score())))
                .divide(BigDecimal.valueOf(100), 2, RoundingMode.HALF_UP);
        return new PlanDraft(action, entryOrderType(candidate, "LIMIT"), direction, confidence, entry, stopLoss.max(BigDecimal.ZERO),
                takeProfit.max(BigDecimal.ZERO), riskReward, candidate.suggestedLeverage(),
                List.of("根据行情信号、入场价与保护价构建交易计划"),
                List.of(),
                "下一轮扫描若评分、方向或风控变化则失效",
                "RULE");
    }

    private PlanDraft selectedDraft(ContractCandidate candidate, ContractSelectionDecision selection) {
        if (selection.entryMode().startsWith("WAIT")) {
            return watchDraft(candidate);
        }
        DirectionBias direction = selection.direction();
        if (!directionMatchesAnalysis(candidate, direction)) {
            return directionMismatchDraft(candidate, direction);
        }
        TradePlanType action = direction == DirectionBias.BEARISH ? TradePlanType.OPEN_SHORT : TradePlanType.OPEN_LONG;
        BigDecimal entry = positive(candidate.entryPrice(), candidate.lastPrice());
        BigDecimal candidateDistance = entry.subtract(positive(candidate.stopLossPrice(), entry)).abs();
        BigDecimal minimumDistance = entry.multiply(new BigDecimal("0.006"));
        BigDecimal riskDistance = candidateDistance.max(minimumDistance);
        BigDecimal stopLoss = direction == DirectionBias.BEARISH
                ? entry.add(riskDistance) : entry.subtract(riskDistance);
        BigDecimal requestedRiskReward = candidate.riskRewardRatio() == null
                ? MIN_RISK_REWARD : candidate.riskRewardRatio().max(MIN_RISK_REWARD);
        BigDecimal takeProfit = direction == DirectionBias.BEARISH
                ? entry.subtract(riskDistance.multiply(requestedRiskReward))
                : entry.add(riskDistance.multiply(requestedRiskReward));
        if (!validGeometry(action, entry, stopLoss, takeProfit)) {
            return watchDraft(candidate);
        }
        List<String> provenance = List.of(
                "candidateOriginalSide=" + candidate.trendDirection(),
                "jevSelectedSide=" + direction,
                "finalPlanSide=" + direction,
                "directionReanalysisPerformed=false",
                "stopDistanceSource=JAVA_CANDIDATE_DIRECTION_MATCH",
                "riskRewardSource=JAVA_CANDIDATE_DIRECTION_MATCH",
                "leverageSource=JAVA_CANDIDATE_CAPPED_BY_JAVA"
        );
        return new PlanDraft(
                action,
                "MARKET".equals(selection.entryMode()) ? "MARKET" : "LIMIT",
                direction,
                BigDecimal.ZERO,
                entry,
                stopLoss,
                takeProfit,
                safeRiskReward(action, entry, stopLoss, takeProfit),
                candidate.suggestedLeverage(),
                Stream.concat(Stream.concat(Stream.of("AI主选合约与方向，规则重建入场、止损、止盈、杠杆和仓位"),
                                        provenance.stream()),
                                selection.reasonList().stream())
                        .distinct().toList(),
                selection.riskList(),
                "AI选择失效或任一硬风控不再满足时停止执行",
                "AI_PRIMARY_RULE_PRICING"
        );
    }

    private static List<String> finalJavaHardDenyReasons(ContractCandidate candidate, PlanDraft draft,
                                                          BigDecimal stopDistanceRate,
                                                          AgentProperties agentProperties,
                                                          AgentPlanOverrides overrides) {
        List<String> reasons = candidate == null
                ? new ArrayList<>(List.of("candidate_invalid"))
                : new ArrayList<>(overrides != null
                ? ContractTradeGate.agentPlanDenyReasons(candidate, agentProperties, overrides.minTotalScore())
                : ContractTradeGate.planDenyReasons(candidate, agentProperties));
        if (candidate == null || candidate.instId() == null || !candidate.instId().endsWith("-USDT-SWAP")) {
            reasons.add("candidate_invalid");
        }
        if (candidate != null) {
            reasons.addAll(ContractTradeGate.hardDenyReasons(candidate, agentProperties));
            if (!ContractTradeGate.consistentSideAndPrices(candidate)) reasons.add("entry_or_side_geometry_invalid");
        }
        if (draft.entryPrice() == null || draft.entryPrice().signum() <= 0
                || !validGeometry(draft.action(), draft.entryPrice(), draft.stopLossPrice(), draft.takeProfitPrice())) {
            reasons.add("entry_or_side_geometry_invalid");
        }
        if (stopDistanceRate.compareTo(BigDecimal.valueOf(0.05)) > 0) {
            reasons.add("final_stop_loss_pct_above_5");
        }
        if (draft.riskRewardRatio() == null || draft.riskRewardRatio().compareTo(MIN_RISK_REWARD) < 0) {
            reasons.add("final_risk_reward_below_" + MIN_RISK_REWARD);
        }
        return reasons.stream().distinct().toList();
    }

    private static boolean directionMatchesAnalysis(ContractCandidate candidate, DirectionBias selectedDirection) {
        return candidate != null && selectedDirection != null
                && ((selectedDirection == DirectionBias.BULLISH && candidate.trendDirection() == DirectionBias.BULLISH)
                || (selectedDirection == DirectionBias.BEARISH && candidate.trendDirection() == DirectionBias.BEARISH));
    }

    private static PlanDraft directionMismatchDraft(ContractCandidate candidate, DirectionBias selectedDirection) {
        BigDecimal entry = positive(candidate.entryPrice(), candidate.lastPrice());
        return new PlanDraft(
                TradePlanType.WATCH,
                "NO_ENTRY",
                DirectionBias.NEUTRAL,
                BigDecimal.ZERO,
                entry,
                positive(candidate.stopLossPrice(), entry),
                positive(candidate.takeProfitPrice(), entry),
                BigDecimal.ZERO,
                0,
                List.of(
                        "candidateOriginalSide=" + candidate.trendDirection(),
                        "jevSelectedSide=" + selectedDirection,
                        "finalPlanSide=NONE",
                        "directionReanalysisPerformed=false",
                        "stopDistanceSource=REJECTED_DIRECTION_MISMATCH",
                        "riskRewardSource=REJECTED_DIRECTION_MISMATCH",
                        "leverageSource=REJECTED_DIRECTION_MISMATCH"
                ),
                List.of("REJECT_SELECTED_SETUP_DIRECTION_MISMATCH"),
                "Jev方向与Java原始分析方向不一致，未重新分析，禁止镜像旧止损/止盈/杠杆",
                "AI_PRIMARY_DIRECTION_MISMATCH_REJECTED"
        );
    }

    private PositionSizingResult sizing(ContractCandidate candidate, PlanDraft draft, AccountSummary account,
                                        int leverage, RiskLevel riskLevel) {
        try {
            PositionSizingResult result = positionSizingService.calculate(new PositionSizingRequest(
                    usableEquity(account),
                    usableBalance(account),
                    draft.entryPrice(),
                    draft.stopLossPrice(),
                    draft.takeProfitPrice(),
                    leverage,
                    percentRate(agentProperties.risk().singleTradeRiskPercent()),
                    percentRate(agentProperties.risk().maxSingleMarginPercent()),
                    MIN_RISK_REWARD,
                    candidate.volatility(),
                    riskLevel
            ));
            if (result.accepted()) {
                return result;
            }
            return result;
        } catch (RuntimeException ex) {
            return new PositionSizingResult(false, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO,
                    BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, List.of(), List.of(),
                    "仓位计算异常：" + compact(ex.getMessage()), BigDecimal.ZERO);
        }
    }

    private AccountSummary safeAccount() {
        try {
            return accountSnapshotService.summary();
        } catch (RuntimeException ex) {
            return new AccountSummary(BigDecimal.ZERO, BigDecimal.ZERO, "OKX_ERROR",
                    "OKX账户读取异常：" + compact(ex.getMessage()));
        }
    }

    private ContractRiskRequest riskRequestFor(TradePlan plan, AccountSummary account, RiskLevel riskLevel,
                                               Instant marketDataAt, boolean deferMarketFreshnessToSubmit,
                                               AgentPlanOverrides overrides) {
        ContractRiskRequest defaults = ContractRiskRequest.safeDefaults();
        long marketDelayMs = deferMarketFreshnessToSubmit
                ? 0
                : marketDataAt == null
                ? Long.MAX_VALUE
                : Math.max(0, Duration.between(marketDataAt, Instant.now()).toMillis());
        int effectiveMaxLeverage = overrides != null && overrides.maxLeverage() > 0
                ? overrides.maxLeverage()
                : agentProperties.risk().maxLeverage();
        int effectiveMinTotalScore = overrides != null && overrides.minTotalScore() > 0
                ? overrides.minTotalScore()
                : agentProperties.score().minTotalScore();
        return new ContractRiskRequest(
                defaults.emergencyStop(),
                marketDataAt != null,
                marketDelayMs,
                defaults.maxMarketDelayMs(),
                usableEquity(account),
                plan.suggestedMargin(),
                percentRate(agentProperties.risk().maxSingleMarginPercent()),
                plan.suggestedLeverage(),
                effectiveMaxLeverage,
                plan.entryPrice(),
                plan.stopLossPrice(),
                plan.riskRewardRatio(),
                MIN_RISK_REWARD,
                plan.fundingRate(),
                agentProperties.market().maxFundingAbs(),
                plan.volume24h(),
                agentProperties.market().minVolume24hUsdt(),
                safeRiskLevel(riskLevel),
                plan.volatility(),
                defaults.maxStopLossDistanceRate(),
                plan.signalScore(),
                effectiveMinTotalScore,
                percentRate(agentProperties.risk().singleTradeRiskPercent())
        );
    }

    private static boolean verifiedAccount(AccountSummary account) {
        return account != null
                && ("OKX_REAL".equals(account.mode()) || "OKX_DEMO".equals(account.mode()))
                && account.equity() != null && account.equity().signum() > 0
                && account.availableBalance() != null && account.availableBalance().signum() > 0;
    }

    private static String entryOrderType(ContractCandidate candidate, String requestedOrderType) {
        if ("AUTO_TRADE_ALLOWED".equals(candidate.action())) {
            return "MARKET";
        }
        return requestedOrderType;
    }

    private static boolean watchOnlyCandidate(ContractCandidate candidate) {
        return !"AUTO_TRADE_ALLOWED".equals(candidate.action())
                || !ContractTradeGate.isTradableSignal(candidate.signalType())
                || candidate.newsAnalysis() == null
                || candidate.newsAnalysis().decision() == null
                || !candidate.newsAnalysis().decision().allowTrade();
    }

    private static PlanDraft watchDraft(ContractCandidate candidate) {
        BigDecimal entry = positive(candidate.entryPrice(), candidate.lastPrice());
        return new PlanDraft(
                TradePlanType.WATCH,
                "NO_ENTRY",
                DirectionBias.NEUTRAL,
                BigDecimal.ZERO,
                entry,
                positive(candidate.stopLossPrice(), entry),
                positive(candidate.takeProfitPrice(), entry),
                BigDecimal.ZERO,
                0,
                List.of("候选信号或外部风险未满足自动交易条件，输出观察计划"),
                List.of("action=" + candidate.action(), "signalType=" + candidate.signalType(),
                        "newsRiskLevel=" + (candidate.newsAnalysis() == null ? "UNKNOWN" : candidate.newsAnalysis().newsRiskLevel())),
                "等待20m结构、5m入场节奏、新闻风险和流动性重新确认",
                "LOCAL_WATCH"
        );
    }

    private TradePlan watchTradePlan(ContractCandidate candidate, List<String> gateWarnings, String reason) {
        return watchTradePlan(candidate, gateWarnings, reason, watchDraft(candidate));
    }

    private TradePlan watchTradePlan(ContractCandidate candidate, List<String> gateWarnings, String reason,
                                     PlanDraft draft) {
        List<String> reasons = Stream.concat(draft.reasonList().stream(), candidate.candidateReasonList().stream())
                .distinct()
                .toList();
        List<String> risks = Stream.concat(
                        Stream.concat(draft.riskList().stream(), candidate.riskTagList().stream()),
                        gateWarnings.stream().map(item -> "交易门控提示：" + item))
                .distinct()
                .toList();
        return new TradePlan(
                UUID.randomUUID(),
                candidate.instId(),
                TradePlanType.WATCH,
                "NO_ENTRY",
                DirectionBias.NEUTRAL,
                BigDecimal.ZERO,
                draft.entryPrice(),
                draft.stopLossPrice(),
                draft.takeProfitPrice(),
                0,
                BigDecimal.ZERO,
                BigDecimal.ZERO,
                BigDecimal.ZERO,
                BigDecimal.ZERO,
                candidate.score(),
                candidate.fundingRate(),
                candidate.volatility(),
                candidate.volume24h(),
                "cross",
                reasons,
                Stream.concat(risks.stream().filter(item -> !item.equals(reason)), Stream.of(reason)).toList(),
                draft.invalidCondition(),
                false,
                Instant.now().plusSeconds(300)
        );
    }

    private TradePlan shadowTradePlan(ContractCandidate candidate, List<String> gateWarnings, PlanDraft draft) {
        List<String> reasons = Stream.concat(
                        Stream.of("Shadow 观察：仅记录确定性策略输出，不创建订单"),
                        draft.reasonList().stream())
                .distinct()
                .toList();
        List<String> risks = Stream.concat(
                        draft.riskList().stream(),
                        gateWarnings.stream().map(item -> "交易门控提示：" + item))
                .distinct()
                .toList();
        return new TradePlan(
                UUID.randomUUID(), candidate.instId(), TradePlanType.WATCH, "NO_ENTRY", draft.direction(),
                draft.confidence(), draft.entryPrice(), draft.stopLossPrice(), draft.takeProfitPrice(), 0,
                BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, draft.riskRewardRatio(), candidate.score(),
                candidate.fundingRate(), candidate.volatility(), candidate.volume24h(), "cross", reasons, risks,
                draft.invalidCondition(), false, Instant.now().plusSeconds(300)
        );
    }

    private static int analyzedLeverage(ContractCandidate candidate, int ruleLeverage, LeverageDecisionResult leverageDecision) {
        int analyzed = Math.max(1, candidate.suggestedLeverage());
        int requested = Math.max(1, ruleLeverage);
        int decided = Math.max(1, leverageDecision.suggestedLeverage());
        return Math.min(Math.min(analyzed, requested), decided);
    }

    private static List<String> mergedPlanReasons(PlanDraft draft,
                                                  ContractCandidate candidate,
                                                  LeverageDecisionResult leverageDecision,
                                                  PositionSizingResult sizing) {
        return Stream.of(
                        draft.reasonList(),
                        candidate.candidateReasonList(),
                        leverageDecision.leverageReasonList(),
                        sizing.reasonList())
                .flatMap(List::stream)
                .distinct()
                .toList();
    }

    private static List<String> mergedPlanRisks(PlanDraft draft,
                                                ContractCandidate candidate,
                                                LeverageDecisionResult leverageDecision,
                                                PositionSizingResult sizing,
                                                AccountSummary account,
                                                List<String> gateWarnings) {
        List<String> risks = new ArrayList<>();
        risks.addAll(draft.riskList());
        risks.addAll(candidate.riskTagList());
        risks.addAll(leverageDecision.leverageRiskList());
        risks.addAll(sizing.warningList());
        gateWarnings.stream()
                .map(reason -> "交易门控提示：" + reason)
                .forEach(risks::add);
        if (!"OKX_REAL".equals(account.mode()) && !"OKX_EMPTY".equals(account.mode())) {
            risks.add("OKX账户未完成读取验证：" + account.message());
        }
        return risks.stream().distinct().toList();
    }

    private static Map<String, Object> auditPayload(ContractCandidate candidate, List<String> gateWarnings, PlanDraft draft) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("strategyVersion", STRATEGY_VERSION);
        payload.put("signalPool", candidate.signalType() == null ? "UNKNOWN" : candidate.signalType().name());
        payload.put("autoTradeEligible", !watchOnlyCandidate(candidate));
        payload.put("dataTimestamp", candidate.createdAt());
        payload.put("analysisSource", draft.source());
        payload.put("source", draft.source());
        payload.put("instId", candidate.instId());
        payload.put("score", candidate.score());
        payload.put("factorScore", candidate.factorScore());
        payload.put("action", draft.action());
        payload.put("entryPrice", draft.entryPrice());
        payload.put("stopLossPrice", draft.stopLossPrice());
        payload.put("takeProfitPrice", draft.takeProfitPrice());
        payload.put("gateWarnings", gateWarnings);
        payload.put("scoreWeights", ContractScoreBreakdown.weightSummary());
        return payload;
    }

    private static BigDecimal fallbackStop(BigDecimal entry, DirectionBias direction) {
        BigDecimal distance = entry.multiply(new BigDecimal("0.01"));
        return direction == DirectionBias.BEARISH ? entry.add(distance) : entry.subtract(distance);
    }

    private static BigDecimal fallbackTakeProfit(BigDecimal entry, BigDecimal stopLoss, DirectionBias direction) {
        BigDecimal distance = entry.subtract(stopLoss).abs().multiply(BigDecimal.valueOf(2));
        return direction == DirectionBias.BEARISH ? entry.subtract(distance) : entry.add(distance);
    }

    private static BigDecimal safeRiskReward(TradePlanType action, BigDecimal entry, BigDecimal stopLoss,
                                             BigDecimal takeProfit) {
        BigDecimal risk = action == TradePlanType.OPEN_SHORT ? stopLoss.subtract(entry) : entry.subtract(stopLoss);
        BigDecimal reward = action == TradePlanType.OPEN_SHORT ? entry.subtract(takeProfit) : takeProfit.subtract(entry);
        if (risk.signum() <= 0 || reward.signum() <= 0) {
            return BigDecimal.ZERO;
        }
        return reward.divide(risk, 2, RoundingMode.HALF_UP);
    }

    private static boolean validGeometry(TradePlanType action, BigDecimal entry, BigDecimal stopLoss,
                                         BigDecimal takeProfit) {
        if (action == TradePlanType.OPEN_LONG) {
            return stopLoss.compareTo(entry) < 0 && takeProfit.compareTo(entry) > 0;
        }
        if (action == TradePlanType.OPEN_SHORT) {
            return stopLoss.compareTo(entry) > 0 && takeProfit.compareTo(entry) < 0;
        }
        return false;
    }

    private static BigDecimal positive(BigDecimal value, BigDecimal fallback) {
        if (value != null && value.signum() > 0) {
            return value;
        }
        return fallback != null && fallback.signum() > 0 ? fallback : BigDecimal.ONE;
    }

    private static String compact(String message) {
        if (message == null || message.isBlank()) {
            return "unknown";
        }
        String compact = message.replaceAll("\\s+", " ").trim();
        return compact.length() > 160 ? compact.substring(0, 160) + "..." : compact;
    }

    private static BigDecimal usableEquity(AccountSummary account) {
        return account.equity();
    }

    private static BigDecimal usableBalance(AccountSummary account) {
        return account.availableBalance();
    }

    private static RiskLevel safeRiskLevel(RiskLevel riskLevel) {
        return riskLevel == null || riskLevel == RiskLevel.BLOCKED ? RiskLevel.HIGH : riskLevel;
    }

    private static BigDecimal percentRate(BigDecimal percent) {
        if (percent == null) {
            return BigDecimal.ZERO;
        }
        return percent.divide(BigDecimal.valueOf(100), 8, RoundingMode.HALF_UP);
    }

    private record PlanDraft(
            TradePlanType action,
            String orderType,
            DirectionBias direction,
            BigDecimal confidence,
            BigDecimal entryPrice,
            BigDecimal stopLossPrice,
            BigDecimal takeProfitPrice,
            BigDecimal riskRewardRatio,
            int suggestedLeverage,
            List<String> reasonList,
            List<String> riskList,
            String invalidCondition,
            String source
    ) {
    }
}
