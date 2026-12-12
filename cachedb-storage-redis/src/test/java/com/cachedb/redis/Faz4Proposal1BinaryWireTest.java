package com.reactor.cachedb.redis;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.reactor.cachedb.core.cache.CachePolicy;
import com.reactor.cachedb.core.codec.BinaryPayloadCodec;
import com.reactor.cachedb.core.config.PageCacheConfig;
import com.reactor.cachedb.core.config.QueryIndexConfig;
import com.reactor.cachedb.core.config.ReadShapeGuardrailConfig;
import com.reactor.cachedb.core.config.RedisFunctionsConfig;
import com.reactor.cachedb.core.config.RedisGuardrailConfig;
import com.reactor.cachedb.core.config.RelationConfig;
import com.reactor.cachedb.core.config.ResourceLimits;
import com.reactor.cachedb.core.config.WriteBehindConfig;
import com.reactor.cachedb.core.model.EntityCodec;
import com.reactor.cachedb.core.model.EntityMetadata;
import com.reactor.cachedb.core.model.RelationDefinition;
import com.reactor.cachedb.core.plan.FetchPlan;
import com.reactor.cachedb.core.query.QueryEvaluator;
import com.reactor.cachedb.core.registry.DefaultEntityRegistry;
import com.reactor.cachedb.core.relation.NoOpRelationBatchLoader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import redis.clients.jedis.CommandObject;
import redis.clients.jedis.UnifiedJedis;
import redis.clients.jedis.executors.CommandExecutor;

final class Faz4Proposal1BinaryWireTest {

    record Invoice(Long id, String customer, String status, long amountCents, String notes) {}

    private static EntityMetadata<Invoice, Long> metadata() {
        return new EntityMetadata<>() {
            @Override public String entityName() { return "Invoice"; }
            @Override public String tableName() { return "invoices"; }
            @Override public String redisNamespace() { return "invoices"; }
            @Override public String idColumn() { return "id"; }
            @Override public String versionColumn() { return "version"; }
            @Override public Class<Invoice> entityType() { return Invoice.class; }
            @Override public Function<Invoice, Long> idAccessor() { return Invoice::id; }
            @Override public List<String> columns() { return List.of("id", "customer", "status", "amountCents", "notes"); }
            @Override public Map<String, String> columnTypes() {
                return Map.of(
                        "id", "java.lang.Long",
                        "customer", "java.lang.String",
                        "status", "java.lang.String",
                        "amountCents", "java.lang.Long",
                        "notes", "java.lang.String");
            }
            @Override public List<RelationDefinition> relations() { return List.of(); }
        };
    }

    private static final class BinaryInvoiceCodec implements EntityCodec<Invoice> {
        final AtomicInteger stringEncodeCalls = new AtomicInteger();
        final AtomicInteger stringDecodeCalls = new AtomicInteger();
        final AtomicInteger rawEncodeCalls = new AtomicInteger();
        final AtomicInteger rawDecodeCalls = new AtomicInteger();

        @Override public boolean binaryWireCodec() { return true; }

        @Override public String toRedisValue(Invoice e) {
            return toBinaryRedisValue(e);
        }

        @Override public Invoice fromRedisValue(String encoded) {
            return fromBinaryRedisValue(encoded);
        }

        @Override public String toBinaryRedisValue(Invoice e) {
            stringEncodeCalls.incrementAndGet();
            var w = BinaryPayloadCodec.stringWriter(5, 96);
            w.writeBoxedLong(0, e.id());
            w.writeString(1, e.customer());
            w.writeString(2, e.status());
            w.writeLong(3, e.amountCents());
            w.writeString(4, e.notes());
            return w.toString();
        }

        @Override public Invoice fromBinaryRedisValue(String encoded) {
            stringDecodeCalls.incrementAndGet();
            var r = BinaryPayloadCodec.stringReader(encoded, 5);
            return new Invoice(
                    r.readBoxedLong(0),
                    r.readString(1),
                    r.readString(2),
                    r.readPrimitiveLong(3),
                    r.readString(4));
        }

