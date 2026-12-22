package com.example.quant.task;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.example.quant.account.OkxAccountBoundEvent;
import com.example.quant.account.OkxAccountUnboundEvent;
import com.example.quant.auth.AuthUserContext;
import com.example.quant.config.AgentProperties;
import com.example.quant.latency.ExecutionPulse;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

class RecoveryDispatchTest {
    private final ExecutionPulse pulse = new ExecutionPulse();
    private final AgentProperties settings = new AgentProperties();
    private final AutoTradeRecoveryTask task = mock(AutoTradeRecoveryTask.class);
    private final LinkedBlockingQueue<String> counts = new LinkedBlockingQueue<>();

    RecoveryDispatchTest() {
        pulse.observe(new ExecutionPulse.Observer() {
            @Override public void count(String code) { counts.add(code); }
        });
    }

    private void wake(String owner, String cause) {
        AuthUserContext.runAs(owner, () -> pulse.account(owner, null, cause, null, Instant.now()));
    }

    @Test
    void onlyAuthenticatedOrderFillPositionAndResyncEnterTheProtectionQueue() throws Exception {
        var seen = new LinkedBlockingQueue<String>();
        when(task.recoverDispatched(anyString(), eq(true), any())).thenAnswer(call -> {
            seen.add(call.getArgument(0, String.class) + "/" + Thread.currentThread().getName());
            return true;
        });
        try (var dispatch = new RecoveryDispatch(pulse, settings, task)) {
            dispatch.start();
            dispatch.start();
            pulse.account("anonymous", null, "FILL", null, Instant.now());
            AuthUserContext.runAs("other", () -> pulse.account("spoofed",null,"FILL",null,Instant.now()));
            wake("heartbeat", "BALANCE");
            for (String cause : List.of("ORDER","FILL","POSITION","RESYNC")) {
                wake("owner-" + cause, cause);
                assertThat(seen.poll(5, SECONDS)).startsWith("owner-" + cause + "/recovery_event-");
            }
        }
        wake("closed", "FILL");
        verify(task, times(4)).recoverDispatched(anyString(), eq(true), any());
        assertThat(seen).isEmpty();
    }

    @Test
    void simultaneousFillsReserveANewReadAndNeverOverlapAnActiveRead() throws Exception {
        var started = new CountDownLatch(1);
        var finish = new CountDownLatch(1);
        var readAgain = new CountDownLatch(1);
        var running = new AtomicInteger();
        var max = new AtomicInteger();
        var calls = new AtomicInteger();
        when(task.recoverDispatched(eq("alice"), eq(true), any())).thenAnswer(call -> {
            max.accumulateAndGet(running.incrementAndGet(), Math::max);
            try {
                if (calls.incrementAndGet() == 1) {
                    started.countDown();
                    assertThat(finish.await(5, SECONDS)).isTrue();
                } else readAgain.countDown();
                return true;
            } finally { running.decrementAndGet(); }
        });
        try (var dispatch = new RecoveryDispatch(pulse, settings, task)) {
            dispatch.start();
            wake("alice", "ORDER");
            assertThat(started.await(5, SECONDS)).isTrue();
            for (int i = 0; i < 100; i++) wake("alice", "FILL");
            finish.countDown();
            assertThat(readAgain.await(5, SECONDS)).isTrue();
            assertThat(max).hasValue(1);
            assertThat(calls).hasValue(2);
            assertThat(counts).contains("recovery_event_coalesced");
        } finally { finish.countDown(); }
    }

    @Test
    void busyAccountIsRetriedWithoutTradingOnTheWebsocketThread() throws Exception {
        var done = new CountDownLatch(1);
        var attempts = new AtomicInteger();
        when(task.recoverDispatched(eq("alice"), eq(true), any())).thenAnswer(call -> {
            if (attempts.incrementAndGet() == 1) return false;
            done.countDown();
            return true;
        });
        try (var dispatch = new RecoveryDispatch(pulse, settings, task)) {
            dispatch.start();
            wake("alice", "POSITION");
            assertThat(done.await(5, SECONDS)).isTrue();
            assertThat(attempts).hasValue(2);
            assertThat(counts).contains("recovery_event_busy");
        }
    }

