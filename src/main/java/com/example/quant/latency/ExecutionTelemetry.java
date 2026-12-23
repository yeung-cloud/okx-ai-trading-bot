package com.example.quant.latency;

import com.example.quant.config.TradingProperties;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.LongAdder;
import org.springframework.stereotype.Component;

/** One terminal per process. Diagnostic queues, samples and persisted timelines have separate limits. */
@Component
public class ExecutionTelemetry implements ExecutionPulse.Observer, AutoCloseable {
    public record Trace(String signalId, String decisionId, Long agentId, String symbol, String venue, String cause,
                        String status, String reason, String source, Map<String,Double> stages,
                        Map<String,Instant> timestamps, Double expectedBps, Double actualBps,
                        Long clockOffsetMs, Long clockUncertaintyMs) {}
    public record Phase(int count, double p50, double p90, double p95, double p99, double max, double mean,
                        long timeouts, int[] distribution) {}
    public record QueueDepth(String name,int active,int size,int capacity) {}
    public record Slippage(int pairs,Double expectedBps,Double actualBps,Double gapBps) {}
    public record Simulation(Map<String,Phase> phases,Map<String,Long> counters) {}
    public record Dashboard(String venue,Instant asOf,String source,int windowSize,String engine,String market,
                            String protection,String research,Instant marketAt,Double marketDelayMs,Long clockOffsetMs,
                            Long clockUncertaintyMs,int blockedMarkets,Map<String,Phase> phases,Map<String,Long> counters,
                            List<QueueDepth> queues,Slippage slippage,List<Trace> traces,Simulation simulation) {}

    private static final int SAMPLES = 1024;
    private static final int[] CEILINGS = {1,5,10,20,50,100,250,500,1000};
    static final class Window {
        private final long[] values;
        private int next;
        private int size;
        private final LongAdder timeouts = new LongAdder();
        Window(int limit) { values = new long[limit]; }
        synchronized void add(long nanos) {
            values[next] = nanos;
            next = (next+1)%values.length;
            size = Math.min(size+1,values.length);
        }
        private synchronized long[] copy() { return Arrays.copyOf(values,size); }
        Phase report() {
            long[] v = copy();
            if (v.length == 0) return null;
            Arrays.sort(v);
            double sum = 0;
            int[] bins = new int[CEILINGS.length+1];
            int i = 0;
            for (long t : v) {
                while (i<CEILINGS.length && t>CEILINGS[i]*1_000_000L) i++;
                bins[i]++;
                sum += t/1_000_000.0;
            }
            return new Phase(v.length,p(v,50),p(v,90),p(v,95),p(v,99),p(v,100),sum/v.length,timeouts.sum(),bins);
        }
        private double p(long[] values,int pct) { return values[(values.length*pct-1)/100]/1_000_000.0; }
    }

    private static final class Samples {
        final Map<String,Window> phases = new ConcurrentHashMap<>();
        final Map<String,LongAdder> counts = new ConcurrentHashMap<>();
        volatile boolean measured;
        void mark(String phase,long nanos) {
            if (nanos>=0) phases.computeIfAbsent(phase,k->new Window(SAMPLES)).add(nanos);
        }
        void count(String name) { counts.computeIfAbsent(name,k->new LongAdder()).increment(); }
        void collect(Map<String,Phase> timing, Map<String,Long> totals) {
            phases.forEach((key,value) -> {
                Phase result = value.report();
                if (result != null) timing.put(key,result);
            });
            counts.forEach((k,v)->totals.merge(k,v.sum(),Long::sum));
        }
    }

    /** Independent windows, one bounded per-owner eviction policy and one ordered trace list. */
    private static final class History {
        final Samples services = new Samples();
        final Samples exchange = new Samples();
        final Samples paper = new Samples();
        final Deque<Trace> recent = new ArrayDeque<>();

        Samples execution(String source) {
            Samples s = "SIMULATED".equals(source) ? paper : exchange;
            if (!s.measured) s.measured = true;
            return s;
        }
    }

    private final String venue;
    private final TimingStore store;
    private final ExecutionPulse pulse;
    private final Samples shared = new Samples();
    private final Map<String,History> users = new LinkedHashMap<>(64,0.75f,true);
    private final Map<String,QueueDepth> depths = new ConcurrentHashMap<>();
    record ClockEstimate(long offset, long uncertainty, Instant at) {}
    private volatile ClockEstimate estimate;
    private record Observation(Instant at, Double delay, ClockEstimate clock) {}
    private volatile Observation latest = new Observation(null, null, null);
    private volatile String research = "UNKNOWN";
    private final ThreadPoolExecutor writer = new ThreadPoolExecutor(1,1,30L,TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(1024),r -> {
                var t = new Thread(r,"execution-timing-writer");
                t.setDaemon(true);
                t.setPriority(Thread.MIN_PRIORITY);
                return t;
            });

