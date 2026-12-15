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
 * 实验性占位规则 B（极端偏离反转）：默认关闭，所有参数均为占位值（待 P2 后验报告验证，不可宣称有效）。
 */
public class ExperimentalMeanReversionRule implements EntryRule {
    private static final String RULE_ID = "EXP_MEAN_REVERSION";
    private static final String RULE_VERSION = "0.1-placeholder";

    // 占位参数（待 P2 验证）
    private final boolean enabled;
    private final BigDecimal minAtrStretch;
    private final BigDecimal minWickRatio;

    public ExperimentalMeanReversionRule(boolean enabled) {
        this(enabled, new BigDecimal("2.0"), new BigDecimal("0.50"));
    }

    public ExperimentalMeanReversionRule(boolean enabled, BigDecimal minAtrStretch, BigDecimal minWickRatio) {
        this.enabled = enabled;
        this.minAtrStretch = minAtrStretch;
        this.minWickRatio = minWickRatio;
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
        if (bars.isEmpty()
                || ctx.ema20() == null || ctx.atr14() == null || ctx.atr14().signum() <= 0) {
            conds.put("indicators_ready", false);
            return RuleEvaluation.rejected(RULE_ID, RULE_VERSION, true, "INDICATORS_UNAVAILABLE", conds);
        }
        conds.put("indicators_ready", true);
        MarketEvent.CandleEvent curr = bars.get(bars.size() - 1);
        BigDecimal range = curr.high().subtract(curr.low());
        if (range.signum() <= 0) {
            conds.put("non_zero_range", false);
            return RuleEvaluation.rejected(RULE_ID, RULE_VERSION, true, "ZERO_BAR_RANGE", conds);
        }
        BigDecimal stretch = curr.close().subtract(ctx.ema20());
        BigDecimal upperWick = curr.high().subtract(curr.open().max(curr.close()))
                .divide(range, 4, RoundingMode.HALF_UP);
        BigDecimal lowerWick = curr.open().min(curr.close()).subtract(curr.low())
                .divide(range, 4, RoundingMode.HALF_UP);
        BigDecimal buyImbalance = view.tradeBuyImbalance();

        boolean stretchedHigh = stretch.compareTo(ctx.atr14().multiply(minAtrStretch)) >= 0
                && upperWick.compareTo(minWickRatio) >= 0
                && buyImbalance.compareTo(new BigDecimal("0.45")) <= 0;
        boolean stretchedLow = stretch.negate().compareTo(ctx.atr14().multiply(minAtrStretch)) >= 0
                && lowerWick.compareTo(minWickRatio) >= 0
                && buyImbalance.compareTo(new BigDecimal("0.55")) >= 0;
        conds.put("stretched_high_rejection", stretchedHigh);
        conds.put("stretched_low_rejection", stretchedLow);

        if (stretchedHigh && ctx.directionPreference() != TradingAgentDirection.LONG_ONLY) {
            return RuleEvaluation.triggered(new EntrySignal(
                    view.symbol(), "SHORT", curr.close(), ctx.now(), ctx.signalTtl(),
                    RULE_ID, RULE_VERSION, "experimental_overstretched_short"), true, conds);
        }
        if (stretchedLow && ctx.directionPreference() != TradingAgentDirection.SHORT_ONLY) {
            return RuleEvaluation.triggered(new EntrySignal(
                    view.symbol(), "LONG", curr.close(), ctx.now(), ctx.signalTtl(),
                    RULE_ID, RULE_VERSION, "experimental_oversold_long"), true, conds);
        }
        return RuleEvaluation.rejected(RULE_ID, RULE_VERSION, true, "NO_REVERSION_SETUP", conds);
    }
}
