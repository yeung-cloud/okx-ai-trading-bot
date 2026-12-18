package com.example.quant.realtime.engine;

import com.example.quant.agent.platform.TradingAgentDirection;
import com.example.quant.config.RealtimeProperties;
import com.example.quant.pit.Visibility;
import com.example.quant.realtime.event.MarketEvent;
import com.example.quant.realtime.state.InMemoryMarketStateStore;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * P5 单币 Agent 实时规则引擎（每 Agent 独立单写者状态机，实盘 WS 与 P2 回放共用同一代码）。
 *
 * <p>状态流转：{@code IDLE -> ARMED -> ENTERING -> IN_POSITION -> EXITING -> COOLDOWN -> IDLE}
 */
public class SingleSymbolRuleEngine {
    private static final Logger log = LoggerFactory.getLogger(SingleSymbolRuleEngine.class);

    public enum State {
        IDLE,
        ARMED,
        ENTERING,
        IN_POSITION,
        EXITING,
        COOLDOWN
    }

    public record AgentConfig(
            Long agentId,
            String userName,
            String symbol,
            TradingAgentDirection directionPreference,
            int cooldownSeconds,
            int signalTtlSeconds,
            BigDecimal maxSpreadBps,
            boolean exitOnly
    ) {
    }

    @FunctionalInterface
    public interface SignalOrderExecutor {
        ExecutionOutcome execute(AgentConfig agent, EntryRule.EntrySignal signal,
                                 InMemoryMarketStateStore.SymbolMarketView liveView, BigDecimal atr14);
    }

    public record ExecutionOutcome(boolean submitted, String rejectReason) {
        public static ExecutionOutcome ok() { return new ExecutionOutcome(true, null); }
        public static ExecutionOutcome rejected(String reason) { return new ExecutionOutcome(false, reason); }
    }

    private final InMemoryMarketStateStore stateStore;
    private final RealtimeProperties realtimeProperties;
    private final List<EntryRule> rules;
    private final SignalOrderExecutor executor;
    private final MeterRegistry meterRegistry;
    private final Timer evalLatencyTimer;
    private final Map<Long, AgentStateMachine> machines = new ConcurrentHashMap<>();

    public SingleSymbolRuleEngine(
            InMemoryMarketStateStore stateStore,
            RealtimeProperties realtimeProperties,
            List<EntryRule> rules,
            SignalOrderExecutor executor,
            MeterRegistry meterRegistry
    ) {
        this.stateStore = stateStore;
        this.realtimeProperties = realtimeProperties == null ? new RealtimeProperties() : realtimeProperties;
        this.rules = rules == null ? List.of() : List.copyOf(rules);
        this.executor = executor;
        this.meterRegistry = meterRegistry;
        this.evalLatencyTimer = Timer.builder("quant.rule.eval.latency")
                .description("Latency from market event arrival to rule evaluation completion")
                .serviceLevelObjectives(Duration.ofMillis(1), Duration.ofMillis(5), Duration.ofMillis(10),
                        Duration.ofMillis(25), Duration.ofMillis(50))
                .publishPercentileHistogram()
                .register(meterRegistry);
    }

    public void registerAgent(AgentConfig config) {
        if (config == null || config.agentId() == null) return;
        machines.put(config.agentId(), new AgentStateMachine(config));
    }

    public void unregisterAgent(Long agentId) {
        if (agentId != null) {
            machines.remove(agentId);
        }
    }

    public State stateOf(Long agentId) {
        AgentStateMachine m = machines.get(agentId);
        return m == null ? null : m.state();
    }

    public void markPositionOpened(Long agentId) {
        AgentStateMachine m = machines.get(agentId);
        if (m != null) m.markInPosition();
    }

    public void markExiting(Long agentId) {
        AgentStateMachine m = machines.get(agentId);
        if (m != null) m.markExiting();
    }

    public void markPositionClosed(Long agentId, Instant now) {
        AgentStateMachine m = machines.get(agentId);
        if (m != null) m.markCooldown(now);
    }

    /**
     * 处理行情事件（可直接挂接到 {@code MarketEventSource.subscribe}，实盘与回放完全一致）。
     */
    public void onMarketEvent(MarketEvent event) {
        var view = stateStore.acceptForDecision(event);
        if (view == null) return;
        Instant now = Visibility.availableAt(event);
        for (AgentStateMachine machine : machines.values()) {
            if (event.symbol().equalsIgnoreCase(machine.config.symbol())) {
                machine.handle(view, now);
            }
        }
    }

    private static List<MarketEvent.CandleEvent> confirmedBars(List<MarketEvent.CandleEvent> bars) {
        if (bars == null) return List.of();
        if (bars.stream().allMatch(MarketEvent.CandleEvent::confirmed)) return bars;
        return bars.stream().filter(MarketEvent.CandleEvent::confirmed).toList();
    }

