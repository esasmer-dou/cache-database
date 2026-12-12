package com.reactor.cachedb.redis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.reactor.cachedb.core.cache.CachePolicy;
import com.reactor.cachedb.core.config.PageCacheConfig;
import com.reactor.cachedb.core.config.QueryIndexConfig;
import com.reactor.cachedb.core.config.ReadShapeGuardrailConfig;
import com.reactor.cachedb.core.config.RedisFunctionsConfig;
import com.reactor.cachedb.core.config.RedisGuardrailConfig;
import com.reactor.cachedb.core.config.RedisWriteCoalescingConfig;
import com.reactor.cachedb.core.config.RelationConfig;
import com.reactor.cachedb.core.config.ResourceLimits;
import com.reactor.cachedb.core.config.WriteBehindConfig;
import com.reactor.cachedb.core.model.EntityCodec;
import com.reactor.cachedb.core.model.EntityMetadata;
import com.reactor.cachedb.core.model.RelationDefinition;
import com.reactor.cachedb.core.model.WriteReceipt;
import com.reactor.cachedb.core.plan.FetchPlan;
import com.reactor.cachedb.core.query.QueryEvaluator;
import com.reactor.cachedb.core.registry.DefaultEntityRegistry;
import com.reactor.cachedb.core.relation.NoOpRelationBatchLoader;
import com.reactor.cachedb.core.route.RouteCacheContext;
import com.reactor.cachedb.core.route.RouteCacheContract;
import com.reactor.cachedb.core.route.TenantCacheQuota;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import redis.clients.jedis.AbstractPipeline;
import redis.clients.jedis.BuilderFactory;
import redis.clients.jedis.CommandObject;
import redis.clients.jedis.CommandObjects;
import redis.clients.jedis.Response;
import redis.clients.jedis.UnifiedJedis;
import redis.clients.jedis.executors.CommandExecutor;

final class Faz4Proposal2FusedWriteAndCoalescerTest {

    record Order(Long id, String tenant, String name) {}

    private static EntityMetadata<Order, Long> metadata() {
        return new EntityMetadata<>() {
            @Override public String entityName() { return "Order"; }
            @Override public String tableName() { return "orders"; }
            @Override public String redisNamespace() { return "orders"; }
            @Override public String idColumn() { return "id"; }
            @Override public String versionColumn() { return "version"; }
            @Override public Class<Order> entityType() { return Order.class; }
            @Override public Function<Order, Long> idAccessor() { return Order::id; }
            @Override public List<String> columns() { return List.of("id", "tenant", "name"); }
            @Override public Map<String, String> columnTypes() {
                return Map.of("id", "java.lang.Long", "tenant", "java.lang.String", "name", "java.lang.String");
            }
            @Override public List<RelationDefinition> relations() { return List.of(); }
        };
    }

