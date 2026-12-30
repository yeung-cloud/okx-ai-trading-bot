package com.example.quant.agent.platform;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import com.example.quant.latency.ExecutionSpan;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import javax.sql.DataSource;
import org.springframework.stereotype.Component;

/** Serialize a user's decision and its durable exchange intent, including across MySQL-backed instances. */
@Component
public class SingleSymbolAccountLock {
    private final DataSource dataSource;
    private static final class Lease {
        final ReentrantLock lock = new ReentrantLock(true);
        int users; // increment and decrement only inside ConcurrentHashMap.compute
    }
    private final ConcurrentHashMap<String,Lease> locks = new ConcurrentHashMap<>();
    private record Held(String owner, Connection session, String legacyKey, String scopedKey, boolean protectionOnly) {}
    private final ThreadLocal<Held> held = new ThreadLocal<>();
    private final com.zaxxer.hikari.HikariDataSource mysqlPool;
    private final Semaphore databaseSlots = new Semaphore(1, true);
    private final Semaphore protectionSlot = new Semaphore(0, true);
    private final Object slotConfigLock = new Object();
    private volatile boolean capacityKnown;

    SingleSymbolAccountLock(DataSource dataSource) {
        this.dataSource = dataSource;
        mysqlPool = dataSource instanceof com.zaxxer.hikari.HikariDataSource pool
                && pool.getJdbcUrl() != null && pool.getJdbcUrl().startsWith("jdbc:mysql:") ? pool : null;
        configureSlots();
    }

    // Hikari can report -1 until the pool is actually started. Take a single ordinary
    // lease then learn the effective capacity after getConnection. No pool setting is changed.
    private void configureSlots() {
        if (mysqlPool == null || capacityKnown) return;
        int max = mysqlPool.getMaximumPoolSize();
        if (max <= 0) return;
        synchronized (slotConfigLock) {
            if (capacityKnown) return;
            int normal = Math.max(1, (max - 2) / 2);
            if (normal > 1) databaseSlots.release(normal - 1);
            // Allow one additional protective lease only when both its JDBC session
            // and a work connection fit alongside the original normal allowance.
            if (max >= 2 * normal + 2) protectionSlot.release();
            capacityKnown = true;
        }
    }

    private Semaphore acquireSlot(int timeoutSeconds) throws InterruptedException {
        configureSlots();
        if (com.example.quant.crypto.OkxRequestPriority.protecting()) {
            if (databaseSlots.tryAcquire(0, TimeUnit.MILLISECONDS)) return databaseSlots;
            if (protectionSlot.tryAcquire()) return protectionSlot;
        }
        return databaseSlots.tryAcquire(timeoutSeconds > 0 ? timeoutSeconds * 1000L : 250L, TimeUnit.MILLISECONDS)
                ? databaseSlots : null;
    }

    public <T> T run(String owner, Supplier<T> work) {
        return runWithTimeout(owner, 0, work);
    }

    public <T> T runWaiting(String owner, int timeoutSeconds, Supplier<T> work) {
        return runWithTimeout(owner, Math.max(0, timeoutSeconds), work);
    }

    private <T> T runWithTimeout(String owner, int timeoutSeconds, Supplier<T> work) {
        if (owner == null || owner.isBlank()) return null;
        Held current = held.get();
        if (current != null) return current.owner().equals(owner) ? work.get() : null;
        Lease lease = locks.compute(owner,(key,prior) -> {
            var active = prior == null ? new Lease() : prior;
            active.users++;
            return active;
        });
        try {
            return underLocalLock(lease.lock,owner,timeoutSeconds,work);
        } finally {
            locks.compute(owner,(key,active) -> --active.users == 0 ? null : active);
        }
    }

    private <T> T underLocalLock(ReentrantLock local, String owner, int timeoutSeconds, Supplier<T> work) {
        boolean acquired;
        long started=System.nanoTime();
        try {
            acquired = timeoutSeconds > 0
                    ? local.tryLock(timeoutSeconds, TimeUnit.SECONDS)
                    : local.tryLock();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return null;
        }
        ExecutionSpan.stage("lock_wait",System.nanoTime()-started);
        if (!acquired) return null;
        Semaphore slot = null;
        try {
            if (mysqlPool != null) {
                long wait = System.nanoTime();
                try {
                    slot = acquireSlot(timeoutSeconds);
                    if (slot == null) return null;
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return null;
                } finally {
                    ExecutionSpan.stage("lock_wait", System.nanoTime() - wait);
                }
            }
            try (Connection connection = dataSource.getConnection()) {
                configureSlots();
                if ("MySQL".equalsIgnoreCase(connection.getMetaData().getDatabaseProductName()))
                    return runWithMysqlLock(connection, owner, timeoutSeconds, slot == protectionSlot, work);
            }
            // Local-only dialects need the JVM lock, but no idle JDBC lease during exchange I/O.
            return execute(new Held(owner,null,null,null,slot == protectionSlot),work);
        } catch (SQLException ex) {
            throw new IllegalStateException("Single-symbol account lock unavailable", ex);
        } finally {
            if (slot != null) slot.release();
            local.unlock();
        }
    }

