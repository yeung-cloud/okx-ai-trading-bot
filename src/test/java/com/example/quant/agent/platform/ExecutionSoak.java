package com.example.quant.agent.platform;

import com.example.quant.latency.ExecutionTelemetry;
import com.zaxxer.hikari.HikariDataSource;
import java.nio.file.Files;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import org.springframework.test.util.ReflectionTestUtils;
import static com.example.quant.agent.platform.ExecutionSoakScenario.*;

/**
 * Opt-in main, never invoked by Surefire. Pass the wall-clock workload duration in seconds.
 * Example: java -cp <isolated test classpath> com.example.quant.agent.platform.ExecutionSoak 1805
 * Emits one JSON record per minute and checks invariants again after the final drain.
 */
public final class ExecutionSoak {
    private final HikariDataSource pool;
    private final ExecutionSoakScenario scenario;
    private final ExecutionSoakMetrics metrics;
    private final List<ThreadPoolExecutor> writers;
    private long started;
    private long priorChecks;

    private ExecutionSoak(HikariDataSource pool, ExecutionSoakScenario scenario) {
        this.pool = pool;
        this.scenario = scenario;
        metrics = scenario.metrics;
        writers = List.of(executor(metrics,"writer"), executor(scenario.journal,"reviews"),
                executor(scenario.journal,"receipts"));
    }

