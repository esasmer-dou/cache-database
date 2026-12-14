package com.reactor.cachedb.redis;

import static org.junit.jupiter.api.Assertions.*;

import com.reactor.cachedb.core.cache.CachePolicy;
import com.reactor.cachedb.core.config.QueryIndexConfig;
import com.reactor.cachedb.core.config.ReadShapeGuardrailConfig;
import com.reactor.cachedb.core.config.RedisGuardrailConfig;
import com.reactor.cachedb.core.config.RelationConfig;
import com.reactor.cachedb.core.config.ResourceLimits;
import com.reactor.cachedb.core.config.WriteBehindConfig;
import com.reactor.cachedb.core.model.EntityCodec;
import com.reactor.cachedb.core.model.EntityMetadata;
import com.reactor.cachedb.core.model.RelationDefinition;
import com.reactor.cachedb.core.query.QueryEvaluator;
import com.reactor.cachedb.core.registry.DefaultEntityRegistry;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import redis.clients.jedis.AbstractPipeline;
import redis.clients.jedis.CommandObject;
import redis.clients.jedis.Response;
import redis.clients.jedis.UnifiedJedis;

/**
 * Verifies v0.19.6 Step 1:
 * 1) RedisHotSetManager variadic ZADD Lua (guard-only ZSCORE, 257 -> 2-3 cmds)
 * 2) RedisPageCacheManager batched eviction (385 -> 3 RTTs for 64 evicted IDs)
 * 3) RedisProducerGuard non-blocking background sampling + pipelined stats/backlog + 0-alloc CachePolicy cache
 */
class Faz5Proposal1HotSetAndGuardrailTest {

    @Test
    void hotSetBatchEvictionCollapsesSequentialRttsIntoPipelinedBatch() {
        AtomicInteger evalCalls = new AtomicInteger();
        AtomicInteger pipelineSyncs = new AtomicInteger();
        AtomicInteger directDelCalls = new AtomicInteger();
        AtomicInteger directZremCalls = new AtomicInteger();
        AtomicInteger directGetCalls = new AtomicInteger();
        AtomicInteger directHgetAllCalls = new AtomicInteger();
        List<String> evicted64 = new ArrayList<>(64);
        for (int i = 0; i < 64; i++) {
            evicted64.add("evict-" + i);
        }

        UnifiedJedis fakeCommands = new UnifiedJedis() {
            @Override public long del(String key) { directDelCalls.incrementAndGet(); return 1L; }
            @Override public long zrem(String key, String... members) { directZremCalls.incrementAndGet(); return 1L; }
            @Override public String get(String key) { directGetCalls.incrementAndGet(); return null; }
            @Override public Map<String, String> hgetAll(String key) { directHgetAllCalls.incrementAndGet(); return Map.of(); }
            @Override public long incr(String key) { return 1L; }
            @Override public long srem(String key, String... members) { return 1L; }
        };

        RedisClientOperations fakeClient = new RedisClientOperations() {
            @Override public UnifiedJedis commands() { return fakeCommands; }
            @Override public Object eval(String script, List<String> keys, List<String> args) {
                evalCalls.incrementAndGet();
                assertTrue(script.contains("unpack(zargs)"), "Hot-set script must use variadic ZADD");
                return evicted64;
            }
            @Override public AbstractPipeline pipeline() {
                return new CountingStubPipeline(pipelineSyncs);
            }
            @Override public void close() {}
        };

        EntityMetadata<String, String> meta = new EntityMetadata<>() {
            @Override public String entityName() { return "Order"; }
            @Override public String tableName() { return "orders"; }
            @Override public String redisNamespace() { return "orders"; }
            @Override public String idColumn() { return "id"; }
            @Override public String versionColumn() { return "version"; }
            @Override public Class<String> entityType() { return String.class; }
            @Override public Function<String, String> idAccessor() { return s -> s; }
            @Override public List<String> columns() { return List.of("id", "status", "version"); }
            @Override public Map<String, String> columnTypes() {
                return Map.of("id", "java.lang.String", "status", "java.lang.String", "version", "java.lang.Long");
            }
            @Override public Set<String> indexedColumns() { return Set.of("status"); }
            @Override public List<RelationDefinition> relations() { return List.of(); }
        };
        EntityCodec<String> codec = new EntityCodec<>() {
            @Override public String toRedisValue(String entity) { return entity; }
            @Override public String fromRedisValue(String encoded) { return encoded; }
            @Override public Map<String, Object> toColumns(String entity) { return Map.of("id", entity); }
            @Override public String fromColumns(Map<String, Object> columns) { return String.valueOf(columns.get("id")); }
        };
        RedisKeyStrategy keys = new RedisKeyStrategy("faz5-p1");
        RedisHotSetManager hotSet = new RedisHotSetManager(fakeClient, keys);
        RedisQueryIndexManager<String, String> indexManager = new RedisQueryIndexManager<>(
                fakeClient, meta, codec, keys, new DefaultEntityRegistry(ResourceLimits.defaults()),
                QueryIndexConfig.defaults(), RelationConfig.defaults(), new QueryEvaluator(), null);
        CachePolicy policy = CachePolicy.builder().hotEntityLimit(1000).lruEvictionEnabled(true).build();
        RedisPageCacheManager<String, String> pageManager = new RedisPageCacheManager<>(
                fakeClient, meta, codec, policy, keys, hotSet, indexManager, null, ReadShapeGuardrailConfig.defaults());

        List<String> incoming = new ArrayList<>(64);
        for (int i = 0; i < 64; i++) incoming.add("new-" + i);
        pageManager.recordEntityAccessBatch(incoming);

        assertEquals(1, evalCalls.get(), "Exactly 1 hot-set Lua eval RTT");
        assertEquals(2, pipelineSyncs.get(), "Exactly 2 pipelined RTTs (1 read owner+meta, 1 write del+index cleanup)");
        assertEquals(0, directDelCalls.get(), "No per-ID direct DEL RTTs");
        assertEquals(0, directZremCalls.get(), "No redundant per-ID ZREM RTTs (Lua already ZREM'd)");
        assertEquals(0, directGetCalls.get(), "No per-ID direct GET owner RTTs");
        assertEquals(0, directHgetAllCalls.get(), "No per-ID direct HGETALL indexMeta RTTs");
        int totalRtts = evalCalls.get() + pipelineSyncs.get();
        int legacyRtts = 1 + 64 * 6;
        assertTrue(totalRtts <= 3, "Expected <= 3 RTTs vs legacy " + legacyRtts + ", got " + totalRtts);
    }