    @Test
    void saturatedEventLaneRequestsAnEarlyPeriodicSweepWithoutBlockingSocketOrDroppingOwners() throws Exception {
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var timer = new LinkedBlockingQueue<String>();
        doAnswer(call -> {
            Consumer<String> enqueue = call.getArgument(0);
            enqueue.accept("bob");
            enqueue.accept("paused");
            return null;
        }).when(task).forEachScheduledOwner(any());
        when(task.recoverDispatched(anyString(), anyBoolean(), any())).thenAnswer(call -> {
            if (call.getArgument(1, Boolean.class)) {
                started.countDown();
                assertThat(release.await(8, SECONDS)).isTrue();
            } else timer.add(call.getArgument(0,String.class) + "/" + Thread.currentThread().getName());
            return true;
        });
        try (var dispatch = new RecoveryDispatch(pulse, settings, task, 1, 1)) {
            dispatch.start();
            wake("alice","FILL");
            assertThat(started.await(5, SECONDS)).isTrue();
            wake("bob","FILL");
            assertThat(timer.poll(5, SECONDS)).startsWith("bob/recovery_timer-");
            assertThat(timer.poll(5, SECONDS)).startsWith("paused/recovery_timer-");
            assertThat(counts).contains("recovery_event_overflow");
            verify(task).forEachScheduledOwner(any());
        } finally { release.countDown(); }
    }

    @Test
    void bindingChangesRevokeRunningTicketsAndDiscardQueuedOldGeneration() throws Exception {
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var turns = new LinkedBlockingQueue<String>();
        when(task.recoverDispatched(anyString(), eq(true), any())).thenAnswer(call -> {
            String owner = call.getArgument(0);
            BooleanSupplier valid = call.getArgument(2);
            if ("alice".equals(owner)) {
                started.countDown();
                assertThat(release.await(5, SECONDS)).isTrue();
            }
            turns.add(owner + "/" + valid.getAsBoolean());
            return true;
        });
        try (var dispatch = new RecoveryDispatch(pulse, settings, task, 1, 3)) {
            dispatch.start();
            wake("alice","ORDER");
            assertThat(started.await(5, SECONDS)).isTrue();
            wake("bob","ORDER");
            dispatch.revoked(new OkxAccountUnboundEvent("alice"));
            dispatch.rebound(new OkxAccountBoundEvent("bob"));
            wake("next","POSITION");
            release.countDown();
            assertThat(turns.poll(5, SECONDS)).isEqualTo("alice/false");
            assertThat(turns.poll(5, SECONDS)).isEqualTo("next/true");
            verify(task, never()).recoverDispatched(eq("bob"), anyBoolean(), any());
        } finally { release.countDown(); }
    }

    @Test
    void timerSurvivesDiscoveryFailureAndRespectsConfiguredRecoveryPeriod() throws Exception {
        settings.recovery().setIntervalSeconds(1);
        var passes = new AtomicInteger();
        var recovered = new CountDownLatch(1);
        doAnswer(call -> {
            if (passes.incrementAndGet() == 1) throw new IllegalStateException("discovery unavailable");
            call.<Consumer<String>>getArgument(0).accept("paused");
            return null;
        }).when(task).forEachScheduledOwner(any());
        when(task.recoverDispatched(eq("paused"), eq(false), any())).thenAnswer(call -> {
            recovered.countDown();
            return true;
        });
        try (var dispatch = new RecoveryDispatch(pulse, settings, task, 1, 2)) {
            dispatch.start();
            assertThat(recovered.await(6, SECONDS)).isTrue();
            assertThat(counts).contains("recovery_discovery_failed");
        }
    }

    @Test
    void disabledRecoveryDoesNotSubscribeOrSchedule() {
        settings.recovery().setEnabled(false);
        try (var dispatch = new RecoveryDispatch(pulse, settings, task)) {
            dispatch.start();
            wake("alice","FILL");
        }
        verifyNoInteractions(task);
    }
}
