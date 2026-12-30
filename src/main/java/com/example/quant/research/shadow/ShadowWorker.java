package com.example.quant.research.shadow;

import com.example.quant.agent.journal.DecisionJournal.Event;
import com.example.quant.agent.journal.DecisionReview;
import com.example.quant.latency.ExecutionPulse;
import com.example.quant.replay.MarketCandle1mRepository;
import com.example.quant.research.ResearchCase;
import com.example.quant.research.shadow.ShadowAnalysis.*;
import com.example.quant.research.shadow.ShadowRepository.*;
import com.example.quant.research.shadow.flow.FlowSnapshot;
import com.example.quant.research.shadow.flow.ShadowFlowService;
import com.example.quant.research.shadow.math.ProbabilityEngine;
import com.fasterxml.jackson.databind.node.NullNode;
import jakarta.annotation.PreDestroy;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** One independent, bounded consumer. Committed decisions are the durable work list, never callbacks into execution. */
@Component
final class ShadowWorker implements AutoCloseable {
    private final ShadowRepository store;
    private final MarketCandle1mRepository candles;
    private final ShadowFlowService flow;
    private final ExecutionPulse pulse;
    private final Clock clock;
    private final boolean enabled;
    private volatile String status;
    private volatile Instant lastPass;
    private record Scope(String owner, String venue, String symbol) {}
    private record State(ProbabilityEngine model, Instant watermark) {}
    private final LinkedHashMap<Scope,State> models = new LinkedHashMap<>(32,0.75f,true);
    private final ThreadPoolExecutor pool = new ThreadPoolExecutor(1,1,30L,TimeUnit.SECONDS,
            new SynchronousQueue<>(),r -> {
                Thread t = new Thread(r,"shadow-analysis");
                t.setDaemon(true);
                t.setPriority(Thread.MIN_PRIORITY);
                return t;
            });
    private long cursor;
    private int rounds;
    private int failures;
    private boolean outstanding;

    @Autowired
    ShadowWorker(ShadowRepository store,MarketCandle1mRepository candles,ShadowFlowService flow,ExecutionPulse pulse,
                 @Value("${quant.research.enabled:true}") boolean research,
                 @Value("${quant.research.shadow-enabled:true}") boolean shadow) {
        this(store,candles,flow,pulse,research,shadow,Clock.systemUTC());
    }

    ShadowWorker(ShadowRepository store,MarketCandle1mRepository candles,ShadowFlowService flow,ExecutionPulse pulse,
                 boolean research, boolean shadow, Clock clock) {
        this.store = store;
        this.candles = candles;
        this.flow = flow;
        this.pulse = pulse;
        this.clock = clock;
        enabled = research && shadow && !"DISABLED".equals(store.venue());
        status = enabled ? "WARMING_UP" : "DISABLED";
    }

    String status() {
        Instant completed = lastPass;
        if (completed != null && "ACTIVE".equals(status)) {
            Instant now = clock.instant();
            if (now.isBefore(completed) || now.isAfter(completed.plusSeconds(5))) return "DEGRADED";
        }
        return status;
    }

    @Scheduled(fixedDelay=1000,initialDelay=3000)
    void schedule() {
        pulse.research(status());
        if (!enabled) return;
        pulse.queue("shadow",pool.getActiveCount(),0,1);
        try { pool.execute(this::drain); }
        catch (RejectedExecutionException busy) { pulse.count("shadow_deferred"); }
    }

    synchronized void drain() {
        if (!enabled) return;
        pulse.queue("shadow",1,0,1);
        long errors = store.errors();
        failures = 0;
        Instant now = clock.instant();
        try {
            for (var work:store.pending(0,now,true)) process(work);
            if (++rounds%60==0) cursor=0;
            var pending = store.pending(cursor,now,false);
            for (var work:pending) {
                process(work);
                cursor = Math.max(cursor,work.event().id());
            }
            var due = store.due(now);
            for (var stored:due) {
                if (Thread.currentThread().isInterrupted()) break;
                try { settle(stored,now); }
                catch (RuntimeException unavailable) { failed(); }
            }
            // Measure durable work, not a synthetic empty executor queue. A zero capacity here
            // means database-backed. Avoid re-counting the entire history on every idle tick.
            boolean full = pending.size() == 32 || due.size() == 48;
            if (rounds % 30 == 1 || full != outstanding || outstanding && !full || failures > 0) {
                int size = store.backlog(now);
                pulse.queue("shadow_backlog",0,size,0);
                outstanding = size > 0;
            }
        } catch (RuntimeException unavailable) { failed(); }
        if (store.errors()!=errors) {
            pulse.count("shadow_invalid_row");
            failures++;
        }
        lastPass = clock.instant();
        status = failures>0 ? "DEGRADED" : "ACTIVE";
        pulse.research(status);
        pulse.queue("shadow",0,0,1);
    }

