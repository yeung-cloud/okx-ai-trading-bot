package com.example.quant.agent.gate;

import com.example.quant.config.AgentProperties;
import com.example.quant.crypto.dto.ContractCandidate;
import com.example.quant.crypto.dto.ContractFactorScore;
import com.example.quant.crypto.dto.ContractSignalType;
import com.example.quant.market.DirectionBias;
import com.example.quant.risk.RiskLevel;
import com.example.quant.tradeplan.TradePlan;
import com.example.quant.tradeplan.TradePlanType;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

public final class ContractTradeGate {
    private static final BigDecimal MIN_PLAN_RISK_REWARD = BigDecimal.valueOf(1.5);

    private ContractTradeGate() {
    }

    public static List<String> planDenyReasons(ContractCandidate candidate, AgentProperties agentProperties) {
        List<String> reasons = baseDenyReasons(candidate, agentProperties, MIN_PLAN_RISK_REWARD);
        if (candidate.score() < agentProperties.score().minTotalScore()) {
            reasons.add(0, "total_score_below_" + agentProperties.score().minTotalScore());
        }
        return reasons;
    }

    /**
     * 个人交易 Agent 和模拟盘共用候选校验，评分使用用户设置，交易许可、方向和价格必须相符。
     */
    public static List<String> agentPlanDenyReasons(ContractCandidate candidate, AgentProperties agentProperties,
                                                    int agentMinTotalScore) {
        List<String> reasons = hardDenyReasons(candidate, agentProperties);
        if (candidate == null) return reasons;
        if (!"AUTO_TRADE_ALLOWED".equals(candidate.action()) || !isTradableSignal(candidate.signalType())) {
            reasons.add("candidate_not_tradeable");
        }
        if (!consistentSideAndPrices(candidate)) reasons.add("entry_or_side_geometry_invalid");
        int effectiveMinScore = agentMinTotalScore > 0 ? agentMinTotalScore : agentProperties.score().minTotalScore();
        if (candidate.score() < effectiveMinScore) {
            reasons.add("total_score_below_" + effectiveMinScore);
        }
        if (candidate.riskRewardRatio() == null || candidate.riskRewardRatio().compareTo(MIN_PLAN_RISK_REWARD) < 0) {
            reasons.add("risk_reward_below_" + MIN_PLAN_RISK_REWARD);
        }
        if (candidate.stopLossPct() != null && candidate.stopLossPct().compareTo(BigDecimal.valueOf(5)) > 0) {
            reasons.add("stop_loss_pct_above_5");
        }
        return reasons;
    }

    public static boolean consistentSideAndPrices(ContractCandidate candidate) {
        if (candidate == null || !isTradableSignal(candidate.signalType())) return false;
        boolean shortSide = candidate.signalType() == ContractSignalType.TREND_SHORT;
        if (candidate.trendDirection() != (shortSide ? DirectionBias.BEARISH : DirectionBias.BULLISH)) return false;
        BigDecimal entry = candidate.entryPrice();
        BigDecimal stop = candidate.stopLossPrice();
        BigDecimal target = candidate.takeProfitPrice();
        if (entry == null || stop == null || target == null
                || entry.signum() <= 0 || stop.signum() <= 0 || target.signum() <= 0) return false;
        BigDecimal loss = shortSide ? stop.subtract(entry) : entry.subtract(stop);
        BigDecimal reward = shortSide ? entry.subtract(target) : target.subtract(entry);
        return loss.signum() > 0 && loss.compareTo(entry.multiply(new BigDecimal("0.05"))) <= 0
                && reward.compareTo(loss.multiply(MIN_PLAN_RISK_REWARD)) >= 0;
    }

    /** 刷新行情可以改变盘口和费用，不能改掉入选币种、方向、入场价和保护价。 */
    public static boolean matchesProgramPlan(ContractCandidate selected, TradePlan plan, Instant now) {
        if (!consistentSideAndPrices(selected) || selected.instId() == null || plan == null || plan.id() == null
                || !selected.instId().equals(plan.instId()) || plan.directionBias() != selected.trendDirection()
                || plan.rejectionReason() != null || plan.suggestedLeverage() <= 0
                || plan.expireTime() == null || !plan.expireTime().isAfter(now)) return false;
        TradePlanType expected = selected.trendDirection() == DirectionBias.BEARISH
                ? TradePlanType.OPEN_SHORT : TradePlanType.OPEN_LONG;
        return plan.action() == expected && plan.entryPrice() != null && plan.stopLossPrice() != null
                && plan.takeProfitPrice() != null && selected.entryPrice().compareTo(plan.entryPrice()) == 0
                && selected.stopLossPrice().compareTo(plan.stopLossPrice()) == 0
                && selected.takeProfitPrice().compareTo(plan.takeProfitPrice()) == 0;
    }

    public static List<String> autoDenyReasons(ContractCandidate candidate, AgentProperties agentProperties) {
        List<String> reasons = new ArrayList<>();
        AgentProperties.AutoTrade autoTrade = agentProperties.autoTrade();
        if (autoTrade.requireBacktestPass()) {
            reasons.add("backtest_gate_required_but_not_available");
        }
        if (!"AUTO_TRADE_ALLOWED".equals(candidate.action())) {
            reasons.add("candidate_action_not_auto_trade_allowed_" + candidate.action());
        }
        if (!isTradableSignal(candidate.signalType())) {
            reasons.add("candidate_signal_not_tradable_" + candidate.signalType());
        }
        if (candidate.spreadBps() == null || candidate.spreadBps().compareTo(agentProperties.market().maxSpreadBps().multiply(BigDecimal.valueOf(3))) > 0) {
            reasons.add("spread_bps_extreme_" + candidate.spreadBps());
        }
        return reasons;
    }

