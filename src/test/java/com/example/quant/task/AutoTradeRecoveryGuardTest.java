package com.example.quant.task;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.example.quant.account.ClosePositionRecoveryService;
import com.example.quant.account.ExchangePositionEntity;
import com.example.quant.account.ExchangePositionRepository;
import com.example.quant.account.JpaOkxCredentialRepository;
import com.example.quant.account.OkxCredentialStore;
import com.example.quant.agent.lifecycle.AutoTradeLifecycleService;
import com.example.quant.agent.platform.SingleSymbolAccountLock;
import com.example.quant.auth.AuthUserContext;
import com.example.quant.config.AgentProperties;
import com.example.quant.config.TradingMode;
import com.example.quant.config.TradingProperties;
import com.example.quant.okxtrade.OkxCurrentOrderSyncService;
import com.example.quant.order.OrderStatus;
import com.example.quant.order.PendingOrder;
import com.example.quant.order.PendingOrderRepository;
import com.example.quant.order.PendingOrderService;
import java.math.BigDecimal;
import java.util.List;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;

class AutoTradeRecoveryGuardTest {
    private final PendingOrderService pending = mock(PendingOrderService.class);
    private final OkxCurrentOrderSyncService sync = mock(OkxCurrentOrderSyncService.class);
    private final AutoTradeLifecycleService lifecycle = mock(AutoTradeLifecycleService.class);
    private final ClosePositionRecoveryService closes = mock(ClosePositionRecoveryService.class);
    private final PendingOrderRepository rows = mock(PendingOrderRepository.class);
    private final ExchangePositionRepository positions = mock(ExchangePositionRepository.class);
    private final AgentProperties settings = new AgentProperties();
    private final AutoTradeRecoveryTask task = new AutoTradeRecoveryTask(
            pending, null, settings, null, lifecycle, closes, sync);

    @Test
    void pausedOwnerWithANegativeNetShortStillHasTimerProtectionOnlyInItsEnvironment() {
        guarded();
        when(bindings.activeBindingIds("alice")).thenReturn(List.of(11L));
        when(positions.findByOwnershipNot("CLOSED")).thenReturn(List.of(
                position("alice", "DEMO", -1), position("bob", "LIVE", -1), position("carol", "DEMO", 0)));
        when(lifecycle.runOnce(any())).thenAnswer(call -> {
            assertThat(AuthUserContext.currentUsername()).contains("alice");
            return null;
        });
        AuthUserContext.runAs("other", () -> {
            task.recoverActiveAgentOwners();
            assertThat(AuthUserContext.currentUsername()).contains("other");
        });
        verify(lifecycle).runOnce(any());
        verify(closes).runOnce(any());
    }

    @Test
    void syncFailureIsReportedAndDoesNotPreventIndependentProtectionAndCloseReads() {
        when(sync.syncOnce()).thenThrow(new IllegalStateException("unavailable"));
        assertThat(task.runOnceForOwner("alice").exchangeSynchronized()).isFalse();
        verify(lifecycle).runOnce(any());
        verify(closes).runOnce(any());
    }

    @Test
    void lifecycleFailureStillAllowsCloseReconciliationAndRestoresCallerIdentity() {
        when(lifecycle.runOnce(any())).thenThrow(new IllegalStateException("unavailable"));
        assertThatThrownBy(() -> task.runOnceForOwner("alice")).isInstanceOf(IllegalStateException.class);
        assertThat(AuthUserContext.currentUsername()).isEmpty();
        verify(closes).runOnce(any());
    }

    private final SingleSymbolAccountLock lock = mock(SingleSymbolAccountLock.class);
    private final JpaOkxCredentialRepository bindings = mock(JpaOkxCredentialRepository.class);

