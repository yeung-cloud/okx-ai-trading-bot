package com.example.quant.order;

import com.example.quant.market.MarketType;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import static org.assertj.core.api.Assertions.*;

@DataJpaTest
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
class PendingOrderVersionTest {
    @Autowired PendingOrderRepository repository;

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void activeSymbolsReadReflectsPeerCommitsWithoutCountingThisOrderOrOtherAccounts() {
        var a=new PendingOrderService(120,repository);
        var b=new PendingOrderService(120,repository);
        var active=java.util.Set.of(OrderStatus.PENDING_CONFIRM,OrderStatus.CONFIRMING);
        com.example.quant.auth.AuthUserContext.runAs("slot-a",() -> {
            var submitted=a.createPendingOrder(MarketType.OKX_SWAP,PendingOrderServiceTest.samplePlan());
            assertThat(b.activeSymbols(active,null)).containsExactly(submitted.instId());
            assertThat(b.activeSymbols(active,submitted.id().toString())).isEmpty();
            com.example.quant.auth.AuthUserContext.runAs("slot-b",() ->
                    assertThat(b.activeSymbols(active,null)).isEmpty());
            var demo=new PendingOrderService(new com.example.quant.config.TradingProperties(
                    com.example.quant.config.TradingMode.DEMO,true,120,false), null,repository);
            assertThat(demo.activeSymbols(active,null)).isEmpty();
            a.cancel(submitted.id());
            assertThat(b.activeSymbols(active,null)).isEmpty();
        });
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void liveConfirmationSurvivesAnotherProcessRefreshingAndRestartingButExpiresOnCrash() {
        var start = Instant.parse("2026-12-01T00:00:00Z");
        var clock = java.time.Clock.fixed(start,java.time.ZoneOffset.UTC);
        com.example.quant.auth.AuthUserContext.runAs("lease-user",() -> {
            var first = new PendingOrderService(120,clock,null,repository);
            var other = new PendingOrderService(120,clock,null,repository);
            var order = first.createPendingOrder(MarketType.OKX_SWAP,PendingOrderServiceTest.samplePlan());
            try (var claim = first.beginConfirmation(order)) {
                assertThat(order.transition(OrderStatus.PENDING_CONFIRM,OrderStatus.CONFIRMING)).isTrue();
                other.refreshForRecovery();
                assertThat(other.isConfirming("lease-user",order.id())).isTrue();
                assertThat(other.isConfirming("not-lease-user",order.id())).isFalse();
                order.markConfirmed(start);
                other.refreshForRecovery();
                assertThat(other.isConfirming("lease-user",order.id())).isTrue();
                assertThat(order.transition(OrderStatus.CONFIRMED,OrderStatus.SUBMITTING)).isTrue();
                var restarted = new PendingOrderService(120,clock,null,repository);
                assertThat(restarted.get(order.id()).status()).isEqualTo(OrderStatus.SUBMITTING);
                assertThat(restarted.isConfirming("lease-user",order.id())).isTrue();
                first.requireCurrentSubmission(order);
            }
            var later = new PendingOrderService(120,java.time.Clock.offset(clock,java.time.Duration.ofSeconds(121)),
                    null,repository);
            later.refreshForRecovery();
            assertThat(later.isConfirming("lease-user",order.id())).isFalse();
            assertThat(later.get(order.id()).status()).isIn(OrderStatus.SUBMITTING,OrderStatus.UNKNOWN_SUBMIT_STATUS);
        });
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void recoveryFindsPeerIntentsAndRetiresStaleStateOnlyForCurrentUser() {
        var submitter = new PendingOrderService(120,repository);
        var peer = new PendingOrderService(120,repository);
        com.example.quant.auth.AuthUserContext.runAs("alice",() -> {
            var order = submitter.createPendingOrder(MarketType.OKX_SWAP, PendingOrderServiceTest.samplePlan());
            peer.refreshForRecovery();
            var stale = peer.get(order.id());
            assertThat(stale.status()).isEqualTo(OrderStatus.PENDING_CONFIRM);
            peer.refreshForRecovery();
            assertThat(peer.get(order.id())).isSameAs(stale);
            order.markSubmitted(Instant.now(),"ord-peer");
            peer.refreshForRecovery();
            assertThat(peer.get(order.id()).externalOrderId()).isEqualTo("ord-peer");
            assertThatThrownBy(() -> peer.requireCurrentSubmission(stale)).isInstanceOf(IllegalStateException.class);
            var cancelled = submitter.createPendingOrder(MarketType.OKX_SWAP,PendingOrderServiceTest.samplePlan());
            peer.refreshForRecovery();
            submitter.cancel(cancelled.id());
            peer.refreshForRecovery();
            assertThat(peer.get(cancelled.id()).status()).isEqualTo(OrderStatus.CANCELLED);
            com.example.quant.auth.AuthUserContext.runAs("bob",() -> {
                peer.refreshForRecovery();
                assertThatThrownBy(() -> peer.get(order.id())).isInstanceOf(IllegalArgumentException.class);
            });
        });
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void staleProcessCannotCancelAnAcknowledgedOrderAndReloadsTheWinner() {
        var submitter = new PendingOrderService(120, repository);
        var order = submitter.createPendingOrder(MarketType.OKX_SWAP, PendingOrderServiceTest.samplePlan());
        var canceller = new PendingOrderService(120, repository);
        order.markSubmitted(Instant.now(), "exchange-ack");
        assertThatThrownBy(() -> canceller.cancel(order.id())).isInstanceOf(OptimisticLockingFailureException.class);
        assertThat(canceller.get(order.id()).status()).isEqualTo(OrderStatus.SUBMITTED);
        assertThat(repository.findById(order.id().toString()).orElseThrow().toDomain().externalOrderId())
                .isEqualTo("exchange-ack");
    }
}
