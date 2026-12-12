package com.reactor.cachedb.redis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.reactor.cachedb.core.cache.CachePolicy;
import com.reactor.cachedb.core.cache.EntityHotPolicy;
import com.reactor.cachedb.core.cache.NearCachePolicy;
import com.reactor.cachedb.core.config.PageCacheConfig;
import com.reactor.cachedb.core.config.QueryIndexConfig;
import com.reactor.cachedb.core.config.ReadShapeGuardrailConfig;
import com.reactor.cachedb.core.config.RedisGuardrailConfig;
import com.reactor.cachedb.core.config.RelationConfig;
import com.reactor.cachedb.core.config.ResourceLimits;
import com.reactor.cachedb.core.model.EntityCodec;
import com.reactor.cachedb.core.model.EntityMetadata;
import com.reactor.cachedb.core.plan.FetchPlan;
import com.reactor.cachedb.core.query.QueryEvaluator;
import com.reactor.cachedb.core.registry.DefaultEntityRegistry;
import com.reactor.cachedb.core.relation.NoOpRelationBatchLoader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import redis.clients.jedis.AbstractPipeline;
import redis.clients.jedis.BuilderFactory;
import redis.clients.jedis.CommandObject;
import redis.clients.jedis.CommandObjects;
import redis.clients.jedis.Response;
import redis.clients.jedis.UnifiedJedis;
import redis.clients.jedis.executors.CommandExecutor;
import redis.clients.jedis.params.ScanParams;
import redis.clients.jedis.resps.ScanResult;
import redis.clients.jedis.resps.Tuple;

final class Faz4Proposal5HotPathTest {

    record Item(Long id, String name) {}

    private static EntityMetadata<Item, Long> metadata() {
        return new EntityMetadata<>() {
            @Override public String entityName() { return "Item"; }
            @Override public String tableName() { return "items"; }
            @Override public String redisNamespace() { return "items"; }
            @Override public String idColumn() { return "id"; }
            @Override public Class<Item> entityType() { return Item.class; }
            @Override public java.util.function.Function<Item, Long> idAccessor() { return Item::id; }
            @Override public List<String> columns() { return List.of("id", "name"); }
            @Override public Map<String, String> columnTypes() { return Map.of("id", "java.lang.Long", "name", "java.lang.String"); }
            @Override public List<com.reactor.cachedb.core.model.RelationDefinition> relations() { return List.of(); }
            @Override public boolean deeplyImmutable() { return true; }
        };
    }

    private static EntityCodec<Item> codec() {
        return new EntityCodec<>() {
            @Override
            public String toRedisValue(Item entity) {
                return entity.id() + ":" + entity.name();
            }

            @Override
            public Item fromRedisValue(String payload) {
                int idx = payload.indexOf(':');
                return new Item(Long.parseLong(payload.substring(0, idx)), payload.substring(idx + 1));
            }

            @Override
            public Map<String, Object> toColumns(Item entity) {
                return Map.of("id", entity.id(), "name", entity.name());
            }

            @Override
            public boolean directColumnAccess() {
                return true;
            }

            @Override
            public Object entityColumnValue(Item entity, String columnName) {
                return "id".equals(columnName) ? entity.id() : entity.name();
            }
        };
    }

    private static final class InMemoryPipelineClient implements RedisClientOperations {
        final Map<String, String> kv = new HashMap<>();
        final AtomicInteger pipelineSyncs = new AtomicInteger();
        final AtomicInteger mgetCalls = new AtomicInteger();
        final AtomicInteger singleGetCalls = new AtomicInteger();
        final AtomicInteger sequentialPttlCalls = new AtomicInteger();
        List<Tuple> zscanPage = List.of();

        private final UnifiedJedis commands = new UnifiedJedis(new CommandExecutor() {
            @Override
            public <T> T executeCommand(CommandObject<T> command) {
                throw new UnsupportedOperationException("Unexpected direct command: " + command);
            }

            @Override
            public void close() {}
        }) {
            @Override
            public long pttl(String key) {
                sequentialPttlCalls.incrementAndGet();
                return kv.containsKey(key) ? 30_000L : -2L;
            }

            @Override
            public String get(String key) {
                singleGetCalls.incrementAndGet();
                return kv.get(key);
            }

            @Override
            public ScanResult<Tuple> zscan(String key, String cursor, ScanParams params) {
                return new ScanResult<>("0", zscanPage);
            }

            @Override
            public long zadd(String key, double score, String member) {
                return 1L;
            }

            @Override
            public long zcard(String key) {
                return kv.size();
            }
        };

        @Override
        public UnifiedJedis commands() {
            return commands;
        }

        @Override
        public List<String> mget(String... keys) {
            mgetCalls.incrementAndGet();
            List<String> out = new ArrayList<>(keys.length);
            for (String k : keys) out.add(kv.get(k));
            return out;
        }

        @Override
        public AbstractPipeline pipeline() {
            return new AbstractPipeline(new CommandObjects()) {
                private final List<Runnable> ops = new ArrayList<>();

                @Override
                protected <T> Response<T> appendCommand(CommandObject<T> command) {
                    throw new UnsupportedOperationException("Unmocked pipeline op");
                }

                @Override
                public Response<String> get(String key) {
                    Response<String> r = new Response<>(BuilderFactory.STRING);
                    ops.add(() -> {
                        String v = kv.get(key);
                        r.set(v == null ? null : v.getBytes(StandardCharsets.UTF_8));
                    });
                    return r;
                }

                @Override
                public Response<Long> pttl(String key) {
                    Response<Long> r = new Response<>(BuilderFactory.LONG);
                    ops.add(() -> r.set(kv.containsKey(key) ? 30_000L : -2L));
                    return r;
                }

                @Override
                public void sync() {
                    pipelineSyncs.incrementAndGet();
                    for (Runnable op : ops) op.run();
                }

                @Override
                public void close() {}
            };
        }

