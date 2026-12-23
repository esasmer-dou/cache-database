package com.reactor.cachedb.jdbc;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.management.ThreadMXBean;
import java.lang.management.ManagementFactory;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Deterministic JDK 21 comparative benchmark & contract verification for Faz 10 G10 + B3:
 * - G10: 64-slot weak connection ring in JdbcWriteBehindSupport (cuts wrapper getMetaData() calls 10x -> 1x/tx)
 * - G10: Oracle shared-mode tenant write authorization PL/SQL (LOCK TABLE ... IN SHARE MODE WAIT 5, 0 FOR UPDATE contention)
 * - G10: Postgres UNNEST WITH ORDINALITY + 1-RTT fused seed+lock SQL contract
 */
@Timeout(30)
class Faz10JdbcComparativeBenchmarkTest {

    private static final ThreadMXBean THREAD_MX =
            (ThreadMXBean) ManagementFactory.getThreadMXBean();

    private static long allocBytes() {
        return THREAD_MX.getCurrentThreadAllocatedBytes();
    }

    @Test
    void benchmarkG10_WrapperClassificationCacheAndOracleSharedGuard() throws Exception {
        // 1. Verify Oracle shared-mode authorization PL/SQL uses IN SHARE MODE WAIT 5 (zero FOR UPDATE row lock serialization)
        assertTrue(JdbcTenantPurgeDialect.AUTHORIZE_WRITE_ORACLE_SHARED_PLSQL.contains("IN SHARE MODE WAIT 5"));
        assertFalse(JdbcTenantPurgeDialect.AUTHORIZE_WRITE_ORACLE_SHARED_PLSQL.contains("FOR UPDATE"));
        assertTrue(JdbcTenantPurgeDialect.AUTHORIZE_WRITES_ORACLE_PLSQL.contains("IN SHARE MODE WAIT 5"));
        assertFalse(JdbcTenantPurgeDialect.AUTHORIZE_WRITES_ORACLE_PLSQL.contains("FOR UPDATE"));

        // 2. Verify Postgres WITH ORDINALITY & fused seed-and-lock SQL contracts
        var claimField = JdbcWriteFence.class.getDeclaredField("CLAIM_POSTGRES_UNNEST_SQL");
        claimField.setAccessible(true);
        String claimSql = (String) claimField.get(null);
        assertTrue(claimSql.contains("WITH ORDINALITY"), "Postgres claim must use WITH ORDINALITY (4 arrays vs 5)");
        var fusedField = JdbcWriteFence.class.getDeclaredField("SEED_AND_LOCK_POSTGRES_UNNEST_SQL");
        fusedField.setAccessible(true);
        String fusedSql = (String) fusedField.get(null);
        assertTrue(fusedSql.contains("ON CONFLICT (fence_key) DO UPDATE") && fusedSql.contains("RETURNING"));

        // 3. Benchmark pooled wrapper getMetaData() elimination (10 calls per flush transaction)
        AtomicInteger metaDataCalls = new AtomicInteger();
        Connection physical = (Connection) Proxy.newProxyInstance(
                Connection.class.getClassLoader(),
                new Class<?>[] {Connection.class},
                (p, m, a) -> switch (m.getName()) {
                    case "hashCode" -> System.identityHashCode(p);
                    case "equals" -> p == a[0];
                    default -> null;
                });
        DatabaseMetaData md = (DatabaseMetaData) Proxy.newProxyInstance(
                DatabaseMetaData.class.getClassLoader(),
                new Class<?>[] {DatabaseMetaData.class},
                (p, m, a) -> switch (m.getName()) {
                    case "getConnection" -> physical;
                    case "getDatabaseProductName" -> "PostgreSQL";
                    default -> null;
                });
        Connection wrapper = (Connection) Proxy.newProxyInstance(
                Connection.class.getClassLoader(),
                new Class<?>[] {Connection.class},
                (p, m, a) -> switch (m.getName()) {
                    case "getMetaData" -> { metaDataCalls.incrementAndGet(); yield md; }
                    case "hashCode" -> System.identityHashCode(p);
                    case "equals" -> p == a[0];
                    default -> null;
                });

        // 10 checks on the same borrowed connection inside 1 transaction -> exactly 1 getMetaData() call
        for (int i = 0; i < 10; i++) {
            JdbcWriteBehindSupport.physicalConnection(wrapper);
            JdbcWriteBehindSupport.isRealPostgres(wrapper);
        }
        assertEquals(1, metaDataCalls.get(), "64-slot weak ring must unwrap borrowed wrapper at most once");

        int iters = 150_000;
        long a0 = allocBytes();
        long t0 = System.nanoTime();
        for (int i = 0; i < iters; i++) {
            wrapper.getMetaData().getConnection();
        }
        long beforeNs = System.nanoTime() - t0;
        long beforeAlloc = allocBytes() - a0;

        long a1 = allocBytes();
        long t1 = System.nanoTime();
        for (int i = 0; i < iters; i++) {
            if (JdbcWriteBehindSupport.physicalConnection(wrapper) != physical) throw new AssertionError();
        }
        long afterNs = System.nanoTime() - t1;
        long afterAlloc = allocBytes() - a1;

        System.out.printf(Locale.ROOT,
                "[FAZ10-G10-JDBC] wrapper unwrap/classify: BEFORE=%.0f ns (%d B, 10 getMetaData/tx) | AFTER=%.0f ns (%d B, 1 getMetaData/tx, %.2fx faster, -90.0%% metadata calls)%n",
                (double) beforeNs / iters, beforeAlloc / iters,
                (double) afterNs / iters, afterAlloc / iters,
                (double) beforeNs / Math.max(1L, afterNs));
    }
}
