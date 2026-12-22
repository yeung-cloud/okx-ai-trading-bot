package com.example.quant.latency;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.Supplier;

/**
 * Collect just the union of transport intervals for a bounded, joined batch. A caller-runs task
 * contributes exactly once. Neither the parent's trading context nor its span is sent to a worker.
 */
public final class ParallelApiWindow implements AutoCloseable {
    private static final ThreadLocal<ParallelApiWindow> ACTIVE = new ThreadLocal<>();
    private record Request(long start, long end) {}
    private final List<Request> requests = new ArrayList<>();
    private final String parent = ExecutionSpan.measuredOwner();

    /** Diagnostic attribution only. No credential, trading authority or mutable span crosses threads. */
    public static String parentOwner() {
        var active = ACTIVE.get();
        return active == null ? null : active.parent;
    }

    public Runnable wrap(Runnable action) {
        return () -> capture(() -> { action.run(); return null; });
    }

    public <T> T capture(Supplier<T> read) {
        var previous = ACTIVE.get();
        ACTIVE.set(this);
        try { return read.get(); }
        finally {
            if (previous == null) ACTIVE.remove();
            else ACTIVE.set(previous);
        }
    }

    static boolean record(long start, long end) {
        var window = ACTIVE.get();
        if (window == null) return false;
        if (end - start >= 0) {
            synchronized (window) { window.requests.add(new Request(start, end)); }
        }
        return true;
    }

    @Override public synchronized void close() {
        if (requests.isEmpty()) return;
        requests.sort(Comparator.comparingLong(Request::start));
        long elapsed = 0;
        long end = requests.get(0).start();
        for (Request r : requests) {
            if (r.end() <= end) continue;
            elapsed += r.end() - Math.max(r.start(), end);
            end = r.end();
        }
        ExecutionSpan.stage("api", elapsed);
    }
}
