package com.example.quant.agent.budget;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.quant.agent.platform.SingleSymbolAccountLock;
import com.example.quant.auth.AuthUserContext;
import com.example.quant.config.AgentProperties;
import com.example.quant.config.TradingMode;
import com.example.quant.config.TradingProperties;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

@DataJpaTest(showSql = false, properties = {
        "spring.datasource.url=jdbc:h2:mem:budget_claims;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver","spring.datasource.username=sa","spring.datasource.password=",
        "spring.datasource.hikari.maximum-pool-size=3","spring.datasource.hikari.connection-timeout=2000",
        "spring.flyway.url=jdbc:h2:mem:budget_claims;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
        "spring.flyway.enabled=true","spring.flyway.user=sa","spring.flyway.password=",
        "spring.jpa.hibernate.ddl-auto=none","trading.mode=DEMO"
})
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Import({AutoTradeBudgetService.class, BudgetReservationTransactions.class, SingleSymbolAccountLock.class})
class AutoTradeBudgetPersistenceTest {
    private static final String SYMBOL = "BTC-USDT-SWAP";
    @Autowired AutoTradeBudgetService service;
    @Autowired BudgetReservationRepository repository;
    @Autowired BudgetReservationTransactions transactions;
    @Autowired SingleSymbolAccountLock accounts;
    @Autowired PlatformTransactionManager manager;
    @Autowired JdbcTemplate jdbc;