    public ExecutionTelemetry(ExecutionPulse pulse, TradingProperties properties, TimingStore store) {
        this.venue = properties.mode().name();
        this.pulse = pulse;
        this.store = store;
        writer.allowCoreThreadTimeOut(true);
        pulse.observe(this);
    }
    String venue() { return venue; }

    private synchronized History history(String owner) {
        History values = users.computeIfAbsent(owner,k->new History());
        if (users.size()>256) users.remove(users.keySet().iterator().next());
        return values;
    }

    @Override public ExecutionPulse.Window begin(ExecutionPulse.Trigger event, String owner, Long agent,
                                                  String symbol, boolean protection) {
        if (owner == null || owner.isBlank()) return () -> {};
        return new ExecutionSpan(this,owner,agent,symbol,protection,event);
    }

    private Samples user(String owner) {
        if (owner == null || owner.isBlank()) return shared;
        History h = history(owner);
        if (!owner.equals(ExecutionSpan.measuredOwner())) return h.services;
        return ExecutionSpan.paperFor(owner) ? h.paper : h.exchange;
    }

    void sample(String owner,String source,Map<String,Long> times) {
        times.forEach(history(owner).execution(source)::mark);
    }

    @Override public void measure(String phase,long nanos) {
        String active = ExecutionSpan.measuredOwner();
        if (ExecutionSpan.paperFor(active)) {
            history(active).paper.mark(phase,nanos);
        } else if ("api_request".equals(phase)) {
            var owner = com.example.quant.auth.AuthUserContext.currentUsername().orElse(null);
            if (owner != null) user(owner).mark(phase, nanos);
            else shared.mark("public_api_request", nanos);
        } else shared.mark(phase,nanos);
    }
    @Override public void measureFor(String owner,String phase,long elapsedNanos) {
        user(owner).mark(phase,elapsedNanos);
    }
    @Override public void count(String code) {
        String owner = ExecutionSpan.measuredOwner();
        if (owner == null) owner = com.example.quant.auth.AuthUserContext.currentUsername().orElse(null);
        countFor(owner, code);
    }
    @Override public void countFor(String owner, String code) {
        Samples samples = user(owner);
        if (code.endsWith("_timeout")) {
            String phase = code.substring(0,code.length()-8);
            samples.phases.computeIfAbsent(phase,k->new Window(SAMPLES)).timeouts.increment();
            samples.count("timeout");
        }
        if (code.endsWith("_overflow") || code.endsWith("_overload")) samples.count("overload");
        if (code.endsWith("_duplicate_wakeup")) samples.count("duplicate_events");
        samples.count(code);
    }
    public void timeout(String phase) { count(phase + "_timeout"); }
    public void research(String status) { research = status; }
    @Override public void queue(String name,int active,int size,int capacity) {
        depths.put(name,new QueueDepth(name,active,size,capacity));
    }
    @Override public void clock(long offset,long uncertainty,Instant at) {
        estimate = at != null && uncertainty >= 0 ? new ClockEstimate(offset,uncertainty,at) : null;
    }
    ClockEstimate clockAt(Instant now) {
        var clock = estimate;
        return clock != null && !clock.at().isAfter(now) && !clock.at().isBefore(now.minusSeconds(60)) ? clock : null;
    }
    @Override public void marketTime(Instant exchange,Instant received) {
        if (received == null) return;
        var clock = clockAt(received);
        Double delay = null;
        if (clock != null && exchange != null) {
            try {
                long nanos = Duration.between(exchange, received.plusMillis(clock.offset())).toNanos();
                if (nanos > TimeUnit.MILLISECONDS.toNanos(clock.uncertainty())) {
                    delay = nanos / 1_000_000.0;
                    measure("market_transport",nanos);
                }
            } catch (ArithmeticException | java.time.DateTimeException ignored) {
                shared.count("invalid_market_time");
            }
        }
        // Only the atomic update is synchronized. Percentiles and remote reads never run under this lock.
        synchronized (this) {
            if (latest.at() == null || !received.isBefore(latest.at())) latest = new Observation(received, delay, clock);
        }
    }

