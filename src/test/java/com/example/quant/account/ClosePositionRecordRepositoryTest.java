package com.example.quant.account;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@DataJpaTest(showSql = false, properties = "spring.datasource.url=jdbc:h2:mem:close_intent_claim;MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("test")
class ClosePositionRecordRepositoryTest {
    @Autowired
    private ClosePositionRecordRepository repository;

    @Test
    void stableCloseClientOrderIdIsUniquePerOwner() {
        repository.saveAndFlush(intent("alice", "MAXC-stable", null));

        assertThatThrownBy(() -> repository.saveAndFlush(intent("alice", "MAXC-stable", null)))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void managedPendingOrderCanOwnOnlyOneCloseIntent() {
        repository.saveAndFlush(intent("bob", "MANUAL-close", "pending-1"));

        assertThatThrownBy(() -> repository.saveAndFlush(intent("bob", "MAXC-close", "pending-1")))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"rejected", "sent", "incomplete", "old-text", "order-id", "wrong-source"})
    void timedCloseCannotClaimRejectedOrAmbiguousRows(String issue) {
        var row = intent("timed-owner", "MAXC-existing", "pending");
        row.setStatus("CLOSE_FAILED_BEFORE_SEND");
        row.setRequestSent(false);
        row.setRecoveryResult("TIMED_NOT_SENT_CONFIRMED");
        row.setErrorClass("LOCAL_VALIDATION");
        switch (issue) {
            case "rejected" -> row.setStatus("CLOSE_REJECTED");
            case "sent" -> row.setRequestSent(true);
            case "incomplete" -> row.setRequestSent(null);
            case "old-text" -> row.setRecoveryResult("NOT_SENT");
            case "order-id" -> row.setCloseOrderId("old");
            case "wrong-source" -> row.setSource("SAFETY");
        }
        repository.saveAndFlush(row);
        assertThat(repository.claimRetry(row.getId(), Instant.now())).isZero();
    }

    @Test
    void aConfirmedTimedLocalFailureIsClaimedAtMostOnce() {
        var row = intent("timed-owner", "MAXC-existing", "pending");
        row.setStatus("CLOSE_FAILED_BEFORE_SEND");
        row.setRequestSent(false);
        row.setRecoveryResult("TIMED_NOT_SENT_CONFIRMED");
        row.setErrorClass("LOCAL_VALIDATION");
        repository.saveAndFlush(row);
        assertThat(repository.claimRetry(row.getId(), Instant.now())).isOne();
        assertThat(repository.claimRetry(row.getId(), Instant.now())).isZero();
    }

    @Test
    void safetyRetryClaimChecksDueTimeAndRejectsStaleReadOfSameStatus() {
        var now = Instant.parse("2026-09-07T09:00:00Z");
        var row = intent("safety-owner", "SAFE-existing", "pending");
        row.setSource("SAFETY");
        row.setStatus("CLOSE_FAILED_BEFORE_SEND");
        row.setRequestSent(false);
        row.setRecoveryResult("SAFETY_NOT_SENT_CONFIRMED");
        row.setErrorClass("LOCAL_VALIDATION");
        row.setRetryCount(1);
        row.setNextAttemptAt(now);
        repository.saveAndFlush(row);
        Long id = row.getId();
        assertThat(repository.claimSafetyRetry(id, 1, 3, now.minusSeconds(1))).isZero();
        assertThat(repository.claimSafetyRetry(id, 1, 3, now)).isOne();
        assertThat(repository.claimSafetyRetry(id, 1, 3, now)).isZero();
        row = repository.findById(id).orElseThrow();
        assertThat(row.getRetryCount()).isEqualTo(2);
        assertThat(row.getStatus()).isEqualTo("CLOSE_SUBMITTING");
        assertThat(row.getNextAttemptAt()).isNull();
        row.setStatus("CLOSE_FAILED_BEFORE_SEND");
        row.setErrorClass("LOCAL_VALIDATION");
        row.setRecoveryResult("SAFETY_NOT_SENT_CONFIRMED");
        row.setNextAttemptAt(now.plusSeconds(5));
        repository.saveAndFlush(row);
        assertThat(repository.claimSafetyRetry(id, 1, 3, now.plusSeconds(6))).isZero();
        assertThat(repository.claimSafetyRetry(id, 2, 3, now.plusSeconds(6))).isOne();
        assertThat(repository.findById(id).orElseThrow().getRetryCount()).isEqualTo(3);
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void twoInstancesReadingTheSameFailedSafetyAttemptCannotBothClaimItsRetry() throws Exception {
        var now = Instant.parse("2026-09-07T09:00:00Z");
        var row = intent("race-owner", "SAFErace", "race-pending");
        row.setExchangeMode("DEMO");
        row.setSource("SAFETY");
        row.setStatus("CLOSE_FAILED_BEFORE_SEND");
        row.setRequestSent(false);
        row.setRecoveryResult("SAFETY_NOT_SENT_CONFIRMED");
        row.setErrorClass("LOCAL_VALIDATION");
        row.setRetryCount(1);
        row.setNextAttemptAt(now);
        repository.saveAndFlush(row);
        var bothRead = new CyclicBarrier(2);
        Callable<Integer> attempt = () -> {
            var read = repository.findByUserNameAndCloseClOrdIdAndExchangeMode("race-owner", "SAFErace", "DEMO")
                    .orElseThrow();
            assertThat(read.getRetryCount()).isOne();
            bothRead.await(5, TimeUnit.SECONDS);
            return repository.claimSafetyRetry(read.getId(), read.getRetryCount(), 3, now);
        };
        var pool = Executors.newFixedThreadPool(2);
        try {
            var result = pool.invokeAll(List.of(attempt, attempt), 10, TimeUnit.SECONDS);
            assertThat(List.of(result.get(0).get(), result.get(1).get())).containsExactlyInAnyOrder(0, 1);
            var claimed = repository.findById(row.getId()).orElseThrow();
            assertThat(claimed.getStatus()).isEqualTo("CLOSE_SUBMITTING");
            assertThat(claimed.getRetryCount()).isEqualTo(2);
        } finally {
            pool.shutdownNow();
        }
    }

    private static ClosePositionRecordEntity intent(String owner, String closeClOrdId, String pendingOrderId) {
        Instant now = Instant.parse("2026-09-07T09:00:00Z");
        ClosePositionRecordEntity record = new ClosePositionRecordEntity();
        record.setUserName(owner);
        record.setInstId("BTC-USDT-SWAP");
        record.setCloseClOrdId(closeClOrdId);
        record.setPendingOrderId(pendingOrderId);
        record.setStatus("CLOSE_SUBMITTING");
        record.setSource("MAX_HOLD_TIMEOUT");
        record.setCreatedAt(now);
        record.setUpdatedAt(now);
        return record;
    }
}
