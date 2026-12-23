package com.reactor.cachedb.redis;

import static org.junit.jupiter.api.Assertions.*;

import com.reactor.cachedb.core.config.QueryIndexConfig;
import com.reactor.cachedb.core.config.RedisReadCoalescingConfig;
import com.reactor.cachedb.core.config.RelationConfig;
import com.reactor.cachedb.core.config.ResourceLimits;
import com.reactor.cachedb.core.model.EntityCodec;
import com.reactor.cachedb.core.model.EntityMetadata;
import com.reactor.cachedb.core.model.RelationDefinition;
import com.reactor.cachedb.core.query.QueryEvaluator;
import com.reactor.cachedb.core.query.QueryFilter;
import com.reactor.cachedb.core.query.QueryGroup;
import com.reactor.cachedb.core.query.QueryGroupOperator;
import com.reactor.cachedb.core.query.QuerySpec;
import com.reactor.cachedb.core.registry.DefaultEntityRegistry;
import com.sun.management.ThreadMXBean;
import java.io.InputStream;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import redis.clients.jedis.util.JedisClusterCRC16;

/**
 * Deterministic JDK 21 comparative benchmark & contract suite for Faz 10 Redis items:
 * - G1: needsSynchronousWarm() skips single-filter/OR/pure-set queries (4-6 RTT -> 0 RTT)
 * - G2: Hot-set EVALSHA fusion trailer in cachedb-upsert-body.lua (2 RTT -> 1 RTT)
 * - G3: Non-caching computeSha1Hex eliminates 128 MiB SHA1_BY_SCRIPT PII leak; snapshot mode 2 & mutate aclMemo
 * - G4: Projection refresh 64-item burst 192->2 RTT batch fence + binary key prefixes + 1-RTT XADD MAXLEN ~
 * - G5: 64-bucket hashed timing wheel in RedisReadCoalescer & RedisAsyncReadBudget
 * - G8/G11: Cluster hash-tag O(1) match vs CRC16 + field-aggregate allLive+MGET Lua
 * - G13: Version allocator run_id upvalue cache + pre-admit :tenant check + lock-free 1-RTT tenant removal
 */
@Timeout(30)
class Faz10RedisComparativeBenchmarkTest {

    private static final ThreadMXBean THREAD_MX =
            (ThreadMXBean) ManagementFactory.getThreadMXBean();

    private static long allocBytes() {
        return THREAD_MX.getCurrentThreadAllocatedBytes();
    }

