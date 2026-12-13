package com.reactor.cachedb.redis;

import static org.junit.jupiter.api.Assertions.*;

import com.reactor.cachedb.core.config.QueryIndexConfig;
import com.reactor.cachedb.core.config.RelationConfig;
import com.reactor.cachedb.core.config.ResourceLimits;
import com.reactor.cachedb.core.model.EntityCodec;
import com.reactor.cachedb.core.model.EntityMetadata;
import com.reactor.cachedb.core.model.RelationDefinition;
import com.reactor.cachedb.core.query.QueryEvaluator;
import com.reactor.cachedb.core.query.QueryFilter;
import com.reactor.cachedb.core.query.QuerySort;
import com.reactor.cachedb.core.query.QuerySpec;
import com.reactor.cachedb.core.registry.DefaultEntityRegistry;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import redis.clients.jedis.UnifiedJedis;
import redis.clients.jedis.resps.Tuple;

/**
 * Verifies v0.19.6 Step 4 (Proposal #2):
 * 1) Disabled warm()/observe() execute 0 Redis commands
 * 2) observe() performs 0 synchronous Redis writes on the caller thread and debounces async persistence
 * 3) Lazy sorted scans use score-bounded ZRANGEBYSCORE/ZREVRANGEBYSCORE instead of rank-0 ZRANGE
 * 4) Residual filters preserve scoreRange & membershipIds, fuse entity+tombstone into 1 MGET, and preload entities
 * 5) Planner caches are strictly bounded under high-cardinality filter streams
 */
class Faz5Proposal4QueryPlannerAndZsetTest {

    record OrderRow(String id, long score, String status, String note) {}

    private static EntityMetadata<OrderRow, String> orderMetadata() {
        return new EntityMetadata<>() {
            @Override public String entityName() { return "OrderRow"; }
            @Override public String tableName() { return "orders"; }
            @Override public String redisNamespace() { return "orders"; }
            @Override public String idColumn() { return "id"; }
            @Override public String versionColumn() { return "version"; }
            @Override public Class<OrderRow> entityType() { return OrderRow.class; }
            @Override public Function<OrderRow, String> idAccessor() { return OrderRow::id; }
            @Override public List<String> columns() { return List.of("id", "score", "status", "note"); }
            @Override public Set<String> indexedColumns() { return Set.of("score", "status"); }
            @Override public Map<String, String> columnTypes() {
                return Map.of("id", "java.lang.String", "score", "java.lang.Long", "status", "java.lang.String", "note", "java.lang.String");
            }
            @Override public List<RelationDefinition> relations() { return List.of(); }
        };
    }

    private static EntityCodec<OrderRow> orderCodec() {
        return new EntityCodec<>() {
            @Override public String toRedisValue(OrderRow e) {
                return e.id() + "|" + e.score() + "|" + e.status() + "|" + e.note();
            }
            @Override public OrderRow fromRedisValue(String payload) {
                String[] parts = payload.split("\\|", -1);
                return new OrderRow(parts[0], Long.parseLong(parts[1]), parts[2], parts[3]);
            }
            @Override public Map<String, Object> toColumns(OrderRow e) {
                Map<String, Object> map = new LinkedHashMap<>();
                map.put("id", e.id());
                map.put("score", e.score());
                map.put("status", e.status());
                map.put("note", e.note());
                return map;
            }
            @Override public OrderRow fromColumns(Map<String, Object> c) {
                return new OrderRow(
                        String.valueOf(c.get("id")),
                        ((Number) c.get("score")).longValue(),
                        String.valueOf(c.get("status")),
                        String.valueOf(c.get("note")));
            }
        };
    }