    private void guarded() {
        task.configureExchangeMode(new TradingProperties(TradingMode.DEMO, false, 120, false));
        task.configureRecoveryOwnerRepositories(positions, rows);
        task.configureRecoverySafety(lock, bindings);
        when(lock.run(anyString(), any())).thenAnswer(call -> {
            assertThat(AuthUserContext.currentUsername()).contains((String) call.getArgument(0));
            return ((Supplier<?>) call.getArgument(1)).get();
        });
        when(sync.syncOnce()).thenReturn(new OkxCurrentOrderSyncService.SyncResult(0,0,0,false,null,List.of()));
    }

    @Test
    void privateWakeAndTimerBothRefreshTheDurableVersionUnderTheCurrentBinding() {
        guarded();
        when(bindings.activeBindingIds("alice")).thenReturn(List.of(11L));
        when(rows.countByUserNameAndExchangeModeAndStatusIn(eq("alice"), eq("DEMO"), any())).thenReturn(1L);
        doAnswer(invocation -> {
            assertThat(AuthUserContext.currentUsername()).contains("alice");
            assertThat(AuthUserContext.requiresBoundOkxAccount()).isTrue();
            return null;
        }).when(pending).refreshForRecovery();
        when(lifecycle.runOnce(any())).thenAnswer(i -> {
            assertThat(AuthUserContext.requiresBoundOkxAccount()).isTrue();
            return null;
        });
        AuthUserContext.runAs("other", () -> {
            assertThat(task.recoverDispatched("alice", true, () -> true)).isTrue();
            assertThat(task.runOnceForOwner("alice").exchangeSynchronized()).isTrue();
            assertThat(AuthUserContext.currentUsername()).contains("other");
            assertThat(AuthUserContext.requiresBoundOkxAccount()).isFalse();
        });
        var ordered = inOrder(lock, bindings, pending, lifecycle, closes);
        for (int i = 0; i < 2; i++) {
            ordered.verify(lock).run(eq("alice"), any());
            ordered.verify(bindings).activeBindingIds("alice");
            ordered.verify(pending).refreshForRecovery();
            ordered.verify(pending).allOrders();
            ordered.verify(lifecycle).runOnce(any());
            ordered.verify(closes).runOnce(any());
        }
    }

    @Test
    void revokedAmbiguousFailedOrStaleBindingsCannotTriggerAnyOrderRecovery() {
        guarded();
        String admin = OkxCredentialStore.SYSTEM_USER;
        when(bindings.existsByUserName(admin)).thenReturn(true);
        when(bindings.activeBindingIds("multiple")).thenReturn(List.of(1L, 2L));
        when(bindings.activeBindingIds("unknown")).thenThrow(new IllegalStateException("read failed"));
        for (String user : List.of(admin, "alice", "multiple")) {
            assertThat(task.runOnceForOwner(user).attentionRequired()).isEqualTo(1);
        }
        assertThatThrownBy(() -> task.runOnceForOwner("unknown")).isInstanceOf(IllegalStateException.class);
        assertThat(task.recoverDispatched("other", false, () -> false)).isTrue();
        verifyNoInteractions(pending, sync, lifecycle, closes);
        assertThat(AuthUserContext.currentUsername()).isEmpty();
    }

    @Test
    void onlyNeverBoundSystemTimerCanUseTheLegacySystemScope() {
        guarded();
        String admin = OkxCredentialStore.SYSTEM_USER;
        when(rows.countByUserNameAndExchangeModeAndStatusIn(eq(admin), eq("DEMO"), any())).thenReturn(1L);
        assertThat(task.recoverDispatched(admin, true, () -> true)).isTrue();
        verifyNoInteractions(pending, lifecycle, sync);
        when(lifecycle.runOnce(any())).thenAnswer(i -> {
            assertThat(AuthUserContext.currentUsername()).contains(admin);
            assertThat(AuthUserContext.requiresBoundOkxAccount()).isFalse();
            return null;
        });
        assertThat(task.runOnceForOwner(admin).exchangeSynchronized()).isTrue();
        verify(bindings).existsByUserName(admin);
        verify(lifecycle).runOnce(any());
    }

