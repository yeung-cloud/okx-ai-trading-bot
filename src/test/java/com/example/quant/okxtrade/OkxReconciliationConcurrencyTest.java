package com.example.quant.okxtrade;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.example.quant.account.PositionReconciliationService;
import com.example.quant.account.PositionSnapshotService;
import com.example.quant.agent.execution.TradeOrderEntity;
import com.example.quant.agent.execution.TradeOrderRepository;
import com.example.quant.auth.AuthUserContext;
import com.example.quant.ledger.TradeFillLedgerService;
import com.example.quant.system.OkxRuntimeReconciliationService;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

@DataJpaTest(showSql = false, properties = "spring.datasource.url=jdbc:h2:mem:order_sync;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1")
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Import({OkxCurrentOrderSyncService.class, OkxRuntimeReconciliationService.class})
class OkxReconciliationConcurrencyTest {
    @Autowired OkxCurrentOrderSyncService sync;
    @Autowired TradeOrderRepository orders;
    @Autowired PlatformTransactionManager transactions;
    @Autowired JdbcTemplate jdbc;
    @Autowired OkxRuntimeReconciliationService runtime;
    @MockBean OkxCurrentOrderService exchange;
    @MockBean TradeFillLedgerService fills;
    @MockBean PositionReconciliationService positions;
    @MockBean PositionSnapshotService snapshots;