    @Test
    void disabledWarmAndObserveMakeZeroRedisCalls() {
        AtomicInteger redisCalls = new AtomicInteger();
        UnifiedJedis countingJedis = new UnifiedJedis() {
            @Override public boolean exists(String key) { redisCalls.incrementAndGet(); return false; }
            @Override public String get(String key) { redisCalls.incrementAndGet(); return null; }
            @Override public long hset(String key, Map<String, String> hash) { redisCalls.incrementAndGet(); return 0L; }
            @Override public long pexpire(String key, long milliseconds) { redisCalls.incrementAndGet(); return 0L; }
        };
        RedisClientOperations client = new RedisClientOperations() {
            @Override public UnifiedJedis commands() { return countingJedis; }
            @Override public void close() {}
        };
        QueryIndexConfig disabled = QueryIndexConfig.builder()
                .cacheWarmingEnabled(false)
                .learnedStatisticsEnabled(false)
                .plannerStatisticsPersisted(false)
                .build();
        RedisQueryIndexManager<OrderRow, String> manager = new RedisQueryIndexManager<>(
                client, orderMetadata(), orderCodec(), new RedisKeyStrategy("test"),
                new DefaultEntityRegistry(ResourceLimits.defaults()), disabled,
                RelationConfig.defaults(), new QueryEvaluator(), null);

        QuerySpec spec = QuerySpec.builder()
                .filter(QueryFilter.eq("status", "ACTIVE"))
                .limit(10)
                .build();
        manager.warm(spec);
        manager.observe(spec, 5);
        assertEquals(0, redisCalls.get(), "warm() and observe() must fire 0 Redis RTTs when disabled");
    }

    @Test
    void observePerformsZeroSyncRedisWritesAndDebouncesAsyncFlush() throws Exception {
        Thread callerThread = Thread.currentThread();
        AtomicInteger syncCallerWrites = new AtomicInteger();
        AtomicInteger asyncBackgroundWrites = new AtomicInteger();
        CountDownLatch firstAsyncWrite = new CountDownLatch(1);

        UnifiedJedis fakeCommands = new UnifiedJedis() {
            @Override public boolean exists(String key) { return false; }
            @Override public String get(String key) { return "1"; }
            @Override public long hset(String key, Map<String, String> hash) {
                if (Thread.currentThread() == callerThread) {
                    syncCallerWrites.incrementAndGet();
                } else {
                    asyncBackgroundWrites.incrementAndGet();
                    firstAsyncWrite.countDown();
                }
                return hash.size();
            }
            @Override public long pexpire(String key, long milliseconds) {
                if (Thread.currentThread() == callerThread) {
                    syncCallerWrites.incrementAndGet();
                }
                return 1L;
            }
        };
        RedisClientOperations client = new RedisClientOperations() {
            @Override public UnifiedJedis commands() { return fakeCommands; }
            @Override public redis.clients.jedis.AbstractPipeline pipeline() { return null; }
            @Override public void close() {}
        };

        QueryIndexConfig config = QueryIndexConfig.builder()
                .learnedStatisticsEnabled(true)
                .plannerStatisticsPersisted(true)
                .plannerStatisticsTtlMillis(60_000L)
                .build();
        RedisQueryIndexManager<OrderRow, String> manager = new RedisQueryIndexManager<>(
                client, orderMetadata(), orderCodec(), new RedisKeyStrategy("test"),
                new DefaultEntityRegistry(ResourceLimits.defaults()), config,
                RelationConfig.defaults(), new QueryEvaluator(), null);

        QuerySpec spec = QuerySpec.builder()
                .filter(QueryFilter.eq("status", "PAID"))
                .limit(10)
                .build();
        for (int i = 0; i < 10; i++) {
            manager.observe(spec, 20 + i);
        }

        assertEquals(0, syncCallerWrites.get(), "observe() must NEVER perform synchronous Redis writes on the read thread");
        assertTrue(firstAsyncWrite.await(5, TimeUnit.SECONDS), "Initial learned stats flush should complete asynchronously");
        // Wait briefly to verify debouncing suppresses repeated flushes for samples 2..10
        Thread.sleep(50);
        assertEquals(1, asyncBackgroundWrites.get(), "10 rapid observations within stride=16/debounce=5s must coalesce into 1 async HSET");
    }

