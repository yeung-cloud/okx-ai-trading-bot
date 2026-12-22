package com.example.quant.crypto;

import com.example.quant.account.OkxAccountBindingService;
import com.example.quant.account.OkxAccountUnboundEvent;
import com.example.quant.agent.platform.TradingAgentEntity;
import com.example.quant.agent.platform.TradingAgentMode;
import com.example.quant.agent.platform.TradingAgentRepository;
import com.example.quant.agent.platform.TradingAgentRunMode;
import com.example.quant.auth.AuthUserContext;
import com.example.quant.config.TradingMode;
import com.example.quant.config.TradingProperties;
import com.example.quant.latency.ExecutionPulse;
import com.example.quant.okxtrade.EntryObservation;
import com.example.quant.okxtrade.OkxOrderEventService;
import com.example.quant.okxtrade.OrderNotSubmittedException;
import com.example.quant.realtime.live.PrivateAccountSnapshots;
import com.example.quant.realtime.live.PrivateSocketWorkers;
import com.example.quant.system.OkxRuntimeReconciliationService;
import com.example.quant.system.SystemControlService;
import com.example.quant.system.TradingEngineState;
import com.example.quant.system.TradingReadinessService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.http.WebSocket;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class OkxPrivateSessionTest {
    private static final Instant NOW = Instant.parse("2026-12-22T07:00:00Z");
    private final ExecutionPulse pulse = new ExecutionPulse();
    private final PrivateAccountSnapshots snapshots = new PrivateAccountSnapshots(pulse);
    private final PrivateSocketWorkers workers = new PrivateSocketWorkers(pulse);
    private final TradingProperties trading = new TradingProperties(TradingMode.DEMO,false,120,false);
    private final OkxOrderEventService orders = mock(OkxOrderEventService.class);
    private final OkxAccountBindingService binding = mock(OkxAccountBindingService.class);
    private final OkxRuntimeReconciliationService reconcile = mock(OkxRuntimeReconciliationService.class);
    private final SystemControlService control = new SystemControlService(trading);
    private final List<ExecutionPulse.Trigger> events = new CopyOnWriteArrayList<>();
    private final List<WebSocket.Listener> listeners = new CopyOnWriteArrayList<>();
    private final WebSocket socket = mock(WebSocket.class);
    private final OkxWebSocketService.Connector connector = (uri,listener) -> {
        listeners.add(listener);
        listener.onOpen(socket);
        return CompletableFuture.completedFuture(socket);
    };
    private final Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
    private final TradingReadinessService readiness = new TradingReadinessService();
    private final OkxWebSocketService main = new OkxWebSocketService(trading,null,binding,new OkxSigner(),
            new ObjectMapper(),orders,reconcile,control,readiness,connector,clock);

    OkxPrivateSessionTest() {
        pulse.subscribe(events::add);
        control.selectTradingOwner("alice");
        when(binding.credentials()).thenReturn(Optional.of(new OkxAccountBindingService.OkxCredentials("fake","test","fixture")));
        when(socket.sendText(any(),eq(true))).thenReturn(CompletableFuture.completedFuture(socket));
        main.configureLive(workers,snapshots);
    }

    @AfterEach void stop() {
        main.stop();
        workers.close();
    }

    private void send(String raw) {
        listeners.get(0).onText(socket,raw,true);
    }
    private void order() {
        send("""
                {"arg":{"channel":"orders"},"data":[{"instId":"BTC-USDT-SWAP","ordId":"202","posSide":"long",
                 "side":"buy","state":"filled","sz":"1","accFillSz":"1","tradeId":"21","uTime":"NOW"}]}
                """.replace("NOW",String.valueOf(NOW.toEpochMilli())));
    }

    @Test void secondaryDisconnectFencesOnlyOutstandingApprovalsEvenWhenReconnectSendsNoUpdates() {
        var time = mock(Clock.class);
        when(time.instant()).thenReturn(NOW);
        control.selectTradingOwner("bob");
        var agents = mock(TradingAgentRepository.class);
        var alice = new TradingAgentEntity();
        alice.setUserName("alice");
        alice.setRunMode(TradingAgentRunMode.AUTO);
        when(agents.findByStatusOrderByUpdatedAtAsc(any())).thenReturn(List.of(alice));
        var pool = new UserPrivateWebSocketPool(trading,null,binding,new OkxSigner(),new ObjectMapper(),
                orders,reconcile,agents,connector,time);
        pool.configureLive(workers,snapshots,control,null,null,null,main);
        try {
            pool.maintainPool();
            var old = listeners.get(0);
            long bob = pulse.accountVersion("bob");
            AuthUserContext.runAs("alice", () -> {
                String symbol = "BTC-USDT-SWAP";
                try (var observation = new EntryObservation(pulse,symbol,null,time)) {
                    EntryObservation.requireCurrent(symbol);
                    AuthUserContext.runAs("bob", () -> old.onClose(socket,1006,"lost"));
                    assertThatThrownBy(() -> EntryObservation.requireCurrent(symbol))
                            .isInstanceOf(OrderNotSubmittedException.class).hasMessage("ENTRY_ACCOUNT_CHANGED");
                }
                assertThat(pool.statusForUser("alice").state()).isEqualTo("DEGRADED");
                long disconnected = pulse.accountVersion("alice");
                try (var fresh = new EntryObservation(pulse,symbol,null,time)) {
                    EntryObservation.requireCurrent(symbol);
                    when(time.instant()).thenReturn(NOW.plusSeconds(31));
                    pool.maintainPool();
                    assertThat(listeners).hasSize(2);
                    old.onError(socket,new IllegalStateException("late"));
                    old.onClose(socket,1006,"late");
                    EntryObservation.requireCurrent(symbol);
                }
                assertThat(pulse.accountVersion("alice")).isEqualTo(disconnected);
            });
            assertThat(pulse.accountVersion("bob")).isEqualTo(bob);
            assertThat(AuthUserContext.currentUsername()).isEmpty();
            assertThat(events).isEmpty();
        } finally { pool.stop(); }
    }

    @Test void exchangeErrorTextAndNonNumericCodesNeverReachSharedStatusOrReadiness() {
        readiness.updateStartup(TradingEngineState.READY,"READY");
        main.maintain();
        send("{\"event\":\"error\",\"code\":\"60033\",\"msg\":\"owner-specific diagnostics\"}");
        assertThat(main.privateReason()).isEqualTo("WS_ERROR:60033");
        assertThat(readiness.snapshot().reason()).isEqualTo("WS_ERROR:60033");
        main.stop();
        main.maintain();
        listeners.get(1).onText(socket,"{\"event\":\"login\",\"code\":\"owner-specific\"}",true);
        assertThat(main.privateReason()).isEqualTo("WS_LOGIN_FAILED:UNKNOWN");
        assertThat(readiness.snapshot().reason()).isEqualTo("WS_LOGIN_FAILED:UNKNOWN");
    }

    @Test void aQueuedOrderFromTheOldSessionCannotChangeTheNewLedgerOrFenceANewApproval() throws Exception {
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var drained = new CountDownLatch(1);
        assertThat(workers.order("alice",() -> {
            started.countDown();
            try { release.await(5,TimeUnit.SECONDS); }
            catch (InterruptedException ex) { Thread.currentThread().interrupt(); }
        })).isTrue();
        try {
            assertThat(started.await(2,TimeUnit.SECONDS)).isTrue();
            main.maintain();
            send("{\"event\":\"login\",\"code\":\"0\"}");
            order();
            assertThat(events).extracting(ExecutionPulse.Trigger::cause).containsExactly("FILL");
            long before = pulse.accountVersion("alice");
            listeners.get(0).onError(socket,new IllegalStateException("lost"));
            long disconnected = pulse.accountVersion("alice");
            assertThat(disconnected).isGreaterThan(before);
            main.stop();
            main.maintain();
            assertThat(workers.order("alice",drained::countDown)).isTrue();
            release.countDown();
            assertThat(drained.await(2,TimeUnit.SECONDS)).isTrue();
            assertThat(main.privateStatus()).isEqualTo("AUTHENTICATING");
            assertThat(pulse.accountVersion("alice")).isEqualTo(disconnected);
            assertThat(events).extracting(ExecutionPulse.Trigger::cause).containsExactly("FILL");
            verifyNoInteractions(orders);
        } finally { release.countDown(); }
    }

    @Test void reconciliationFailureDetailStaysOutOfSharedReadiness() {
        var reasons = new CopyOnWriteArrayList<String>();
        var observed = new TradingReadinessService() {
            @Override public synchronized void updateConnection(TradingEngineState state,String reason) {
                super.updateConnection(state,reason);
                reasons.add(snapshot().reason());
            }
        };
        observed.updateStartup(TradingEngineState.READY,"READY");
        when(reconcile.reconcile("alice")).thenReturn(
                new OkxRuntimeReconciliationService.Result(false,"owner-specific diagnostics",0));
        var inline = new OkxWebSocketService(trading,null,binding,new OkxSigner(),
                new ObjectMapper(),orders,reconcile,control,observed,connector,clock);
        try {
            inline.maintain();
            send("{\"event\":\"login\",\"code\":\"0\"}");
            for (String channel : List.of("orders","positions","account"))
                send("{\"event\":\"subscribe\",\"arg\":{\"channel\":\"" + channel + "\"}}");
            assertThat(reasons).isNotEmpty().containsOnly("REST_RECONCILIATION_FAILED");
        } finally { inline.stop(); }
    }

    @Test void hangingRestNeverBlocksAnOrderPulseOrItsLedgerAndRevocationFencesLateCallbacks() throws Exception {
        var release = new CountDownLatch(1);
        var started = new CountDownLatch(1);
        var written = new CountDownLatch(1);
        var thread = new AtomicReference<Thread>();
        var callbackOwner = new AtomicReference<String>();
        when(reconcile.reconcile("alice")).thenAnswer(invocation -> {
            started.countDown();
            release.await(5,TimeUnit.SECONDS);
            return new OkxRuntimeReconciliationService.Result(true,"READY",0);
        });
        when(orders.apply(any())).thenAnswer(invocation -> {
            thread.set(Thread.currentThread());
            callbackOwner.set(AuthUserContext.currentUsername().orElse(null));
            written.countDown();
            return false; // Single-symbol orders need a wake even without a general order row.
        });
        main.maintain();
        send("{\"event\":\"login\",\"code\":\"0\"}");
        for (String channel : List.of("orders","positions","account"))
            send("{\"event\":\"subscribe\",\"arg\":{\"channel\":\"" + channel + "\"}}");
        try {
            assertThat(started.await(3,TimeUnit.SECONDS)).isTrue();
            assertThat(main.privateStatus()).isEqualTo("SUBSCRIBING");
            order();
            order();
            assertThat(written.await(3,TimeUnit.SECONDS)).isTrue();
            assertThat(callbackOwner.get()).isEqualTo("alice");
            assertThat(thread.get()).isNotSameAs(Thread.currentThread());
            assertThat(AuthUserContext.currentUsername()).isEmpty();
            assertThat(events).extracting(ExecutionPulse.Trigger::cause).containsExactly("FILL");
            var revoked = new OkxAccountUnboundEvent("alice");
            snapshots.unbound(revoked);
            main.unbound(revoked);
            order();
            assertThat(events).extracting(ExecutionPulse.Trigger::cause).containsExactly("FILL","RESYNC");
            assertThat(pulse.accountVersion("alice")).isEqualTo(2);
            verify(socket).abort();
            verify(orders,times(1)).apply(any());
            assertThat(main.privateStatus()).isEqualTo("DISCONNECTED");
            AuthUserContext.runAs("alice",() -> assertThat(snapshots.snapshot("alice",TradingMode.DEMO)).isEmpty());
        } finally {
            release.countDown();
        }
    }

    @Test void pausedPositionOrPendingEntryKeepsOneSecondarySessionAndPrimaryIsNotDuplicated() {
        var agents = mock(TradingAgentRepository.class);
        var a = new TradingAgentEntity();
        a.setUserName("alice");
        a.setRunMode(TradingAgentRunMode.AUTO);
        var b = new TradingAgentEntity();
        b.setUserName("bob");
        b.setRunMode(TradingAgentRunMode.AUTO);
        b.setActivePositionSide("short");
        when(agents.findByStatusOrderByUpdatedAtAsc(any())).thenReturn(List.of(a));
        when(agents.findByModeAndActiveSymbolIsNotNull(TradingAgentMode.SINGLE_SYMBOL)).thenReturn(List.of(b));
        var pool = new UserPrivateWebSocketPool(trading,null,binding,new OkxSigner(),new ObjectMapper(),
                orders,reconcile,agents,connector,clock);
        pool.configureLive(workers,snapshots,control,null,null,null,main);
        main.maintain();
        pool.maintainPool();
        b.setActivePositionSide(null);
        b.setPendingEntryJson("{}");
        pool.maintainPool();
        assertThat(listeners).hasSize(2);
        assertThat(pool.poolSnapshot()).extracting(UserPrivateWebSocketPool.UserWsStatus::username)
                .containsExactly("alice","bob");
        pool.unbound(new OkxAccountUnboundEvent("bob"));
        assertThat(pool.statusForUser("bob").state()).isEqualTo("DISCONNECTED");
        assertThat(main.privateStatus()).isEqualTo("AUTHENTICATING");
        pool.stop();
    }
}
