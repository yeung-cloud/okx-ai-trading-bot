package com.example.quant.agent.platform;

import com.example.quant.okxtrade.OkxInstrumentRulesProvider;
import com.example.quant.realtime.state.InMemoryMarketStateStore.SymbolMarketView;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** The engine serializes evaluations per agent. Protection can read the pending stop on every reconcile. */
@Component
final class SingleSymbolYellowLight {
    private static final Logger log = LoggerFactory.getLogger(SingleSymbolYellowLight.class);
    private static final BigDecimal TRAIL_GAP_RATE = new BigDecimal("0.0020");
    private static final BigDecimal MIN_PROFIT_CLEARANCE_RATE = new BigDecimal("0.0015");
    private final DirectionalConfluenceScorer scorer;
    private final OkxInstrumentRulesProvider instruments;
    private final boolean enabled;
    private final ConcurrentHashMap<Long, State> states = new ConcurrentHashMap<>();

    private static final class State {
        Instant evaluated;
        boolean priorWarning;
        volatile BigDecimal stop;
    }

    record Action(double lead, BigDecimal netMove, BigDecimal stop, String closeReason) {}

    SingleSymbolYellowLight(DirectionalConfluenceScorer scorer, OkxInstrumentRulesProvider instruments,
                            @Value("${quant.direction-engine.yellow-light-enabled:true}") boolean enabled) {
        this.scorer = scorer;
        this.instruments = instruments;
        this.enabled = enabled;
    }

    BigDecimal stop(Long tradeId) {
        var state = states.get(tradeId);
        return state == null ? null : state.stop;
    }

    void clear(Long tradeId) {
        states.remove(tradeId);
    }

    Action evaluate(TradingAgentEntity agent, SingleSymbolTradeRecordEntity trade, String symbol,
                    BigDecimal live, SymbolMarketView view, Instant now, boolean isLong,
                    BigDecimal favorable, BigDecimal risk) {
        return evaluate(agent, trade, symbol, live, view, now, isLong, favorable, risk, () -> true);
    }

    Action evaluate(TradingAgentEntity agent, SingleSymbolTradeRecordEntity trade, String symbol,
                    BigDecimal live, SymbolMarketView view, Instant now, boolean isLong,
                    BigDecimal favorable, BigDecimal risk, java.util.function.BooleanSupplier priceCurrent) {
        if (!enabled || now.isBefore(trade.getOpenedAt().plusSeconds(180))) return null;
        var previous = states.get(trade.getId());
        if (previous != null && now.isBefore(previous.evaluated.plusSeconds(30))) return null;
        // 打分和合约精度查询可能阻塞。只在原始报价仍有效时原子发布新止损和预警状态。
        var candidate = new State();
        if (previous != null) {
            candidate.priorWarning = previous.priorWarning;
            candidate.stop = previous.stop;
        }
        var action = score(agent, trade, symbol, live, view, now, isLong, favorable, risk, candidate);
        if (!priceCurrent.getAsBoolean()) return null;
        states.put(trade.getId(), candidate);
        return action;
    }

    private Action score(TradingAgentEntity agent, SingleSymbolTradeRecordEntity trade, String symbol,
                         BigDecimal live, SymbolMarketView view, Instant now, boolean isLong,
                         BigDecimal favorable, BigDecimal risk, State state) {
        state.evaluated = now;
        boolean prior = state.priorWarning;
        state.priorWarning = false;
        double lead;
        try {
            var scores = scorer.evaluate(agent, symbol, live, view, isLong ? "LONG" : "SHORT", now);
            lead = isLong ? scores.shortScore() - scores.longScore() : scores.longScore() - scores.shortScore();
        } catch (RuntimeException unavailable) {
            log.warn("Yellow-light score unavailable tradeId={} symbol={}", trade.getId(), symbol, unavailable);
            return null;
        }
        if (!Double.isFinite(lead) || lead < 15) return null;
        state.priorWarning = true;
        if (lead < 25 && !prior) return null;

        BigDecimal entry = trade.getEntryPrice();
        BigDecimal cost = entry.multiply(trade.getExitPolicyJson() == null ? new BigDecimal("0.0020")
                : ExitPolicy.fromJson(trade.getExitPolicyJson()).costFraction());
        BigDecimal net = favorable.subtract(cost);
        BigDecimal target;
        if (net.signum() > 0) {
            target = profitTarget(entry, live, cost, net, instruments.rules(symbol).tickSize(), isLong, lead);
        } else {
            BigDecimal move = risk.multiply(new BigDecimal("-0.55"));
            if (favorable.compareTo(move) <= 0) {
                return lead >= 20 ? new Action(lead, net, null, "黄灯预警主动减损平仓") : null;
            }
            BigDecimal tick = instruments.rules(symbol).tickSize();
            target = entry.add(isLong ? move : move.negate());
            target = roundToTick(target, tick, isLong ? RoundingMode.CEILING : RoundingMode.FLOOR);
            BigDecimal clearance = isLong ? live.subtract(target) : target.subtract(live);
            if (clearance.compareTo(tick.multiply(BigDecimal.valueOf(2))) < 0) return null;
        }
        if (target.signum() <= 0) return null;
        BigDecimal existing = SingleSymbolLadderExecution.tighter(trade.getSlPrice(), trade.getConfirmedStopPrice(), isLong);
        existing = SingleSymbolLadderExecution.tighter(existing, state.stop, isLong);
        if (existing != null && (isLong ? target.compareTo(existing) <= 0 : target.compareTo(existing) >= 0)) return null;
        state.stop = target;
        return new Action(lead, net, target, null);
    }

    private static BigDecimal profitTarget(BigDecimal entry, BigDecimal live, BigDecimal cost, BigDecimal net,
                                           BigDecimal tick, boolean isLong, double lead) {
        boolean strong = lead >= 25;
        BigDecimal gap = live.multiply(strong ? TRAIL_GAP_RATE : MIN_PROFIT_CLEARANCE_RATE)
                .max(tick.multiply(BigDecimal.valueOf(2)));
        BigDecimal boundary = roundToTick(isLong ? live.subtract(gap) : live.add(gap), tick,
                isLong ? RoundingMode.FLOOR : RoundingMode.CEILING);
        if (strong) return boundary;

        BigDecimal move = cost.add(net.multiply(new BigDecimal("0.50")));
        BigDecimal halfNetTarget = roundToTick(isLong ? entry.add(move) : entry.subtract(move), tick,
                isLong ? RoundingMode.CEILING : RoundingMode.FLOOR);
        return isLong ? halfNetTarget.min(boundary) : halfNetTarget.max(boundary);
    }

    private static BigDecimal roundToTick(BigDecimal price, BigDecimal tick, RoundingMode rounding) {
        return price.divide(tick, 0, rounding).multiply(tick);
    }
}