    @Test
    void unknownDurableStateCannotProduceASecondProtectionSubmission() {
        guarded();
        when(bindings.activeBindingIds("alice")).thenReturn(List.of(11L));
        doThrow(new IllegalStateException("version conflict")).when(pending).refreshForRecovery();
        assertThatThrownBy(() -> task.recoverDispatched("alice", false, () -> true))
                .isInstanceOf(IllegalStateException.class);
        verifyNoInteractions(sync, lifecycle, closes);
        assertThat(AuthUserContext.currentUsername()).isEmpty();
        assertThat(AuthUserContext.requiresBoundOkxAccount()).isFalse();
    }

    @Test
    void newEventAvoidsTakingTheEntryLockForAnIdleOrSingleSymbolOnlyOwner() {
        guarded();
        var held = position("single", "DEMO", 3);
        held.setReason("SINGLE_SYMBOL_AGENT_MANAGED");
        when(positions.findByUserName("single")).thenReturn(List.of(held));
        assertThat(task.recoverDispatched("idle", true, () -> true)).isTrue();
        assertThat(task.recoverDispatched("single", true, () -> true)).isTrue();
        verifyNoInteractions(lock, pending, sync, lifecycle);
        when(closes.unresolvedCloseIntentCount()).thenReturn(1);
        when(bindings.activeBindingIds("single")).thenReturn(List.of(11L));
        task.recoverDispatched("single", true, () -> true);
        verify(closes).runOnce(any());
    }

    @Test
    void eventsWhileDisabledOrAfterRevocationInsideTheLockAreDiscarded() {
        guarded();
        task.configureExchangeMode(new TradingProperties(TradingMode.DISABLED, false, 120, false));
        task.recoverDispatched("alice", true, () -> true);
        verifyNoInteractions(lock, pending, sync);
        var valid = new java.util.concurrent.atomic.AtomicBoolean(true);
        doAnswer(call -> {
            valid.set(false);
            return ((Supplier<?>) call.getArgument(1)).get();
        }).when(lock).run(eq("alice"), any());
        task.recoverDispatched("alice", false, valid::get);
        verifyNoInteractions(pending, sync, lifecycle, closes);
    }

    @Test
    void unavailablePositionScanCannotMaskUnresolvedManualCloseOrPersistedOrderOwner() {
        guarded();
        var row = mock(com.example.quant.order.PendingOrderEntity.class);
        when(row.getUserName()).thenReturn("paused");
        when(row.getExchangeMode()).thenReturn("DEMO");
        when(positions.findByOwnershipNot("CLOSED")).thenThrow(new IllegalStateException("unavailable"));
        when(rows.findByStatusIn(any())).thenReturn(List.of(row));
        when(closes.ownersWithUnresolvedCloses()).thenReturn(List.of("manual", "paused"));
        when(bindings.activeBindingIds(anyString())).thenReturn(List.of(11L));
        task.recoverActiveAgentOwners();
        verify(bindings).activeBindingIds("manual");
        verify(bindings).activeBindingIds("paused");
        verify(lifecycle, times(2)).runOnce(any());
    }

    @Test
    void missingLockOnAConfiguredTradingAccountIsNeverAnInMemoryBypass() {
        task.configureExchangeMode(new TradingProperties(TradingMode.LIVE, false, 120, false));
        assertThatThrownBy(() -> task.runOnceForOwner("alice")).isInstanceOf(IllegalStateException.class);
        verifyNoInteractions(pending, sync, lifecycle, closes);
    }

    @Test
    void preSubmitOrdersDoNotCompeteWithRiskChecksForTheAccountLockOnPrivateMessages() {
        guarded();
        task.recoverDispatched("alice", true, () -> true);
        verify(rows).countByUserNameAndExchangeModeAndStatusIn(eq("alice"), eq("DEMO"), argThat(states ->
                !states.contains("BUDGET_RESERVED") && !states.contains("CONFIRMING") && !states.contains("CONFIRMED")
                        && states.contains("SUBMITTED") && states.contains("UNKNOWN_SUBMIT_STATUS")));
        verifyNoInteractions(lock, pending);
    }

