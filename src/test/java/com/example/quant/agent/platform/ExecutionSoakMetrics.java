package com.example.quant.agent.platform;

import com.example.quant.latency.ExecutionPulse;
import com.example.quant.latency.ExecutionTelemetry;
import com.example.quant.latency.TimingStore;
import com.zaxxer.hikari.HikariDataSource;
import java.lang.management.ManagementFactory;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.LongAdder;

/** Independent per-interval observations alongside the real rolling telemetry. */
final class ExecutionSoakMetrics extends ExecutionTelemetry {
    // The same production span crosses the evaluation/confirmation queue. Do not assume
    // that its worker thread is also the one which submits or receives the reply.
    private record Observation(ExecutionPulse.Trigger trigger, String owner) {}
    private final ThreadLocal<?> activeSpan = (ThreadLocal<?>) org.springframework.test.util.ReflectionTestUtils
            .getField(com.example.quant.latency.ExecutionSpan.class, "ACTIVE");
    private final Map<ExecutionPulse.Window, Observation> observations = new ConcurrentHashMap<>();
    private final Map<String,LongAdder> totals = new ConcurrentHashMap<>();
    private final Map<String,List<Long>> phases = new TreeMap<>();
    private final Map<String,QueueDepth> current = new ConcurrentHashMap<>();
    private final Set<String> executing = ConcurrentHashMap.newKeySet();
    private final Map<String,Integer> peaks = new TreeMap<>();
    private final AtomicReference<String> failure = new AtomicReference<>();
    private final Set<String> critical = Set.of("single_entry_failed", "single_protection_failed",
            "event_listener_failure", "timing_unpersisted", "telemetry_failure", "unexpected_risk_failure",
            "market_repair_failed", "single_timer_overflow", "single_entry_overflow", "single_protection_overflow",
            "single_maker_unreadable", "timing_storage_unavailable");
    private volatile int entryWorkers;
    private volatile int protectionWorkers;

    ExecutionSoakMetrics(ExecutionPulse pulse, TimingStore store) {
        super(pulse, ExecutionSoakScenario.DEMO, store);
        for (String key : List.of("duplicate_order","duplicate_entry","duplicate_maker","duplicate_algo",
                "stale_submit","wrong_owner","wrong_venue","risk_bypass","veto_bypass","account_change_bypass",
                "journal_missing","unreleased_budget","concurrent_owner","stale_evaluation"))
            totals.put(key, new LongAdder());
    }

    @Override public ExecutionPulse.Window begin(ExecutionPulse.Trigger event, String owner, Long agent,
                                                  String symbol, boolean protection) {
        var span = super.begin(event, owner, agent, symbol, protection);
        observations.put(span, new Observation(event, owner));
        return () -> {
            try { span.close(); }
            finally { observations.remove(span); }
        };
    }

    void enter(String owner) {
        require(owner.equals(owner()), "wrong_owner");
        require(executing.add(owner), "concurrent_owner");
    }
    void leave(String owner) { require(executing.remove(owner), "unmatched_owner"); }
    private Observation current() {
        Object span = activeSpan.get();
        return span == null ? null : observations.get(span);
    }
    private ExecutionPulse.Trigger trigger() { return current() == null ? null : current().trigger(); }
    String owner() {
        var span = current();
        return span != null ? span.owner() : com.example.quant.latency.ParallelApiWindow.parentOwner();
    }
    boolean freshTrigger() {
        var t = trigger();
        if (t == null || t.exchangeAt() == null || t.receivedAt() == null) return false;
        Instant now = Instant.now();
        Instant oldest = now.minusSeconds(5);
        return !t.exchangeAt().isBefore(oldest) && !t.receivedAt().isBefore(oldest)
                && !t.exchangeAt().isAfter(now) && !t.receivedAt().isAfter(now)
                && System.nanoTime() - t.receivedNanos() <= TimeUnit.SECONDS.toNanos(5);
    }
    void phaseFromTrigger(String phase) {
        var t = trigger();
        if (t == null) return;
        long elapsed = System.nanoTime() - t.receivedNanos();
        record(phase,elapsed);
        if ("evaluation".equals(phase)) {
            record("evaluation_fixture" + owner().substring(owner().lastIndexOf('-') + 1),elapsed);
            record(t.event() == null ? "evaluation_timer" : "evaluation_market",elapsed);
        }
    }
    void since(String phase, long start) { record(phase, System.nanoTime()-start); }

    @Override public void count(String name) {
        super.count(name);
        increment(name);
        if ("single_entry_obsolete".equals(name) && trigger() != null && !freshTrigger())
            increment("expired_blocked");
    }
    void increment(String name) {
        totals.computeIfAbsent(name, k -> new LongAdder()).increment();
        if (critical.contains(name)) failure.compareAndSet(null, name);
    }
    long total(String name) { var v = totals.get(name); return v == null ? 0 : v.sum(); }
    Map<String,Long> counts() {
        var result = new TreeMap<String,Long>();
        totals.forEach((k,v) -> result.put(k, v.sum()));
        return result;
    }
    void require(boolean pass, String issue) {
        if (!pass) {
            increment(issue);
            failure.compareAndSet(null, issue);
            throw new IllegalStateException("SOAK_CHECK_" + issue);
        }
    }
    void healthy() {
        if (failure.get() != null) throw new IllegalStateException("SOAK_ASYNC_" + failure.get());
    }

