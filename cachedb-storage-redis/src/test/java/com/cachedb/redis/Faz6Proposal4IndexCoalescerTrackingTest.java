package com.reactor.cachedb.redis;

import static org.junit.jupiter.api.Assertions.*;

import com.reactor.cachedb.core.cache.OffHeapNearCacheConfig;
import com.reactor.cachedb.core.config.QueryIndexConfig;
import com.reactor.cachedb.core.config.RedisWriteCoalescingConfig;
import com.reactor.cachedb.core.config.RelationConfig;
import com.reactor.cachedb.core.config.ResourceLimits;
import com.reactor.cachedb.core.model.EntityCodec;
import com.reactor.cachedb.core.model.EntityMetadata;
import com.reactor.cachedb.core.model.OperationType;
import com.reactor.cachedb.core.model.RelationDefinition;
import com.reactor.cachedb.core.model.WriteReceipt;
import com.reactor.cachedb.core.protection.ProtectionKey;
import com.reactor.cachedb.core.protection.TenantPurgeProtocol;
import com.reactor.cachedb.core.query.QueryEvaluator;
import com.reactor.cachedb.core.query.QueryFilter;
import com.reactor.cachedb.core.query.QuerySpec;
import com.reactor.cachedb.core.registry.DefaultEntityRegistry;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import redis.clients.jedis.UnifiedJedis;

@Timeout(20)
class Faz6Proposal4IndexCoalescerTrackingTest {

    record Item(String id, long amount, String title, String numericCode) {}

    private static EntityMetadata<Item, String> itemMetadata() {
        return new EntityMetadata<>() {
            @Override public String entityName() { return "Item"; }
            @Override public String tableName() { return "items"; }
            @Override public String redisNamespace() { return "items"; }
            @Override public String idColumn() { return "id"; }
            @Override public String versionColumn() { return "version"; }
            @Override public Class<Item> entityType() { return Item.class; }
            @Override public Function<Item, String> idAccessor() { return Item::id; }
            @Override public List<String> columns() { return List.of("id", "amount", "title", "numericCode"); }
            @Override public Set<String> indexedColumns() { return Set.of("amount", "title", "numericCode"); }
            @Override public Map<String, String> columnTypes() {
                return Map.of(
                        "id", "java.lang.String",
                        "amount", "java.lang.Long",
                        "title", "java.lang.String",
                        "numericCode", "java.lang.String");
            }
            @Override public List<RelationDefinition> relations() { return List.of(); }
        };
    }

