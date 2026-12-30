package com.example.quant.agent.platform;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class SingleSymbolAccountLockTest {
    private final DataSource source = mock(DataSource.class);
    private final Connection connection = mock(Connection.class);
    private final SingleSymbolAccountLock lock = new SingleSymbolAccountLock(source);

    private void dialect(String product) throws Exception {
        var metadata = mock(DatabaseMetaData.class);
        when(source.getConnection()).thenReturn(connection);
        when(connection.getMetaData()).thenReturn(metadata);
        when(metadata.getDatabaseProductName()).thenReturn(product);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans={false,true})
    void independentOwnerProtectionCanUseReservedCapacityAfterTheNormalMysqlLimit(boolean lazy) throws Exception {
        // Pool and JDBC sessions are mocks. No MySQL server is contacted.
        var pool = mock(com.zaxxer.hikari.HikariDataSource.class);
        var ready = new AtomicBoolean(!lazy);
        when(pool.getJdbcUrl()).thenReturn("jdbc:mysql://fixture.invalid/mock");
        when(pool.getMaximumPoolSize()).thenAnswer(i -> ready.get() ? 10 : -1);
        var opened = new java.util.concurrent.atomic.AtomicInteger();
        when(pool.getConnection()).thenAnswer(i -> {
            opened.incrementAndGet();
            ready.set(true);
            var conn = mock(Connection.class);
            var metadata = mock(DatabaseMetaData.class);
            when(conn.getMetaData()).thenReturn(metadata);
            when(metadata.getDatabaseProductName()).thenReturn("MySQL");
            when(conn.prepareStatement(anyString())).thenAnswer(call -> {
                var query = mock(PreparedStatement.class);
                var row = mock(ResultSet.class);
                when(query.executeQuery()).thenReturn(row);
                when(row.next()).thenReturn(true);
                when(row.getInt(1)).thenReturn(1);
                return query;
            });
            return conn;
        });
        var shared = new SingleSymbolAccountLock(pool);
        var workers = java.util.concurrent.Executors.newFixedThreadPool(4);
        var release = new java.util.concurrent.CountDownLatch(1);
        var entries = new java.util.ArrayList<java.util.concurrent.Future<Boolean>>();
        try {
            for (int i=0; i<4; i++) {
                String owner="normal-"+i;
                var acquired=new java.util.concurrent.CountDownLatch(1);
                entries.add(workers.submit(() -> shared.run(owner, () -> {
                    shared.requireEntryLease(owner);
                    acquired.countDown();
                    try { return release.await(6,java.util.concurrent.TimeUnit.SECONDS); }
                    catch (InterruptedException ex) { throw new AssertionError(ex); }
                })));
                assertTrue(acquired.await(1,java.util.concurrent.TimeUnit.SECONDS), "normal slot "+i);
            }
            assertNull(shared.run("extra",() -> fail("reserved capacity cannot take a normal job")));
            try (var priority = com.example.quant.crypto.OkxRequestPriority.protection(true)) {
                assertNull(shared.run("normal-0",() -> fail("cannot overlap one owner")));
                long start = System.nanoTime();
                var result = shared.run("protected",() -> {
                    assertThrows(IllegalStateException.class, () -> shared.requireEntryLease("protected"));
                    return "closed";
                });
                System.out.println("SIMULATED_PROTECTION_LOCK ns="+(System.nanoTime()-start)+" result="+result);
                assertEquals("closed",result);
                assertThrows(IllegalArgumentException.class, () -> shared.run("another",() -> {
                    throw new IllegalArgumentException("fixture");
                }));
                assertEquals("recovered",shared.run("next",() -> "recovered"));
            }
            assertEquals(7,opened.get());
        } finally {
            release.countDown();
            workers.shutdown();
            assertTrue(workers.awaitTermination(5,java.util.concurrent.TimeUnit.SECONDS));
        }
        for (var entry:entries) assertTrue(entry.get());
        assertEquals("restored",shared.run("extra",() -> "restored"));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"acquire","release","unproven"})
    void anUnconfirmedMysqlSessionMustNotGoBackToThePool(String phase) throws Exception {
        dialect("MySQL");
        var pool = mock(com.zaxxer.hikari.HikariDataSource.class);
        when(pool.getJdbcUrl()).thenReturn("jdbc:mysql://fixture.invalid/mock");
        when(pool.getMaximumPoolSize()).thenReturn(8);
        when(pool.getConnection()).thenReturn(connection);
        var acquire = function("SELECT GET_LOCK(?, ?)",1);
        var release = function("SELECT RELEASE_LOCK(?)",phase.equals("unproven") ? 0 : 1);
        if (phase.equals("acquire")) when(acquire.executeQuery()).thenThrow(new java.sql.SQLException("lost"));
        if (phase.equals("release")) when(release.executeQuery()).thenThrow(new java.sql.SQLException("lost"));
        var ran = new AtomicBoolean();
        var isolated = new SingleSymbolAccountLock(pool);
        assertThrows(IllegalStateException.class, () -> isolated.run("alice",() -> ran.getAndSet(true)));
        assertEquals(!phase.equals("acquire"),ran.get());
        var calls = inOrder(pool,connection);
        calls.verify(pool).evictConnection(connection);
        calls.verify(connection).close();
        assertThrows(IllegalStateException.class, () -> isolated.requireEntryLease("alice"));
    }

    private static String key(String scope) {
        return "quant:ss:" + java.util.UUID.nameUUIDFromBytes(scope.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    @Test void oldInstanceHoldingOwnerKeyBlocksCatalogInstance() throws Exception {
        dialect("MySQL");
        when(connection.getCatalog()).thenReturn("demo");
        var acquire = function("SELECT GET_LOCK(?, ?)", 1);
        var row = acquire.executeQuery();
        var names = new java.util.ArrayList<String>();
        doAnswer(i -> { names.add(i.getArgument(1)); return null; }).when(acquire).setString(eq(1),anyString());
        when(row.getInt(1)).thenAnswer(i -> names.get(names.size()-1).equals(key("alice")) ? 0 : 1);
        function("SELECT RELEASE_LOCK(?)", 1);
        assertNull(lock.run("alice", () -> fail("legacy instance still owns account")));
        assertEquals(java.util.List.of(key("alice")),names);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans={true,false})
    void secondLockFailureReleasesLegacyAndDiscardsOnlyUncertainSession(boolean ambiguous) throws Exception {
        dialect("MySQL");
        when(connection.getCatalog()).thenReturn("live");
        var acquire = function("SELECT GET_LOCK(?, ?)",1);
        var row = acquire.executeQuery();
        var release = function("SELECT RELEASE_LOCK(?)",1);
        if (ambiguous) {
            when(acquire.executeQuery()).thenReturn(row).thenThrow(new java.sql.SQLException("lost"));
            assertThrows(IllegalStateException.class, () -> lock.run("alice", () -> fail("unknown lease")));
            verify(connection).abort(any());
        } else {
            when(row.getInt(1)).thenReturn(1,0);
            assertNull(lock.run("alice", () -> fail("busy scoped lease")));
            verify(connection,never()).abort(any());
        }
        verify(release).setString(1,key("alice"));
        verify(release).executeQuery();
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"legacy","catalog","neither"})
    void catalogLeaseChecksBothKeysAndReleasesInReverse(String lost) throws Exception {
        dialect("MySQL");
        when(connection.getCatalog()).thenReturn("live");
        var acquire = function("SELECT GET_LOCK(?, ?)",1);
        var check = function("SELECT IS_USED_LOCK(?) = CONNECTION_ID()",1);
        var release = function("SELECT RELEASE_LOCK(?)",1);
        when(check.executeQuery().getInt(1)).thenReturn(lost.equals("legacy") ? 0 : 1, lost.equals("catalog") ? 0 : 1);
        String legacy=key("alice"), scoped=key("live\0alice");
        assertTrue(lock.run("alice", () -> {
            if (lost.equals("neither")) lock.requireEntryLease("alice");
            else assertEquals("ACCOUNT_ENTRY_LEASE_LOST",assertThrows(IllegalStateException.class,
                    () -> lock.requireEntryLease("alice")).getMessage());
            return true;
        }));
        var calls = inOrder(acquire,check,release);
        calls.verify(acquire).setString(1,legacy);
        calls.verify(acquire).setString(1,scoped);
        calls.verify(check).setString(1,legacy);
        if (!lost.equals("legacy")) calls.verify(check).setString(1,scoped);
        calls.verify(release).setString(1,scoped);
        calls.verify(release).setString(1,legacy);
    }

    @Test void failedScopedReleaseStillReleasesLegacyAndPreservesBusinessError() throws Exception {
        dialect("MySQL");
        when(connection.getCatalog()).thenReturn("live");
        function("SELECT GET_LOCK(?, ?)",1);
        var release = function("SELECT RELEASE_LOCK(?)",1);
        var row = release.executeQuery();
        when(release.executeQuery()).thenThrow(new java.sql.SQLException("lost")).thenReturn(row);
        var failure = new IllegalArgumentException("business");
        assertSame(failure, assertThrows(IllegalArgumentException.class, () -> lock.run("alice", () -> {throw failure;})));
        assertEquals(1,failure.getSuppressed().length);
        verify(release).setString(1,key("alice"));
        verify(connection).abort(any());
    }

    @Test void newExposureRequiresTheOriginalMysqlSessionUpToSubmission() throws Exception {
        dialect("MySQL");
        var acquire = function("SELECT GET_LOCK(?, ?)", 1);
        var ownership = function("SELECT IS_USED_LOCK(?) = CONNECTION_ID()", 1);
        var release = function("SELECT RELEASE_LOCK(?)", 1);
        assertThrows(IllegalStateException.class, () -> lock.requireEntryLease("alice"));
        assertTrue(lock.run("alice", () -> {
            lock.requireEntryLease("alice");
            assertThrows(IllegalStateException.class, () -> lock.requireEntryLease("bob"));
            try {
                var result = ownership.executeQuery();
                when(result.getInt(1)).thenReturn(0);
                assertEquals("ACCOUNT_ENTRY_LEASE_LOST",
                        assertThrows(IllegalStateException.class, () -> lock.requireEntryLease("alice")).getMessage());
                when(ownership.executeQuery()).thenThrow(new java.sql.SQLException("disconnected"));
                assertEquals("ACCOUNT_ENTRY_LEASE_UNKNOWN",
                        assertThrows(IllegalStateException.class, () -> lock.requireEntryLease("alice")).getMessage());
            } catch (java.sql.SQLException e) { throw new AssertionError(e); }
            return true;
        }));
        assertThrows(IllegalStateException.class, () -> lock.requireEntryLease("alice"));
        verify(source).getConnection();
        var keys = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(acquire).setString(eq(1),keys.capture());
        verify(ownership,times(3)).setString(1,keys.getValue());
        verify(release).setString(1,keys.getValue());
    }

    @Test void localLeaseDoesNotReopenAnIdleConnectionAtSubmission() throws Exception {
        dialect("H2");
        assertEquals(1,lock.run("alice", () -> {
            lock.requireEntryLease("alice");
            return 1;
        }).intValue());
        assertThrows(IllegalStateException.class, () -> lock.requireEntryLease("alice"));
        verify(source).getConnection();
        verify(connection, never()).prepareStatement(anyString());
    }

    @Test void returnsUnusedH2ConnectionBeforeWorkingUnderLocalLock() throws Exception {
        dialect("H2");
        var closed = new AtomicBoolean();
        doAnswer(call -> { closed.set(true); return null; }).when(connection).close();
        assertTrue(lock.run("alice", closed::get));
        verify(connection).close();
        verify(connection, never()).prepareStatement(anyString());
    }

    private PreparedStatement function(String sql, int result) throws Exception {
        var statement = mock(PreparedStatement.class);
        var row = mock(ResultSet.class);
        when(connection.prepareStatement(sql)).thenReturn(statement);
        when(statement.executeQuery()).thenReturn(row);
        when(row.next()).thenReturn(true);
        when(row.getInt(1)).thenReturn(result);
        return statement;
    }

    @Test void mysqlHoldsTheSameConnectionUntilReleaseEvenIfWorkFails() throws Exception {
        dialect("MySQL");
        var acquire = function("SELECT GET_LOCK(?, ?)", 1);
        var release = function("SELECT RELEASE_LOCK(?)", 1);
        var expected = new IllegalStateException("rejected");
        var work = mock(Runnable.class);
        assertSame(expected, assertThrows(IllegalStateException.class, () -> lock.run("alice", () -> {
            work.run();
            throw expected;
        })));
        var ordered = inOrder(acquire, work, release, connection);
        ordered.verify(acquire).executeQuery();
        ordered.verify(work).run();
        ordered.verify(release).executeQuery();
        ordered.verify(connection).close();
        verify(source).getConnection();
    }

    @Test void nestedOwnerReusesOneLeaseAndRejectsCrossOwnerNesting() throws Exception {
        dialect("MySQL");
        var acquire = function("SELECT GET_LOCK(?, ?)",1);
        var release = function("SELECT RELEASE_LOCK(?)",1);
        assertEquals(7, lock.run("Aa",() -> {
            assertNull(lock.run("BB",() -> fail("hash collision must not reuse the owner's lock")));
            return lock.run("Aa", () -> Integer.valueOf(7));
        }).intValue());
        verify(source).getConnection();
        verify(acquire).executeQuery();
        verify(release).executeQuery();
    }

    @Test void hashCollisionDoesNotBlockOtherOwner() throws Exception {
        dialect("H2");
        var done = new java.util.concurrent.CompletableFuture<Boolean>();
        assertTrue(lock.run("Aa",() -> {
            Thread peer = new Thread(() -> {
                try {
                    assertNull(lock.run("Aa",() -> Boolean.TRUE));
                    done.complete(lock.run("BB",() -> Boolean.TRUE));
                } catch (Throwable t) { done.completeExceptionally(t); }
            });
            peer.start();
            return done.orTimeout(3,java.util.concurrent.TimeUnit.SECONDS).join();
        }));
    }

    @Test void busyMysqlLockNeverFallsBackToLocalWork() throws Exception {
        dialect("MySQL");
        function("SELECT GET_LOCK(?, ?)", 0);
        assertNull(lock.run("alice", () -> fail("unexpected local execution")));
        verify(connection, never()).prepareStatement(contains("RELEASE_LOCK"));
        verify(connection).close();
    }
}
