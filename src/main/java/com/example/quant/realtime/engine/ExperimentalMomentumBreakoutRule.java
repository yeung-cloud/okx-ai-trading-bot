package com.example.quant.realtime.engine;

import com.example.quant.agent.platform.TradingAgentDirection;
import com.example.quant.pit.PitCandleView;
import com.example.quant.realtime.event.MarketEvent;
import com.example.quant.realtime.state.InMemoryMarketStateStore;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 实验性占位规则 A（顺势突破）：默认关闭，所有参数均为占位值（待 P2 后验报告验证，不可宣称有效）。
 */
public class ExperimentalMomentumBreakoutRule implements EntryRule {
    private static final String RULE_ID = "EXP_MOMENTUM_BREAKOUT";
    private static final String RULE_VERSION = "0.1-placeholder";

    // 占位参数（待 P2 验证）
    private final boolean enabled;
    private final int lookbackBars;
    private final BigDecimal minVolumeMultiple;
    private final BigDecimal maxEmaDistanceAtrMult;

    public ExperimentalMomentumBreakoutRule(boolean enabled) {
        this(enabled, 10, new BigDecimal("1.5"), new BigDecimal("1.5"));
    }

    public ExperimentalMomentumBreakoutRule(boolean enabled, int lookbackBars,
                                            BigDecimal minVolumeMultiple, BigDecimal maxEmaDistanceAtrMult) {
        this.enabled = enabled;
        this.lookbackBars = Math.max(3, lookbackBars);
        this.minVolumeMultiple = minVolumeMultiple;
        this.maxEmaDistanceAtrMult = maxEmaDistanceAtrMult;
    }

    @Override public String ruleId() { return RULE_ID; }
    @Override public String ruleVersion() { return RULE_VERSION; }
    @Override public boolean experimental() { return true; }
    @Override public boolean enabled() { return enabled; }

    @Override
    public RuleEvaluation evaluate(InMemoryMarketStateStore.SymbolMarketView view, RuleContext ctx) {
        Map<String, Boolean> conds = new LinkedHashMap<>();
        if (!enabled) {
            return RuleEvaluation.rejected(RULE_ID, RULE_VERSION, true, "RULE_DISABLED", conds);
        }
        List<MarketEvent.CandleEvent> bars = view == null ? List.of()
                : PitCandleView.closedMinutes(view.candles1m(), ctx.now());
        if (bars.size() < lookbackBars + 1) {
            conds.put("enough_bars", false);
            return RuleEvaluation.rejected(RULE_ID, RULE_VERSION, true, "INSUFFICIENT_BARS", conds);
        }
        conds.put("enough_bars", true);
        MarketEvent.CandleEvent curr = bars.get(bars.size() - 1);
        List<MarketEvent.CandleEvent> prior = bars.subList(bars.size() - 1 - lookbackBars, bars.size() - 1);

        BigDecimal priorHigh = prior.stream().map(MarketEvent.CandleEvent::high).max(BigDecimal::compareTo).orElse(curr.high());
        BigDecimal priorLow = prior.stream().map(MarketEvent.CandleEvent::low).min(BigDecimal::compareTo).orElse(curr.low());
        BigDecimal avgVol = prior.stream().map(MarketEvent.CandleEvent::volume)
                .reduce(BigDecimal.ZERO, BigDecimal::add)
                .divide(BigDecimal.valueOf(prior.size()), 8, RoundingMode.HALF_UP);

        boolean volExpanded = avgVol.signum() > 0 && curr.volume().compareTo(avgVol.multiply(minVolumeMultiple)) >= 0;
        conds.put("volume_expanded", volExpanded);

        boolean nearEma = true;
        if (ctx.ema20() != null && ctx.atr14() != null && ctx.atr14().signum() > 0) {
            BigDecimal dist = curr.close().subtract(ctx.ema20()).abs();
            nearEma = dist.compareTo(ctx.atr14().multiply(maxEmaDistanceAtrMult)) <= 0;
        }
        conds.put("near_ema_atr", nearEma);

        boolean breakoutUp = curr.close().compareTo(priorHigh) > 0;
        boolean breakdownDown = curr.close().compareTo(priorLow) < 0;
        conds.put("breakout_up", breakoutUp);
        conds.put("breakdown_down", breakdownDown);

        if (!volExpanded) {
            return RuleEvaluation.rejected(RULE_ID, RULE_VERSION, true, "VOLUME_NOT_EXPANDED", conds);
        }
        if (!nearEma) {
            return RuleEvaluation.rejected(RULE_ID, RULE_VERSION, true, "EMA_DISTANCE_TOO_WIDE", conds);
        }
        if (breakoutUp && ctx.directionPreference() != TradingAgentDirection.SHORT_ONLY) {
            return RuleEvaluation.triggered(new EntrySignal(
                    view.symbol(), "LONG", curr.close(), ctx.now(), ctx.signalTtl(),
                    RULE_ID, RULE_VERSION, "experimental_breakout_up"), true, conds);
        }
        if (breakdownDown && ctx.directionPreference() != TradingAgentDirection.LONG_ONLY) {
            return RuleEvaluation.triggered(new EntrySignal(
                    view.symbol(), "SHORT", curr.close(), ctx.now(), ctx.signalTtl(),
                    RULE_ID, RULE_VERSION, "experimental_breakdown_down"), true, conds);
        }
        return RuleEvaluation.rejected(RULE_ID, RULE_VERSION, true, "NO_BREAKOUT_OR_DIRECTION_BLOCKED", conds);
    }
}
