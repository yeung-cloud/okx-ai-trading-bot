package com.example.quant.task;

import com.example.quant.config.AgentProperties;
import com.example.quant.config.ContractProperties;
import com.example.quant.config.RealtimeProperties;
import com.example.quant.latency.ExecutionPulse;
import com.example.quant.realtime.event.MarketEvent;
import com.example.quant.realtime.event.MarketEventListener;
import com.example.quant.realtime.event.MarketEventSource;
import jakarta.annotation.PreDestroy;
import java.time.Clock;
import java.time.Instant;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * BTC is a clock, never a proxy signal. The original all-symbol scanner must still
 * evaluate each candidate on its own completed 5m bar. Research feeds cannot wake it.
 */
@Component
final class ClosedCandleScanDispatch implements MarketEventListener, AutoCloseable {
    private static final String CLOCK_SYMBOL = "BTC-USDT-SWAP";
    record Wake(Instant closedAt, Instant expiresAt, BooleanSupplier active) {
        boolean valid() { return active.getAsBoolean(); }
    }

    private final MarketEventSource source;
    private final ContractMarketScanTask task;
    private final ExecutionPulse pulse;
    private final RealtimeProperties realtime;
    private final ContractProperties contracts;
    private final AgentProperties agents;
    private final Clock clock;
    private final AtomicLong last = new AtomicLong();
    private volatile boolean subscribed;
    private final ThreadPoolExecutor worker = new ThreadPoolExecutor(1, 1, 60, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(1), work -> {
                Thread thread = new Thread(work, "contract-scan-close");
                thread.setDaemon(true);
                return thread;
            });

    @Autowired
    ClosedCandleScanDispatch(MarketEventSource source, ContractMarketScanTask task, ExecutionPulse pulse,
                             RealtimeProperties realtime, ContractProperties contracts, AgentProperties agents) {
        this(source, task, pulse, realtime, contracts, agents, Clock.systemUTC());
    }

    ClosedCandleScanDispatch(MarketEventSource source, ContractMarketScanTask task, ExecutionPulse pulse,
                             RealtimeProperties realtime, ContractProperties contracts, AgentProperties agents, Clock clock) {
        this.source = source;
        this.task = task;
        this.pulse = pulse;
        this.realtime = realtime;
        this.contracts = contracts;
        this.agents = agents;
        this.clock = clock;
        worker.allowCoreThreadTimeOut(true);
    }

    private boolean enabled() {
        return realtime.ws().enabled() && contracts.enabled() && agents.concurrency().scanLockEnabled();
    }

    @EventListener(ApplicationReadyEvent.class)
    public synchronized void start() {
        if (subscribed || worker.isShutdown() || !enabled()) return;
        pulse.watch("close_scan", worker);
        source.subscribe(CLOCK_SYMBOL, this);
        subscribed = true;
    }

    @Override public void onEvent(MarketEvent event) {
        if (!(event instanceof MarketEvent.CandleEvent bar) || !bar.confirmed() || !"1m".equals(bar.bar())
                || !CLOCK_SYMBOL.equals(bar.symbol()) || bar.openTime() == null || bar.receivedAt() == null
                || !subscribed || !enabled()) return;
        Instant close = bar.openTime().plusSeconds(60);
        long key = close.getEpochSecond();
        if (close.getNano() != 0 || key % 300 != 0) return;
        int ttl = Math.min(5, realtime.signalTtlSeconds());
        long started = System.nanoTime();
        long generation = pulse.marketVersion(CLOCK_SYMBOL);
        Instant deadline = close.plusSeconds(ttl);
        var wake = new Wake(close, deadline, () -> subscribed && enabled() && pulse.trusted(CLOCK_SYMBOL)
                && generation == pulse.marketVersion(CLOCK_SYMBOL) && clock.instant().isBefore(deadline)
                && System.nanoTime() - started < TimeUnit.SECONDS.toNanos(ttl));
        Instant now = clock.instant();
        if (bar.receivedAt().isBefore(close) || bar.receivedAt().isAfter(now) || !wake.valid()) {
            pulse.count("close_scan_unavailable");
            return;
        }
        if (last.getAndAccumulate(key, Math::max) >= key) {
            pulse.count("close_scan_duplicate");
            return;
        }
        try {
            worker.execute(() -> {
                pulse.measure("close_scan_queue", System.nanoTime() - started);
                if (!wake.valid()) {
                    pulse.count("close_scan_unavailable");
                    return;
                }
                try {
                    var result = task.afterClose(wake);
                    if (result != null) {
                        pulse.count(switch (result.status()) {
                            case "SUCCESS" -> "close_scan_completed";
                            case "SKIPPED" -> "close_scan_skipped";
                            default -> "close_scan_failed";
                        });
                    }
                } catch (RuntimeException unavailable) {
                    pulse.count("close_scan_failed");
                }
            });
        } catch (RejectedExecutionException full) {
            pulse.count("close_scan_overflow");
        }
    }

    @Override @PreDestroy public synchronized void close() {
        worker.shutdown();
        if (subscribed) {
            subscribed = false;
            source.unsubscribe(CLOCK_SYMBOL, this);
        }
    }
}