    @Test void aBusyOwnerTimesOutWithoutSpendingOrBlockingAnotherOwnerOrARelease() throws Exception {
        String owner = "busy";
        var pending = UUID.randomUUID();
        var held = AuthUserContext.callAs(owner, () -> reserve(service, pending));
        var lockHeld = new CountDownLatch(1);
        var unlock = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(3);
        try {
            var locked = pool.submit(() -> accounts.run(owner, () -> {
                lockHeld.countDown();
                try {
                    return unlock.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }));
            assertThat(lockHeld.await(5, TimeUnit.SECONDS)).isTrue();
            var waiting = pool.submit(() -> AuthUserContext.callAs(owner, () -> reserve(service, UUID.randomUUID())));
            var free = pool.submit(() -> AuthUserContext.callAs("other", () -> reserve(service, UUID.randomUUID())));
            assertThat(free.get(4, TimeUnit.SECONDS).reserved()).isTrue();
            assertThat(AuthUserContext.callAs(owner,
                    () -> service.releaseForOrder(held.reservationId(), pending, "AGENT_ORDER_CREATE_FAILED"))).isTrue();
            assertThat(waiting.get(4, TimeUnit.SECONDS).reason()).isEqualTo("BUDGET_ACCOUNT_BUSY");
            assertThat(AuthUserContext.callAs(owner, service::reservedBudget)).isZero();
            unlock.countDown();
            assertThat(locked.get(4, TimeUnit.SECONDS)).isTrue();
            assertThat(AuthUserContext.callAs(owner, () -> reserve(service, UUID.randomUUID())).reserved()).isTrue();
        } finally {
            unlock.countDown();
            pool.shutdownNow();
        }
    }

    @Test void concurrentClaimsOnTwoServicesCannotSpendTheSameLastSlotOrAmount() throws Exception {
        var other = newService(TradingMode.DEMO);
        for (String owner : List.of("last-slot", "last-amount", "same-pending", "available")) {
            UUID pending = UUID.randomUUID();
            var pool = Executors.newFixedThreadPool(6);
            var start = new CountDownLatch(1);
            var results = new ArrayList<Future<BudgetReservation>>();
            try {
                for (int i = 0; i < 18; i++) {
                    var worker = i % 2 == 0 ? service : other;
                    results.add(pool.submit(() -> {
                        start.await();
                        return AuthUserContext.callAs(owner, () -> switch (owner) {
                            case "last-slot" -> reserve(worker, UUID.randomUUID());
                            case "last-amount" -> worker.reserveBudget(UUID.randomUUID(), UUID.randomUUID(), SYMBOL,
                                    BigDecimal.TEN, BigDecimal.TEN);
                            case "available" -> worker.reserveAgentBudget(7L, UUID.randomUUID(), UUID.randomUUID(),
                                    SYMBOL, BigDecimal.ONE, BigDecimal.TEN, 4);
                            default -> worker.reserveBudget(UUID.randomUUID(), pending, SYMBOL, BigDecimal.ONE, BigDecimal.TEN);
                        });
                    }));
                }
                start.countDown();
                int accepted = 0;
                for (var result : results) {
                    if (result.get(10, TimeUnit.SECONDS).reserved()) accepted++;
                }
                assertThat(accepted).as(owner).isEqualTo("available".equals(owner) ? 4 : 1);
                assertThat(AuthUserContext.callAs(owner, service::reservedBudget))
                        .isEqualByComparingTo("last-amount".equals(owner) ? "10" : Integer.toString(accepted));
            } finally {
                pool.shutdownNow();
            }
        }
    }

    @Test void reentrantClaimAndAnotherServicesReleaseAreDurableAndScoped() {
        var other = newService(TradingMode.DEMO);
        var live = newService(TradingMode.LIVE);
        AuthUserContext.runAs("alice", () -> {
            var pending = UUID.randomUUID();
            var first = accounts.run("alice", () -> reserve(service, pending));
            UUID id = first.reservationId();
            assertThat(first.reserved()).isTrue();
            assertThat(service.reservedBudget()).isEqualByComparingTo("1");
            assertThat(other.matchesReserved(id, pending, 7L, SYMBOL, BigDecimal.ONE)).isTrue();
            assertThat(other.matchesReserved(id, pending, 6L, SYMBOL, BigDecimal.ONE)).isFalse();
            assertThat(live.reservation(id)).isEmpty();
            assertThat(live.release(id, "PLAN_OR_CONFIRM_FAILED")).isNull();
            assertThat(live.matchesReserved(id, pending, 7L, SYMBOL, BigDecimal.ONE)).isFalse();
            var second = reserve(live, pending);
            assertThat(second.reserved()).isTrue();
            assertThat(live.reservationByPendingOrder(pending).orElseThrow().reservationId()).isEqualTo(second.reservationId());
            AuthUserContext.runAs("bob", () -> {
                assertThat(other.reservation(id)).isEmpty();
                assertThat(other.reservationByPendingOrder(pending)).isEmpty();
                assertThat(other.markUsed(id)).isNull();
                assertThat(other.release(id, "AGENT_ORDER_CREATE_FAILED")).isNull();
                assertThat(other.matchesReserved(id, pending, 7L, SYMBOL, BigDecimal.ONE)).isFalse();
                assertThat(reserve(other, pending).reserved()).isTrue();
            });
            assertThat(service.reservationByPendingOrder(pending).orElseThrow().reservationId()).isEqualTo(id);
            assertThat(reserve(other, UUID.randomUUID()).reason()).isEqualTo("AGENT_MAX_OPEN_POSITIONS");
            other.release(id, "PLAN_OR_CONFIRM_FAILED");
            assertThat(service.release(id, "RETRY").reason()).isEqualTo("PLAN_OR_CONFIRM_FAILED");
            assertThat(service.matchesReserved(id, pending, 7L, SYMBOL, BigDecimal.ONE)).isFalse();
            assertThat(service.reservedBudget()).isZero();
            assertThat(service.activeAgentBudget(7L)).isZero();
            assertThat(reserve(service, pending).reason()).isEqualTo("BUDGET_PENDING_ORDER_DUPLICATE");
            assertThat(reserve(service, UUID.randomUUID()).reserved()).isTrue();
            assertThat(live.reservedBudget()).isEqualByComparingTo("1");
        });
    }

    @Test void separateClaimCommitsBeforeAccountUnlockAndCannotBeUndoneByTheCallersRollback() {
        var other = newService(TradingMode.DEMO);
        AuthUserContext.runAs("separate", () -> {
            var pending = UUID.randomUUID();
            var result = new TransactionTemplate(manager).execute(tx -> {
                var first = reserve(service, pending);
                assertThat(first.reserved()).isTrue();
                tx.setRollbackOnly();
                return first;
            });
            assertThat(other.reservedBudget()).isEqualByComparingTo("1");
            assertThat(other.matchesReserved(result.reservationId(), pending, 7L, SYMBOL, BigDecimal.ONE)).isTrue();
            assertThat(reserve(other, UUID.randomUUID()).reserved()).isFalse();
            order(result, "BUDGET_RESERVED");
            assertThat(other.release(result.reservationId(), "AGENT_ORDER_CREATE_FAILED").status())
                    .isEqualTo(BudgetReservationStatus.RELEASED);
            assertThat(service.reservedBudget()).isZero();
        });
    }

    @Test void staleJpaReaderCannotResurrectTheClaimAfterAnotherWorkerReleasedIt() {
        var other = newService(TradingMode.DEMO);
        AuthUserContext.runAs("stale", () -> {
            var held = reserve(service, UUID.randomUUID());
            order(held, "REJECTED");
            UUID id = held.reservationId();
            new TransactionTemplate(manager).executeWithoutResult(tx -> {
                assertThat(service.reservation(id).orElseThrow().reserved()).isTrue();
                transactions.fresh(() -> other.release(id, "OKX_REJECTED"));
                assertThat(service.matchesReserved(id, held.pendingOrderId(), 7L, SYMBOL, BigDecimal.ONE)).isFalse();
                assertThat(service.markUsed(id).status()).isEqualTo(BudgetReservationStatus.RELEASED);
                assertThat(service.release(id, "RETRY").reason()).isEqualTo("OKX_REJECTED");
            });
            assertThat(service.usedBudget()).isZero();
            assertThat(service.reservedBudget()).isZero();
        });
    }

    @Test void partialFillKeepsFullBudgetUntilFinalClosureAndRollsBackWithTheOrder() {
        AuthUserContext.runAs("partial", () -> {
            var held = reserve(service, UUID.randomUUID());
            UUID id = held.reservationId();
            order(held, "SUBMITTED");
            entry(held, "PARTIALLY_FILLED", "0.25", false);
            assertReleaseBlocked(id);
            assertThat(service.markUsed(id).status()).isEqualTo(BudgetReservationStatus.USED);
            assertThat(service.activeAgentBudget(7L)).isEqualByComparingTo("1");
            assertThat(reserve(service, UUID.randomUUID()).reserved()).isFalse();
            status(held, "CLOSED_RECONCILING");
            assertReleaseBlocked(id);
            new TransactionTemplate(manager).executeWithoutResult(tx -> {
                status(held, "CLOSED");
                assertThat(service.release(id, "POSITION_CLOSED").status()).isEqualTo(BudgetReservationStatus.RELEASED);
                tx.setRollbackOnly();
            });
            assertThat(service.usedBudget()).isEqualByComparingTo("1");
            assertReleaseBlocked(id);
            status(held, "CLOSED");
            assertThat(service.release(id, "POSITION_CLOSED").status()).isEqualTo(BudgetReservationStatus.RELEASED);
            assertThat(service.markUsed(id).status()).isEqualTo(BudgetReservationStatus.RELEASED);
            assertThat(service.activeAgentBudget(7L)).isZero();
            assertThat(reserve(service, UUID.randomUUID()).reserved()).isTrue();
        });
    }

    @Test void uncertainSendAndContradictoryCancellationEvidenceCannotReleaseTheClaim() {
        AuthUserContext.runAs("uncertain", () -> {
            var held = reserve(service, UUID.randomUUID());
            UUID id = held.reservationId();
            order(held, "UNKNOWN_SUBMIT_STATUS");
            assertThat(service.markUsed(id)).isNull();
            assertThat(service.reservedBudget()).isEqualByComparingTo("1");
            assertReleaseBlocked(id);
            status(held, "SUBMITTING");
            assertReleaseBlocked(id);
            status(held, "ENTRY_TIMEOUT_CANCELLED");
            entry(held, "CANCELED", "0.0", true);
            assertReleaseBlocked(id);
            jdbc.update("update trade_order set fill_facts_pending=false, filled_size=0.1 where pending_order_id=?",
                    held.pendingOrderId().toString());
            assertReleaseBlocked(id);
            jdbc.update("update trade_order set filled_size=0 where pending_order_id=?", held.pendingOrderId().toString());
            assertThat(service.release(id, "ENTRY_TIMEOUT_CANCELLED").status()).isEqualTo(BudgetReservationStatus.RELEASED);
            var ledger = reserve(service, UUID.randomUUID());
            order(ledger, "ENTRY_TIMEOUT_CANCELLED");
            jdbc.update("""
                    insert into trade_fill (user_name,exchange_mode,pending_order_id,inst_id,ord_id,trade_id,fill_sz,fill_time)
                    values (?,'DEMO',?,?,?, ?,0.1,current_timestamp)
                    """, ledger.userName(), ledger.pendingOrderId().toString(), SYMBOL, "entry123", "receipt123");
            assertReleaseBlocked(ledger.reservationId());
            status(ledger, "CLOSED");
            assertThat(service.release(ledger.reservationId(), "POSITION_CLOSED").status())
                    .isEqualTo(BudgetReservationStatus.RELEASED);
            var rejected = reserve(service, UUID.randomUUID());
            order(rejected, "REJECTED");
            assertThat(service.release(rejected.reservationId(), "OKX_REJECTED").status())
                    .isEqualTo(BudgetReservationStatus.RELEASED);
        });
    }

    @Test void unrelatedOrderAndDuplicateReservationCannotAuthorizeAChangeOrSend() {
        AuthUserContext.runAs("mismatched", () -> {
            var held = reserve(service, UUID.randomUUID());
            order(held, "CLOSED");
            jdbc.update("update pending_order_state set inst_id='ETH-USDT-SWAP' where id=?", held.pendingOrderId().toString());
            assertThat(service.release(held.reservationId(), "POSITION_CLOSED").status())
                    .isEqualTo(BudgetReservationStatus.RESERVED);
            // A local bookkeeping mismatch must not interrupt protection of an already filled order.
            assertThat(service.markUsed(held.reservationId())).isNull();
            assertThat(service.reservedBudget()).isEqualByComparingTo("1");
            assertThat(service.usedBudget()).isZero();
            jdbc.update("""
                    insert into auto_trade_budget_reservation
                    (reservation_id,user_name,exchange_mode,agent_id,pending_order_id,symbol,amount,status,created_at,updated_at)
                    values (?,'mismatched','DEMO',7,?,?,1,'RESERVED',current_timestamp,current_timestamp)
                    """, UUID.randomUUID().toString(), held.pendingOrderId().toString(), SYMBOL);
            assertThat(service.matchesReserved(held.reservationId(), held.pendingOrderId(), 7L, SYMBOL, BigDecimal.ONE)).isFalse();
            assertThat(service.isReserved(held.reservationId(), held.pendingOrderId())).isFalse();
            assertThat(service.reservationByPendingOrder(held.pendingOrderId())).isEmpty();
            assertThat(service.activeAgentBudget(7L)).isEqualByComparingTo("2");
        });
    }

    @Test void anAcknowledgedEntryOrUnlinkedFillOverridesAContradictoryLocalRejection() {
        AuthUserContext.runAs("exchange-evidence", () -> {
            var held = reserve(service, UUID.randomUUID());
            String pending = held.pendingOrderId().toString();
            order(held, "REJECTED");
            entry(held, "SUBMITTED", "0", false);
            jdbc.update("update trade_order set okx_ord_id='entry-a' where pending_order_id=?", pending);
            assertThat(service.releaseForOrder(held.reservationId(), held.pendingOrderId(), "OKX_REJECTED")).isFalse();
            jdbc.update("""
                    update pending_order_state set status='ENTRY_TIMEOUT_CANCELLED',external_order_id='entry-b',
                        submitted_at=current_timestamp where id=?
                    """, pending);
            assertReleaseBlocked(held.reservationId());
            jdbc.update("update pending_order_state set external_order_id='entry-a' where id=?", pending);
            jdbc.update("""
                    insert into trade_fill (user_name,exchange_mode,inst_id,ord_id,trade_id,fill_sz,fill_time)
                    values (?,'DEMO',?,'entry-a','receipt-a',0.1,current_timestamp)
                    """, held.userName(), SYMBOL);
            assertReleaseBlocked(held.reservationId());
            assertThat(service.reservedBudget()).isEqualByComparingTo("1");
        });
    }

    @Test void aConfirmedUnfilledCancellationCanSupersedeItsOwnStaleAck() {
        AuthUserContext.runAs("zero-fill", () -> {
            var held = reserve(service, UUID.randomUUID());
            order(held, "ENTRY_TIMEOUT_CANCELLED");
            entry(held, "SUBMITTED", "0", false);
            jdbc.update("update pending_order_state set external_order_id='entry-c' where id=?",
                    held.pendingOrderId().toString());
            jdbc.update("update trade_order set okx_ord_id='entry-c' where pending_order_id=?",
                    held.pendingOrderId().toString());
            jdbc.update("""
                    insert into trade_fill (user_name,exchange_mode,inst_id,ord_id,trade_id,fill_sz,fill_time)
                    values (?,'LIVE',?,'entry-c','receipt-c',0.1,current_timestamp)
                    """, held.userName(), SYMBOL);
            assertThat(service.releaseForOrder(held.reservationId(), held.pendingOrderId(),
                    "ENTRY_TIMEOUT_CANCELLED")).isTrue();
            assertThat(service.reservedBudget()).isZero();
        });
    }

    private AutoTradeBudgetService newService(TradingMode mode) {
        return new AutoTradeBudgetService(new AgentProperties(), repository,
                new TradingProperties(mode, true, 120, false), transactions);
    }

    private BudgetReservation reserve(AutoTradeBudgetService worker, UUID pending) {
        return worker.reserveAgentBudget(7L, UUID.randomUUID(), pending, SYMBOL, BigDecimal.ONE, BigDecimal.TEN, 1);
    }

    private void assertReleaseBlocked(UUID id) {
        var before = service.reservation(id).orElseThrow();
        assertThat(service.release(id, "ENTRY_TIMEOUT_CANCELLED")).isEqualTo(before);
        assertThat(service.activeAgentBudget(7L)).isEqualByComparingTo("1");
    }

    private void order(BudgetReservation held, String status) {
        jdbc.update("""
                insert into pending_order_state (id,market_type,inst_id,action,user_name,exchange_mode,trade_plan_id,
                    budget_reservation_id,status,created_at,expire_at)
                values (?,'OKX_SWAP',?,'OPEN_LONG',?,'DEMO',?,?,?,current_timestamp,current_timestamp)
                """, held.pendingOrderId().toString(), held.symbol(), held.userName(), held.planId().toString(),
                held.reservationId().toString(), status);
    }

    private void status(BudgetReservation held, String status) {
        jdbc.update("update pending_order_state set status=? where id=?", status, held.pendingOrderId().toString());
    }

    private void entry(BudgetReservation held, String status, String size, boolean pending) {
        jdbc.update("""
                insert into trade_order (user_name,exchange_mode,order_role,inst_id,side,ord_type,td_mode,status,
                    pending_order_id,filled_size,fill_facts_pending)
                values (?,'DEMO','ENTRY',?,'buy','limit','cross',?,?,?,?)
                """, held.userName(), held.symbol(), status, held.pendingOrderId().toString(), new BigDecimal(size), pending);
    }
}
