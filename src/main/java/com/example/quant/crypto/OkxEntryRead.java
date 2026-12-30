package com.example.quant.crypto;

import java.net.http.HttpRequest;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * Restrict only pre-submit reads to the original signal clock. Re-evaluate at permission, retry and
 * transport boundaries. This context carries no authorization and cannot extend a network timeout.
 */
public final class OkxEntryRead {
    private static final ThreadLocal<LongSupplier> WINDOW = new ThreadLocal<>();

    private OkxEntryRead() {}

    public static LongSupplier capture() {
        return WINDOW.get();
    }

    public static <T> T propagate(LongSupplier captured, Supplier<T> work) {
        return captured == null ? work.get() : within(captured, work);
    }

    public static <T> T within(LongSupplier remaining, Supplier<T> work) {
        var outer = WINDOW.get();
        WINDOW.set(outer == null ? remaining : () -> Math.min(outer.getAsLong(),remaining.getAsLong()));
        try {
            nanos();
            return work.get();
        } finally {
            if (outer == null) WINDOW.remove(); else WINDOW.set(outer);
        }
    }

    static boolean limited(String path, String method) {
        // Server time is a separate, shared single-flight read. Never expire it for another caller.
        return "GET".equalsIgnoreCase(method) && !"/api/v5/public/time".equals(path) && WINDOW.get() != null;
    }

    static long nanos() {
        var value = WINDOW.get();
        // The original clock throws after expiry. A floor avoids busy-spinning at an inclusive boundary.
        return value == null ? Long.MAX_VALUE : Math.max(TimeUnit.MILLISECONDS.toNanos(1),value.getAsLong());
    }

    static HttpRequest restrict(HttpRequest request) {
        if (!limited(request.uri().getPath(), request.method())) return request;
        Duration cap = Duration.ofNanos(nanos());
        if (request.timeout().filter(t -> t.compareTo(cap) <= 0).isPresent()) return request;
        return HttpRequest.newBuilder(request, (key, value) -> true).timeout(cap).build();
    }
}