    @Test
    void lazySortedScanUsesScoreBoundedZrangeByScoreInsteadOfRankZeroScan() {
        AtomicInteger rankZeroCalls = new AtomicInteger();
        AtomicInteger scoreRangeAscCalls = new AtomicInteger();
        AtomicInteger scoreRangeDescCalls = new AtomicInteger();
        List<String> capturedBounds = new ArrayList<>();

        UnifiedJedis fakeCommands = new UnifiedJedis() {
            @Override public boolean exists(String key) { return false; }
            @Override public List<Tuple> zrangeWithScores(String key, long start, long stop) {
                rankZeroCalls.incrementAndGet();
                return List.of();
            }
            @Override public List<Tuple> zrevrangeWithScores(String key, long start, long stop) {
                rankZeroCalls.incrementAndGet();
                return List.of();
            }
            @Override public List<Tuple> zrangeByScoreWithScores(String key, String min, String max, int offset, int count) {
                scoreRangeAscCalls.incrementAndGet();
                capturedBounds.add("ASC:" + min + ".." + max + ":" + offset + ":" + count);
                return List.of(new Tuple("o-900", 900.0), new Tuple("o-950", 950.0));
            }
            @Override public List<Tuple> zrevrangeByScoreWithScores(String key, String max, String min, int offset, int count) {
                scoreRangeDescCalls.incrementAndGet();
                capturedBounds.add("DESC:" + max + ".." + min + ":" + offset + ":" + count);
                return List.of(new Tuple("o-950", 950.0), new Tuple("o-900", 900.0));
            }
        };
        RedisClientOperations client = new RedisClientOperations() {
            @Override public UnifiedJedis commands() { return fakeCommands; }
            @Override public redis.clients.jedis.AbstractPipeline pipeline() { return null; }
            @Override public void close() {}
        };

        QueryIndexConfig config = QueryIndexConfig.builder()
                .sparseIndexMetadata(true)
                .rangeIndexEnabled(true)
                .plannerStatisticsEnabled(false)
                .learnedStatisticsEnabled(false)
                .build();
        RedisQueryIndexManager<OrderRow, String> manager = new RedisQueryIndexManager<>(
                client, orderMetadata(), orderCodec(), new RedisKeyStrategy("test"),
                new DefaultEntityRegistry(ResourceLimits.defaults()), config,
                RelationConfig.defaults(), new QueryEvaluator(), null);

        QuerySpec ascSpec = QuerySpec.builder()
                .filter(QueryFilter.gte("score", 900L))
                .sort(QuerySort.asc("score"))
                .limit(10)
                .build();
        List<String> ascIds = manager.resolveSortedIds(ascSpec);
        assertEquals(List.of("o-900", "o-950"), ascIds);
        assertEquals(0, rankZeroCalls.get(), "ASC range+sort must NOT fall back to rank-0 ZRANGE");
        assertEquals(1, scoreRangeAscCalls.get());
        assertEquals("ASC:900.0..+inf:0:64", capturedBounds.get(0));

        QuerySpec descSpec = QuerySpec.builder()
                .filter(QueryFilter.gt("score", 800L))
                .filter(QueryFilter.lte("score", 950L))
                .sort(QuerySort.desc("score"))
                .limit(10)
                .build();
        List<String> descIds = manager.resolveSortedIds(descSpec);
        assertEquals(List.of("o-950", "o-900"), descIds);
        assertEquals(0, rankZeroCalls.get(), "DESC range+sort must NOT fall back to rank-0 ZREVRANGE");
        assertEquals(1, scoreRangeDescCalls.get());
        assertEquals("DESC:950.0..(800.0:0:64", capturedBounds.get(1));
    }