    // Keep operational failures, strategy decisions and actual risk checks separate.
    // The original reason is retained on the trace for both the journal and the UI.
    private static String rejection(Trace trace, String reason) {
        if (reason.startsWith("JOURNAL_") || reason.startsWith("AGENT_")
                || reason.equals("SKIP_DIRECTION_AUDIT_UNAVAILABLE") || reason.equals("ENTRY_ACCOUNT_CHANGED")
                || reason.equals("ENTRY_AUTHORIZATION_CHANGED") || reason.equals("ENTRY_OWNER_CHANGED")
                || reason.equals("ENTRY_COOLDOWN") || reason.equals("ENTRY_NOT_READY")
                || reason.equals("TRADING_MODE_DISABLED") || reason.equals("ENTRY_OWNER_MISSING")
                || reason.equals("DISPATCH_STOPPED") || reason.equals("CONFIRMATION_OVERFLOW"))
            return "execution_blocked";
        if (reason.equals("SKIP_ENTRY_RISK") || reason.equals("SKIP_EXIT_PLAN")
                || reason.startsWith("SKIP_RISK_") || reason.startsWith("PAUSED_")) return "risk_rejected";
        if (reason.startsWith("SKIP_")) return "strategy_skipped";
        if (reason.startsWith("ENTRY_") || reason.startsWith("RISK_")
                || (trace.timestamps().containsKey("riskStartedAt") && !trace.timestamps().containsKey("riskApprovedAt")))
            return "risk_rejected";
        return "execution_blocked";
    }

    void completed(String owner,Trace trace) {
        var current = history(owner);
        var sample = current.execution(trace.source());
        trace.stages().forEach((k,v)->sample.mark(k,Math.round(v*1_000_000)));
        String reason = Objects.toString(trace.reason(),"");
        if ("UNKNOWN".equals(trace.status())) sample.count("unknown_order");
        boolean expired = reason.contains("SIGNAL_STALE") || reason.contains("SIGNAL_EXPIRED")
                || reason.equals("ENTRY_ORDER_EXPIRED");
        if ("SCREENED".equals(trace.status())) sample.count("single_market_screen");
        else if ("EXCHANGE_REJECTED".equals(trace.status())) sample.count("exchange_rejected");
        else if (reason.equals("EVENT_EXPIRED")) sample.count("event_expired");
        else if (expired) sample.count("expired");
        else if (reason.equals("ENTRY_SIGNAL_DRIFT")) sample.count("signal_drift");
        else if (reason.contains("STALE") || reason.contains("MARKET_UNTRUSTED")) sample.count("stale");
        else if ("REJECTED".equals(trace.status())) sample.count(rejection(trace,reason));
        if (reason.contains("DUPLICATE") || reason.contains("DUPLICATED")) sample.count("duplicate_signals");
        // Only count a known delay loss after the original strategy and hard checks have passed.
        if (expired && trace.timestamps().containsKey("riskApprovedAt") && trace.timestamps().containsKey("riskCompletedAt")
                && trace.timestamps().containsKey("journalCommittedAt") && !trace.timestamps().containsKey("orderSubmittedAt"))
            sample.count("missed");
        synchronized (current.recent) {
            current.recent.addFirst(trace);
            if (current.recent.size()>100) current.recent.removeLast();
        }
        try { writer.execute(()->persist(owner,trace)); }
        catch (RejectedExecutionException full) { count("timing_unpersisted"); }
    }
    private void persist(String owner, Trace trace) {
        for (int attempt=0;attempt<3;attempt++) {
            try { store.save(owner,trace); return; }
            catch (RuntimeException failure) {
                count("timing_retry");
                if (attempt<2) java.util.concurrent.locks.LockSupport.parkNanos(25_000_000L << attempt);
            }
        }
        count("timing_unpersisted");
    }