    private static EntityCodec<Order> codec() {
        return new EntityCodec<>() {
            @Override public String toRedisValue(Order o) { return o.id() + ":" + o.tenant() + ":" + o.name(); }
            @Override public Order fromRedisValue(String s) {
                String[] p = s.split(":");
                return new Order(Long.parseLong(p[0]), p[1], p[2]);
            }
            @Override public Map<String, Object> toColumns(Order o) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", o.id());
                m.put("tenant", o.tenant());
                m.put("name", o.name());
                return m;
            }
            @Override public boolean directColumnAccess() { return true; }
            @Override public Object entityColumnValue(Order o, String col) {
                return switch (col) {
                    case "id" -> o.id();
                    case "tenant" -> o.tenant();
                    default -> o.name();
                };
            }
        };
    }

    @Test
    void atomicTenantQuotaAdmissionUsesSingleEvalRttInsteadOfDistributedLockLoop() {
        AtomicInteger evalCalls = new AtomicInteger();
        AtomicInteger directCmdCalls = new AtomicInteger();
        UnifiedJedis cmds = new UnifiedJedis(new CommandExecutor() {
            @Override public <T> T executeCommand(CommandObject<T> c) {
                directCmdCalls.incrementAndGet();
                throw new AssertionError("Should not fall back to sequential locked commands: " + c);
            }
            @Override public void close() {}
        });
        RedisClientOperations redis = new RedisClientOperations() {
            @Override public UnifiedJedis commands() { return cmds; }
            @Override public Object eval(String script, List<String> keys, List<String> args) {
                if (keys.size() == 1) {
                    // RedisHotSetManager.recordAccess
                    return List.of();
                }
                evalCalls.incrementAndGet();
                if (keys.size() == 5) {
                    // ATOMIC_TENANT_TOUCH_SCRIPT
                    return 1L;
                }
                assertEquals(4, keys.size());
                // Simulate admitted on id=1 and denied on id=2
                return "1".equals(args.get(0)) ? 1L : 0L;
            }
            @Override public void close() {}
        };

        RedisKeyStrategy keys = new RedisKeyStrategy();
        EntityMetadata<Order, Long> meta = metadata();
        EntityCodec<Order> codec = codec();
        DefaultEntityRegistry reg = new DefaultEntityRegistry(ResourceLimits.defaults());
        RedisQueryIndexManager<Order, Long> idx = new RedisQueryIndexManager<>(
                redis, meta, codec, keys, reg, QueryIndexConfig.defaults(),
                RelationConfig.defaults(), new QueryEvaluator(), null);
        RedisPageCacheManager<Order, Long> pcm = new RedisPageCacheManager<>(
                redis, meta, codec, CachePolicy.builder().hotEntityLimit(CachePolicy.UNBOUNDED).build(),
                keys, new RedisHotSetManager(redis, keys),
                idx, null, ReadShapeGuardrailConfig.defaults());

        RouteCacheContract contract = RouteCacheContract.builder()
                .routeName("orders-write")
                .tenantQuota(new TenantCacheQuota("tenant", 10L, 0L, false))
                .build();
        RouteCacheContext.runWithContract(contract, () -> {
            assertTrue(pcm.allowTenantQuota(1L, Map.of("tenant", "t1"), 128L));
            assertFalse(pcm.allowTenantQuota(2L, Map.of("tenant", "t1"), 128L));
            pcm.recordEntityAccess(1L, Map.of("tenant", "t1"), 128L);
        });
        assertEquals(3, evalCalls.get(), "Exactly 1 atomic Lua RTT per admission and 1 per touch");
        assertEquals(0, directCmdCalls.get(), "Zero distributed lock or sequential command RTTs");
    }

    @Test
    void writeCoalescerFoldsConcurrentVirtualThreadSavesAndSplitsDuplicateIds() throws Exception {
        AtomicInteger fcallPipelines = new AtomicInteger();
        AtomicInteger fcallOps = new AtomicInteger();
        AtomicLong versionSeq = new AtomicLong();

        UnifiedJedis cmds = new UnifiedJedis(new CommandExecutor() {
            @Override public <T> T executeCommand(CommandObject<T> c) { throw new UnsupportedOperationException(); }
            @Override public void close() {}
        });

        RedisClientOperations redis = new RedisClientOperations() {
            @Override public UnifiedJedis commands() { return cmds; }
            @Override public Object eval(String script, List<String> keys, List<String> args) {
                return List.of();
            }
            @Override public AbstractPipeline pipeline() {
                return new AbstractPipeline(new CommandObjects()) {
                    private final List<Runnable> ops = new ArrayList<>();
                    @Override protected <T> Response<T> appendCommand(CommandObject<T> command) {
                        throw new UnsupportedOperationException();
                    }
                    @Override public Response<Object> fcall(String name, List<String> keys, List<String> args) {
                        Response<Object> r = new Response<>(BuilderFactory.RAW_OBJECT);
                        ops.add(() -> {
                            fcallOps.incrementAndGet();
                            r.set(versionSeq.incrementAndGet());
                        });
                        return r;
                    }
                    @Override public void sync() {
                        if (!ops.isEmpty()) {
                            fcallPipelines.incrementAndGet();
                            try { Thread.sleep(3); } catch (InterruptedException ignored) {}
                            for (Runnable op : ops) op.run();
                        }
                    }
                    @Override public void close() {}
                };
            }
            @Override public void close() {}
        };

        RedisKeyStrategy keys = new RedisKeyStrategy();
        EntityMetadata<Order, Long> meta = metadata();
        EntityCodec<Order> codec = codec();
        DefaultEntityRegistry reg = new DefaultEntityRegistry(ResourceLimits.defaults());
        QueryIndexConfig idxDisabled = QueryIndexConfig.builder()
                .exactIndexEnabled(false)
                .rangeIndexEnabled(false)
                .prefixIndexEnabled(false)
                .textIndexEnabled(false)
                .plannerStatisticsEnabled(false)
                .build();
        RedisQueryIndexManager<Order, Long> idx = new RedisQueryIndexManager<>(
                redis, meta, codec, keys, reg, idxDisabled,
                RelationConfig.defaults(), new QueryEvaluator(), null);
        RedisHotSetManager hotSet = new RedisHotSetManager(redis, keys);
        CachePolicy policy = CachePolicy.builder().hotEntityLimit(CachePolicy.UNBOUNDED).build();
        RedisPageCacheManager<Order, Long> pcm = new RedisPageCacheManager<>(
                redis, meta, codec, policy, keys, hotSet, idx, null, ReadShapeGuardrailConfig.defaults());
        RedisProducerGuard guard = new RedisProducerGuard(
                redis, RedisGuardrailConfig.defaults(), WriteBehindConfig.defaults(), keys, "s", 16);
        RedisFunctionExecutor fnExec = new RedisFunctionExecutor(
                redis, RedisFunctionsConfig.defaults(), RedisGuardrailConfig.defaults(),
                WriteBehindConfig.defaults(), new RedisFunctionArgsMapper());

        RedisEntityRepository<Order, Long> repo = new RedisEntityRepository<>(
                redis, meta, codec, null, keys, FetchPlan.empty(), policy,
                fnExec, guard, RedisGuardrailConfig.defaults(), "stream", "cstream", 1,
                reg, new NoOpRelationBatchLoader<>(), RelationConfig.defaults(),
                idxDisabled, null, PageCacheConfig.defaults(), ReadShapeGuardrailConfig.defaults(),
                pcm, new QueryEvaluator(), idx, null, redis, null, null)
                .withWriteCoalescing(RedisWriteCoalescingConfig.builder()
                        .enabled(true).maxBatchSize(32).maxLingerMicros(1500).build());

        int writers = 24;
        CountDownLatch start = new CountDownLatch(1);
        try (var exec = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<WriteReceipt<Order, Long>>> futures = new ArrayList<>(writers);
            for (int i = 0; i < writers; i++) {
                // Intentionally include 4 writers targeting the same ID (1L) to verify conflict splitting
                long id = i < 4 ? 1L : (long) (i + 10);
                Order order = new Order(id, "t1", "order-" + i);
                futures.add(exec.submit(() -> {
                    start.await(5, TimeUnit.SECONDS);
                    return repo.saveWithReceipt(order);
                }));
            }
            start.countDown();
            for (Future<WriteReceipt<Order, Long>> f : futures) {
                WriteReceipt<Order, Long> receipt = f.get(10, TimeUnit.SECONDS);
                assertTrue(receipt.version() > 0);
            }
        }
        assertEquals(writers, fcallOps.get());
        assertTrue(fcallPipelines.get() < writers / 2,
                () -> "Expected coalescing to fold 24 writers into few pipelines, got " + fcallPipelines.get());
        assertTrue(repo.writeCoalescer().coalescedWrites() > 0);
    }
}
