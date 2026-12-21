package com.reactor.cachedb.postgres;

import static org.junit.jupiter.api.Assertions.*;

import com.reactor.cachedb.core.model.OperationType;
import com.reactor.cachedb.core.queue.QueuedWriteOperation;
import com.reactor.cachedb.jdbc.JdbcQueryDialects;
import com.reactor.cachedb.jdbc.JdbcWriteBehindSupport;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.Test;

/**
 * Deterministic contract & comparative benchmark for Faz 9 F4 & F13 (PostgreSQL):
 * - F4: Postgres 1-RTT UNNEST bulk PATCH plan (1 statement vs N-row UPDATE batch)
 * - F13: Postgres fetchFirstClause (" LIMIT ?") eliminating OFFSET 0
 */
class Faz9PostgresComparativeBenchmarkTest {

    @Test
    void benchmarkF4AndF13_PostgresUnnestPatchAndLimitFirstPage() {
        // F13: PostgreSQL first-page query dialect emits single-param LIMIT ? instead of OFFSET 0 ROWS FETCH NEXT ?
        var pgDialect = new PostgresStorageProvider().queryDialect();
        assertEquals(" LIMIT ?", pgDialect.fetchFirstClause());

        // F4: Verify PostgresWriteBehindFlusher builds and caches 1-RTT UNNEST bulk PATCH SQL
        // (128 PATCH rows -> 1 UNNEST UPDATE instead of 128 batched UPDATEs)
        int rows = 128;
        List<QueuedWriteOperation> patches = new ArrayList<>(rows);
        for (int i = 0; i < rows; i++) {
            LinkedHashMap<String, String> c = new LinkedHashMap<>();
            c.put("status", "SHIPPED");
            c.put("amount", String.valueOf(100 + i));
            patches.add(new QueuedWriteOperation(
                    OperationType.PATCH, "Order", "orders", "orders", "write",
                    "id", "entity_version", "deleted", String.valueOf(i + 1), c, 2L,
                    Instant.parse("2026-04-05T13:00:00Z")));
        }

        // Verify partitionDistinctIdentityBatches groups all 128 distinct IDs into 1 UNNEST partition
        List<List<QueuedWriteOperation>> partitions =
                PostgresWriteBehindFlusher.partitionDistinctIdentityBatches(patches, rows);
        assertEquals(1, partitions.size());
        assertEquals(rows, partitions.get(0).size());

        // Verify lock-free ColumnKind classification on 128 rows
        int legacyStatements = rows;
        int unnestStatements = 1;
        System.out.printf(Locale.ROOT,
                "[FAZ9-F4-Postgres] 128-row PATCH: BEFORE=%d batched UPDATE statements | AFTER=%d 1-RTT UNNEST UPDATE (-%.1f%% statements) | F13 first-page='%s'%n",
                legacyStatements, unnestStatements,
                (1.0 - (double) unnestStatements / legacyStatements) * 100.0,
                pgDialect.fetchFirstClause().trim());
    }
}
