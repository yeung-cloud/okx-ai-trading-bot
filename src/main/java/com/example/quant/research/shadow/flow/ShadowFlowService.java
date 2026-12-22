package com.example.quant.research.shadow.flow;

import com.example.quant.config.RealtimeProperties;
import com.example.quant.config.TradingMode;
import com.example.quant.config.TradingProperties;
import com.example.quant.crypto.scout.MarketScout;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import java.time.Clock;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Public-only research sidecar. No trading callbacks, private endpoints or account state. */
@Component
public class ShadowFlowService implements AutoCloseable {
    private final MarketScout scout;
    private final String venue;
    private final Clock clock;
    private final boolean researchEnabled;
    private final FlowCatalog catalog;
    private final FlowHistory history = new FlowHistory();
    private final ShadowPublicSocket socket;
    private final String disabled;
    private final ThreadPoolExecutor catalogWorker = worker("shadow-flow-catalog", 1);
    private volatile boolean stopped;

    @Autowired
    public ShadowFlowService(MarketScout scout, RealtimeProperties realtime, TradingProperties trading, ObjectMapper json,
                             @Value("${quant.research.enabled:true}") boolean research,
                             @Value("${quant.research.shadow-enabled:true}") boolean shadow) {
        this(scout, realtime, trading, json, research, shadow, Clock.systemUTC(), new ShadowPublicSocket.PublicConnector());
    }

    ShadowFlowService(MarketScout scout, RealtimeProperties realtime, TradingProperties trading, ObjectMapper json,
                      boolean research, boolean shadow, Clock clock, ShadowPublicSocket.Connector connector) {
        this.scout = scout;
        this.clock = clock;
        venue = trading.mode().name();
        catalog = new FlowCatalog(venue);
        researchEnabled = research && shadow && trading.mode() != TradingMode.DISABLED;
        var ws = realtime.ws();
        var uri = ShadowPublicSocket.endpoint(ws, trading.mode());
        disabled = !researchEnabled || !ws.enabled() ? "DISABLED" : uri == null ? "INVALID_ENDPOINT" : null;
        socket = disabled == null
                ? new ShadowPublicSocket(venue, uri, ws, json, clock, connector, catalog, history)
                : null;
    }

    @Autowired
    void monitor(com.example.quant.latency.ExecutionPulse metrics) {
        if (researchEnabled) metrics.watch("flow_catalog",catalogWorker);
        if (socket != null) socket.monitor(metrics);
    }

    static ThreadPoolExecutor worker(String name, int capacity) {
        return new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(capacity), work -> {
            var thread = new Thread(work, name);
            thread.setDaemon(true);
            return thread;
        });
    }

    @Scheduled(fixedDelay = 15000, initialDelay = 5000)
    void scheduleCatalog() {
        if (researchEnabled && !stopped) {
            try {
                catalogWorker.execute(this::refresh);
            } catch (RejectedExecutionException ignored) {
                // A refresh is already queued or the sidecar has been closed.
            }
        }
    }

    void refresh() {
        if (!researchEnabled || stopped) return;
        MarketScout.Frame frame;
        try {
            frame = scout.frame(null);
        } catch (RuntimeException unavailable) {
            frame = null;
        }
        catalog.update(frame, clock.instant());
    }

    @Scheduled(fixedDelay = 1000, initialDelay = 6000)
    void tick() {
        if (socket != null && !stopped) socket.tick();
    }

    /** Includes eligible unobserved contracts, each with an explicit reason. Never fetches a scan. */
    public Map<String, FlowSnapshot> current() {
        var plan = catalog.plan();
        var now = clock.instant();
        var result = new HashMap<String, FlowSnapshot>();
        for (String symbol : plan.symbols()) result.put(symbol, lookup(symbol, now, now, plan));
        return Map.copyOf(result);
    }

    /** The latest sealed point visible at the requested cutoff. Absent data never becomes zero. */
    public FlowSnapshot snapshot(String symbol, Instant asOf) {
        Instant now = clock.instant();
        if (symbol == null || symbol.isBlank() || asOf == null)
            return FlowSnapshot.unavailable(symbol, asOf, venue, "INVALID");
        return lookup(symbol, asOf, now, catalog.plan());
    }

    private FlowSnapshot lookup(String symbol, Instant at, Instant now, FlowCatalog.Plan plan) {
        if (at.isAfter(now)) return FlowSnapshot.unavailable(symbol, at, venue, "FUTURE");
        if (at.isBefore(now.minusSeconds(FlowHistory.RETENTION_SECONDS)))
            return FlowSnapshot.unavailable(symbol, at, venue, "EXPIRED");
        if (disabled != null || stopped)
            return FlowSnapshot.unavailable(symbol, at, venue, stopped ? "DISABLED" : disabled);
        if (plan.effectiveAt() != null && !at.isBefore(plan.effectiveAt())) {
            if (!plan.fresh(at)) return FlowSnapshot.unavailable(symbol, at, venue, "STALE");
            if (!plan.symbols().contains(symbol)) return FlowSnapshot.unavailable(symbol, at, venue, "UNAVAILABLE");
            if (!plan.active().contains(symbol)) return FlowSnapshot.unavailable(symbol, at, venue, "NOT_SUBSCRIBED");
        }
        String error = socket.failure(at);
        if (error != null) return FlowSnapshot.unavailable(symbol, at, venue, error);
        var point = history.before(symbol, at);
        if (point == null) return FlowSnapshot.unavailable(symbol, at, venue, "UNAVAILABLE");
        if (point.asOf().isBefore(at.minusSeconds(2))) return FlowSnapshot.unavailable(symbol, at, venue, "STALE");
        return point.visibleAt(at);
    }

    @Override @PreDestroy
    public void close() {
        stopped = true;
        catalogWorker.shutdownNow();
        if (socket != null) socket.close();
    }
}