    public Dashboard snapshot(String owner,String decision) {
        if (owner == null || owner.isBlank()) throw new IllegalArgumentException("TIMING_OWNER");
        Instant now = Instant.now();
        var current = history(owner);
        var traces = new LinkedHashMap<String,Trace>();
        synchronized (current.recent) {
            for (Trace t : current.recent) if (decision == null || decision.equals(t.decisionId())) traces.put(t.signalId(),t);
        }
        try { for (var t : store.recent(owner,decision)) traces.putIfAbsent(t.signalId(), t); }
        catch (RuntimeException incomplete) { count("timing_storage_unavailable"); }
        var list = traces.values().stream().limit(100).toList();
        var phases = new TreeMap<String,Phase>();
        var counts = new TreeMap<String,Long>();
        shared.collect(phases,counts);
        current.services.collect(phases,counts);
        counts.merge("telemetry_failure", pulse.diagnosticFailures(), Long::sum);
        // System-wide feed and queue observations describe the terminal. Never blend a PAPER
        // execution's durations, rejection counts or fill evidence into exchange decisions.
        boolean paperOnly = current.paper.measured && !current.exchange.measured
                && list.stream().noneMatch(t -> venue.equals(t.source()));
        var main = paperOnly ? current.paper : current.exchange;
        main.collect(phases,counts);
        defaultCounts(counts);
        Simulation simulation = null;
        if (!paperOnly && current.paper.measured) {
            var local = new TreeMap<String,Phase>();
            var totals = new TreeMap<String,Long>();
            current.paper.collect(local,totals);
            defaultCounts(totals);
            simulation = new Simulation(Map.copyOf(local),Map.copyOf(totals));
        }
        pulse.sampleQueues();
        queue("timing",writer.getActiveCount(),writer.getQueue().size(),1024);
        var clock = clockAt(now);
        int blocked = pulse.unavailable().size();
        var observation = latest;
        var last = observation.at();
        String market = blocked>0 ? "DEGRADED" : last==null ? "UNKNOWN"
                : last.isBefore(now.minusSeconds(5)) ? "STALE" : "HEALTHY";
        return new Dashboard(venue,now,paperOnly ? "SIMULATED" : venue,SAMPLES,"UNKNOWN",market,
                "UNKNOWN",research,last,
                clock == null || clock != observation.clock() || !"HEALTHY".equals(market) ? null : observation.delay(),
                clock == null ? null : clock.offset(), clock == null ? null : clock.uncertainty(), blocked,
                Map.copyOf(phases),Map.copyOf(counts),depths.values().stream()
                        .sorted(Comparator.comparing(QueueDepth::name)).toList(),new Slippage(0,null,null,null),list,simulation);
    }

    private static void defaultCounts(Map<String,Long> counts) {
        for (String counter:List.of("expired","event_expired","missed","duplicate_signals","risk_rejected",
                "stale","timeout","overload","unknown_order")) counts.putIfAbsent(counter,0L);
    }

    private static boolean venueObservation(Dashboard view,Trace trace) {
        return view.venue().equals(view.source()) && view.venue().equals(trace.venue())
                && view.venue().equals(trace.source());
    }

    public Dashboard report(Dashboard base, String engine, String protection, List<Trace> enriched) {
        return report(base,engine,protection,enriched,OptionalLong.empty());
    }

    public Dashboard report(Dashboard base, String engine, String protection, List<Trace> enriched,
                            OptionalLong duplicateOrders) {
        var counts = new TreeMap<>(base.counters());
        if (base.venue().equals(base.source())) duplicateOrders.ifPresent(count -> counts.put("duplicate_orders", count));
        var phases = new TreeMap<>(base.phases());
        for (String name : List.of("first_fill","final_fill")) {
            Window fill = new Window(SAMPLES);
            for (Trace trace : enriched) {
                if (!venueObservation(base,trace)) continue;
                Double elapsed = trace.stages().get(name);
                if (elapsed != null) fill.add(Math.round(elapsed * 1_000_000));
            }
            Phase samples = fill.report();
            if (samples != null) phases.put(name,samples);
        }
        int pairs = 0;
        double expected = 0, actual = 0;
        Set<String> counted = new HashSet<>();
        for (var t : enriched) {
            if (!venueObservation(base,t) || t.actualBps() == null || t.expectedBps() == null || !counted.add(t.decisionId())) continue;
            pairs++;
            expected += t.expectedBps();
            actual += t.actualBps();
        }
        Slippage difference = pairs == 0 ? new Slippage(0,null,null,null)
                : new Slippage(pairs,expected/pairs,actual/pairs,(actual-expected)/pairs);
        return new Dashboard(base.venue(),base.asOf(),base.source(),base.windowSize(),engine,base.market(),
                protection,base.research(),base.marketAt(),base.marketDelayMs(),base.clockOffsetMs(),
                base.clockUncertaintyMs(),base.blockedMarkets(),Map.copyOf(phases),Map.copyOf(counts),base.queues(),
                difference,List.copyOf(enriched),base.simulation());
    }

    @PreDestroy @Override public void close() { writer.shutdown(); }
}
