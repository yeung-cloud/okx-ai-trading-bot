package com.example.quant.agent.platform;

import com.example.quant.crypto.OkxRestResilience;
import com.example.quant.crypto.OkxRestResilience.EndpointGroup;
import com.example.quant.latency.ExecutionPulse;
import com.example.quant.realtime.state.InMemoryMarketStateStore;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Read only public data on a dedicated lane. No account context or order path on this worker. */
@Component
final class DirectionPreparation implements AutoCloseable {
    private static final List<String> PERIODS = List.of("5m","15m","1H","4H");
    private static final String BTC = DirectionalFlowAndAnchorAnalyzer.BTC;
    private static final int MAX_PER_TICK = 4;
    private final ThreadPoolExecutor lane = new ThreadPoolExecutor(1,1,0L,TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(1), runnable -> {
                var t = new Thread(null,runnable,"quant-direction-warm",0,false);
                t.setDaemon(true);
                return t;
            }, new ThreadPoolExecutor.AbortPolicy());
    private final AtomicBoolean active = new AtomicBoolean();
    private final DirectionCandles candles;
    private final DirectionalFlowAndAnchorAnalyzer flows;
    private final OkxRestResilience resilience;
    private final ExecutionPulse pulse;
    private final Supplier<Instant> clock;
    private final boolean enabled;
    private int cursor;

    @Autowired
    DirectionPreparation(DirectionCandles candles, DirectionalFlowAndAnchorAnalyzer flows,
                         OkxRestResilience resilience, ExecutionPulse pulse, InMemoryMarketStateStore store,
                         @Value("${quant.direction-engine.enabled:true}") boolean enabled) {
        this(candles,flows,resilience,pulse,store::now,enabled);
    }

    DirectionPreparation(DirectionCandles candles, DirectionalFlowAndAnchorAnalyzer flows,
                         OkxRestResilience resilience, ExecutionPulse pulse, Supplier<Instant> clock, boolean enabled) {
        this.candles = candles;
        this.flows = flows;
        this.resilience = resilience;
        this.pulse = pulse;
        this.clock = clock;
        this.enabled = enabled;
        pulse.watch("direction_warm",lane);
    }

    void schedule(List<SingleSymbolEventDispatch.Route> routes) {
        if (!enabled || routes.isEmpty() || lane.isShutdown()) return;
        if (!active.compareAndSet(false,true)) {
            pulse.count("direction_busy");
            return;
        }
        var snapshot = List.copyOf(routes);
        try {
            lane.execute(() -> {
                long began = System.nanoTime();
                try { fill(snapshot); }
                catch (RuntimeException ignored) { pulse.count("direction_prepare_failed"); }
                finally {
                    pulse.measure("direction_warm",System.nanoTime()-began);
                    active.set(false);
                }
            });
        } catch (RejectedExecutionException stopping) {
            active.set(false);
            pulse.count("direction_busy");
        }
    }

    // A rotating cap keeps one busy owner or failing market from consuming the full candle budget.
    // A quiet-lane check is only an optimization. Every GET still uses the original limiter.
    void fill(List<SingleSymbolEventDispatch.Route> routes) {
        var jobs = new LinkedHashSet<DirectionCandles.Key>();
        for (var route : routes) {
            if (route.protection() || route.mode() == TradingAgentRunMode.MANUAL_CONFIRM
                    || route.mode() == TradingAgentRunMode.AUTO && route.binding() == null) continue;
            var instrument = candles.forRoute(route,route.symbol());
            var btc = candles.forRoute(route,BTC);
            for (var bar : PERIODS) {
                jobs.add(new DirectionCandles.Key(instrument,bar));
                jobs.add(new DirectionCandles.Key(btc,bar));
            }
            jobs.add(new DirectionCandles.Key(btc,"1m"));
            jobs.add(new DirectionCandles.Key(instrument,"OI"));
            jobs.add(new DirectionCandles.Key(instrument,"FUNDING"));
        }
        var list = List.copyOf(jobs);
        int reads = 0;
        for (int i=0; i<list.size() && reads<MAX_PER_TICK && !lane.isShutdown(); i++) {
            cursor = cursor % list.size();
            var key = list.get(cursor++);
            if (!pulse.trusted(key.instrument().symbol())) continue;
            boolean fetched = switch (key.bar()) {
                case "OI" -> resilience.sparePublicReads(EndpointGroup.RUBIK_STAT)
                        && flows.prepareOi(key.instrument());
                case "FUNDING" -> resilience.sparePublicReads(EndpointGroup.PUBLIC_DATA)
                        && flows.prepareFunding(key.instrument());
                default -> resilience.sparePublicReads(EndpointGroup.MARKET_CANDLES)
                        && candles.prepare(key,clock);
            };
            if (fetched) reads++;
        }
    }

    @Override public void close() { lane.shutdownNow(); }
}
