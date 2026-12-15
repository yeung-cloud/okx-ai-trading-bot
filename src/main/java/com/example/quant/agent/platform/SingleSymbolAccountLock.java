package com.example.quant.agent.platform;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import javax.sql.DataSource;
import org.springframework.stereotype.Component;

/** Serialize a user's decision and its durable exchange intent, including across MySQL-backed instances. */
@Component
public class SingleSymbolAccountLock {
    private final DataSource dataSource;
    private final ReentrantLock[] locks = new ReentrantLock[64];

    SingleSymbolAccountLock(DataSource dataSource) {
        this.dataSource = dataSource;
        for (int i = 0; i < locks.length; i++) locks[i] = new ReentrantLock();
    }

    public <T> T run(String owner, Supplier<T> work) {
        return runWithTimeout(owner, 0, work);
    }

    <T> T runWaiting(String owner, int timeoutSeconds, Supplier<T> work) {
        return runWithTimeout(owner, Math.max(0, timeoutSeconds), work);
    }

    private <T> T runWithTimeout(String owner, int timeoutSeconds, Supplier<T> work) {
        ReentrantLock local = locks[Math.floorMod(owner.hashCode(), locks.length)];
        boolean acquired;
        try {
            acquired = timeoutSeconds > 0
                    ? local.tryLock(timeoutSeconds, TimeUnit.SECONDS)
                    : local.tryLock();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return null;
        }
        if (!acquired) return null;
        try (Connection connection = dataSource.getConnection()) {
            if (!"MySQL".equalsIgnoreCase(connection.getMetaData().getDatabaseProductName())) {
                return work.get();
            }
            String name = "quant:ss:" + UUID.nameUUIDFromBytes(owner.getBytes(StandardCharsets.UTF_8));
            if (!acquireMysqlLock(connection, name, timeoutSeconds)) return null;
            try {
                return work.get();
            } finally {
                if (!lockFunction(connection, "SELECT RELEASE_LOCK(?)", name)) {
                    throw new IllegalStateException("Lost single-symbol account lock");
                }
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Single-symbol account lock unavailable", ex);
        } finally {
            local.unlock();
        }
    }

    private boolean acquireMysqlLock(Connection connection, String name, int timeoutSeconds) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("SELECT GET_LOCK(?, ?)")) {
            statement.setString(1, name);
            statement.setInt(2, timeoutSeconds);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() && rows.getInt(1) == 1;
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
