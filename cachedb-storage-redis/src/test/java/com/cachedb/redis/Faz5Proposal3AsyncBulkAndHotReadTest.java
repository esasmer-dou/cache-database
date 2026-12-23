package com.reactor.cachedb.redis;

import static org.junit.jupiter.api.Assertions.*;

import com.reactor.cachedb.core.async.CacheAsyncExecutor;
import com.reactor.cachedb.core.cache.CachePolicy;
import com.reactor.cachedb.core.cache.PageWindow;
import com.reactor.cachedb.core.config.QueryIndexConfig;
import com.reactor.cachedb.core.config.ReadShapeGuardrailConfig;
import com.reactor.cachedb.core.config.RedisReadCoalescingConfig;
import com.reactor.cachedb.core.config.RelationConfig;
import com.reactor.cachedb.core.config.ResourceLimits;
import com.reactor.cachedb.core.model.EntityCodec;
import com.reactor.cachedb.core.model.EntityMetadata;
import com.reactor.cachedb.core.model.RelationDefinition;
import com.reactor.cachedb.core.query.QueryEvaluator;
import com.reactor.cachedb.core.registry.DefaultEntityRegistry;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import redis.clients.jedis.AbstractPipeline;
import redis.clients.jedis.CommandObject;
import redis.clients.jedis.Response;
import redis.clients.jedis.UnifiedJedis;

/**
 * Verifies v0.19.6 Step 3:
 * 1) RedisReadCoalescer.tryReadBatchAsync collapses 128-key async bulk read into 1 RTT (not 128)
 * 2) RedisPageCacheManager.getCachedPage fuses 2 MGETs + N hot-set touches into 1 MGET + 1 batch touch
 */
class Faz5Proposal3AsyncBulkAndHotReadTest {

    @Test
    void readBatchAsyncCollapses128KeysIntoSingleBoundedEvalRtt() throws Exception {
        AtomicInteger evalShaCalls = new AtomicInteger();
        UnifiedJedis fakeCommands = new UnifiedJedis() {
            @Override
            public Object evalsha(byte[] sha1, List<byte[]> keys, List<byte[]> args) {
                evalShaCalls.incrementAndGet();
                int keyCount = keys.size();
                List<Object> values = new ArrayList<>(keyCount);
                List<Object> ttls = new ArrayList<>(keyCount);
                for (int i = 0; i < keyCount; i++) {
                    String k = new String(keys.get(i), StandardCharsets.UTF_8);
                    values.add(k.startsWith("e:") ? ("payload-" + k).getBytes(StandardCharsets.UTF_8) : null);
                    ttls.add(RedisPointRead.TTL_NOT_REQUESTED);
                }
                return List.of(values, ttls);
            }
        };
        RedisClientOperations client = new RedisClientOperations() {
            @Override public UnifiedJedis commands() { return fakeCommands; }
            @Override public void close() {}
        };

        try (RedisReadRuntime runtime = new RedisReadRuntime(client, RedisReadCoalescingConfig.defaults(), 8)) {
            List<RedisBoundedPointRead.KeyPair> pairs = new ArrayList<>(128);
            for (int i = 0; i < 128; i++) {
                pairs.add(new RedisBoundedPointRead.KeyPair("e:" + i, "t:" + i, false));
            }
            var batch = runtime.tryReadBatchAsync(pairs);
            assertNotNull(batch, "tryReadBatchAsync must accept 128-key batch");
            RedisPointRead[] reads = batch.result().get(5, TimeUnit.SECONDS);
            batch.physical().get(5, TimeUnit.SECONDS);

            assertEquals(128, reads.length);
            assertEquals("payload-e:0", reads[0].payload());
            assertEquals("payload-e:127", reads[127].payload());
            assertEquals(1, evalShaCalls.get(), "128 keys must execute in 1 single EVALSHA RTT (not 128)");
            assertEquals(1L, runtime.metrics().batches());
            assertEquals(127L, runtime.metrics().coalescedRequests());
        }
    }