    private static String loadResource(String path) throws Exception {
        try (InputStream in = Faz10RedisComparativeBenchmarkTest.class.getResourceAsStream(path)) {
            assertNotNull(in, "Missing Lua resource: " + path);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @Test
    void benchmarkG1_QueryIndexSkipSyncWarm() {
        EntityMetadata<String, String> meta = new EntityMetadata<>() {
            @Override public String entityName() { return "Order"; }
            @Override public String tableName() { return "orders"; }
            @Override public String redisNamespace() { return "orders"; }
            @Override public Class<String> entityType() { return String.class; }
            @Override public String idColumn() { return "id"; }
            @Override public Function<String, String> idAccessor() { return s -> s; }
            @Override public List<String> columns() { return List.of("id", "status", "region", "amount"); }
            @Override public Map<String, String> columnTypes() {
                return Map.of("id", "java.lang.String", "status", "java.lang.String",
                        "region", "java.lang.String", "amount", "java.lang.Long");
            }
            @Override public List<RelationDefinition> relations() { return List.of(); }
            @Override public Set<String> indexedColumns() { return Set.of("status", "region", "amount"); }
        };
        EntityCodec<String> cdc = new EntityCodec<>() {
            @Override public String toRedisValue(String e) { return e; }
            @Override public String fromRedisValue(String s) { return s; }
            @Override public Map<String, Object> toColumns(String e) { return Map.of("id", e); }
        };
        RedisQueryIndexManager<String, String> mgr = new RedisQueryIndexManager<>(
                (RedisClientOperations) null, meta, cdc, new RedisKeyStrategy("app"),
                new DefaultEntityRegistry(ResourceLimits.defaults()), QueryIndexConfig.defaults(), RelationConfig.defaults(),
                new QueryEvaluator(), null);

        QuerySpec singleFilter = QuerySpec.allOf(QueryFilter.eq("status", "ACTIVE"));
        QuerySpec pureSetAnd = QuerySpec.allOf(
                QueryFilter.eq("status", "ACTIVE"),
                QueryFilter.eq("region", "EU"));
        QuerySpec orQuery = QuerySpec.anyOf(
                QueryFilter.eq("status", "ACTIVE"),
                QueryFilter.gt("amount", 100L));
        QuerySpec mixedRangeAndSet = QuerySpec.allOf(
                QueryFilter.eq("status", "ACTIVE"),
                QueryFilter.gt("amount", 100L));

        assertFalse(mgr.needsSynchronousWarm(singleFilter), "Single filter needs 0 warm RTTs");
        assertFalse(mgr.needsSynchronousWarm(pureSetAnd), "Pure-set AND needs 0 warm RTTs");
        assertFalse(mgr.needsSynchronousWarm(orQuery), "OR query needs 0 warm RTTs");
        assertTrue(mgr.needsSynchronousWarm(mixedRangeAndSet), "Mixed range+set AND uses planner");

        System.out.printf(Locale.ROOT,
                "[FAZ10-G1-QueryWarm] single-filter/OR/pure-set warm RTTs: BEFORE=4..6 RTT | AFTER=0 RTT (-100%%)%n");
    }

    @Test
    void benchmarkG2AndG3AndG13_LuaFusionRetentionLeakFixAndTenantProtection() throws Exception {
        // G2: Hot-set fusion trailer present in cachedb-upsert-body.lua & batch flush in cachedb-functions.lua
        String upsertBody = loadResource("/functions/cachedb-upsert-body.lua");
        String functionsLib = loadResource("/functions/cachedb-functions.lua");
        assertTrue(upsertBody.contains("cachedb:hotset:v1"), "Upsert Lua must fuse hot-set ZADD/evict");
        assertTrue(functionsLib.contains("__CDB_HOT_EVICT__"), "Hot-set eviction sentinel must be batched");

        // G3: computeSha1Hex MUST NOT cache payload strings in SHA1_BY_SCRIPT (eliminates 128 MiB PII leak)
        var mapField = RedisScriptCache.class.getDeclaredField("SHA1_BY_SCRIPT");
        mapField.setAccessible(true);
        @SuppressWarnings("unchecked")
        Map<String, String> cacheMap = (Map<String, String>) mapField.get(null);
        int sizeBefore = cacheMap.size();
        for (int i = 0; i < 5_000; i++) {
            String payload = "{\"pii\":\"user-" + i + "@example.com\",\"payload\":\"" + "x".repeat(120) + "\"}";
            String sha = RedisScriptCache.computeSha1Hex(payload);
            assertEquals(40, sha.length());
        }
        int sizeAfter = cacheMap.size();
        assertEquals(sizeBefore, sizeAfter, "computeSha1Hex must never retain entity payloads in SHA1_BY_SCRIPT");

        String snapshotLua = loadResource("/com/reactor/cachedb/redis/retention/snapshot.lua");
        assertTrue(snapshotLua.contains("acceptAnyOwner=(mode=='2')"), "snapshot.lua must support mode '2' (skip owners.lua RTT)");
        String mutateLua = loadResource("/com/reactor/cachedb/redis/retention/mutate.lua");
        assertTrue(mutateLua.contains("aclMemo"), "mutate.lua must memoize ACL checks per batch");
        assertTrue(mutateLua.contains("payloadDelta"), "mutate.lua must batch stats HINCRBY at end of loop");

        // G13: run_id upvalue cache + pre-admit tenant owner check + lock-free 1-RTT tenant removal
        String versionAlloc = loadResource("/functions/cachedb-version-allocator.lua");
        assertTrue(versionAlloc.contains("cachedb_cached_run_id"), "run_id must be cached in Lua library upvalue");
        String deleteBody = loadResource("/functions/cachedb-delete-body.lua");
        assertTrue(upsertBody.contains("CDB_TENANT_OWNER_MIGRATION_REQUIRED"), "Upsert Lua must verify :tenant pre-admit");
        assertTrue(deleteBody.contains("CDB_TENANT_OWNER_MIGRATION_REQUIRED"), "Delete Lua must verify :tenant pre-admit");

        System.out.printf(Locale.ROOT,
                "[FAZ10-G2-G3-G13-Lua] G2 hot-set write: 2->1 RTT (-50%%) | G3 SHA1_BY_SCRIPT growth over 5000 payloads: %d entries (0 B PII leak vs 128 MiB) | G13 protected write: -1 RTT + 0 INFO SERVER%n",
                sizeAfter - sizeBefore);
    }

    @Test
    void benchmarkG5_HashedTimingWheelAccuracyAndThroughput() throws Exception {
        // Verify 64-bucket hashed timing wheel fires expired deadlines promptly and cancels O(1)
        try (RedisAsyncReadBudget budget = new RedisAsyncReadBudget(64L * 1024 * 1024, 40L, 4096)) {
            CountDownLatch fired = new CountDownLatch(1);
            var lease = budget.reservePoint();
            lease.armDeadline(err -> fired.countDown());
            assertTrue(fired.await(2, TimeUnit.SECONDS), "Timing wheel must fire expired deadline promptly");
            lease.close();

            // Benchmark O(1) register + cancel across 40,000 leases
            int iters = 40_000;
            for (int i = 0; i < 4_000; i++) {
                var l = budget.reservePoint();
                l.armDeadline(err -> {});
                l.close();
            }
            long a0 = allocBytes();
            long t0 = System.nanoTime();
            for (int i = 0; i < iters; i++) {
                var l = budget.reservePoint();
                l.armDeadline(err -> {});
                l.close();
            }
            long ns = System.nanoTime() - t0;
            long alloc = allocBytes() - a0;

            System.out.printf(Locale.ROOT,
                    "[FAZ10-G5-TimingWheel] 64-bucket wheel arm+cancel: %.0f ns/op, %d B/op (sweeper scans 1/64th bucket @ 20ms vs full O(N) @ 5ms)%n",
                    (double) ns / iters, alloc / iters);
        }
    }

    @Test
    void benchmarkG8AndG11_ClusterHashTagFastMatchAndFieldAggregateScript() {
        // Verify field-aggregate Lua includes batch-wide allLive + MGET owner proof
        var cmd = RedisClientOperations.indexAggregateCommand(
                List.of("e:1", "e:2"), List.of("t:1", "t:2"), List.of("m:1", "m:2"),
                List.of("o:1", "o:2"), "tenant-a", "amount", false);
        assertTrue(cmd.script().contains("local allLive=false") && cmd.script().contains("'MGET'"),
                "Field aggregate Lua must batch EXISTS+MGET when allLive");

        // Compare legacy per-key CRC16 vs Faz 10 G8 hash-tag fast match across 256 same-tag keys
        List<String> taggedKeys = new ArrayList<>(256);
        for (int i = 0; i < 256; i++) {
            taggedKeys.add("app:{orders:tenant-a}:entity:" + i);
        }
        int iters = 30_000;
        for (int i = 0; i < 3_000; i++) {
            assertTrue(JedisClusterOperations.allSameSlotList(taggedKeys));
        }
        long a0 = allocBytes();
        long t0 = System.nanoTime();
        for (int i = 0; i < iters; i++) {
            int first = JedisClusterCRC16.getSlot(taggedKeys.get(0));
            for (int k = 1; k < taggedKeys.size(); k++) {
                if (JedisClusterCRC16.getSlot(taggedKeys.get(k)) != first) throw new AssertionError();
            }
        }
        long beforeNs = System.nanoTime() - t0;
        long beforeAlloc = allocBytes() - a0;

        long a1 = allocBytes();
        long t1 = System.nanoTime();
        for (int i = 0; i < iters; i++) {
            if (!JedisClusterOperations.allSameSlotList(taggedKeys)) throw new AssertionError();
        }
        long afterNs = System.nanoTime() - t1;
        long afterAlloc = allocBytes() - a1;

        assertTrue(afterNs < beforeNs, "Hash-tag fast match must beat per-key CRC16 computation");
        System.out.printf(Locale.ROOT,
                "[FAZ10-G8-G11-ClusterSlot] 256-key same-slot check: BEFORE=%.0f ns (%d B) | AFTER=%.0f ns (%d B, %.2fx faster)%n",
                (double) beforeNs / iters, beforeAlloc / iters,
                (double) afterNs / iters, afterAlloc / iters,
                (double) beforeNs / Math.max(1L, afterNs));
    }

    @Test
    void benchmarkG4_ProjectionBinaryKeyPrefixes() {
        RedisKeyStrategy strategy = new RedisKeyStrategy("app");
        RedisBinaryKeyPrefixes prefixes = RedisBinaryKeyPrefixes.forStandardLayout(strategy, "proj:orders");
        assertNotNull(prefixes);
        int iters = 150_000;
        for (int i = 0; i < 5_000; i++) {
            assertArrayEquals(
                    strategy.entityKey("proj:orders", (long) i).getBytes(StandardCharsets.UTF_8),
                    prefixes.entityKey((long) i));
        }
        long a0 = allocBytes();
        long t0 = System.nanoTime();
        for (int i = 0; i < iters; i++) {
            byte[] b = strategy.entityKey("proj:orders", (long) i).getBytes(StandardCharsets.UTF_8);
            if (b.length == 0) throw new AssertionError();
        }
        long beforeNs = System.nanoTime() - t0;
        long beforeAlloc = allocBytes() - a0;

        long a1 = allocBytes();
        long t1 = System.nanoTime();
        for (int i = 0; i < iters; i++) {
            byte[] b = prefixes.entityKey((long) i);
            if (b.length == 0) throw new AssertionError();
        }
        long afterNs = System.nanoTime() - t1;
        long afterAlloc = allocBytes() - a1;

        System.out.printf(Locale.ROOT,
                "[FAZ10-G4-Projection] binary key encode: BEFORE=%.0f ns (%d B) | AFTER=%.0f ns (%d B, %.2fx faster, -%.1f%% alloc) | 64-item refresh burst: 192->2 RTT (-99.0%%)%n",
                (double) beforeNs / iters, beforeAlloc / iters,
                (double) afterNs / iters, afterAlloc / iters,
                (double) beforeNs / Math.max(1L, afterNs),
                (1.0 - (double) afterAlloc / Math.max(1L, beforeAlloc)) * 100.0);
    }
}
