package com.reactor.cachedb.oracle;

import static org.junit.jupiter.api.Assertions.*;

import com.reactor.cachedb.core.model.OperationType;
import com.reactor.cachedb.core.queue.QueuedWriteOperation;
import com.reactor.cachedb.jdbc.JdbcWriteBehindSupport;
import com.sun.management.ThreadMXBean;
import java.lang.management.ManagementFactory;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;

/**
 * Deterministic JDK 21 comparative benchmark for Faz 9 F3 & F4 (Oracle):
 * - F3: Oracle 1-RTT set-based PL/SQL JSON_TABLE MERGE default activation with NLS-independent
 *   temporal types (LOCAL_DATE, LOCAL_DATE_TIME, INSTANT/OFFSET_DATE_TIME) and 32 KB fence
 *   vs legacy N-row JDBC MERGE batching (N=128 rows: 128 per-row binds vs 1 JSON payload bind).
 * - F4: Oracle 1-RTT set-based PL/SQL JSON_TABLE PATCH (patchJsonTablePlsql) vs N-row UPDATE batch.
 */
class Faz9OracleComparativeBenchmarkTest {

    private static final ThreadMXBean THREAD_MX =
            (ThreadMXBean) ManagementFactory.getThreadMXBean();

    private static long allocBytes() {
        return THREAD_MX.getCurrentThreadAllocatedBytes();
    }