        @Override public byte[] toWireBytes(Invoice e) {
            rawEncodeCalls.incrementAndGet();
            var w = BinaryPayloadCodec.writer(5, 96);
            w.writeBoxedLong(0, e.id());
            w.writeString(1, e.customer());
            w.writeString(2, e.status());
            w.writeLong(3, e.amountCents());
            w.writeString(4, e.notes());
            return w.toByteArray();
        }

        @Override public Invoice fromWireBytes(byte[] wire) {
            rawDecodeCalls.incrementAndGet();
            var r = BinaryPayloadCodec.reader(wire, 5);
            return new Invoice(
                    r.readBoxedLong(0),
                    r.readString(1),
                    r.readString(2),
                    r.readPrimitiveLong(3),
                    r.readString(4));
        }

        @Override public Map<String, Object> toColumns(Invoice e) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", e.id());
            m.put("customer", e.customer());
            m.put("status", e.status());
            m.put("amountCents", e.amountCents());
            m.put("notes", e.notes());
            return m;
        }

        @Override public boolean directColumnAccess() { return true; }

        @Override public Object entityColumnValue(Invoice e, String col) {
            return switch (col) {
                case "id" -> e.id();
                case "customer" -> e.customer();
                case "status" -> e.status();
                case "amountCents" -> e.amountCents();
                default -> e.notes();
            };
        }
    }

    @Test
    void binaryKeyPrefixesMatchStandardAndClusterStrategiesByteForByte() {
        RedisKeyStrategy std = new RedisKeyStrategy();
        ClusterHashTagKeyStrategy cluster = new ClusterHashTagKeyStrategy("cachedb");
        RedisBinaryKeyPrefixes stdBin = RedisBinaryKeyPrefixes.forStandardLayout(std, "invoices");
        RedisBinaryKeyPrefixes clusterBin = RedisBinaryKeyPrefixes.forStandardLayout(cluster, "invoices");

        for (Object id : List.of(0L, 42L, -999L, Long.MIN_VALUE, 1234567890123L, "ord-abc-99", "türkçe-öğı-42")) {
            assertArrayEquals(std.entityKey("invoices", id).getBytes(StandardCharsets.UTF_8), stdBin.entityKey(id));
            assertArrayEquals(std.tombstoneKey("invoices", id).getBytes(StandardCharsets.UTF_8), stdBin.tombstoneKey(id));
            assertArrayEquals(std.versionKey("invoices", id).getBytes(StandardCharsets.UTF_8), stdBin.versionKey(id));
            assertArrayEquals(cluster.entityKey("invoices", id).getBytes(StandardCharsets.UTF_8), clusterBin.entityKey(id));
        }
        assertEquals(123456789L, RedisBinaryKeyPrefixes.parseAsciiLong("123456789".getBytes(StandardCharsets.UTF_8)));
        assertEquals(-42L, RedisBinaryKeyPrefixes.parseAsciiLong("-42".getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void rawBinaryWireTransportSavesReadsAndTransparentlyDecodesLegacyV19Payloads() {
        Map<String, byte[]> store = new ConcurrentHashMap<>();
        AtomicLong versions = new AtomicLong();
        AtomicInteger binaryFcallCount = new AtomicInteger();
        AtomicInteger binaryMgetCount = new AtomicInteger();

        UnifiedJedis cmds = new UnifiedJedis(new CommandExecutor() {
            @Override public <T> T executeCommand(CommandObject<T> c) { throw new UnsupportedOperationException(); }
            @Override public void close() {}
        });
        RedisClientOperations redis = new RedisClientOperations() {
            @Override public UnifiedJedis commands() { return cmds; }
            @Override public boolean supportsBinaryTransport() { return true; }
            @Override public Object eval(String script, List<String> keys, List<String> args) { return List.of(); }
            @Override public Object fcallBytes(byte[] name, List<byte[]> keys, List<byte[]> args) {
                binaryFcallCount.incrementAndGet();
                String entityKey = new String(keys.get(0), StandardCharsets.UTF_8);
                byte[] payload = args.get(0);
                store.put(entityKey, payload);
                return versions.incrementAndGet();
            }
            @Override public List<byte[]> mgetBytes(byte[]... keys) {
                binaryMgetCount.incrementAndGet();
                List<byte[]> out = new ArrayList<>(keys.length);
                for (byte[] k : keys) {
                    out.add(store.get(new String(k, StandardCharsets.UTF_8)));
                }
                return out;
            }
            @Override public void close() {}
        };

        RedisKeyStrategy keys = new RedisKeyStrategy();
        EntityMetadata<Invoice, Long> meta = metadata();
        BinaryInvoiceCodec codec = new BinaryInvoiceCodec();
        DefaultEntityRegistry reg = new DefaultEntityRegistry(ResourceLimits.defaults());
        QueryIndexConfig idxOff = QueryIndexConfig.builder()
                .exactIndexEnabled(false).rangeIndexEnabled(false).prefixIndexEnabled(false)
                .textIndexEnabled(false).plannerStatisticsEnabled(false).build();
        RedisQueryIndexManager<Invoice, Long> idx = new RedisQueryIndexManager<>(
                redis, meta, codec, keys, reg, idxOff, RelationConfig.defaults(), new QueryEvaluator(), null);
        CachePolicy policy = CachePolicy.builder().hotEntityLimit(CachePolicy.UNBOUNDED).build();
        RedisPageCacheManager<Invoice, Long> pcm = new RedisPageCacheManager<>(
                redis, meta, codec, policy, keys, new RedisHotSetManager(redis, keys),
                idx, null, ReadShapeGuardrailConfig.defaults());
        RedisProducerGuard guard = new RedisProducerGuard(
                redis, RedisGuardrailConfig.defaults(), WriteBehindConfig.defaults(), keys, "s", 16);
        RedisFunctionExecutor fnExec = new RedisFunctionExecutor(
                redis, RedisFunctionsConfig.defaults(), RedisGuardrailConfig.defaults(),
                WriteBehindConfig.defaults(), new RedisFunctionArgsMapper());

        RedisEntityRepository<Invoice, Long> repo = new RedisEntityRepository<>(
                redis, meta, codec, null, keys, FetchPlan.empty(), policy,
                fnExec, guard, RedisGuardrailConfig.defaults(), "stream", "cstream", 1,
                reg, new NoOpRelationBatchLoader<>(), RelationConfig.defaults(),
                idxOff, null, PageCacheConfig.defaults(), ReadShapeGuardrailConfig.defaults(),
                pcm, new QueryEvaluator(), idx, null, redis, null, null)
                .withBinaryWireTransport(true);

        Invoice fresh = new Invoice(101L, "Acme Corp", "PAID", 995_000L, "Priority shipment Q4-2026");
        repo.saveWithReceipt(fresh);

        assertEquals(1, binaryFcallCount.get());
        assertEquals(1, codec.rawEncodeCalls.get());
        assertEquals(0, codec.stringEncodeCalls.get(), "Binary wire write must not encode UTF-16 ~B2: String");

        byte[] storedRaw = store.get(keys.entityKey("invoices", 101L));
        assertTrue(BinaryPayloadCodec.isBinaryFrame(storedRaw), "Stored Redis payload must be raw 0xCB 0x02 frame");
        String legacyText = codec.toBinaryRedisValue(fresh);
        assertTrue(storedRaw.length < legacyText.length(),
                () -> "Raw binary (" + storedRaw.length + "B) must be strictly smaller than ~B2: text (" + legacyText.length() + "B)");

        // Read back raw binary entity via findById
        Optional<Invoice> loaded = repo.findById(101L);
        assertTrue(loaded.isPresent());
        assertEquals(fresh, loaded.get());
        assertEquals(1, codec.rawDecodeCalls.get());
        assertEquals(0, codec.stringDecodeCalls.get(), "Raw binary read must not allocate UTF-16 String");

        // Coexistence test: seed a legacy v0.19.4 "~B2:..." text payload under ID 102L
        Invoice legacy = new Invoice(102L, "Legacy Inc", "OPEN", 42_000L, "Written by v0.19.4 pod");
        store.put(keys.entityKey("invoices", 102L),
                codec.toBinaryRedisValue(legacy).getBytes(StandardCharsets.UTF_8));

        // Single findAll transparently decodes BOTH raw binary (101L) and legacy ~B2: text (102L)
        List<Invoice> both = repo.findAll(List.of(101L, 102L));
        assertEquals(2, both.size());
        assertEquals(fresh, both.get(0));
        assertEquals(legacy, both.get(1));
        assertTrue(binaryMgetCount.get() >= 2);
    }
}