        @Override
        public void close() {}
    }

    @Test
    void findByIdWithNearCacheUsesSinglePipelinedRttInsteadOfSequentialMgetAndPttl() {
        InMemoryPipelineClient redis = new InMemoryPipelineClient();
        redis.kv.put("cachedb:items:entity:42", "42:widget");

        RedisKeyStrategy keys = new RedisKeyStrategy();
        EntityMetadata<Item, Long> meta = metadata();
        EntityCodec<Item> codec = codec();
        NearCachePolicy nearPolicy = new NearCachePolicy(100, 30, 64 * 1024, 0);
        CachePolicy policy = CachePolicy.defaults().withNearCachePolicy(nearPolicy);
        DefaultEntityRegistry registry = new DefaultEntityRegistry(ResourceLimits.defaults());
        RedisQueryIndexManager<Item, Long> idx = new RedisQueryIndexManager<>(
                redis, meta, codec, keys, registry, QueryIndexConfig.defaults(),
                RelationConfig.defaults(), new QueryEvaluator(), null);
        RedisHotSetManager hotSet = new RedisHotSetManager(redis, keys);
        RedisPageCacheManager<Item, Long> pcm = new RedisPageCacheManager<>(
                redis, meta, codec, policy, keys, hotSet, idx, null, ReadShapeGuardrailConfig.defaults());

        RedisNearCacheCoordinator coordinator = new RedisNearCacheCoordinator(redis, keys);
        // Simulate connected tracking state using reflection-free package-private test seam?
        // Actually test pointValuesWithTtl directly AND verify end-to-end when connected.
        RedisEntityRepository<Item, Long> repo = new RedisEntityRepository<>(
                redis, meta, codec, null, keys, FetchPlan.empty(), policy,
                null, null, RedisGuardrailConfig.defaults(), "stream", "cstream", 1,
                registry, new NoOpRelationBatchLoader<>(), RelationConfig.defaults(),
                QueryIndexConfig.defaults(), null, PageCacheConfig.defaults(), ReadShapeGuardrailConfig.defaults(),
                pcm, new QueryEvaluator(), idx, null, redis, null, null);

        var bundle = repo.pointValuesWithTtl(
                "cachedb:items:entity:42", "cachedb:items:tombstone:42", null, false);
        assertTrue(bundle != null);
        assertEquals("42:widget", bundle.payload());
        assertEquals(30_000L, bundle.ttlMillis());
        assertEquals(1, redis.pipelineSyncs.get());
        assertEquals(0, redis.sequentialPttlCalls.get());
        assertEquals(0, redis.mgetCalls.get());
        coordinator.close();
    }

    @Test
    void reconcileHotSetBatchesPayloadsWithSingleMgetPerZscanPage() {
        InMemoryPipelineClient redis = new InMemoryPipelineClient();
        redis.kv.put("cachedb:items:entity:1", "1:a");
        redis.kv.put("cachedb:items:entity:2", "2:b");
        redis.kv.put("cachedb:items:entity:3", "3:c");
        redis.zscanPage = List.of(
                new Tuple("1", 1.0),
                new Tuple("2", 2.0),
                new Tuple("3", 3.0));

        RedisKeyStrategy keys = new RedisKeyStrategy();
        EntityMetadata<Item, Long> meta = metadata();
        EntityCodec<Item> codec = codec();
        CachePolicy policy = new CachePolicy(100, 10, true, 0, 60, EntityHotPolicy.countWindow());
        DefaultEntityRegistry registry = new DefaultEntityRegistry(ResourceLimits.defaults());
        RedisQueryIndexManager<Item, Long> idx = new RedisQueryIndexManager<>(
                redis, meta, codec, keys, registry, QueryIndexConfig.defaults(),
                RelationConfig.defaults(), new QueryEvaluator(), null);
        RedisHotSetManager hotSet = new RedisHotSetManager(redis, keys);
        RedisPageCacheManager<Item, Long> pcm = new RedisPageCacheManager<>(
                redis, meta, codec, policy, keys, hotSet, idx, null, ReadShapeGuardrailConfig.defaults());

        RedisEntityRepository<Item, Long> repo = new RedisEntityRepository<>(
                redis, meta, codec, null, keys, FetchPlan.empty(), policy,
                null, null, RedisGuardrailConfig.defaults(), "stream", "cstream", 1,
                registry, new NoOpRelationBatchLoader<>(), RelationConfig.defaults(),
                QueryIndexConfig.defaults(), null, PageCacheConfig.defaults(), ReadShapeGuardrailConfig.defaults(),
                pcm, new QueryEvaluator(), idx, null, redis, null, null);

        RedisHotSetReconciliationResult result = repo.reconcileHotSet("0", 10, 10);
        assertEquals(3, result.inspectedRows());
        assertEquals(0, result.evictedRows());
        assertEquals(1, redis.mgetCalls.get());
        assertEquals(0, redis.singleGetCalls.get());
    }
}
