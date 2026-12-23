package com.example.quant.latency;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Thread-confined measurements only. Never use a diagnostic span as an authorization.
 * Durations are monotonic even if the wall clock is corrected during a submission.
 */
public final class ExecutionSpan implements ExecutionPulse.Window {
    private static final ThreadLocal<ExecutionSpan> ACTIVE = new ThreadLocal<>();
    private final ExecutionSpan parent;
    private final ExecutionTelemetry collector;
    private final String owner;
    private final Long agent;
    private final boolean protection;
    private final String cause;
    private String symbol;
    private String source;
    private String signalId = UUID.randomUUID().toString();
    private String decision;
    private String outcome = "OBSERVED";
    private String reason;
    private final long started = System.nanoTime();
    private final long received;
    private long detected = started;
    private long sent;
    private long submitting;
    private ExecutionTelemetry.ClockEstimate clock;
    private long risk;
    private long externalAtRisk;
    private Double expectedBps;
    private final Map<String,Instant> times = new LinkedHashMap<>();
    private final Map<String,Long> durations = new LinkedHashMap<>();

    ExecutionSpan(ExecutionTelemetry collector, String owner, Long agent, String symbol,
                  boolean protection, ExecutionPulse.Trigger trigger) {
        this.collector = collector;
        this.owner = owner;
        this.agent = agent;
        this.symbol = symbol;
        this.protection = protection;
        this.source = collector.venue();
        this.cause = trigger == null ? "TIMER" : trigger.cause();
        this.received = trigger == null ? started : trigger.receivedNanos();
        if (trigger != null) {
            // Timer timestamps and bucket/receipt timestamps keep their original scheduling semantics.
            // Neither proves an exchange transmission instant.
            if (!"TIMER".equals(cause) && !"CANDLE".equals(cause) && trigger.exchangeAt() != null)
                times.put("exchangeEventAt",trigger.exchangeAt());
            if (trigger.receivedAt() != null) times.put("localReceivedAt",trigger.receivedAt());
            add("scheduling", started-received);
        }
        this.parent = ACTIVE.get();
        ACTIVE.set(this);
    }

    /** Works for scheduled, agent and manual paths, without replacing an enclosing event's start. */
    public static ExecutionPulse.Window enter(ExecutionPulse bus, String owner, Long agent, String symbol, String cause) {
        return enter(bus,owner,agent,symbol,cause,System.nanoTime());
    }

    public static ExecutionPulse.Window enter(ExecutionPulse bus, String owner, Long agent, String symbol,
                                              String cause,long receivedNanos) {
        if (bus == null || owner == null || owner.isBlank() || ACTIVE.get() != null) return () -> {};
        return bus.begin(new ExecutionPulse.Trigger(owner,symbol,cause,null,null,null,receivedNanos),
                owner,agent,symbol,false);
    }

    /** Hand off one root measurement to the confirmation worker, without carrying credentials or permissions. */
    public static Runnable suspend() {
        var pending = ACTIVE.get();
        if (pending == null) return () -> {};
        if (pending.parent != null) throw new IllegalStateException("NESTED_SPAN_HANDOFF");
        ACTIVE.remove();
        var claimed = new java.util.concurrent.atomic.AtomicBoolean();
        return () -> {
            if (ACTIVE.get()!=null || !claimed.compareAndSet(false,true))
                throw new IllegalStateException("INVALID_SPAN_HANDOFF");
            ACTIVE.set(pending);
        };
    }

    public static void signal(String id, String symbol, Instant observed, Instant expires, Double cost) {
        var span = ACTIVE.get();
        if (span == null) return;
        if (span.decision != null && id != null && !span.decision.equals(id)) span.nextCandidate();
        if (id != null) span.decision = id;
        if (symbol != null) span.symbol = symbol;
        if (cost != null && Double.isFinite(cost)) span.expectedBps = cost;
        if (!span.times.containsKey("signalDetectedAt")) {
            span.detected = System.nanoTime();
            span.times.put("signalDetectedAt",observed == null ? Instant.now() : observed);
        }
        if (expires != null) span.times.put("signalExpiresAt",expires);
    }

    private void nextCandidate() {
        publish();
        times.keySet().removeIf(key -> !key.equals("localReceivedAt") && !key.equals("exchangeEventAt"));
        durations.clear();
        signalId = UUID.randomUUID().toString();
        reason = null;
        expectedBps = null;
        outcome = "OBSERVED";
        decision = null;
        sent = 0;
        submitting = 0;
        clock = null;
    }

    public static void link(String id) {
        var s = ACTIVE.get();
        if (s != null && id != null && !id.isBlank()) s.decision = id;
    }

    public static void paper() {
        var s = ACTIVE.get();
        if (s != null) s.source = "SIMULATED";
    }

    /** Keep the original scan-trigger clock distinct from evaluation of each selected candidate. */
    public static void roundStarted() {
        var s = ACTIVE.get();
        if (s == null) return;
        s.times.putIfAbsent("roundStartedAt", Instant.now());
        s.durations.putIfAbsent("trigger_evaluation",System.nanoTime()-s.received);
    }

    /** An intent may have been created by another process. Never invent its monotonic start. */
    public static void pendingIntent(String symbol, Instant created, Instant expires) {
        var s = ACTIVE.get();
        if (s == null) return;
        if (symbol != null) s.symbol = symbol;
        if (created != null) s.times.put("intentCreatedAt",created);
        if (expires != null) s.times.put("signalExpiresAt",expires);
    }