    public static List<String> scoreDenyReasons(ContractCandidate candidate, AgentProperties agentProperties) {
        return planDenyReasons(candidate, agentProperties);
    }

    public static List<String> newsDenyReasons(ContractCandidate candidate, AgentProperties properties) {
        List<String> reasons = new ArrayList<>();
        addNewsDenyReasons(reasons, candidate, properties.score().minNewsRiskRawScore());
        return reasons;
    }

    public static List<String> aiHardDenyReasons(ContractCandidate candidate, AgentProperties properties) {
        return hardDenyReasons(candidate, properties);
    }

    public static List<String> hardDenyReasons(ContractCandidate candidate, AgentProperties properties) {
        List<String> reasons = new ArrayList<>();
        if (candidate == null || candidate.instId() == null || !candidate.instId().endsWith("-USDT-SWAP")) {
            reasons.add("unsupported_instrument");
            return reasons;
        }
        if (candidate.signalType() == ContractSignalType.WAIT_RECLAIM) {
            reasons.add("short_term_reclaim_unconfirmed");
        }
        if (candidate.lastPrice() == null || candidate.lastPrice().signum() <= 0) reasons.add("invalid_last_price");
        if (candidate.volume24h() == null || candidate.volume24h().signum() <= 0) reasons.add("invalid_turnover");
        if (candidate.fundingRate() == null) reasons.add("funding_unavailable");
        if (candidate.marketRiskLevel() == null || candidate.marketRiskLevel().ordinal() >= RiskLevel.HIGH.ordinal()) {
            reasons.add("market_risk_high");
        }
        addNewsDenyReasons(reasons, candidate, properties.score().minNewsRiskRawScore());
        BigDecimal maxSpread = properties.market().maxSpreadBps().multiply(BigDecimal.valueOf(3));
        if (candidate.spreadBps() == null || candidate.spreadBps().compareTo(maxSpread) > 0) {
            reasons.add("spread_bps_extreme");
        }
        return reasons;
    }

    private static List<String> baseDenyReasons(
            ContractCandidate candidate,
            AgentProperties agentProperties,
            BigDecimal minRiskReward
    ) {
        List<String> reasons = new ArrayList<>();
        AgentProperties.Score score = agentProperties.score();
        ContractFactorScore factor = candidate.factorScore();
        if (factor.trendScore() < score.minTrendScore()) {
            reasons.add("trend_score_below_" + score.minTrendScore());
        }
        if (factor.volumeScore() < score.minVolumeScore()) {
            reasons.add("volume_score_below_" + score.minVolumeScore());
        }
        if (factor.liquidityScore() < score.minLiquidityScore()) {
            reasons.add("liquidity_score_below_" + score.minLiquidityScore());
        }
        addNewsDenyReasons(reasons, candidate, score.minNewsRiskRawScore());
        if (candidate.riskRewardRatio() == null || candidate.riskRewardRatio().compareTo(minRiskReward) < 0) {
            reasons.add("risk_reward_below_" + minRiskReward);
        }
        if (candidate.stopLossPct() != null && candidate.stopLossPct().compareTo(BigDecimal.valueOf(5)) > 0) {
            reasons.add("stop_loss_pct_above_5");
        }
        if (!isTradableSignal(candidate.signalType())) {
            reasons.add("signal_type_not_tradable_" + candidate.signalType());
        }
        if (candidate.spreadBps().compareTo(agentProperties.market().maxSpreadBps()) > 0) {
            reasons.add("spread_bps_above_" + agentProperties.market().maxSpreadBps());
        }
        if (candidate.marketRiskLevel().ordinal() >= RiskLevel.HIGH.ordinal()) {
            reasons.add("market_environment_high_risk");
        }
        return reasons;
    }

    private static void addNewsDenyReasons(List<String> reasons, ContractCandidate candidate,
                                           int minRawSafetyScore) {
        if (candidate.newsAnalysis() == null || candidate.newsAnalysis().decision() == null) {
            reasons.add("news_data_unavailable");
            return;
        }
        String level = candidate.newsAnalysis().newsRiskLevel();
        if ("CRITICAL".equals(level)) {
            reasons.add("news_risk_critical");
            return;
        }
        if ("HIGH".equals(level)) {
            reasons.add("news_risk_high");
            return;
        }
        if (!candidate.newsAnalysis().decision().allowTrade()) {
            reasons.add("UNKNOWN".equals(level) ? "news_data_unavailable" : "news_decision_not_tradeable");
            return;
        }
        if (candidate.newsAnalysis().newsRiskScore() < minRawSafetyScore) {
            reasons.add("news_risk_raw_score_below_" + minRawSafetyScore);
        }
    }

    public static boolean isTradableSignal(ContractSignalType signalType) {
        return signalType == ContractSignalType.STRONG_LONG
                || signalType == ContractSignalType.PULLBACK_LONG
                || signalType == ContractSignalType.TREND_SHORT;
    }
}