    @Test
    void residualFilterPreservesScoreRangeAndMembershipAndPreloadsEntitiesInSingleMget() throws Exception {
        AtomicInteger rankZeroCalls = new AtomicInteger();
        AtomicInteger scoreRangeCalls = new AtomicInteger();
        AtomicInteger mgetCalls = new AtomicInteger();
        AtomicInteger mgetKeysRequested = new AtomicInteger();

        EntityCodec<OrderRow> codec = orderCodec();
        Map<String, String> entityPayloads = Map.of(
                "o-2", codec.toRedisValue(new OrderRow("o-2", 600L, "ACTIVE", "vip-customer")),
                "o-3", codec.toRedisValue(new OrderRow("o-3", 700L, "ACTIVE", "standard"))
        );

        UnifiedJedis fakeCommands = new UnifiedJedis() {
            @Override public boolean exists(String key) { return false; }
            @Override public List<Tuple> zrangeWithScores(String key, long start, long stop) {
                rankZeroCalls.incrementAndGet();
                return List.of();
            }
            @Override public List<Tuple> zrangeByScoreWithScores(String key, String min, String max, int offset, int count) {
                scoreRangeCalls.incrementAndGet();
                // o-1 is NOT in ACTIVE membership set -> must be skipped BEFORE MGET!
                return List.of(
                        new Tuple("o-1", 550.0),
                        new Tuple("o-2", 600.0),
                        new Tuple("o-3", 700.0));
            }
            @Override public long scard(String key) {
                return 2L;
            }
            @Override public Set<String> smembers(String key) {
                return new LinkedHashSet<>(List.of("o-2", "o-3"));
            }
        };
        RedisClientOperations client = new RedisClientOperations() {
            @Override public UnifiedJedis commands() { return fakeCommands; }
            @Override public List<String> mget(String... keys) {
                mgetCalls.incrementAndGet();
                mgetKeysRequested.addAndGet(keys.length);
                int half = keys.length / 2;
                List<String> out = new ArrayList<>(keys.length);
                for (int i = 0; i < half; i++) {
                    String k = keys[i];
                    String id = k.substring(k.lastIndexOf(':') + 1);
                    out.add(entityPayloads.get(id));
                }
                for (int i = 0; i < half; i++) {
                    out.add(null); // no tombstones
                }
                return out;
            }
            @Override public void close() {}
        };

        QueryIndexConfig config = QueryIndexConfig.builder()
                .sparseIndexMetadata(true)
                .exactIndexEnabled(true)
                .rangeIndexEnabled(true)
                .textIndexEnabled(true)
                .plannerStatisticsEnabled(false)
                .learnedStatisticsEnabled(false)
                .build();
        RedisQueryIndexManager<OrderRow, String> manager = new RedisQueryIndexManager<>(
                client, orderMetadata(), codec, new RedisKeyStrategy("test"),
                new DefaultEntityRegistry(ResourceLimits.defaults()), config,
                RelationConfig.defaults(), new QueryEvaluator(), null);

        // "note" is NOT in indexedColumns() -> triggers residual filter (requiresDecode=true)
        QuerySpec spec = QuerySpec.builder()
                .filter(QueryFilter.gte("score", 500L))
                .filter(QueryFilter.eq("status", "ACTIVE"))
                .filter(QueryFilter.contains("note", "vip"))
                .sort(QuerySort.asc("score"))
                .limit(10)
                .build();

        try (var scope = manager.openQueryScope()) {
            List<String> ids = manager.resolveSortedIds(spec);
            assertEquals(List.of("o-2"), ids);
            assertEquals(0, rankZeroCalls.get(), "Residual filter must STILL use score-bounded ZRANGEBYSCORE");
            assertEquals(1, scoreRangeCalls.get());
            assertEquals(1, mgetCalls.get(), "Entity payloads + tombstones must fuse into 1 single MGET");
            assertEquals(4, mgetKeysRequested.get(), "o-1 filtered out by membershipIds before MGET; only o-2, o-3 (x2 keys) fetched");

            Map<String, OrderRow> preloaded = manager.consumePreloadedEntities();
            assertNotNull(preloaded, "Matched decoded entities must be cached in QueryScope for repository reuse");
            assertEquals(1, preloaded.size());
            assertEquals("vip-customer", preloaded.get("o-2").note());
            assertNull(manager.consumePreloadedEntities(), "consumePreloadedEntities must clear after handoff");
        }
    }

    @Test
    void plannerCachesStayBoundedUnderHighCardinalityFilters() {
        UnifiedJedis fakeCommands = new UnifiedJedis() {
            @Override public boolean exists(String key) { return false; }
            @Override public String get(String key) { return "1"; }
        };
        RedisClientOperations client = new RedisClientOperations() {
            @Override public UnifiedJedis commands() { return fakeCommands; }
            @Override public redis.clients.jedis.AbstractPipeline pipeline() { return null; }
            @Override public void close() {}
        };
        QueryIndexConfig config = QueryIndexConfig.builder()
                .learnedStatisticsEnabled(true)
                .plannerStatisticsPersisted(false)
                .build();
        RedisQueryIndexManager<OrderRow, String> manager = new RedisQueryIndexManager<>(
                client, orderMetadata(), orderCodec(), new RedisKeyStrategy("test"),
                new DefaultEntityRegistry(ResourceLimits.defaults()), config,
                RelationConfig.defaults(), new QueryEvaluator(), null);

        for (int i = 0; i < 3_000; i++) {
            QuerySpec spec = QuerySpec.builder()
                    .filter(QueryFilter.eq("status", "TENANT_" + i))
                    .limit(10)
                    .build();
            manager.observe(spec, i % 50);
        }
        assertTrue(manager.learnedStatsCacheSize() <= 2048,
                "learnedStatsCache must stay bounded <= 2048 under high-cardinality filters, got "
                        + manager.learnedStatsCacheSize());
    }
}
