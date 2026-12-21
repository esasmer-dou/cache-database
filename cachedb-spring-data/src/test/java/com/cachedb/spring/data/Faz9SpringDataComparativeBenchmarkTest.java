package com.reactor.cachedb.spring.data;

import static org.junit.jupiter.api.Assertions.*;

import com.reactor.cachedb.core.model.EntityCodec;
import com.reactor.cachedb.core.model.EntityMetadata;
import com.reactor.cachedb.core.model.RelationDefinition;
import com.reactor.cachedb.core.query.QueryFilter;
import com.reactor.cachedb.core.query.QuerySort;
import com.reactor.cachedb.core.query.QuerySpec;
import com.reactor.cachedb.core.repository.WindowCursor;
import com.sun.management.ThreadMXBean;
import java.lang.management.ManagementFactory;
import java.util.*;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

/**
 * Deterministic JDK 21 comparative benchmark for Faz 9 F14 Spring Data:
 * Single-borrow 3-stage windowFingerprintChecked vs legacy multi-borrow contractChecked + contractFingerprintUncached.
 */
class Faz9SpringDataComparativeBenchmarkTest {

    private static final ThreadMXBean THREAD_MX =
            (ThreadMXBean) ManagementFactory.getThreadMXBean();

    private static long allocBytes() {
        return THREAD_MX.getCurrentThreadAllocatedBytes();
    }

    record Row(Long id, String status, String region) {}

    @Test
    void benchmarkF14_SingleBorrowWindowFingerprintChecked() {
        EntityMetadata<Row, Long> meta = new EntityMetadata<>() {
            @Override public String entityName() { return "Row"; }
            @Override public String tableName() { return "rows"; }
            @Override public String redisNamespace() { return "rows"; }
            @Override public Class<Row> entityType() { return Row.class; }
            @Override public String idColumn() { return "id"; }
            @Override public Function<Row, Long> idAccessor() { return Row::id; }
            @Override public List<String> columns() { return List.of("id", "status", "region"); }
            @Override public Map<String, String> columnTypes() {
                return Map.of("id", "java.lang.Long", "status", "java.lang.String", "region", "java.lang.String");
            }
            @Override public List<RelationDefinition> relations() { return List.of(); }
            @Override public Set<String> indexedColumns() { return Set.of("status", "region"); }
        };
        EntityCodec<Row> codec = new EntityCodec<>() {
            @Override public String toRedisValue(Row e) { return ""; }
            @Override public Row fromRedisValue(String s) { return null; }
            @Override public Map<String, Object> toColumns(Row e) { return Map.of(); }
        };

        QuerySpec spec = QuerySpec.ofAndNodes(
                List.of(QueryFilter.eq("status", "ACTIVE"), QueryFilter.eq("region", "EU")),
                List.of(QuerySort.asc("id")), 100, 30);
        List<QuerySort> sorts = spec.sorts();
        String expected = WindowCursor.contractFingerprintUncached(
                SpringDataQueryFingerprint.contractChecked(spec, "RowRepo#find", "global", sorts, meta, codec));
        String actual = SpringDataQueryFingerprint.windowFingerprintChecked(
                spec, "RowRepo#find", "global", sorts, meta, codec, null);
        assertEquals(expected, actual, "Single-borrow windowFingerprintChecked must be byte-identical to legacy");

        int iters = 50_000;
        for (int i = 0; i < 5_000; i++) {
            WindowCursor.contractFingerprintUncached(
                    SpringDataQueryFingerprint.contractChecked(spec, "RowRepo#find", "global", sorts, meta, codec));
            SpringDataQueryFingerprint.windowFingerprintChecked(
                    spec, "RowRepo#find", "global", sorts, meta, codec, null);
        }

        long a0 = allocBytes();
        long t0 = System.nanoTime();
        for (int i = 0; i < iters; i++) {
            String fp = WindowCursor.contractFingerprintUncached(
                    SpringDataQueryFingerprint.contractChecked(spec, "RowRepo#find", "global", sorts, meta, codec));
            if (fp.length() != expected.length()) throw new AssertionError();
        }
        long beforeNs = System.nanoTime() - t0;
        long beforeAlloc = allocBytes() - a0;

        long a1 = allocBytes();
        long t1 = System.nanoTime();
        for (int i = 0; i < iters; i++) {
            String fp = SpringDataQueryFingerprint.windowFingerprintChecked(
                    spec, "RowRepo#find", "global", sorts, meta, codec, null);
            if (fp.length() != expected.length()) throw new AssertionError();
        }
        long afterNs = System.nanoTime() - t1;
        long afterAlloc = allocBytes() - a1;

        System.out.printf(Locale.ROOT,
                "[FAZ9-F14-SpringData] windowFingerprintChecked (%d ops): BEFORE=%.3f us (%.1f B) | AFTER=%.3f us (%.1f B) | speedup=%.2fx | alloc=-%.1f%%%n",
                iters, beforeNs / 1000.0 / iters, (double) beforeAlloc / iters,
                afterNs / 1000.0 / iters, (double) afterAlloc / iters,
                (double) beforeNs / Math.max(1L, afterNs),
                (1.0 - (double) afterAlloc / beforeAlloc) * 100.0);

        assertTrue(afterAlloc < beforeAlloc, "Single-borrow windowFingerprintChecked must reduce heap allocation");
    }
}
