package com.example.quant.agent.platform;
import com.example.quant.agent.journal.DecisionTrace;
import com.example.quant.agent.journal.DecisionJournal;


import com.example.quant.agent.platform.SingleSymbolMarketRules.ShortTermRegime;
import com.example.quant.realtime.event.MarketEvent;
import com.example.quant.realtime.state.InMemoryMarketStateStore.SymbolMarketView;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** 同一决策时点、同一份已知行情，供模拟盘与交易所执行入口共用。 */
@Component
class SingleSymbolProgramDecision {
    private final DirectionalConfluenceScorer scorer;
    private final DirectionSignalAuditService audit;
    private final boolean enabled;
    private final boolean strictGate;
    private final boolean requireSetup;
    private final boolean preferMaker;

    SingleSymbolProgramDecision(DirectionalConfluenceScorer scorer, DirectionSignalAuditService audit,
            @Value("${quant.direction-engine.enabled:true}") boolean enabled,
            @Value("${quant.direction-engine.strict-gate:false}") boolean strictGate,
            @Value("${quant.direction-engine.require-setup:false}") boolean requireSetup,
            @Value("${quant.direction-engine.prefer-maker-entry:true}") boolean preferMaker) {
        this.scorer = scorer;
        this.audit = audit;
        this.enabled = enabled;
        this.strictGate = strictGate;
        this.requireSetup = requireSetup;
        this.preferMaker = preferMaker;
    }

    record Decision(String direction, String skip, String reason, boolean maker, boolean range,
                    boolean rangeReversionMode, double riskMultiplier) {
        // A market wake-up is an additional chance to find a setup between two regular
        // evaluations. Unknown skips, data/audit failures and vetoes remain formal decisions.
        boolean marketNotReady() {
            if (direction != null || skip == null) return false;
            return switch (skip) {
                case "SKIP_CHOP_REGIME", "SKIP_OVEREXTENDED", "SKIP_COUNTER_4H", "SKIP_WEAK_GAP",
                     "SKIP_COUNTER_TREND", "SKIP_MID_RANGE", "SKIP_NO_SETUP", "SKIP_FLOW_DIVERGENCE",
                     "SKIP_BTC_ANCHOR", "SKIP_LOW_CONFLUENCE" -> true;
                default -> false;
            };
        }
    }

    Decision evaluate(TradingAgentEntity agent, String symbol, BigDecimal price, SymbolMarketView view,
                      BigDecimal atr, DirectionCandles candles, Instant now) {
        var profile = SymbolProfile.classify(symbol, price, view, atr);
        var fallback = profile.decideRuleDirection(agent.getDirectionPreference(), price, view);
        var assessment = enabled && scorer != null
                ? scorer.evaluate(agent, symbol, price, view, fallback.direction(), now) : null;
        if (assessment == null) {
            String skip = enabled && (strictGate || requireSetup) ? "SKIP_NO_SETUP" : null;
            DecisionTrace.signal(DecisionJournal.fields("at", now, "symbol", symbol, "price", price,
                    "candidate", fallback.direction(), "regime", "UNKNOWN", "source", "RULE_FALLBACK"));
            return new Decision(skip == null ? fallback.direction() : null, skip, fallback.reason(), false, false, false, 1.0);
        }
        var structure = assessment.structure();
        boolean range = structure.flatRangeRegime() || structure.bias() == MacroBias.RANGE_BIAS;
        boolean unknown = !structure.hasHtf() && structure.bias() == MacroBias.UNKNOWN && !range;
        String side = unknown ? fallback.direction() : assessment.candidate();
        if (agent.getDirectionPreference() == TradingAgentDirection.LONG_ONLY) side = "LONG";
        if (agent.getDirectionPreference() == TradingAgentDirection.SHORT_ONLY) side = "SHORT";
        String skip = assessment.skipFor(side);
        if (skip == null && requireSetup && (structure.setupType() == DirectionSetupType.NONE
                || !side.equals(structure.direction()))) skip = "SKIP_NO_SETUP";
        var score = assessment.forSide(side);
        var setup = side.equals(structure.direction()) ? structure.setupType() : DirectionSetupType.NONE;
        DecisionTrace.signal(DecisionJournal.fields("at", now, "symbol", symbol, "price", price,
                "candidate", side, "setup", setup.name(), "longScore", assessment.longScore(),
                "shortScore", assessment.shortScore(), "regime", unknown ? "UNKNOWN" : range ? "RANGE" : "TREND",
                "structure", score.structure(), "flow", score.flow(), "anchor", score.anchor(), "news", score.news().score(),
                "strictGate", strictGate, "requireSetup", requireSetup, "sidePreference", agent.getDirectionPreference()));
        if (audit != null) {
            var receipt = audit.record(new DirectionSignalAuditService.Evaluation(agent.getId(), symbol, assessment.candidate(),
                    skip == null ? side : null, skip, setup.name(), score.total(), score.news().score(),
                    score.structure(), score.flow(), score.anchor(), score.regime(), null,
                    score.news().state(), price, now));
            if (receipt == DirectionSignalAuditService.Receipt.FAILED) {
                return new Decision(null, "SKIP_DIRECTION_AUDIT_UNAVAILABLE", "方向审计未提交，等待下一次重新评估",
                        false, range, false, 0.0);
            }
        }
        var bars = SingleSymbolMarketRules.closed5mBars(candles == null ? List.of() : candles.cached(symbol, "5m", now),
                view == null ? List.of() : view.candles1m(), now);
        var regime = SingleSymbolMarketRules.detectShortTermRegime(price, bars);
        boolean maker = bars.size() >= 6 && (preferMaker ? regime != ShortTermRegime.BREAKOUT
                : regime == ShortTermRegime.RANGING || regime == ShortTermRegime.TRANSITION);
        String rangeObservation = structure.flatRangeRegime()
                ? "，区间回归观察=" + structure.rangeReversionDirection() : "";
        String reason = (unknown ? "沿用原规则 " + fallback.reason() : range ? "震荡" : "趋势")
                + "，程序方向=" + side + rangeObservation + "，" + assessment.summary();
        // 倍率仅来自该方向的程序分差。不能把相反方向的高分用于放大受限方向的仓位。
        double otherScore = "LONG".equals(side) ? assessment.shortScore() : assessment.longScore();
        double multiplier = side.equals(assessment.candidate()) && score.total() > otherScore
                ? assessment.confidenceMultiplier() : 0.3;
        // 识别出震荡仅用于解释当前评分，沿用原策略的独立开关选择止盈梯度。
        return new Decision(skip == null ? side : null, skip, reason, maker, range,
                assessment.rangeReversionMode(), multiplier);
    }

    static List<MarketEvent.CandleEvent> closedMinutes(SymbolMarketView view, Instant now) {
        return view == null ? List.of() : com.example.quant.pit.PitCandleView.closedMinutes(view.candles1m(), now);
    }
}