    @Override public void measure(String name, long nanos) {
        super.measure(name, nanos);
        record(name,nanos);
    }
    // Fixture-level measurements must not contaminate the production rolling windows.
    synchronized void record(String name, long nanos) {
        phases.computeIfAbsent(name,k -> new ArrayList<>()).add(nanos);
    }
    @Override public synchronized void queue(String name, int active, int size, int capacity) {
        super.queue(name, active, size, capacity);
        current.put(name, new QueueDepth(name,active,size,capacity));
        peak(name + "_queued", size);
        peak(name + "_active", active);
        require(size >= 0 && size <= capacity && active >= 0, "invalid_queue");
    }
    private void peak(String name, int value) { peaks.merge(name, value, Math::max); }
    boolean idle() {
        return observations.isEmpty() && executing.isEmpty() && current.values().stream()
                .filter(q -> q.name().startsWith("single_") && !q.name().equals("single_timer"))
                .allMatch(q -> q.active() == 0 && q.size() == 0);
    }
    boolean drained() {
        return idle() && current.values().stream().noneMatch(q -> q.name().equals("single_timer") && q.size() != 0);
    }

    synchronized void sample(HikariDataSource pool,List<ThreadPoolExecutor> writers) {
        var bean = pool.getHikariPoolMXBean();
        peak("db_active", bean.getActiveConnections());
        peak("db_waiters", bean.getThreadsAwaitingConnection());
        peak("threads", ManagementFactory.getThreadMXBean().getThreadCount());
        for (int i=0; i<writers.size(); i++) peak("writer_" + i + "_queued",writers.get(i).getQueue().size());
    }

    private record Latency(int count, double p50, double p95, double p99, double max) {}
    private static double percentile(List<Long> times, int p) {
        return times.get((p*times.size()-1)/100) / 1e6;
    }
    synchronized Map<String,Object> interval() {
        var result = new TreeMap<String,Latency>();
        phases.forEach((key,list) -> {
            list.sort(null);
            result.put(key,new Latency(list.size(), percentile(list,50),percentile(list,95),
                    percentile(list,99),percentile(list,100)));
        });
        var range = Map.<String,Object>of("elapsedMs",result,"peaks",Map.copyOf(peaks),"queues",Map.copyOf(current));
        phases.clear();
        peaks.clear();
        return range;
    }

    Map<String,Object> resources(HikariDataSource pool) {
        var threads = ManagementFactory.getThreadMXBean();
        var memory = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
        var beans = ManagementFactory.getGarbageCollectorMXBeans();
        var names = Thread.getAllStackTraces().keySet().stream().map(Thread::getName).toList();
        entryWorkers = (int) names.stream().filter(name -> name.startsWith("single_entry-")).count();
        protectionWorkers = (int) names.stream().filter(name -> name.startsWith("single_protection-")).count();
        var db = pool.getHikariPoolMXBean();
        var result = new TreeMap<String,Object>();
        result.put("heapUsed", memory.getUsed());
        result.put("heapCommitted", memory.getCommitted());
        result.put("gcCount", beans.stream().mapToLong(b -> Math.max(0, b.getCollectionCount())).sum());
        result.put("gcMs", beans.stream().mapToLong(b -> Math.max(0, b.getCollectionTime())).sum());
        ManagementFactory.getMemoryPoolMXBeans().stream().filter(b -> b.getName().contains("Old")
                && b.getCollectionUsage() != null).forEach(b -> result.put("lastGcOldUsed", b.getCollectionUsage().getUsed()));
        if (ManagementFactory.getOperatingSystemMXBean() instanceof com.sun.management.OperatingSystemMXBean os)
            result.put("cpuNanos", os.getProcessCpuTime());
        result.put("threads", threads.getThreadCount());
        result.put("threadsStarted", threads.getTotalStartedThreadCount());
        result.put("entryWorkers", entryWorkers);
        result.put("protectionWorkers", protectionWorkers);
        long readers = names.stream().filter(name -> name.startsWith("quant-entry-algo-read")).count();
        result.put("algoReaders", readers);
        result.put("db",Map.of("total",db.getTotalConnections(),"active",db.getActiveConnections(),
                "idle",db.getIdleConnections(),"awaiting",db.getThreadsAwaitingConnection(),"max",pool.getMaximumPoolSize()));
        boolean deadlocked = threads.findDeadlockedThreads() != null;
        result.put("deadlocked", deadlocked);
        require(!deadlocked && entryWorkers == 4 && protectionWorkers == 3 && names.contains("single_protection-urgent") && readers <= 2, "worker_failure");
        return result;
    }
}