    @BeforeEach
    void setUp() {
        when(exchange.hasCredentials()).thenReturn(true);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void sameOwnerWaitsForRuntimeReconciliationWhileOtherOwnersProceed(boolean directSync) throws Exception {
        var inPositions = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var competing = new CountDownLatch(1);
        var first = new AtomicBoolean(true);
        when(positions.reconcile()).thenAnswer(call -> {
            if (first.getAndSet(false)) {
                inPositions.countDown();
                assertThat(release.await(5, SECONDS)).isTrue();
            }
            return new PositionReconciliationService.Result(0, 0, false, null);
        });
        var workers = Executors.newFixedThreadPool(3);
        try {
            var initial = workers.submit(() -> runtime.reconcile("admin"));
            assertThat(inPositions.await(5, SECONDS)).isTrue();
            var second = workers.submit(() -> {
                competing.countDown();
                return directSync ? AuthUserContext.callAs("admin", sync::syncOnce).errorMessage() == null
                        : runtime.reconcile("admin").ready();
            });
            assertThat(competing.await(5, SECONDS)).isTrue();
            assertThat(workers.submit(() -> runtime.reconcile("other")).get(5, SECONDS).ready()).isTrue();
            assertThatThrownBy(() -> second.get(150, MILLISECONDS))
                    .isInstanceOf(TimeoutException.class);
            release.countDown();
            assertThat(initial.get(5, SECONDS).ready()).isTrue();
            assertThat(second.get(5, SECONDS)).isTrue();
        } finally {
            release.countDown();
            workers.shutdownNow();
        }
    }

    @Test
    void directSyncHoldsTheOwnerLockUntilDatabaseCommit() throws Exception {
        var order = insert("committing", "SUBMITTED");
        var beforeCommit = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var competing = new CountDownLatch(1);
        var workers = Executors.newFixedThreadPool(2);
        when(exchange.orderDetail("BTC-USDT-SWAP", "committing", null)).thenAnswer(call -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void beforeCommit(boolean readOnly) {
                    beforeCommit.countDown();
                    try {
                        assertThat(release.await(5, SECONDS)).isTrue();
                    } catch (InterruptedException e) {
                        throw new AssertionError(e);
                    }
                }
            });
            return canceled("committing");
        });
        try {
            var first = workers.submit(() -> AuthUserContext.callAs("admin", sync::syncOnce));
            assertThat(beforeCommit.await(5, SECONDS)).isTrue();
            var second = workers.submit(() -> {
                competing.countDown();
                return AuthUserContext.callAs("admin", sync::syncOnce);
            });
            assertThat(competing.await(5, SECONDS)).isTrue();
            assertThatThrownBy(() -> second.get(150, MILLISECONDS)).isInstanceOf(TimeoutException.class);
            release.countDown();
            assertThat(first.get(5, SECONDS).errorMessage()).isNull();
            assertThat(second.get(5, SECONDS).errorMessage()).isNull();
            verify(exchange).orderDetail("BTC-USDT-SWAP", "committing", null);
            assertThat(orders.findById(order.getId()).orElseThrow().getStatus()).isEqualTo("CANCELED");
        } finally {
            release.countDown();
            workers.shutdownNow();
            orders.deleteById(order.getId());
        }
    }

    @Test
    void confirmedEffectiveAlgoClearsStaleDetailErrorWithoutAnExchangeTimestamp() {
        var order = insertCompleteEffectiveAlgo("stale-stop",
                "ORDER_RECONCILIATION_PENDING: ALGO_ORDER_DETAILS_STALE_OR_INCONSISTENT");
        try {
            when(exchange.algoOrderDetail("stale-stop", null)).thenReturn(
                    new OkxCurrentOrderService.AlgoOrderDetail("stale-stop", "effective",
                            BigDecimal.TEN, BigDecimal.TEN, BigDecimal.ONE, null, null, List.of()));

            var result = AuthUserContext.callAs("admin", sync::syncOnce);

            verify(exchange).algoOrderDetail("stale-stop", null);
            var saved = orders.findById(order.getId()).orElseThrow();
            assertThat(saved.getErrorMessage()).isNull();
            assertThat(saved.getOkxUpdatedAt()).isEqualTo(order.getOkxUpdatedAt());
            assertThat(saved.getPnlCompleteness()).isEqualTo("COMPLETE");
            assertThat(result.errorMessage()).isNull();
        } finally {
            orders.deleteById(order.getId());
        }
    }

    @Test
    void completeEffectiveAlgoSkipsDetailOnSubsequentSyncs() {
        var order = insertCompleteEffectiveAlgo("settled-stop", null);
        try {
            var first = AuthUserContext.callAs("admin", sync::syncOnce);
            var second = AuthUserContext.callAs("admin", sync::syncOnce);

            verify(exchange, never()).algoOrderDetail("settled-stop", null);
            assertThat(first.errorMessage()).isNull();
            assertThat(second.errorMessage()).isNull();
            assertThat(orders.findById(order.getId()).orElseThrow().getErrorMessage()).isNull();
        } finally {
            orders.deleteById(order.getId());
        }
    }

    private TradeOrderEntity insertCompleteEffectiveAlgo(String id, String errorMessage) {
        var order = insert(id, "ALGO_EFFECTIVE");
        order.setOrderRole("STOP_LOSS");
        order.setReduceOnly(true);
        order.setSide("sell");
        order.setOkxState("effective");
        order.setFilledSize(BigDecimal.TEN);
        order.setOkxUpdatedAt(Instant.parse("2026-12-01T00:00:00Z"));
        order.setPnlCompleteness("COMPLETE");
        order.setErrorMessage(errorMessage);
        return orders.saveAndFlush(order);
    }

    @Test
    void firstOrderIsCommittedBeforeSecondOrderReceives429() {
        var first = insert("first", "SUBMITTED");
        var second = insert("second", "OPEN");
        try {
            when(exchange.orderDetail("BTC-USDT-SWAP", "first", null)).thenReturn(canceled("first"));
            var independentRead = new TransactionTemplate(transactions);
            independentRead.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            when(exchange.orderDetail("BTC-USDT-SWAP", "second", null)).thenAnswer(call -> {
                assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
                String committed = independentRead.execute(tx -> orders.findById(first.getId()).orElseThrow().getStatus());
                assertThat(committed).isEqualTo("CANCELED");
                throw new IllegalStateException("OKX HTTP 429 (50011) upstream diagnostic");
            });
            var result = AuthUserContext.callAs("admin", sync::syncOnce);
            assertThat(result.errorMessage()).isEqualTo("ORDER_RECONCILIATION_REQUIRED:1");
            assertThat(orders.findById(first.getId()).orElseThrow().getStatus()).isEqualTo("CANCELED");
            assertThat(orders.findById(second.getId()).orElseThrow().getErrorMessage()).contains("429").doesNotContain("upstream diagnostic");
        } finally {
            orders.deleteById(first.getId());
            orders.deleteById(second.getId());
        }
    }

    @Test
    void newlyCommittedTerminalOrderStillRequiresAllExchangeFills() {
        var order = insert("no-fills", "SUBMITTED");
        try {
            when(exchange.orderDetail("BTC-USDT-SWAP", "no-fills", null))
                    .thenReturn(new OkxCurrentOrderService.OrderDetail("no-fills", "", "filled",
                            BigDecimal.TEN, BigDecimal.TEN, BigDecimal.ONE, Instant.now()));
            var result = AuthUserContext.callAs("admin", sync::syncOnce);
            assertThat(result.errorMessage()).isEqualTo("FILL_RECONCILIATION_REQUIRED:1");
        } finally {
            orders.deleteById(order.getId());
        }
    }

    @Test
    void optimisticConflictReloadsTheOrderAndPreservesNewerTerminalFacts() {
        var order = insert("racing", "SUBMITTED");
        var push = new TransactionTemplate(transactions);
        push.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        try {
            when(exchange.orderDetail("BTC-USDT-SWAP", "racing", null)).thenAnswer(call -> {
                push.executeWithoutResult(tx -> {
                    var latest = orders.findById(order.getId()).orElseThrow();
                    latest.setStatus("FILLED");
                    latest.setOkxState("filled");
                    latest.setFilledSize(BigDecimal.TEN);
                    orders.saveAndFlush(latest);
                });
                return canceled("racing");
            });
            var result = AuthUserContext.callAs("admin", sync::syncOnce);
            assertThat(result.failed()).isFalse();
            assertThat(orders.findById(order.getId()).orElseThrow().getStatus()).isEqualTo("FILLED");
        } finally {
            orders.deleteById(order.getId());
        }
    }

    @Test
    void exhaustedRetriesBlockOneOrderAndStillCommitTheNext() {
        var contested = insert("contested", "RECONCILING");
        var next = insert("next", "RECONCILING");
        var push = new TransactionTemplate(transactions);
        push.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        try {
            when(exchange.orderDetail("BTC-USDT-SWAP", "contested", null)).thenAnswer(call -> {
                push.executeWithoutResult(tx -> {
                    var latest = orders.findById(contested.getId()).orElseThrow();
                    latest.setUpdatedAt(latest.getUpdatedAt().plusSeconds(1));
                    orders.saveAndFlush(latest);
                });
                return canceled("contested");
            });
            when(exchange.orderDetail("BTC-USDT-SWAP", "next", null)).thenReturn(canceled("next"));
            var result = AuthUserContext.callAs("admin", sync::syncOnce);
            assertThat(result.errorMessage()).isEqualTo("ORDER_RECONCILIATION_REQUIRED:1");
            verify(exchange, org.mockito.Mockito.times(2)).orderDetail("BTC-USDT-SWAP", "contested", null);
            assertThat(orders.findById(next.getId()).orElseThrow().getStatus()).isEqualTo("CANCELED");
        } finally {
            orders.deleteById(contested.getId());
            orders.deleteById(next.getId());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void blankClientIdSkipsOnlyTheMatchingClosedSingleSymbolOrder(boolean protection) {
        var owned = insert("owned", "RECONCILING");
        var unknown = insert("other-id", "RECONCILING");
        if (protection) {
            owned.setReduceOnly(true);
            owned.setOrderRole("STOP_LOSS");
            owned.setSide("sell");
            orders.saveAndFlush(owned);
        }
        try {
            jdbc.update("""
                    INSERT INTO single_symbol_trade_record
                        (agent_id,user_name,symbol,direction,order_id,attached_algo_id,attachment_terminal,
                         margin_usdt,leverage,contract_size,entry_price,status,opened_at,closed_at,exchange_mode)
                    VALUES (1,'admin','BTC-USDT-SWAP','LONG',?,?,true,1,1,1,1,'CLOSED',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,'DISABLED')
                    """, protection ? "entry" : "owned", protection ? "owned" : null);
            var result = AuthUserContext.callAs("admin", sync::syncOnce);
            assertThat(result.errorMessage()).isEqualTo("ORDER_RECONCILIATION_REQUIRED:1");
            verify(exchange, never())
                    .orderDetail("BTC-USDT-SWAP", "owned", null);
            verify(exchange, never()).algoOrderDetail("owned", null);
            verify(exchange).orderDetail("BTC-USDT-SWAP", "other-id", null);
        } finally {
            jdbc.update("DELETE FROM single_symbol_trade_record WHERE user_name='admin'");
            orders.deleteById(owned.getId());
            orders.deleteById(unknown.getId());
        }
    }

    private OkxCurrentOrderService.OrderDetail canceled(String id) {
        return new OkxCurrentOrderService.OrderDetail(id, "", "canceled", BigDecimal.TEN,
                BigDecimal.ZERO, BigDecimal.ZERO, Instant.now());
    }

    private TradeOrderEntity insert(String id, String status) {
        var row = new TradeOrderEntity();
        row.setExchangeMode("DISABLED");
        row.setUserName("admin");
        row.setInstId("BTC-USDT-SWAP");
        row.setOkxOrdId(id);
        row.setStatus(status);
        row.setOrderRole("ENTRY");
        row.setSide("buy");
        row.setOrdType("limit");
        row.setTdMode("cross");
        row.setCreatedAt(Instant.now());
        row.setUpdatedAt(row.getCreatedAt());
        return orders.saveAndFlush(row);
    }
}