    static BigDecimal computeAtr14(List<MarketEvent.CandleEvent> bars) {
        bars = confirmedBars(bars);
        if (bars.size() < 2) {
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
        return sum.divide(BigDecimal.valueOf(period), 8, RoundingMode.HALF_UP);
    }

    static BigDecimal computeEma20(List<MarketEvent.CandleEvent> bars) {
        bars = confirmedBars(bars);
        if (bars.isEmpty()) {
            return null;
        }
        int period = Math.min(20, bars.size());
        BigDecimal k = BigDecimal.valueOf(2.0 / (period + 1));
        BigDecimal oneMinusK = BigDecimal.ONE.subtract(k);
        BigDecimal ema = bars.get(0).close();
        for (int i = 1; i < bars.size(); i++) {
            ema = bars.get(i).close().multiply(k).add(ema.multiply(oneMinusK));
        }
        return ema.setScale(8, RoundingMode.HALF_UP);
    }

    private void recordDecision(String ruleId, String outcome, String reason) {
        Counter.builder("quant.rule.decisions")
                .tag("rule", ruleId == null ? "NONE" : ruleId)
                .tag("outcome", outcome)
                .tag("reason", reason == null ? "OK" : reason)
                .register(meterRegistry)
                .increment();
    }

    private final class AgentStateMachine {
        private final AgentConfig config;
        private State state = State.IDLE;
        private Instant lastDecision = Instant.MIN;
        private long lastDecisionSequence;
        private Instant cooldownUntil = Instant.EPOCH;

        private AgentStateMachine(AgentConfig config) {
            this.config = config;
        }

        synchronized State state() {
            return state;
        }

        synchronized void markInPosition() {
            state = State.IN_POSITION;
        }

        synchronized void markExiting() {
            state = State.EXITING;
        }

        synchronized void markCooldown(Instant now) {
            state = State.COOLDOWN;
            cooldownUntil = (now == null ? Instant.now() : now).plusSeconds(Math.max(0, config.cooldownSeconds()));
        }

        /** 单写者同步入口，避免同一 Agent 并发重入。 */
        synchronized void handle(InMemoryMarketStateStore.SymbolMarketView view, Instant now) {
            if (now.isBefore(lastDecision) || view.decisionSequence() <= lastDecisionSequence) return;
            lastDecision = now;
            lastDecisionSequence = view.decisionSequence();
            long startNs = System.nanoTime();
            try {
                if (state == State.COOLDOWN && !now.isBefore(cooldownUntil)) {
                    state = State.IDLE;
                }
                if (state != State.IDLE && state != State.ARMED) {
                    return;
                }
                if (config.exitOnly()) {
                    recordDecision("GATE", "SKIPPED", "EXIT_ONLY");
                    return;
                }
                if (view.spreadBps() != null && config.maxSpreadBps() != null
                        && view.spreadBps().compareTo(config.maxSpreadBps()) > 0) {
                    recordDecision("GATE", "REJECTED", "SPREAD_TOO_WIDE");
                    return;
                }

                BigDecimal atr14 = computeAtr14(view.candles1m());
                BigDecimal ema20 = computeEma20(view.candles1m());
                Duration ttl = Duration.ofSeconds(Math.max(1, config.signalTtlSeconds()));
                EntryRule.RuleContext ctx = new EntryRule.RuleContext(
                        config.agentId(), config.directionPreference(), now, atr14, ema20, ttl);

                for (EntryRule rule : rules) {
                    if (!rule.enabled()) {
                        continue;
                    }
                    EntryRule.RuleEvaluation eval = rule.evaluate(view, ctx);
                    if (eval.signal().isEmpty()) {
                        recordDecision(eval.ruleId(), "NO_SIGNAL", eval.rejectReason());
                        continue;
                    }
                    EntryRule.EntrySignal sig = eval.signal().get();
                    if (sig.isExpired(now)) {
                        recordDecision(sig.ruleId(), "EXPIRED", "SIGNAL_TTL_EXPIRED");
                        continue;
                    }
                    if (atr14 != null && atr14.signum() > 0 && view.lastPrice() != null) {
                        BigDecimal drift = view.lastPrice().subtract(sig.signalPrice()).abs();
                        BigDecimal maxDrift = atr14.multiply(realtimeProperties.maxPriceDriftAtrMult());
                        if (drift.compareTo(maxDrift) > 0) {
                            recordDecision(sig.ruleId(), "REJECTED", "SIGNAL_PRICE_DRIFT_EXCEEDED");
                            continue;
                        }
                    }

                    state = State.ENTERING;
                    ExecutionOutcome outcome = executor == null
                            ? ExecutionOutcome.rejected("EXECUTOR_UNAVAILABLE")
                            : executor.execute(config, sig, view, atr14);
                    if (outcome.submitted()) {
                        state = State.IN_POSITION;
                        recordDecision(sig.ruleId(), "EXECUTED", "OK");
                    } else {
                        markCooldown(now);
                        recordDecision(sig.ruleId(), "EXECUTION_REJECTED", outcome.rejectReason());
                    }
                    return;
                }
            } finally {
                evalLatencyTimer.record(System.nanoTime() - startNs, TimeUnit.NANOSECONDS);
            }
        }
    }
}