    private static EntityCodec<Item> itemCodec() {
        return new EntityCodec<>() {
            @Override public String toRedisValue(Item e) {
                return e.id() + "|" + e.amount() + "|" + e.title() + "|" + e.numericCode();
            }
            @Override public Item fromRedisValue(String s) {
                String[] p = s.split("\\|", -1);
                return new Item(p[0], Long.parseLong(p[1]), p[2], p[3]);
            }
            @Override public Map<String, Object> toColumns(Item e) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", e.id());
                m.put("amount", e.amount());
                m.put("title", e.title());
                m.put("numericCode", e.numericCode());
                return m;
            }
            @Override public boolean directColumnAccess() { return true; }
            @Override public Object entityColumnValue(Item e, String col) {
                return switch (col) {
                    case "id" -> e.id();
                    case "amount" -> e.amount();
                    case "title" -> e.title();
                    case "numericCode" -> e.numericCode();
                    default -> null;
                };
            }
        };
    }

    @Test
    void indexMutationPlannerSkipsStringScoresDiffsSharedPrefixesAndSkipsUpdateIndexAll() {
        EntityMetadata<Item, String> meta = itemMetadata();
        RedisKeyStrategy keys = new RedisKeyStrategy("t");
        QueryIndexConfig config = QueryIndexConfig.builder()
                .exactIndexEnabled(true)
                .rangeIndexEnabled(true)
                .prefixIndexEnabled(true)
                .prefixMaxLength(8)
                .textIndexEnabled(true)
                .build();

        // Numeric string column declared as java.lang.String must NOT produce a ZSET score.
        assertNull(RedisScoreSupport.toScore(meta.columnTypes(), "numericCode", "12345"));
        assertEquals(42.0d, RedisScoreSupport.toScore(meta.columnTypes(), "amount", 42L));

        Map<String, String> prior = Map.of(
                "amount", "10",
                "title", "alpha beta",
                "numericCode", "100");
        Map<String, String> next = Map.of(
                "amount", "20",
                "title", "alpha gamma",
                "numericCode", "200");
        Map<String, Object> cols = Map.of(
                "id", "i1",
                "amount", 20L,
                "title", "alpha gamma",
                "numericCode", "200");

        RedisIndexMutationPlanner.Plan plan = RedisIndexMutationPlanner.plan(prior, next, false);
        try (RedisProjectionCommandBuffer buffer = new RedisProjectionCommandBuffer()) {
            RedisIndexMutationPlanner.apply(buffer, keys, meta, config, "i1", cols, plan, Map.of());
            List<List<String>> cmds = buffer.commands();
            // 1. No ZADD/ZREM on String columns (title, numericCode)
            for (List<String> cmd : cmds) {
                String op = cmd.get(0);
                if ("ZADD".equals(op) || "ZREM".equals(op)) {
                    assertTrue(cmd.get(1).contains(":sort:amount"),
                            "Only numeric column 'amount' should emit ZSET command, saw: " + cmd);
                }
                // 2. No prefix/token commands on non-String column 'amount'
                if (cmd.get(1).contains(":prefix:amount:") || cmd.get(1).contains(":token:amount:")) {
                    fail("Non-string column 'amount' must not emit prefix/token commands: " + cmd);
                }
                // 3. Shared prefix "alpha " (len 1..6) and shared token "alpha" must NOT be removed/re-added!
                String alphaTokenKey = keys.indexTokenKey("items", "title", RedisIndexKeySpace.encodeKeyPart("alpha"));
                assertNotEquals(alphaTokenKey, cmd.get(1),
                        "Shared token 'alpha' should not be churned on update");
                String aPrefixKey = keys.indexPrefixKey("items", "title", RedisIndexKeySpace.encodeKeyPart("a"));
                assertNotEquals(aPrefixKey, cmd.get(1),
                        "Shared prefix 'a' should not be churned on update");
                // 4. Update with non-empty prior must skip redundant SADD indexAllKey
                if ("SADD".equals(op)) {
                    assertNotEquals(keys.indexAllKey("items"), cmd.get(1),
                            "Update with existing index meta should skip redundant SADD indexAllKey");
                }
            }
            // Changed tokens 'beta' (SREM) and 'gamma' (SADD) MUST still be emitted.
            String betaKey = keys.indexTokenKey("items", "title", RedisIndexKeySpace.encodeKeyPart("beta"));
            String gammaKey = keys.indexTokenKey("items", "title", RedisIndexKeySpace.encodeKeyPart("gamma"));
            assertTrue(cmds.stream().anyMatch(c -> "SREM".equals(c.get(0)) && betaKey.equals(c.get(1))));
            assertTrue(cmds.stream().anyMatch(c -> "SADD".equals(c.get(0)) && gammaKey.equals(c.get(1))));
        }
    }

    @Test
    void writeCoalescerRunsDisjointTenantsConcurrentlyWhilePreservingPerIdOrder() throws Exception {
        AtomicInteger active = new AtomicInteger();
        AtomicInteger maxConcurrent = new AtomicInteger();
        CountDownLatch twoConcurrent = new CountDownLatch(2);
        CountDownLatch release = new CountDownLatch(1);
        ConcurrentLinkedQueue<String> observedTenants = new ConcurrentLinkedQueue<>();

        RedisWriteCoalescingConfig cfg = RedisWriteCoalescingConfig.builder()
                .enabled(true)
                .maxBatchSize(16)
                .maxLingerMicros(200)
                .timeoutMillis(5_000)
                .build();
        RedisWriteCoalescer<Item, String> coalescer = new RedisWriteCoalescer<>(
                cfg,
                Item::id,
                batch -> {
                    int cur = active.incrementAndGet();
                    maxConcurrent.accumulateAndGet(cur, Math::max);
                    String tenant = com.reactor.cachedb.core.tenant.CacheTenantContext.currentTenant().orElse("none");
                    observedTenants.add(tenant + ":" + batch.size());
                    twoConcurrent.countDown();
                    try {
                        release.await(2, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } finally {
                        active.decrementAndGet();
                    }
                    List<WriteReceipt<Item, String>> out = new ArrayList<>(batch.size());
                    for (Item it : batch) {
                        out.add(new WriteReceipt<>(it, it.id(), "items", OperationType.UPSERT, 1L, Instant.EPOCH));
                    }
                    return out;
                });

        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<WriteReceipt<Item, String>> f1 = pool.submit(() -> {
                try (var ignored = com.reactor.cachedb.core.tenant.CacheTenantContext.withTenant("tenant-A")) {
                    return coalescer.submit(new Item("a-1", 1, "t1", "1"), "tenant-A");
                }
            });
            Future<WriteReceipt<Item, String>> f2 = pool.submit(() -> {
                try (var ignored = com.reactor.cachedb.core.tenant.CacheTenantContext.withTenant("tenant-B")) {
                    return coalescer.submit(new Item("b-1", 2, "t2", "2"), "tenant-B");
                }
            });
            assertTrue(twoConcurrent.await(3, TimeUnit.SECONDS),
                    "Two disjoint tenants must execute their coalesced batches concurrently");
            release.countDown();
            assertEquals("a-1", f1.get(5, TimeUnit.SECONDS).id());
            assertEquals("b-1", f2.get(5, TimeUnit.SECONDS).id());
            assertTrue(maxConcurrent.get() >= 2, "Expected >= 2 concurrent tenant batches, got " + maxConcurrent.get());
        }

        // Strict per-ID ordering under concurrency on same ID
        AtomicInteger sameIdConcurrent = new AtomicInteger();
        AtomicInteger sameIdPeak = new AtomicInteger();
        List<Long> observedOrder = Collections.synchronizedList(new ArrayList<>());
        RedisWriteCoalescer<Item, String> orderedCoalescer = new RedisWriteCoalescer<>(
                cfg,
                Item::id,
                batch -> {
                    int c = sameIdConcurrent.incrementAndGet();
                    sameIdPeak.accumulateAndGet(c, Math::max);
                    try {
                        Thread.sleep(5);
                        List<WriteReceipt<Item, String>> receipts = new ArrayList<>(batch.size());
                        for (Item it : batch) {
                            observedOrder.add(it.amount());
                            receipts.add(new WriteReceipt<>(it, it.id(), "items", OperationType.UPSERT, it.amount(), Instant.EPOCH));
                        }
                        return receipts;
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new RuntimeException(e);
                    } finally {
                        sameIdConcurrent.decrementAndGet();
                    }
                });
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<WriteReceipt<Item, String>>> futures = new ArrayList<>();
            for (int i = 1; i <= 6; i++) {
                long v = i;
                futures.add(pool.submit(() -> orderedCoalescer.submit(new Item("same-id", v, "t", "1"), "tenant-A")));
            }
            for (var f : futures) {
                assertNotNull(f.get(5, TimeUnit.SECONDS));
            }
        }
        assertEquals(1, sameIdPeak.get(), "Concurrent writes to the same ID must never overlap in flight");
        assertEquals(6, observedOrder.size());
    }

    @Test
    void offHeapSlabAsciiZeroAllocFastPathMatchesBytesAndSupportsUtf8Fallback() {
        OffHeapNearCacheConfig cfg = OffHeapNearCacheConfig.builder()
                .enabled(true)
                .maxEntries(256)
                .maxBytes(256 * 1024)
                .ttlSeconds(60)
                .build();
        try (OffHeapNearCacheSlab slab = new OffHeapNearCacheSlab(cfg)) {
            byte[] p1 = "payload-ascii-1".getBytes(StandardCharsets.UTF_8);
            byte[] p2 = "payload-utf8-🚀".getBytes(StandardCharsets.UTF_8);
            assertTrue(slab.put("order:1234567890", p1, 30_000, 7L));
            assertTrue(slab.put("sipariş:İstanbul-🚀", p2, 30_000, 9L));

            long now = System.nanoTime();
            var hit1 = slab.lookup("order:1234567890", 7L, now);
            assertNotNull(hit1);
            assertArrayEquals(p1, hit1.payload());
            assertEquals(7L, hit1.version());
            assertNull(slab.lookup("order:1234567890", 8L, now));

            var hitBytes1 = slab.lookupBytes("order:1234567890".getBytes(StandardCharsets.UTF_8), 7L, now);
            assertNotNull(hitBytes1);
            assertArrayEquals(p1, hitBytes1.payload());

            var hit2 = slab.lookup("sipariş:İstanbul-🚀", 9L, now);
            assertNotNull(hit2);
            assertArrayEquals(p2, hit2.payload());

            slab.invalidate("order:1234567890");
            assertNull(slab.lookup("order:1234567890", 1L, now));
            slab.invalidate("sipariş:İstanbul-🚀");
            assertNull(slab.lookup("sipariş:İstanbul-🚀", 1L, now));
        }
    }

    @Test
    void tenantReadFenceFreeSlotStackAndReentrantBorrowingWorkCleanly() {
        ProtectionKey key = ProtectionKey.of("items", "tenant-1");
        TenantPurgeProtocol.Generation gen = new TenantPurgeProtocol.Generation(key, 42L);
        RedisTenantReadFence.Authority stubAuthority = new RedisTenantReadFence.Authority() {
            @Override public TenantPurgeProtocol.Generation capture(ProtectionKey k) { return gen; }
            @Override public void validate(TenantPurgeProtocol.Generation original) {}
            @Override public Object execute(TenantPurgeProtocol.Generation original, RedisTenantReadFence.Publication p) { return null; }
            @Override public void assertClosed(TenantPurgeProtocol.Lease lease, long generation) {}
        };
        try (RedisTenantReadFence fence = new RedisTenantReadFence(stubAuthority, 4, List.of())) {
            // Fill and release slots repeatedly to verify O(1) free-slot stack never leaks or collides.
            for (int round = 0; round < 20; round++) {
                try (var outer = fence.begin(key)) {
                    assertEquals(gen, outer.generation());
                    String nestedResult = outer.withReentrantReads(() -> {
                        try (var inner = fence.begin(key)) {
                            assertEquals(gen, inner.generation());
                            return "ok";
                        }
                    });
                    assertEquals("ok", nestedResult);
                }
            }
        }
    }

    @Test
    void plannerNegativeCachesLearnedMissesAndBatchesMultiTokenContains() {
        AtomicInteger hgetAllCalls = new AtomicInteger();
        AtomicInteger smembersBatchCalls = new AtomicInteger();
        AtomicInteger syncHsetCalls = new AtomicInteger();
        Thread caller = Thread.currentThread();

        UnifiedJedis fakeCmds = new UnifiedJedis() {
            @Override public boolean exists(String key) { return false; }
            @Override public String get(String key) { return "1"; }
            @Override public long scard(String key) { return 10L; }
            @Override public Map<String, String> hgetAll(String key) {
                hgetAllCalls.incrementAndGet();
                return Map.of();
            }
            @Override public long hset(String key, Map<String, String> hash) {
                if (Thread.currentThread() == caller) {
                    syncHsetCalls.incrementAndGet();
                }
                return hash.size();
            }
            @Override public long pexpire(String key, long milliseconds) { return 1L; }
        };
        RedisClientOperations ops = new RedisClientOperations() {
            @Override public UnifiedJedis commands() { return fakeCmds; }
            @Override public Map<String, Set<String>> smembersBatch(Collection<String> keys, int maxCandidates) {
                smembersBatchCalls.incrementAndGet();
                Map<String, Set<String>> out = new LinkedHashMap<>();
                int i = 0;
                for (String k : keys) {
                    out.put(k, i++ == 0 ? Set.of("1", "2", "3") : Set.of("2", "3", "4"));
                }
                return out;
            }
            @Override public void close() {}
        };

        QueryIndexConfig cfg = QueryIndexConfig.builder()
                .plannerStatisticsEnabled(true)
                .plannerStatisticsPersisted(true)
                .learnedStatisticsEnabled(true)
                .textIndexEnabled(true)
                .build();
        RedisQueryIndexManager<Item, String> manager = new RedisQueryIndexManager<>(
                ops, itemMetadata(), itemCodec(), new RedisKeyStrategy("t"),
                new DefaultEntityRegistry(ResourceLimits.defaults()), cfg,
                RelationConfig.defaults(), new QueryEvaluator(), null);

        // Multi-token CONTAINS must use 1 batched smembersBatch instead of K serial calls
        List<String> matched = manager.resolveCandidateIds(
                QuerySpec.where(QueryFilter.contains("title", "alpha beta")));
        assertEquals(Set.of("2", "3"), Set.copyOf(matched));
        assertEquals(2, matched.size());
        assertEquals(1, smembersBatchCalls.get(), "Multi-token CONTAINS must issue 1 batched smembersBatch call");

        // Repeated estimate calls on missing learned stats must negative-cache the miss and do 0 sync writes
        QueryFilter f = QueryFilter.eq("title", "alpha");
        manager.estimate(f);
        int afterFirst = hgetAllCalls.get();
        manager.estimate(f);
        manager.estimate(f);
        assertEquals(afterFirst, hgetAllCalls.get(), "Cached estimate + negative-cached learned miss must fire 0 extra HGETALL");
        assertEquals(0, syncHsetCalls.get(), "estimate() must not perform synchronous HSET writes on the caller thread");
    }
}