    @Test
    void producerGuardSamplesAsynchronouslyWithoutBlockingForegroundAndCachesPolicy() throws Exception {
        AtomicInteger memoryInfoCalls = new AtomicInteger();
        AtomicInteger pipelineSyncs = new AtomicInteger();
        AtomicInteger directHgetAllCalls = new AtomicInteger();
        AtomicInteger directXlenCalls = new AtomicInteger();
        CountDownLatch slowSampleEntered = new CountDownLatch(1);
        CountDownLatch releaseSlowSample = new CountDownLatch(1);

        UnifiedJedis fakeCommands = new UnifiedJedis() {
            @Override public Map<String, String> hgetAll(String key) {
                directHgetAllCalls.incrementAndGet();
                return Map.of("pendingCount", "5", "payloadCount", "5", "hardRejectedWriteCount", "0");
            }
            @Override public long xlen(String key) {
                directXlenCalls.incrementAndGet();
                return 0L;
            }
        };

        RedisClientOperations fakeClient = new RedisClientOperations() {
            @Override public UnifiedJedis commands() { return fakeCommands; }
            @Override public Object memoryInfo(String routingKey) {
                int call = memoryInfoCalls.incrementAndGet();
                if (call >= 2) {
                    slowSampleEntered.countDown();
                    try { releaseSlowSample.await(2, TimeUnit.SECONDS); }
                    catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
                }
                return "used_memory:1048576\r\nused_memory_peak:2097152\r\nmaxmemory:1073741824\r\nmaxmemory_policy:noeviction\r\n";
            }
            @Override public AbstractPipeline pipeline() {
                return new CountingStubPipeline(pipelineSyncs);
            }
            @Override public void close() {}
        };

        RedisGuardrailConfig config = RedisGuardrailConfig.builder()
                .enabled(true)
                .producerBackpressureEnabled(true)
                .sampleIntervalMillis(15L)
                .build();
        RedisProducerGuard guard = new RedisProducerGuard(
                fakeClient, config, WriteBehindConfig.defaults(),
                new RedisKeyStrategy("faz5-guard"), null, 0);

        guard.applyBackpressure();
        assertEquals(1, memoryInfoCalls.get());
        assertEquals(1, pipelineSyncs.get(), "Compaction stats + backlog sampled in 1 pipeline RTT");
        assertEquals(0, directHgetAllCalls.get());
        assertEquals(0, directXlenCalls.get());

        Thread.sleep(25L);
        long startNanos = System.nanoTime();
        guard.applyBackpressure();
        long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
        assertTrue(elapsedMillis < 100L, "Foreground thread must NOT block on slow background Redis probe (took " + elapsedMillis + "ms)");
        assertTrue(slowSampleEntered.await(1, TimeUnit.SECONDS), "Background sample must have started asynchronously");
        releaseSlowSample.countDown();

        guard.setManualRuntimeProfile("BALANCED");
        CachePolicy base = CachePolicy.builder().hotEntityLimit(1000).entityTtlSeconds(3600).build();
        CachePolicy first = guard.effectiveCachePolicy(base);
        CachePolicy second = guard.effectiveCachePolicy(base);
        assertSame(first, second, "effectiveCachePolicy must reuse cached CachePolicy instance with zero allocation");
    }

    private static final class CountingStubPipeline extends AbstractPipeline {
        private final AtomicInteger syncs;
        private final List<Runnable> finishers = new ArrayList<>();

        CountingStubPipeline(AtomicInteger syncs) {
            super((redis.clients.jedis.CommandObjects) null);
            this.syncs = syncs;
        }

        private <T> Response<T> stub(T value) {
            Response<T> resp = new Response<>(new redis.clients.jedis.Builder<>() {
                @Override public T build(Object data) { return value; }
            });
            finishers.add(() -> resp.set(value));
            return resp;
        }

        @Override public <T> Response<T> appendCommand(CommandObject<T> commandObject) { return stub(null); }
        @Override public Response<String> get(String key) { return stub(null); }
        @Override public Response<Map<String, String>> hgetAll(String key) { return stub(Map.of()); }
        @Override public Response<Long> xlen(String key) { return stub(0L); }
        @Override public Response<Long> del(String key) { return stub(1L); }
        @Override public Response<Long> incr(String key) { return stub(1L); }
        @Override public Response<Long> srem(String key, String... member) { return stub(1L); }
        @Override public Response<Long> zrem(String key, String... members) { return stub(1L); }
        @Override public void sync() {
            syncs.incrementAndGet();
            for (Runnable finisher : finishers) finisher.run();
            finishers.clear();
        }
        @Override public void close() {}
    }
}
