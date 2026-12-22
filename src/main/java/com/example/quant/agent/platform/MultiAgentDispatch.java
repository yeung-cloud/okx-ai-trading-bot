package com.example.quant.agent.platform;

import com.example.quant.auth.AuthUserContext;
import com.example.quant.latency.ExecutionPulse;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.*;
import java.util.function.Supplier;

/** FIFO per owner preserves symbol allocation. The monitor only moves references, never runs a decision. */
final class MultiAgentDispatch implements AutoCloseable {
    private record Job<T>(CompletableFuture<T> result,Supplier<T> work,long queuedAt) {
        void run(String owner,ExecutionPulse pulse) {
            if (result.isCancelled()) return;
            if (pulse != null) pulse.measure("multi_queue_wait",System.nanoTime()-queuedAt);
            try { result.complete(AuthUserContext.callAs(owner,work)); }
            catch (RuntimeException | Error failure) { result.completeExceptionally(failure); }
        }
    }

    private final Map<String,ArrayDeque<Job<?>>> lanes = new HashMap<>();
    private final ThreadPoolExecutor pool;
    private final int capacity;
    private int outstanding;
    private int active;
    private volatile boolean closed;
    private volatile ExecutionPulse pulse;

    MultiAgentDispatch(int threads,int capacity) {
        this.capacity = capacity;
        pool = new ThreadPoolExecutor(threads,threads,30,TimeUnit.SECONDS,new ArrayBlockingQueue<>(capacity),r -> {
            var t = new Thread(r,"multi-agent-decision");
            t.setDaemon(true);
            return t;
        });
        pool.allowCoreThreadTimeOut(true);
    }

    void observe(ExecutionPulse target) { pulse=target; }
    boolean closed() { return closed; }

    synchronized <T> CompletableFuture<T> submit(String owner,Supplier<T> work) {
        if (owner == null || owner.isBlank()) throw new IllegalArgumentException("MISSING_OWNER");
        if (closed || outstanding>=capacity) {
            if (pulse!=null) pulse.count("multi_agent_overflow");
            throw new RejectedExecutionException("MULTI_AGENT_UNAVAILABLE");
        }
        Job<T> job = new Job<>(new CompletableFuture<>(),work,System.nanoTime());
        var lane = lanes.get(owner);
        if (lane==null) {
            lane = new ArrayDeque<>();
            lanes.put(owner,lane);
            try { pool.execute(() -> drain(owner)); }
            catch (RejectedExecutionException unavailable) {
                lanes.remove(owner);
                if (pulse!=null) pulse.count("multi_agent_overflow");
                throw unavailable;
            }
        }
        lane.addLast(job);
        outstanding++;
        publish();
        return job.result();
    }

    private void drain(String owner) {
        Job<?> job;
        synchronized (this) {
            var lane = lanes.get(owner);
            if (closed || lane==null) return;
            job = lane.removeFirst();
            active++;
            publish();
        }
        try { job.run(owner,pulse); }
        finally {
            synchronized (this) {
                active--;
                outstanding--;
                var lane=lanes.get(owner);
                if (lane==null || lane.isEmpty()) lanes.remove(owner);
                // Each queued drain accounts for at least one outstanding job. Capacity is
                // therefore available until close(), which takes this same monitor.
                else if (!closed) pool.execute(() -> drain(owner));
                publish();
            }
        }
    }

    private void publish() {
        if (pulse!=null) pulse.queue("multi_agent",active,outstanding-active,capacity);
    }

    @Override public void close() {
        var abandoned = new ArrayDeque<Job<?>>();
        synchronized (this) {
            if (closed) return;
            closed=true;
            lanes.values().forEach(abandoned::addAll);
            lanes.clear();
            outstanding-=abandoned.size();
            publish();
        }
        for (var job:abandoned) job.result().completeExceptionally(new CancellationException("QUEUE_CLOSED"));
        // Already-submitted exchange operations must consume their ACK. The final guard rejects unsent entries.
        pool.shutdown();
    }
}
