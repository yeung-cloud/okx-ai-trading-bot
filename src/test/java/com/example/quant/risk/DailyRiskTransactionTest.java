package com.example.quant.risk;

import com.example.quant.agent.platform.AccountDayRisk;
import com.example.quant.ledger.AccountBillLedgerService;
import com.example.quant.ledger.LedgerPnlService;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import static java.math.BigDecimal.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@DataJpaTest(showSql = false, properties = {
        "spring.datasource.url=jdbc:h2:mem:daily_risk_tx;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
        "spring.datasource.driver-class-name=org.h2.Driver","spring.datasource.username=sa","spring.datasource.password=",
        "spring.flyway.url=jdbc:h2:mem:daily_risk_tx;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
        "spring.flyway.enabled=true","spring.flyway.user=sa","spring.flyway.password=",
        "spring.jpa.hibernate.ddl-auto=none","trading.mode=DEMO"
})
@ActiveProfiles("test")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Import(DailyRiskService.class)
class DailyRiskTransactionTest {
    @Autowired DailyRiskService risk;
    @Autowired DailyRiskStateRepository states;
    @Autowired DailyRiskEntryClaimRepository claims;
    @MockBean LedgerPnlService pnl;
    @MockBean AccountBillLedgerService exchange;
    @MockBean AccountDayRisk day;

    static final Instant NOW = Instant.parse("2026-01-21T12:00:00Z");
    static final BigDecimal EQUITY = valueOf(1000);
    static final LedgerPnlService.Summary TRUSTED =
            new LedgerPnlService.Summary(ZERO, ZERO, ZERO, ZERO, ZERO, "EXCHANGE_RECENT_LEDGER");

    @BeforeEach void snapshots() {
        when(pnl.summary(anyString())).thenReturn(TRUSTED);
        when(day.read(anyString(), eq("DEMO"), any(), any())).thenAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
            assertThat(TransactionSynchronizationManager.getCurrentTransactionIsolationLevel())
                    .isEqualTo(TransactionDefinition.ISOLATION_READ_COMMITTED);
            var existing = claims.findByUserNameAndExchangeModeInAndOutcomeRecordedFalse(
                    invocation.getArgument(0), List.of("DEMO"));
            var total = existing.stream().map(DailyRiskEntryClaimEntity::getReservedLossUsdt)
                    .reduce(ZERO, BigDecimal::add);
            return new AccountDayRisk.Snapshot(ZERO, Map.of("active", total));
        });
    }

    @Test void networkRefreshOutsideTransactionAndRecheckBeforeCommit() {
        var reads = new AtomicInteger();
        when(pnl.summary("refresh")).thenAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
            return reads.incrementAndGet() == 1 ? null : TRUSTED;
        });
        when(exchange.syncRecent()).thenAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            assertThat(states.findFirstByUserNameAndExchangeModeOrderByTradeDayDesc("refresh","DEMO")).isEmpty();
            return new AccountBillLedgerService.SyncResult("RECENT_WINDOW_SYNCED", 1, null);
        });
        assertThat(risk.claimAutomaticEntry("refresh", "first", EQUITY, NOW, ONE).allowed()).isTrue();
        verify(exchange).syncRecent();
        assertThat(reads).hasValue(2);
        assertThat(risk.awaitsOutcome("refresh", "first")).isTrue();
    }

    @Test void unverifiedRefreshBlocksWithoutClaimOrInfiniteRetry() {
        when(pnl.summary("unknown")).thenReturn(null);
        assertThat(risk.claimEntry("unknown", "first", EQUITY, NOW).reason()).isEqualTo("DAILY_LEDGER_SYNC_REQUIRED");
        verify(exchange).syncRecent();
        verify(pnl,times(2)).summary("unknown");
        verifyNoInteractions(day);
        assertThat(risk.awaitsOutcome("unknown", "first")).isFalse();
    }

    @Test void failedClaimPersistenceRollsBackCounter() {
        assertThat(risk.claimEntry("rollback", "prior", EQUITY, NOW).allowed()).isTrue();
        assertThatThrownBy(() -> risk.claimEntry("rollback", "x".repeat(180), EQUITY, NOW))
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
        assertThat(states.findFirstByUserNameAndExchangeModeOrderByTradeDayDesc("rollback","DEMO")
                .orElseThrow().getEntryCount()).isOne();
        verifyNoInteractions(exchange);
    }

    @Test void contendersReadCommittedReservationsUnderSameAccountDayLock() throws Exception {
        assertThat(risk.claimEntry("concurrent","seed", EQUITY, NOW).allowed()).isTrue();
        var start = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var results = List.of("btc", "eth").stream().map(key -> pool.submit(() -> {
                assertThat(start.await(5, TimeUnit.SECONDS)).isTrue();
                return risk.claimAutomaticEntry("concurrent", key, EQUITY, NOW, ONE,
                        ONE, new BigDecimal("0.1")).reason();
            })).toList();
            start.countDown();
            assertThat(List.of(results.get(0).get(8,TimeUnit.SECONDS),results.get(1).get(8,TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder("DAILY_RISK_ENTRY_CLAIMED","MAX_DAILY_LOSS_REACHED");
            assertThat(states.findFirstByUserNameAndExchangeModeOrderByTradeDayDesc("concurrent","DEMO")
                    .orElseThrow().getEntryCount()).isEqualTo(2);
            verifyNoInteractions(exchange);
        } finally {
            pool.shutdownNow();
        }
    }
}
