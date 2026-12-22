package com.example.quant.observability;

import com.example.quant.config.TradingProperties;
import com.example.quant.latency.ExecutionPulse;
import jakarta.annotation.PreDestroy;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Optional market history only. FIFO keeps the risk statistics behind the initial funnel.
 * Never enqueue trading authority, risk reservations, rejection logs or fill receipts here.
 */
@Component
public class ScanResearchWriter implements AutoCloseable {
    public enum Stage { SCORE, FUNNEL, RISK_SUMMARY }
    private static final Logger log = LoggerFactory.getLogger(ScanResearchWriter.class);
    private final ThreadPoolExecutor worker = new ThreadPoolExecutor(1, 1, 2, TimeUnit.MINUTES,
            new ArrayBlockingQueue<>(128), runnable -> {
                Thread thread = new Thread(runnable, "scan-research-archive");
                thread.setDaemon(true);
                return thread;
            });
    private final TransactionTemplate tx;
    private final JdbcTemplate db;
    private final String venue;
    private final ExecutionPulse pulse;

    public ScanResearchWriter(JdbcTemplate db, PlatformTransactionManager manager,
                              TradingProperties properties, ExecutionPulse pulse) {
        this.db = db;
        this.tx = new TransactionTemplate(manager);
        this.venue = properties.mode().name();
        this.pulse = pulse;
        worker.allowCoreThreadTimeOut(true);
        pulse.watch("scan_archive", worker);
    }

    public void submit(String scanId, Stage stage, Runnable save) {
        long queued = System.nanoTime();
        try {
            worker.execute(() -> {
                pulse.measure("scan_archive_queue", System.nanoTime() - queued);
                deliver(scanId, stage, save);
            });
        } catch (RejectedExecutionException full) {
            pulse.count("scan_archive_overflow");
            log.error("Scan history queue unavailable venue={} scanId={} stage={}", venue, scanId, stage);
        }
    }

    private void deliver(String scanId, Stage stage, Runnable save) {
        for (int attempt = 0; ; attempt++) {
            long started = System.nanoTime();
            try {
                commit(scanId, stage, save);
                if (attempt > 0) pulse.count("scan_archive_recovered");
                return;
            } catch (RuntimeException unavailable) {
                if (attempt == 4 || Thread.currentThread().isInterrupted()) {
                    failed(scanId, stage, unavailable);
                    return;
                }
            } finally {
                pulse.measure("scan_archive", System.nanoTime() - started);
            }
            pulse.count("scan_archive_retry");
            try {
                // No connection or transaction held while backing off.
                Thread.sleep(40L << (2 * attempt));
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
                failed(scanId, stage, stopped);
                return;
            }
        }
    }

    private void commit(String scanId, Stage stage, Runnable save) {
        try {
            tx.executeWithoutResult(status -> {
                db.update("INSERT INTO quant_scan_delivery(venue,scan_id,stage,created_at) VALUES(?,?,?,?)",
                        venue, scanId, stage.name(), Timestamp.from(Instant.now()));
                save.run();
            });
        } catch (DuplicateKeyException conflict) {
            // A previous attempt may have committed even if the caller never received the response.
            var ids = db.queryForList("SELECT scan_id FROM quant_scan_delivery WHERE venue=? AND scan_id=? AND stage=?",
                    String.class, venue, scanId, stage.name());
            if (!ids.contains(scanId)) throw conflict;
            pulse.count("scan_archive_duplicate");
        }
    }

    private void failed(String scanId, Stage stage, Exception failure) {
        pulse.count("scan_archive_failed");
        log.error("Scan history incomplete venue={} scanId={} stage={} failure={}",
                venue, scanId, stage, failure.getClass().getSimpleName());
    }

    @Override @PreDestroy
    public void close() {
        worker.shutdown();
        try {
            if (worker.awaitTermination(5, TimeUnit.SECONDS)) return;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        int pending = worker.shutdownNow().size();
        if (pending != 0) {
            pulse.count("scan_archive_incomplete_shutdown");
            log.error("Scan history stopped with {} pending records venue={}", pending, venue);
        }
    }
}