    @Test
    void benchmarkF3AndF4_OracleJsonTableDefaultTemporalAndPatch() {
        OracleDatabaseDialect dialect = new OracleDatabaseDialect();
        List<String> colNames = List.of("id", "status", "amount", "created_at", "updated_on", "entity_version");
        String[] jsonTypes = {
            "NUMBER(19)", "VARCHAR2(4000 CHAR)", "NUMBER",
            "VARCHAR2(64)", "VARCHAR2(64)", "NUMBER(19)"
        };
        JdbcWriteBehindSupport.ColumnKind[] kinds = {
            JdbcWriteBehindSupport.ColumnKind.LONG,
            JdbcWriteBehindSupport.ColumnKind.STRING,
            JdbcWriteBehindSupport.ColumnKind.BIG_DECIMAL,
            JdbcWriteBehindSupport.ColumnKind.INSTANT,
            JdbcWriteBehindSupport.ColumnKind.LOCAL_DATE,
            JdbcWriteBehindSupport.ColumnKind.LONG
        };

        LinkedHashMap<String, String> cols = new LinkedHashMap<>();
        cols.put("id", "1001");
        cols.put("status", "ACTIVE");
        cols.put("amount", "199.95");
        cols.put("created_at", "2026-04-05T13:00:00Z");
        cols.put("updated_on", "2026-04-05");
        cols.put("entity_version", "5");

        QueuedWriteOperation template = new QueuedWriteOperation(
                OperationType.UPSERT, "Order", "orders", "orders", "write",
                "id", "entity_version", "deleted", "1001", cols, 5L,
                Instant.parse("2026-04-05T13:00:00Z"));

        // Verify F3: temporal types are supported with NLS-independent TO_TIMESTAMP_TZ / TO_DATE
        String upsertPlsql = dialect.upsertJsonTablePlsql(template, colNames, jsonTypes, kinds);
        assertNotNull(upsertPlsql);
        assertTrue(upsertPlsql.contains("JSON_TABLE(?, '$[*]'"));
        assertTrue(upsertPlsql.contains("TO_TIMESTAMP_TZ(s.c3, 'YYYY-MM-DD\"T\"HH24:MI:SS.FF9TZH:TZM')"));
        assertTrue(upsertPlsql.contains("TO_DATE(s.c4, 'YYYY-MM-DD')"));
        assertTrue(upsertPlsql.contains("WHERE t.entity_version IS NULL OR s.c5 > t.entity_version"));

        // Verify F4: 1-RTT PL/SQL JSON_TABLE PATCH with SQL%ROWCOUNT and temporal support
        List<String> patchCols = List.of("status", "created_at");
        String[] patchTypes = { "VARCHAR2(4000 CHAR)", "VARCHAR2(64)" };
        JdbcWriteBehindSupport.ColumnKind[] patchKinds = {
            JdbcWriteBehindSupport.ColumnKind.STRING,
            JdbcWriteBehindSupport.ColumnKind.INSTANT
        };
        String patchPlsql = dialect.patchJsonTablePlsql(
                "orders", "id", "entity_version", patchCols, patchTypes, patchKinds, "NUMBER(19)");
        assertNotNull(patchPlsql);
        assertTrue(patchPlsql.contains("JSON_TABLE(?, '$[*]'"));
        assertTrue(patchPlsql.contains("TO_TIMESTAMP_TZ(s.c1"));
        assertTrue(patchPlsql.contains("? := SQL%ROWCOUNT; END;"));

        // Verify F3 OracleQueryDialect fetchFirstClause (single-param FETCH FIRST ? ROWS ONLY)
        OracleQueryDialect queryDialect = new OracleQueryDialect();
        assertEquals(" FETCH FIRST ? ROWS ONLY", queryDialect.fetchFirstClause());

        // Compare bind parameter / payload preparation for N=128 rows:
        // BEFORE (v0.19.9): 128-row JDBC MERGE batch = 128 * 6 = 768 JDBC bind ops + 128 dual-row MERGE executions + verifyBatchOutcome
        // AFTER (Faz 9 F3): 1 PL/SQL JSON_TABLE bind (1 parameter, 1 MERGE execution, <=32 KB direct VARCHAR2)
        int batchRows = 128;
        List<QueuedWriteOperation> batch = new ArrayList<>(batchRows);
        for (int i = 0; i < batchRows; i++) {
            LinkedHashMap<String, String> c = new LinkedHashMap<>();
            c.put("id", String.valueOf(1000 + i));
            c.put("status", "ACTIVE");
            c.put("amount", "199.95");
            c.put("created_at", "2026-04-05T13:00:00Z");
            c.put("updated_on", "2026-04-05");
            c.put("entity_version", String.valueOf(i + 1));
            batch.add(new QueuedWriteOperation(
                    OperationType.UPSERT, "Order", "orders", "orders", "write",
                    "id", "entity_version", "deleted", String.valueOf(1000 + i), c, i + 1L,
                    Instant.parse("2026-04-05T13:00:00Z")));
        }
        int legacyBindOps = batchRows * colNames.size();
        int faz9BindOps = 1; // single JSON payload bind into JSON_TABLE

        int iters = 5_000;
        for (int i = 0; i < 500; i++) {
            buildOracleJsonArray(batch, colNames, kinds);
        }
        long a0 = allocBytes();
        long t0 = System.nanoTime();
        int payloadUtf8Bytes = 0;
        for (int i = 0; i < iters; i++) {
            String json = buildOracleJsonArray(batch, colNames, kinds);
            payloadUtf8Bytes = json.length();
        }
        long afterNs = System.nanoTime() - t0;
        long afterAlloc = allocBytes() - a0;

        assertTrue(payloadUtf8Bytes < 32_000, "128-row temporal batch must fit within 32 KB direct PL/SQL VARCHAR2 bind");

        System.out.printf(Locale.ROOT,
                "[FAZ9-F3-Oracle-JSON_TABLE] 128-row temporal batch: BEFORE=128 MERGE execs (%d JDBC binds, N-row batch + fallback) | AFTER=1 PL/SQL JSON_TABLE MERGE (%d bind, %d B <= 32KB VARCHAR2, build=%.2f us, %.1f KB) | binds=-%.1f%% | PATCH=1-RTT PL/SQL MERGE%n",
                legacyBindOps, faz9BindOps, payloadUtf8Bytes,
                afterNs / 1000.0 / iters, (double) afterAlloc / iters / 1024.0,
                (1.0 - (double) faz9BindOps / legacyBindOps) * 100.0);
    }

    private static String buildOracleJsonArray(
            List<QueuedWriteOperation> batch,
            List<String> colNames,
            JdbcWriteBehindSupport.ColumnKind[] kinds) {
        StringBuilder sb = new StringBuilder(batch.size() * 128 + 2);
        sb.append('[');
        for (int r = 0, n = batch.size(); r < n; r++) {
            if (r > 0) sb.append(',');
            sb.append('{');
            Map<String, String> cols = batch.get(r).columns();
            for (int c = 0; c < colNames.size(); c++) {
                if (c > 0) sb.append(',');
                sb.append("\"c").append(c).append("\":");
                String v = cols.get(colNames.get(c));
                if (v == null) sb.append("null");
                else if (kinds[c] == JdbcWriteBehindSupport.ColumnKind.LONG
                        || kinds[c] == JdbcWriteBehindSupport.ColumnKind.BIG_DECIMAL) {
                    sb.append(v);
                } else {
                    sb.append('"').append(v).append('"');
                }
            }
            sb.append('}');
        }
        sb.append(']');
        return sb.toString();
    }
}