    public static void evaluated() {
        var s = ACTIVE.get();
        if (s == null || s.times.containsKey("signalEvaluatedAt")) return;
        s.times.put("signalEvaluatedAt", Instant.now());
        s.durations.putIfAbsent("trigger_evaluation",System.nanoTime()-s.received);
    }

    public static void decided() {
        var s = ACTIVE.get();
        if (s != null) s.times.putIfAbsent("decisionCompletedAt",Instant.now());
    }

    public static void riskStart() {
        var s = ACTIVE.get();
        if (s == null) return;
        s.risk = System.nanoTime();
        s.externalAtRisk = s.durations.getOrDefault("api",0L);
        s.times.put("riskStartedAt",Instant.now());
    }

    public static void riskEnd() {
        var s = ACTIVE.get();
        if (s == null || s.risk == 0) return;
        long elapsed = System.nanoTime() - s.risk;
        s.add("risk_total",elapsed);
        // Includes local queries and account checks. Excludes synchronous exchange round trips.
        s.add("risk_local",elapsed - (s.durations.getOrDefault("api",0L) - s.externalAtRisk));
        s.risk = 0;
        s.times.put("riskCompletedAt",Instant.now());
    }

    public static void committed(long nanos) {
        var s = ACTIVE.get();
        if (s == null) return;
        s.add("commit",nanos);
        s.times.put("journalCommittedAt",Instant.now());
    }

    static boolean paperFor(String owner) {
        var span = ACTIVE.get();
        return span != null && span.owner.equals(owner) && "SIMULATED".equals(span.source);
    }

    static String measuredOwner() {
        var span = ACTIVE.get();
        return span == null ? ParallelApiWindow.parentOwner() : span.owner;
    }

    public static void approved() {
        var span = ACTIVE.get();
        if (span != null) span.times.put("riskApprovedAt",Instant.now());
    }

    public static void submissionStart() {
        var s = ACTIVE.get();
        if (s != null) s.submitting = System.nanoTime();
    }

    /** Invoked only after the limiter and all final guards, immediately before HttpClient.send. */
    public static void submitted() { submitted(false); }

    public static void submitted(boolean rateRetry) {
        var s = ACTIVE.get();
        if (s == null) return;
        // A later protective leg must never overwrite an earlier opening timestamp.
        if (s.sent != 0) {
            if (!rateRetry || !"SUBMITTED".equals(s.outcome)) return;
            s.times.putIfAbsent("firstOrderAttemptAt", s.times.get("orderSubmittedAt"));
        }
        s.sent = System.nanoTime();
        Instant sentAt = Instant.now();
        if (s.submitting != 0) s.durations.put("submit",s.sent-s.submitting);
        s.clock = s.collector.clockAt(sentAt);
        s.times.put("orderSubmittedAt",sentAt);
        s.durations.put("trigger_submit",s.sent-s.received);
        if (s.times.containsKey("signalDetectedAt")) s.durations.put("signal_submit",s.sent-s.detected);
        s.outcome = "SUBMITTED";
    }

    public static void finish(String status, String code) {
        var s = ACTIVE.get();
        if (s == null || status == null || "ACK".equals(s.outcome)
                || "UNKNOWN".equals(s.outcome) && !"ACK".equals(status)) return;
        if ("ACK".equals(status) && s.sent != 0) {
            s.add("ack", System.nanoTime()-s.sent);
            s.times.put("exchangeAcknowledgedAt", Instant.now());
        }
        s.outcome = status;
        s.reason = code != null && code.matches("[A-Z_0-9]{1,100}") ? code : null;
    }

    public static void api(long start, long end) {
        if (ParallelApiWindow.record(start, end)) return;
        var s = ACTIVE.get();
        if (s != null) s.add("api", end - start);
    }

    public static void stage(String name,long nanos) {
        if ("api".equals(name)) {
            long end = System.nanoTime();
            api(end - nanos, end);
            return;
        }
        var s = ACTIVE.get();
        if (s != null) s.add(name,nanos);
    }

    public static <T> T measured(String name, Supplier<T> work) {
        long start = System.nanoTime();
        try { return work.get(); }
        finally { stage(name, System.nanoTime()-start); }
    }

    private void add(String name,long value) {
        if (value >= 0) durations.merge(name,value,Long::sum);
    }

    private void publish() {
        if (decision == null && !times.containsKey("signalDetectedAt") && !times.containsKey("intentCreatedAt")
                && "OBSERVED".equals(outcome)) {
            collector.sample(owner, source, durations);
            return;
        }
        var ms = new LinkedHashMap<String,Double>();
        durations.forEach((k,v) -> ms.put(k,v / 1_000_000.0));
        collector.completed(owner,new ExecutionTelemetry.Trace(signalId, decision == null ? signalId : decision,
                agent,symbol,collector.venue(),cause,outcome,reason,source,Map.copyOf(ms),Map.copyOf(times),
                expectedBps,null,clock==null ? null : clock.offset(),clock==null ? null : clock.uncertainty()));
    }

    @Override public void close() {
        if (ACTIVE.get() != this) return;
        if (parent == null) ACTIVE.remove(); else ACTIVE.set(parent);
        try {
            if (protection) add("protection",System.nanoTime()-started);
            publish();
        } catch (RuntimeException invalid) {
            collector.count("telemetry_failure");
        }
    }
}