    /** A detached or reconnected MySQL session no longer proves exclusive ownership. */
    public void requireEntryLease(String owner) {
        var lease = held.get();
        if (lease == null || !lease.owner().equals(owner)) throw new IllegalStateException("ACCOUNT_ENTRY_LEASE_MISSING");
        if (lease.protectionOnly()) throw new IllegalStateException("ACCOUNT_PROTECTION_LEASE_ONLY");
        if (lease.session() == null) return;
        long started = System.nanoTime();
        try {
            String check = "SELECT IS_USED_LOCK(?) = CONNECTION_ID()";
            if (!lockFunction(lease.session(), check, lease.legacyKey())
                    || (lease.scopedKey() != null && !lockFunction(lease.session(), check, lease.scopedKey())))
                throw new IllegalStateException("ACCOUNT_ENTRY_LEASE_LOST");
        } catch (SQLException unavailable) {
            throw new IllegalStateException("ACCOUNT_ENTRY_LEASE_UNKNOWN", unavailable);
        } finally {
            ExecutionSpan.stage("database",System.nanoTime()-started);
        }
    }

    private <T> T execute(Held lease,Supplier<T> work) {
        held.set(lease);
        try { return work.get(); }
        finally { held.remove(); }
    }

    private <T> T runWithMysqlLock(Connection connection, String owner, int timeoutSeconds,
                                   boolean protectionOnly, Supplier<T> work) throws SQLException {
        String catalog = connection.getCatalog();
        String legacy = lockName(owner);
        String scoped = catalog == null || catalog.isBlank() ? null : lockName(catalog + "\0" + owner);
        // During a rolling upgrade, serialize with both owner-only and catalog-scoped peers.
        // Always take the owner lock first. The same session releases both in reverse order.
        try (var session = new MysqlSession(connection);
             var first = session.acquire(legacy, timeoutSeconds)) {
            if (first == null) return null;
            var lease = new Held(owner, connection, legacy, scoped, protectionOnly);
            if (scoped == null) return execute(lease, work);
            try (var second = session.acquire(scoped, timeoutSeconds)) {
                return second == null ? null : execute(lease, work);
            }
        }
    }

    private static String lockName(String scope) {
        return "quant:ss:" + UUID.nameUUIDFromBytes(scope.getBytes(StandardCharsets.UTF_8));
    }

    @FunctionalInterface
    private interface NamedLock extends AutoCloseable {
        @Override void close() throws SQLException;
    }

    private final class MysqlSession implements AutoCloseable {
        private final Connection connection;
        private boolean uncertain;

        MysqlSession(Connection connection) { this.connection = connection; }

        NamedLock acquire(String name, int timeoutSeconds) throws SQLException {
            long started = System.nanoTime();
            uncertain = true;
            try {
                boolean acquired = acquireMysqlLock(connection, name, timeoutSeconds);
                uncertain = false;
                return acquired ? () -> release(name) : null;
            } finally {
                ExecutionSpan.stage("lock_wait", System.nanoTime() - started);
            }
        }

        private void release(String name) throws SQLException {
            boolean priorFailure = uncertain;
            uncertain = true;
            if (!lockFunction(connection, "SELECT RELEASE_LOCK(?)", name))
                throw new IllegalStateException("Lost single-symbol account lock");
            uncertain = priorFailure;
        }

        @Override public void close() throws SQLException {
            // Even a successful release of the first lock cannot clear an ambiguous second operation.
            if (!uncertain) return;
            if (dataSource instanceof com.zaxxer.hikari.HikariDataSource pool) pool.evictConnection(connection);
            else connection.abort(Runnable::run);
        }
    }

    private boolean acquireMysqlLock(Connection connection, String name, int timeoutSeconds) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("SELECT GET_LOCK(?, ?)")) {
            statement.setString(1, name);
            statement.setInt(2, timeoutSeconds);
            try (ResultSet rows = statement.executeQuery()) {
                if (!rows.next()) throw new SQLException("No account lock response");
                int result = rows.getInt(1);
                if (rows.wasNull() || (result != 0 && result != 1)) throw new SQLException("Unknown account lock state");
                return result == 1;
            }
        }
    }

    private boolean lockFunction(Connection connection, String sql, String name) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, name);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() && rows.getInt(1) == 1;
            }
        }
    }
}
