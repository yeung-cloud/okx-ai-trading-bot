package com.example.quant.research;

import com.example.quant.crypto.scout.MarketScout;
import com.example.quant.news.ResearchNewsReader;
import jakarta.annotation.PreDestroy;
import java.time.Clock;
import java.util.List;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Consumes committed observations only. Never invoked by a strategy, order, HTTP or risk path. */
@Component
final class ResearchWorker implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(ResearchWorker.class);
    private final ResearchStore reports;
    private final ResearchNewsReader news;
    private final MarketScout scout;
    private final ResearchInputs inputs;
    private final BlockscoutSource chain;
    private final ResearchModel model;
    private final boolean enabled;
    private final Clock clock;
    private final ThreadPoolExecutor worker = ResearchWorkers.single("research-journal");
    private long cursor;
    private int rounds;

    @Autowired
    ResearchWorker(ResearchStore reports, ResearchNewsReader news, MarketScout scout, ResearchInputs inputs,
                   BlockscoutSource chain, ResearchModel model, @Value("${quant.research.enabled:true}") boolean enabled) {
        this(reports, news, scout, inputs, chain, model, enabled, Clock.systemUTC());
    }

    ResearchWorker(ResearchStore reports, ResearchNewsReader news, MarketScout scout, ResearchInputs inputs,
                   BlockscoutSource chain, ResearchModel model, boolean enabled, Clock clock) {
        this.reports = reports;
        this.news = news;
        this.scout = scout;
        this.inputs = inputs;
        this.chain = chain;
        this.model = model;
        this.enabled = enabled;
        this.clock = clock;
    }

    @Autowired(required = false)
    void watch(com.example.quant.latency.ExecutionPulse pulse) { pulse.watch("research_reports",worker); }

    @Scheduled(fixedDelay = 5000, initialDelay = 5000)
    void schedule() {
        if (!enabled) return;
        try { worker.execute(this::drain); }
        catch (RejectedExecutionException busy) { /* The next pass sees every unclaimed event. */ }
    }

    void drain() {
        if (!enabled) return;
        try {
            // Revisit lower IDs periodically because an earlier transaction may commit after a later one.
            long after = ++rounds % 60 == 0 ? 0 : Math.max(0, cursor - 64);
            var now = clock.instant();
            for (var work : reports.urgent(now)) {
                if (Thread.currentThread().isInterrupted()) return;
                try { process(work); }
                catch (RuntimeException failure) { failed(failure); }
            }
            for (var work : reports.pending(after, now)) {
                if (Thread.currentThread().isInterrupted()) return;
                try {
                    process(work);
                    cursor = Math.max(cursor, work.event().id());
                } catch (RuntimeException failure) {
                    failed(failure);
                }
            }
        } catch (RuntimeException failure) {
            failed(failure);
        }
    }

    private void process(ResearchStore.Work work) {
        var event = work.event();
        if (work.owner().isBlank() || !ResearchCase.eligible(event)) {
            reports.skip(work, clock.instant());
            return;
        }
        var at = ResearchCase.cutoff(event);
        List<ResearchNewsReader.Article> articles;
        try { articles = news.articles(event.symbol(), at); }
        catch (RuntimeException unavailable) { articles = List.of(); }
        MarketScout.Frame frame = null;
        if (event.scanId() != null && !event.scanId().isBlank()) {
            try { frame = scout.frame(event.scanId()); }
            catch (RuntimeException unavailable) { /* Missing optional market evidence. */ }
        }
        var c = ResearchCase.collect(event, reports.venue(), inputs.read(at), chain.samples(), articles, frame);
        String owner = work.owner();
        long id = event.id();
        var now = clock.instant();
        var status = model.fallback(owner, reports.venue(), c, now);
        Long window = reports.start(work, c, now, status);
        if (window == null) return;
        model.submit(owner, reports.venue(), c, outcome -> {
            try { reports.complete(owner, id, window, c, clock.instant(), outcome); }
            catch (RuntimeException failure) { failed(failure); }
        });
    }

    private static void failed(RuntimeException failure) {
        LOG.warn("Research unavailable cause={}", failure.getClass().getSimpleName());
    }

    @PreDestroy @Override public void close() { worker.shutdownNow(); }
}
