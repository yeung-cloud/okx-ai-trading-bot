package com.example.quant.realtime.live;

import com.example.quant.latency.ExecutionPulse;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class PrivateSocketWorkersTest {
    @Test void fullOrderQueueNeverExecutesOnTheSocketThreadOrConsumesTheReconciliationLane() throws Exception {
        var pulse = new ExecutionPulse();
        var rejected = new AtomicInteger();
        pulse.observe(new ExecutionPulse.Observer() {
            @Override public void count(String code) {
                if ("private_orders_rejected".equals(code)) rejected.incrementAndGet();
            }
        });
        var workers = new PrivateSocketWorkers(pulse,1,1);
        var started = new CountDownLatch(1);
        var unblock = new CountDownLatch(1);
        var recovered = new CountDownLatch(1);
        try {
            assertThat(workers.order("alice",() -> {
                started.countDown();
                try { unblock.await(4,TimeUnit.SECONDS); }
                catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
            })).isTrue();
            assertThat(started.await(2,TimeUnit.SECONDS)).isTrue();
            assertThat(workers.order("alice",() -> {})).isTrue();
            assertThat(workers.order("alice",() -> { throw new AssertionError("caller runs"); })).isFalse();
            assertThat(rejected.get()).isOne();
            assertThat(workers.reconcile(recovered::countDown)).isTrue();
            assertThat(recovered.await(2,TimeUnit.SECONDS)).isTrue();
        } finally {
            unblock.countDown();
            workers.close();
        }
    }
}