    private static ThreadPoolExecutor executor(Object owner, String field) {
        return (ThreadPoolExecutor) Objects.requireNonNull(ReflectionTestUtils.getField(owner,field));
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 1) throw new IllegalArgumentException("Supply workload duration in seconds");
        int seconds = Integer.parseInt(args[0]);
        if (seconds < 12 || seconds > 7200) throw new IllegalArgumentException("Expected 12..7200 seconds");
        var uncaught = new AtomicReference<Throwable>();
        Thread.setDefaultUncaughtExceptionHandler((t, error) -> {
            uncaught.compareAndSet(null,error);
            System.err.println("SOAK_UNCAUGHT " + t.getName() + " " + error.getClass().getName());
            error.printStackTrace(System.err);
        });
        // Keep retained journal rows on disk, outside the JVM heap trend being measured.
        // Never reopen an existing file, share the server's data source or accept connection options.
        var directory = Files.createTempDirectory("soak-").toRealPath();
        if (directory.toString().contains(";")) throw new IllegalArgumentException("Unsafe temporary directory");
        var pool = new HikariDataSource();
        try (pool) {
            pool.setJdbcUrl("jdbc:h2:file:" + directory.resolve("fixture") + ";MODE=MySQL;CACHE_SIZE=8192");
            pool.setDriverClassName("org.h2.Driver");
            pool.setMinimumIdle(2);
            pool.setMaximumPoolSize(8);
            pool.setConnectionTimeout(2000);
            try (var s = new ExecutionSoakScenario(pool)) {
                var probe = new ExecutionSoak(pool,s);
                probe.run(seconds);
            }
            await(() -> Thread.getAllStackTraces().keySet().stream().noneMatch(t ->
                    t.getName().startsWith("single_entry-") || t.getName().startsWith("single_protection-")
                            || t.getName().equals("execution-timing-writer") || t.getName().equals("journal-receipts")
                            || t.getName().equals("holding-review-queue")),5,"worker_shutdown");
            await(() -> pool.getHikariPoolMXBean().getActiveConnections() == 0, 3, "db_shutdown");
        }
        if (uncaught.get() != null) throw new IllegalStateException("SOAK_WORKER_FAILED",uncaught.get());
        output(Map.of("phase","COMPLETE","secondsRequested", seconds, "endedAt", Instant.now().toString(),
                "scope", seconds < 1800 ? "SMOKE" : "SOAK", "poolClosed",pool.isClosed(),
                "h2Directory",directory.toString(),"h2CacheKiB",8192));
    }

    private static void await(BooleanSupplier done, int seconds, String phase) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        while (!done.getAsBoolean()) {
            if (System.nanoTime() >= deadline) throw new IllegalStateException("SOAK_TIMEOUT_" + phase);
            Thread.sleep(10);
        }
    }

    private static void output(Object value) throws Exception {
        System.out.println("SOAK " + JSON.writeValueAsString(value));
    }

    private void run(int seconds) throws Exception {
        scenario.engine.tick();
        await(metrics::idle,10,"warmup_order");
        for (int i = 0; i < 5 && !scenario.protectedPosition(); i++) {
            metrics.healthy();
            scenario.pulse.account(owner(1),ETH,"ORDER",null,Instant.now());
            await(metrics::idle,5,"warmup_protection");
        }
        metrics.require(scenario.protectedPosition(),"warmup_stop");
        scenario.feed.privateReconnect(scenario.wallets.get(1L));
        scenario.riskProbe.round(metrics);
        scenario.feed.stale();
        await(metrics::idle, 5, "warmup_queue");
        started = System.nanoTime();
        report("WARM",0);
        var warmCounts = metrics.counts();
        long end = started + TimeUnit.SECONDS.toNanos(seconds);
        long nextSecond = started;
        int step = 0;
        while (System.nanoTime() < end) {
            long now = System.nanoTime();
            if (now >= nextSecond) {
                if (step > 0 && step % 60 == 0) report("MINUTE",step);
                metrics.since("driver_lag",nextSecond);
                if (step % 60 == 2) scenario.feed.disconnect();
                if (step % 60 == 4) {
                    scenario.feed.reconnect();
                    scenario.feed.privateReconnect(scenario.wallets.get(1L));
                }
                if (step % 60 == 6) contend();
                if (step % 60 == 8) scenario.feed.stale();
                if (step % 2 == 0) {
                    scenario.feed.publish(true);
                    scenario.engine.tick();
                    scenario.riskProbe.round(metrics);
                }
                step++;
                nextSecond = started + TimeUnit.SECONDS.toNanos(step);
            }
            metrics.sample(pool,writers);
            metrics.healthy();
            LockSupport.parkNanos(Math.min(TimeUnit.MILLISECONDS.toNanos(100), Math.min(nextSecond,end)-System.nanoTime()));
            if (Thread.interrupted()) throw new InterruptedException("SOAK_INTERRUPTED");
        }
        report(seconds % 60 == 0 ? "MINUTE" : "PARTIAL", seconds);
        // Stop new work. Do not clear outstanding venue orders or skip the maker's real expiration timer.
        await(() -> metrics.drained() && pending() == 0 && writersEmpty()
                && pool.getHikariPoolMXBean().getActiveConnections()==0, 15, "drain");
        metrics.require(step == seconds, "driver_stalled");
        metrics.require(metrics.total("entry_posts") > 0 && metrics.total("lost_ack_filled") == 1
                && metrics.total("maker_open") > 0 && metrics.total("maker_open") == metrics.total("maker_cancel")
                && metrics.total("loss_veto") > 0 && metrics.total("explicit_reject") > 0
                && metrics.total("expired_blocked") > 0 && metrics.total("drift_injected") > 0
                && metrics.total("account_change_veto") > 0 && metrics.total("lock_busy") > 0
                && metrics.total("protection_during_outage") > 0 && metrics.total("ordinary_claim_release") > 0
                && metrics.total("private_reconciled") > 1 && metrics.total("public_reconnect") > 0,
                "missing_exercise");
        metrics.require(scenario.protectedPosition(),"unprotected_after_drain");
        metrics.require(scenario.db.queryForObject("SELECT COUNT(*) FROM quant_decision_event WHERE venue <> 'DEMO'",
                Integer.class)==0, "journal_venue");
        metrics.healthy();
        var workload = metrics.counts();
        workload.replaceAll((k,v) -> v - warmCounts.getOrDefault(k,0L));
        metrics.require(scenario.pulse.diagnosticFailures()==0,"diagnostic_failures");
        output(Map.of("phase","DRAINED","counts",metrics.counts(),"workloadAndDrain",workload,
                "elapsedMs", TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-started), "resources",metrics.resources(pool),
                "pendingIntents",pending(),"writersEmpty",writersEmpty(),"interval",metrics.interval(),
                "ordinaryRisk",scenario.riskProbe.snapshot()));
    }

    private void contend() {
        String owner = owner(1);
        Boolean acquired = scenario.lock.run(owner, () -> {
            var prior = metrics.total("lock_busy");
            scenario.pulse.account(owner,ETH,"POSITION",null, Instant.now());
            long stop = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(200);
            while (metrics.total("lock_busy") == prior && System.nanoTime() < stop)
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
            return true;
        });
        if (Boolean.TRUE.equals(acquired)) metrics.increment("induced_contention");
    }

    private void report(String phase, int step) throws Exception {
        metrics.healthy();
        var record = new LinkedHashMap<String,Object>();
        record.put("phase",phase);
        record.put("targetSec",step);
        record.put("elapsedMs",TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-started));
        record.put("at",Instant.now().toString());
        record.put("resources",metrics.resources(pool));
        record.put("counts",metrics.counts());
        record.put("ordinaryRisk",scenario.riskProbe.snapshot());
        record.put("journalRows",scenario.db.queryForObject("SELECT COUNT(*) FROM quant_decision_event",Long.class));
        record.put("timingRows",scenario.db.queryForObject("SELECT COUNT(*) FROM quant_execution_timing",Long.class));
        record.put("protected",scenario.protectedPosition());
        record.put("marketTrusted",scenario.pulse.trusted(ETH));
        record.put("pendingIntents",pending());
        record.put("writerBacklogs",writers.stream().map(w -> w.getQueue().size()).toList());
        var rolling = new TreeMap<String,Object>();
        for (long id : scenario.wallets.keySet()) {
            var snapshot = metrics.snapshot(owner(id),null);
            var phases = new TreeMap<String,Object>();
            for (String name : List.of("features","strategy","risk_local","commit","trigger_evaluation","trigger_submit","protection")) {
                ExecutionTelemetry.Phase p = snapshot.phases().get(name);
                if (p != null) phases.put(name,Map.of("samples",p.count(),"p95",p.p95()));
            }
            rolling.put("fixture"+id, phases);
        }
        record.put("rolling1024ms",rolling);
        record.put("interval",metrics.interval());
        output(record);
        long checks = metrics.total("protection_checks");
        metrics.require(scenario.protectedPosition() && checks > priorChecks,"protection_stalled");
        priorChecks = checks;
    }

    private long pending() {
        return scenario.wallets.values().stream().filter(w -> w.agent.getPendingEntryJson()!=null).count();
    }

    private boolean writersEmpty() {
        return writers.stream().allMatch(w -> w.getActiveCount()==0 && w.getQueue().isEmpty());
    }
}