    @Test
    void getCachedPageUsesSingleMgetAndSingleBatchedHotSetTouch() {
        AtomicInteger mgetCalls = new AtomicInteger();
        AtomicInteger hotSetEvalCalls = new AtomicInteger();
        List<String> pageIds = new ArrayList<>(50);
        for (int i = 0; i < 50; i++) pageIds.add("id-" + i);

        UnifiedJedis fakeCommands = new UnifiedJedis() {
            @Override public List<String> lrange(String key, long start, long stop) { return pageIds; }
        };
        RedisClientOperations client = new RedisClientOperations() {
            @Override public UnifiedJedis commands() { return fakeCommands; }
            @Override public List<String> mget(String... keys) {
                mgetCalls.incrementAndGet();
                List<String> out = new ArrayList<>(keys.length);
                int half = keys.length / 2;
                for (int i = 0; i < half; i++) out.add("row-" + i);
                for (int i = 0; i < half; i++) out.add(null);
                return out;
            }
            @Override public Object eval(String script, List<String> keys, List<String> args) {
                hotSetEvalCalls.incrementAndGet();
                return List.of();
            }
            @Override public AbstractPipeline pipeline() {
                return new AbstractPipeline((redis.clients.jedis.CommandObjects) null) {
                    @Override public <T> Response<T> appendCommand(CommandObject<T> commandObject) { return null; }
                    @Override public void sync() {}
                    @Override public void close() {}
                };
            }
            @Override public void close() {}
        };

        EntityMetadata<String, String> meta = new EntityMetadata<>() {
            @Override public String entityName() { return "Item"; }
            @Override public String tableName() { return "items"; }
            @Override public String redisNamespace() { return "items"; }
            @Override public String idColumn() { return "id"; }
            @Override public String versionColumn() { return "version"; }
            @Override public Class<String> entityType() { return String.class; }
            @Override public Function<String, String> idAccessor() { return s -> s; }
            @Override public List<String> columns() { return List.of("id", "version"); }
            @Override public Map<String, String> columnTypes() { return Map.of("id", "java.lang.String", "version", "java.lang.Long"); }
            @Override public List<RelationDefinition> relations() { return List.of(); }
        };
        EntityCodec<String> codec = new EntityCodec<>() {
            @Override public String toRedisValue(String e) { return e; }
            @Override public String fromRedisValue(String s) { return s; }
            @Override public Map<String, Object> toColumns(String e) { return Map.of("id", e); }
            @Override public String fromColumns(Map<String, Object> c) { return String.valueOf(c.get("id")); }
        };
        RedisKeyStrategy keys = new RedisKeyStrategy("faz5-p3");
        RedisHotSetManager hotSet = new RedisHotSetManager(client, keys);
        RedisQueryIndexManager<String, String> idx = new RedisQueryIndexManager<>(
                client, meta, codec, keys, new DefaultEntityRegistry(ResourceLimits.defaults()),
                QueryIndexConfig.defaults(), RelationConfig.defaults(), new QueryEvaluator(), null);
        RedisPageCacheManager<String, String> pageManager = new RedisPageCacheManager<>(
                client, meta, codec, CachePolicy.builder().hotEntityLimit(1000).build(),
                keys, hotSet, idx, null, ReadShapeGuardrailConfig.defaults());

        Optional<List<String>> page = pageManager.getCachedPage(new PageWindow(0, 50));
        assertTrue(page.isPresent());
        assertEquals(50, page.get().size());
        assertEquals(1, mgetCalls.get(), "getCachedPage must fuse entity+tombstone into 1 single MGET RTT");
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(2);
        while (hotSetEvalCalls.get() == 0 && System.nanoTime() < deadline) {
            try {
                Thread.sleep(2);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        assertEquals(1, hotSetEvalCalls.get(), "getCachedPage must batch all 50 hot-set touches into 1 RTT (not 50)");
    }
}