    @Test
    void timerLeavesTheOwnersCurrentlyConfirmingOrderAloneButProtectsOtherExposure() {
        guarded();
        var inFlight = mock(PendingOrder.class);
        var id = java.util.UUID.randomUUID();
        when(inFlight.id()).thenReturn(id);
        when(inFlight.status()).thenReturn(OrderStatus.CONFIRMING);
        when(pending.isConfirming("alice", id)).thenReturn(true);
        when(pending.allOrders()).thenReturn(List.of(inFlight));
        when(bindings.activeBindingIds("alice")).thenReturn(List.of(11L));
        task.recoverDispatched("alice", false, () -> true);
        verify(inFlight, never()).transition(any(), any());
        verify(lifecycle).runOnce(any());
        verify(closes).runOnce(any());
    }

    @Test
    void secondInstanceCannotRunProtectionWhileAnotherOwnsTheSimulatedMysqlLease() throws Exception {
        var leased = new java.util.concurrent.atomic.AtomicBoolean();
        var first = simulatedInstance(leased);
        var second = simulatedInstance(leased);
        when(bindings.activeBindingIds("alice")).thenReturn(List.of(11L));
        when(lifecycle.runOnce(any())).thenAnswer(call -> {
            assertThat(leased).isTrue();
            assertThat(second.recoverDispatched("alice", false, () -> true)).isFalse();
            assertThat(AuthUserContext.currentUsername()).contains("alice");
            return null;
        });
        assertThat(first.recoverDispatched("alice", false, () -> true)).isTrue();
        assertThat(leased).isFalse();
        verify(pending).refreshForRecovery();
        verify(lifecycle).runOnce(any());
        verify(closes).runOnce(any());
        assertThat(AuthUserContext.currentUsername()).isEmpty();
    }

    private AutoTradeRecoveryTask simulatedInstance(java.util.concurrent.atomic.AtomicBoolean leased) throws Exception {
        var database = mock(javax.sql.DataSource.class);
        var connection = mock(java.sql.Connection.class);
        var metadata = mock(java.sql.DatabaseMetaData.class);
        when(database.getConnection()).thenReturn(connection);
        when(connection.getMetaData()).thenReturn(metadata);
        when(metadata.getDatabaseProductName()).thenReturn("MySQL");
        for (boolean acquire : List.of(true,false)) {
            var statement = mock(java.sql.PreparedStatement.class);
            var result = mock(java.sql.ResultSet.class);
            when(connection.prepareStatement(acquire ? "SELECT GET_LOCK(?, ?)" : "SELECT RELEASE_LOCK(?)"))
                    .thenReturn(statement);
            when(statement.executeQuery()).thenReturn(result);
            when(result.next()).thenReturn(true);
            when(result.getInt(1)).thenAnswer(i -> leased.compareAndSet(!acquire, acquire) ? 1 : 0);
        }
        var constructor = SingleSymbolAccountLock.class.getDeclaredConstructor(javax.sql.DataSource.class);
        constructor.setAccessible(true);
        var instance = new AutoTradeRecoveryTask(pending, null, settings, null, lifecycle, closes, sync);
        instance.configureRecoverySafety(constructor.newInstance(database), bindings);
        instance.configureExchangeMode(new TradingProperties(TradingMode.DEMO, false, 120, false));
        return instance;
    }

    private static ExchangePositionEntity position(String owner, String mode, int size) {
        var row = new ExchangePositionEntity();
        row.setUserName(owner);
        row.setExchangeMode(mode);
        row.setSize(BigDecimal.valueOf(size));
        row.setOwnership("MANAGED");
        return row;
    }
}