    private void failed() {
        failures++;
        pulse.count("shadow_retry");
    }

    private void process(Candidate work) {
        if (Thread.currentThread().isInterrupted()) return;
        try {
            Event event = work.event();
            if (work.owner().isBlank() || !ResearchCase.eligible(event)
                    || DecisionReview.reference(event)==null || DecisionReview.reference(event).signum()<=0) {
                store.record(work,null,null,clock.instant());
                if (work.owner().isBlank()) pulse.count("shadow_invalid");
                else pulse.countFor(work.owner(),"shadow_invalid");
                return;
            }
            Instant at = event.observationTime();
            FlowSnapshot snapshot = flow.snapshot(event.symbol(),at);
            if (snapshot==null || !store.venue().equals(snapshot.venue()))
                snapshot = FlowSnapshot.unavailable(event.symbol(),at,store.venue(),"MISSING");
            var in = new Input(event.id(),event.decisionId(),event.symbol(),event.stage(),event.direction(),
                    event.facts().at("/signal/regime").asText("UNKNOWN"), at,DecisionReview.reference(event).doubleValue(),
                    snapshot);
            ProbabilityEngine model;
            long refresh = System.nanoTime();
            try { model = ready(new Scope(work.owner(),store.venue(),event.symbol()),at); }
            finally { pulse.measureFor(work.owner(),"shadow_training",System.nanoTime()-refresh); }
            long started = System.nanoTime();
            var computed = ShadowAnalysis.predict(model,in,clock.instant());
            var prediction = new Prediction(computed.forecast(),computed.edge(),clock.instant());
            pulse.measureFor(work.owner(),"shadow_compute",System.nanoTime()-started);
            long writing = System.nanoTime();
            try { store.record(work,in,prediction,prediction.generatedAt()); }
            finally { pulse.measureFor(work.owner(),"shadow_record",System.nanoTime()-writing); }
        } catch (RuntimeException unavailable) { failed(); }
    }

    private ProbabilityEngine ready(Scope scope,Instant at) {
        State state = models.get(scope);
        if (state!=null && state.watermark().isAfter(at)) state=null;
        ProbabilityEngine model = state==null ? ShadowAnalysis.model() : state.model();
        Instant after = state==null ? null : state.watermark();
        if (at.equals(after)) return model;
        var training = store.training(scope.owner(),scope.symbol(),after,at);
        for (var entry:training) {
            if (!ShadowAnalysis.observe(model,entry.input(),entry.label())) pulse.countFor(scope.owner(),"shadow_label_out_of_order");
        }
        // Cold retrospective queries must not invalidate the online cursor.
        State existing = models.get(scope);
        if (existing==null || existing.watermark().isBefore(at)) {
            models.put(scope,new State(model,at));
            if (models.size()>128) models.remove(models.keySet().iterator().next());
        }
        return model;
    }

    private void settle(Stored stored,Instant now) {
        Input in = stored.input();
        var event = new Event(in.eventId(),in.decisionId(),null,null,in.symbol(),in.programSide(),in.stage(),
                null,stored.reference(),stored.rule(),in.asOf(),NullNode.instance);
        Instant start = in.asOf().truncatedTo(ChronoUnit.MINUTES);
        Instant end = start.plusSeconds(59*60);
        var bars = candles.findBySymbolAndOpenTimeBetweenOrderByOpenTimeAsc(in.symbol(),start,end.isAfter(now)?now:end);
        var labels = new ArrayList<>(stored.labels());
        Instant due = null;
        for (int minutes:List.of(15,30,60)) {
            if (labels.stream().anyMatch(label -> label.minutes()==minutes)) continue;
            var maturity = in.asOf().plusSeconds(minutes*60L);
            if (maturity.isAfter(now)) { due = maturity; break; }
            var directional = DecisionReview.horizon(event,bars,now,minutes);
            Double move = directional==null ? null : directional.doubleValue()*("SHORT".equals(in.programSide())?-100:100);
            labels.add(new Label(minutes,move==null ? "MISSING" : "AVAILABLE",maturity,move));
        }
        if (labels.size()!=stored.labels().size() && !store.complete(stored,labels,due,clock.instant()))
            pulse.countFor(stored.owner(),"shadow_concurrent_writer");
    }

    @PreDestroy @Override public void close() { pool.shutdownNow(); }
}
