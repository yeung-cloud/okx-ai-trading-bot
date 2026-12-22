package com.example.quant.crypto;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** Real rate limiter, inert suppliers. No HTTP/OKX client exists in this test. */
public final class OkxPermitProfile {
    private OkxPermitProfile() {}
    public static void main(String[] args) throws Exception {
        for (int i=0; i<3; i++) run();
    }

    record Result(double closeMs,int firstWindow,int ordinaryBeforeClose) {}

    static Result run() throws Exception {
        int count = OkxRestResilience.EndpointGroup.TRADE.limitForPeriod();
        var launched = new CountDownLatch(count);
        var start = new CountDownLatch(1);
        var ordinary = new AtomicInteger();
        var arrivals = new java.util.concurrent.ConcurrentLinkedQueue<Long>();
        var registry = new SimpleMeterRegistry();
        var limiter = new OkxRestResilience(registry,Duration.ofMillis(1),1,Duration.ofSeconds(5));
        List<Thread> threads = new ArrayList<>();
        List<FutureTask<Void>> pending = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            FutureTask<Void> task = new FutureTask<>(() -> {
                launched.countDown();
                start.await();
                return limiter.execute("/api/v5/trade/orders-pending", "GET", () -> {
                    arrivals.add(System.nanoTime());
                    ordinary.incrementAndGet();
                    return null;
                });
            });
            pending.add(task);
            var thread = new Thread(task, "inert-order-read-"+i);
            thread.setDaemon(true);
            threads.add(thread);
            thread.start();
        }
        assertThat(launched.await(1,TimeUnit.SECONDS)).isTrue();
        for (int i=0; i<count; i++) limiter.execute("/api/v5/trade/orders-pending", "GET", () -> 1);
        long began = System.nanoTime();
        start.countDown();
        while (threads.stream().anyMatch(t -> t.getState()!=Thread.State.TIMED_WAITING)
                && System.nanoTime()-began < 1_000_000_000L) Thread.sleep(2);
        assertThat(threads).allMatch(t -> t.getState()==Thread.State.TIMED_WAITING);
        assertThat(ordinary.get()).isZero();
        long submit = System.nanoTime();
        var at = limiter.execute("/api/v5/trade/close-position","POST",() -> {
            long observed = System.nanoTime();
            arrivals.add(observed);
            return observed;
        });
        int ahead = ordinary.get();
        for (var task : pending) task.get(6,TimeUnit.SECONDS);
        assertThat(ordinary.get()).isEqualTo(count);
        assertThat(arrivals).hasSize(count+1);
        int first = (int) arrivals.stream().filter(t -> (t-began)<3_000_000_000L).count();
        assertThat(first).isLessThanOrEqualTo(count);
        double close = (at-submit)/1e6;
        System.out.printf(Locale.ROOT,"PERMIT ordinary=%d first_window=%d before_close=%d close_ms=%.4f%n",
                count,first,ahead,close);
        registry.close();
        return new Result(close,first,ahead);
    }
}
