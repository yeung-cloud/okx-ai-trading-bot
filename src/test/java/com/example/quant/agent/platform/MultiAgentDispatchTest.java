package com.example.quant.agent.platform;

import com.example.quant.latency.ExecutionPulse;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class MultiAgentDispatchTest {
    @Test void anAlreadyWaitingOwnerGetsAWorkerBeforeLaterJobsOfTheBusyOwner() throws Exception {
        var started = new CountDownLatch(1);
        var proceed = new CountDownLatch(1);
        var steps = new CopyOnWriteArrayList<Integer>();
        try (var queue = new MultiAgentDispatch(1,4)) {
            var initial = queue.submit("alice",() -> {
                started.countDown();
                try { proceed.await(2,TimeUnit.SECONDS); }
                catch (InterruptedException ex) { Thread.currentThread().interrupt(); }
                return steps.add(1);
            });
            assertThat(started.await(1,TimeUnit.SECONDS)).isTrue();
            var waiting = queue.submit("bob",() -> steps.add(2));
            var later = queue.submit("alice",() -> steps.add(3));
            proceed.countDown();
            CompletableFuture.allOf(initial,waiting,later).get(2,TimeUnit.SECONDS);
            assertThat(steps).containsExactly(1,2,3);
        } finally { proceed.countDown(); }
    }

    @Test void aQueuedPlanIsBoundToOneCredentialAndShutdownInvalidatesEvenTheActiveTask() {
        var agents = org.mockito.Mockito.mock(TradingAgentRepository.class);
        org.mockito.Mockito.when(agents.executionRevision(101L,"alice",TradingAgentStatus.RUNNING))
                .thenReturn(java.util.Optional.of(9L));
        var agent = new TradingAgentEntity();
        org.springframework.test.util.ReflectionTestUtils.setField(agent,"id",101L);
        agent.setUserName("alice"); agent.setRevision(9L); agent.setStatus(TradingAgentStatus.RUNNING);
        try (var queue = new MultiAgentDispatch(1,2)) {
            var token = AgentEntryGuard.capture(agent,false).queued(List.of(42L),queue);
            token.execute(agents,() -> {
                assertThat(AgentEntryGuard.currentAgentId()).isEqualTo(101L);
                assertThat(AgentEntryGuard.matchesBinding("alice",List.of(42L))).isTrue();
                assertThat(AgentEntryGuard.matchesBinding("bob",List.of(42L))).isFalse();
                assertThat(AgentEntryGuard.matchesBinding("alice",List.of(45L))).isFalse();
                queue.close();
                assertThatThrownBy(() -> AgentEntryGuard.requireUnchanged(agents)).hasMessage("AGENT_AUTHORIZATION_CHANGED");
                return null;
            });
            assertThat(AgentEntryGuard.currentAgentId()).isNull();
        }
    }

    @Test void stableIntentSurvivesTwoProcessesWithoutCrossingTerminalOwnerOrCandle() {
        var at = java.time.Instant.parse("2026-12-01T00:00:00Z");
        String key = com.example.quant.strategydecision.StrategyDecisionService.multiAgentClientId(
                "alice","DEMO","BTC-USDT-SWAP",at,at.plusSeconds(3));
        assertThat(key).hasSize(32).isEqualTo(com.example.quant.strategydecision.StrategyDecisionService.multiAgentClientId(
                "alice","DEMO","BTC-USDT-SWAP",at,at.plusSeconds(10)));
        for (var pair : List.of(List.of("alice","LIVE"),List.of("bob","DEMO")))
            assertThat(com.example.quant.strategydecision.StrategyDecisionService.multiAgentClientId(
                    pair.get(0),pair.get(1),"BTC-USDT-SWAP",at,at)).isNotEqualTo(key);
        assertThat(com.example.quant.strategydecision.StrategyDecisionService.multiAgentClientId(
                "alice","DEMO","BTC-USDT-SWAP",at.plusSeconds(300),at)).isNotEqualTo(key);
    }

    @Test void sameOwnerIsFifoAcrossScansAndSlowOwnerCannotBlockAnother() throws Exception {
        var wake = new CountDownLatch(1);
        var running = new CountDownLatch(1);
        var steps = new CopyOnWriteArrayList<Integer>();
        try (var queue = new MultiAgentDispatch(2,4)) {
            var start = queue.submit("alice",() -> {
                running.countDown();
                try { assertThat(wake.await(3,TimeUnit.SECONDS)).isTrue(); }
                catch (InterruptedException ex) { throw new AssertionError(ex); }
                steps.add(1);
                return 1;
            });
            assertThat(running.await(1,TimeUnit.SECONDS)).isTrue();
            var later = queue.submit("alice",() -> { steps.add(2); return 2; });
            assertThat(queue.submit("bob",() -> 42).get(1,TimeUnit.SECONDS)).isEqualTo(42);
            assertThat(later.isDone()).isFalse();
            wake.countDown();
            assertThat(start.get(1,TimeUnit.SECONDS)).isEqualTo(1);
            assertThat(later.get(1,TimeUnit.SECONDS)).isEqualTo(2);
            assertThat(steps).containsExactly(1,2);
        } finally { wake.countDown(); }
    }

    @Test void boundedOverloadNeverRunsOnCallerAndCancelledQueueCannotResume() throws Exception {
        var running = new CountDownLatch(1);
        var blocked = new CountDownLatch(1);
        var calls = new AtomicInteger();
        var counters = new CopyOnWriteArrayList<String>();
        var pulse = new ExecutionPulse();
        pulse.observe(new ExecutionPulse.Observer() {
            @Override public void count(String code) { counters.add(code); }
        });
        var queue = new MultiAgentDispatch(1,2);
        queue.observe(pulse);
        try {
            queue.submit("alice",() -> {
                running.countDown();
                try { blocked.await(3,TimeUnit.SECONDS); }
                catch (InterruptedException ex) { Thread.currentThread().interrupt(); }
                return 1;
            });
            assertThat(running.await(1,TimeUnit.SECONDS)).isTrue();
            var queued = queue.submit("bob",calls::incrementAndGet);
            assertThatThrownBy(() -> queue.submit("eve",calls::incrementAndGet)).isInstanceOf(RejectedExecutionException.class);
            assertThat(counters).contains("multi_agent_overflow");
            queue.close();
            assertThat(queued.isCompletedExceptionally()).isTrue();
            assertThatThrownBy(() -> queue.submit("bob",calls::incrementAndGet)).isInstanceOf(RejectedExecutionException.class);
        } finally { blocked.countDown(); queue.close(); }
        assertThat(calls.get()).isZero();
    }

    @Test void failureDrainsTailAndExecutionContextDoesNotMigrateAcrossUsers() {
        var names = new CopyOnWriteArrayList<String>();
        try (var queue = new MultiAgentDispatch(1,3)) {
            assertThatThrownBy(() -> queue.submit("alice",() -> {
                names.add(com.example.quant.auth.AuthUserContext.currentUsername().orElseThrow());
                throw new IllegalStateException("injected");
            }).join()).isInstanceOf(CompletionException.class);
            queue.submit("bob",() -> names.add(com.example.quant.auth.AuthUserContext.currentUsername().orElseThrow())).join();
            assertThat(names).isEqualTo(List.of("alice","bob"));
        }
        assertThat(com.example.quant.auth.AuthUserContext.currentUsername()).isEmpty();
    }
}
