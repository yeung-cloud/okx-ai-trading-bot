package com.example.quant.observability;

import static com.example.quant.observability.ScanResearchWriter.Stage.*;
import static org.assertj.core.api.Assertions.assertThat;

import com.example.quant.config.TradingMode;
import com.example.quant.config.TradingProperties;
import com.example.quant.latency.ExecutionPulse;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

class ScanResearchWriterTest {
    private final DriverManagerDataSource ds = new DriverManagerDataSource(
            "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
    private final JdbcTemplate db = new JdbcTemplate(ds);
    private final ExecutionPulse pulse = new ExecutionPulse();
    private final ConcurrentLinkedQueue<String> metrics = new ConcurrentLinkedQueue<>();

    ScanResearchWriterTest() {
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V97__scan_research_delivery.sql")).execute(ds);
        db.execute("CREATE TABLE sample(id INT AUTO_INCREMENT PRIMARY KEY, stage VARCHAR(32))");
        pulse.observe(new ExecutionPulse.Observer() {
            @Override public void count(String name) { metrics.add(name); }
        });
    }

    private ScanResearchWriter writer() {
        return new ScanResearchWriter(db, new DataSourceTransactionManager(ds),
                new TradingProperties(TradingMode.DEMO, true, 60, false), pulse);
    }

    @Test void rollsBackRowsAndReceiptBeforeRetryAndPreservesFunnelOrder() {
        AtomicInteger attempts = new AtomicInteger();
        try (var writer = writer()) {
            writer.submit("retry", FUNNEL, () -> {
                db.update("INSERT INTO sample(stage) VALUES('snapshot')");
                if (attempts.incrementAndGet() < 3) throw new IllegalStateException("INJECTED_DATABASE_FAULT");
            });
            writer.submit("retry", RISK_SUMMARY, () -> db.update("INSERT INTO sample(stage) VALUES('risk')"));
            writer.submit("retry", RISK_SUMMARY, () -> db.update("INSERT INTO sample(stage) VALUES('duplicate')"));
        }
        assertThat(db.queryForList("SELECT stage FROM sample ORDER BY id", String.class)).containsExactly("snapshot", "risk");
        assertThat(db.queryForObject("SELECT COUNT(*) FROM quant_scan_delivery", Integer.class)).isEqualTo(2);
        assertThat(metrics).containsExactly("scan_archive_retry", "scan_archive_retry",
                "scan_archive_recovered", "scan_archive_duplicate");
    }

    @Test void delayedCommitAndSecondInstanceNeverWriteTheSameStageTwice() throws Exception {
        var held = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var first = writer(); var second = writer()) {
            first.submit("held", SCORE, () -> {
                db.update("INSERT INTO sample(stage) VALUES('first')");
                held.countDown();
                await(release);
            });
            try {
                assertThat(held.await(2, TimeUnit.SECONDS)).isTrue();
                second.submit("held", SCORE, () -> db.update("INSERT INTO sample(stage) VALUES('duplicate')"));
            } finally {
                release.countDown();
            }
        }
        assertThat(db.queryForList("SELECT stage FROM sample", String.class)).isEqualTo(List.of("first"));
        assertThat(metrics).containsExactly("scan_archive_duplicate");
    }

    @Test void overloadIsObservableAndNeverInvokesAnArchiveOnTheScannerThread() throws Exception {
        var held = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        AtomicInteger completed = new AtomicInteger();
        try (var writer = writer()) {
            writer.submit("held", SCORE, () -> { held.countDown(); await(release); });
            try {
                assertThat(held.await(2, TimeUnit.SECONDS)).isTrue();
                for (int i = 0; i < 129; i++) writer.submit("load-" + i, SCORE, completed::incrementAndGet);
                assertThat(completed.get()).isZero();
                assertThat(metrics).containsExactly("scan_archive_overflow");
            } finally {
                release.countDown();
            }
        }
        assertThat(completed.get()).isEqualTo(128);
    }

    @Test void permanentFailureRemainsVisibleAndManualRedeliveryIsPossible() {
        AtomicInteger attempts = new AtomicInteger();
        try (var writer = writer()) {
            writer.submit("invalid", SCORE, () -> {
                attempts.incrementAndGet();
                throw new IllegalStateException("INJECTED_DATABASE_FAULT");
            });
            writer.submit("invalid", SCORE, () -> db.update("INSERT INTO sample(stage) VALUES('redelivered')"));
        }
        assertThat(attempts.get()).isEqualTo(5);
        assertThat(metrics).contains("scan_archive_failed").doesNotContain("scan_archive_duplicate");
        assertThat(db.queryForList("SELECT stage FROM sample", String.class)).containsExactly("redelivered");
    }

    private static void await(CountDownLatch release) {
        try {
            if (!release.await(3, TimeUnit.SECONDS)) throw new IllegalStateException("INJECTED_TIMEOUT");
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(stopped);
        }
    }
}
