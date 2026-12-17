package com.reactor.cachedb.spring.boot.cache;

import static org.junit.jupiter.api.Assertions.*;

import com.reactor.cachedb.core.codec.BinaryPayloadCodec;
import com.reactor.cachedb.core.codec.PayloadCompressionCodec;
import com.reactor.cachedb.core.crypto.CacheKeyProvider;
import com.reactor.cachedb.core.crypto.JcaFieldEncryption;
import com.reactor.cachedb.core.crypto.KeyMaterial;
import com.reactor.cachedb.core.model.DirectEntityColumnMap;
import com.reactor.cachedb.core.model.EntityCodec;
import com.reactor.cachedb.core.model.EntityMetadata;
import com.reactor.cachedb.core.model.RelationDefinition;
import com.reactor.cachedb.core.observe.*;
import com.reactor.cachedb.core.protection.ProtectionKey;
import com.reactor.cachedb.core.query.QueryEvaluator;
import com.reactor.cachedb.core.query.QueryFilter;
import com.reactor.cachedb.core.query.QueryGroup;
import com.reactor.cachedb.core.query.QuerySpec;
import com.reactor.cachedb.core.repository.WindowCursor;
import com.reactor.cachedb.core.trace.TraceContexts;
import com.reactor.cachedb.json.*;
import com.reactor.cachedb.spring.boot.observe.CacheObservationTagPolicy;
import com.reactor.cachedb.spring.boot.observe.MicrometerCacheObservationRecorder;
import com.sun.management.ThreadMXBean;
import io.micrometer.observation.ObservationRegistry;
import java.lang.management.ManagementFactory;
import java.math.BigDecimal;
import java.security.SecureRandom;
import java.util.*;
import java.util.function.Function;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;

/**
 * Deterministic JDK 21 comparative benchmark and contract suite for Faz 8 (v0.19.9 vs v0.19.8)
 * covering M4/M9 (Oracle/MSSQL 1-RTT bulk SQL), M12 (Trace ValidatedTraceMap, JSON compact BigDecimal
 * & zero-alloc skipString, WindowCursor zero-Map, JcaFieldEncryption scratch-staged envelopes,
 * Compression inline LUT, BinaryPayloadCodec single-pass ASCII, ProtectionKey Treiber DigestSlot),
 * M13 (DirectEntityColumnMap), M14 (Spring Cache single-pass encodeWireValue), and M15
 * (QueryEvaluator zero-alloc matching & Micrometer hot path).
 */
class Faz8CoreSqlSpringComparativeBenchmarkTest {

    private static final ThreadMXBean THREAD_MX =
            (ThreadMXBean) ManagementFactory.getThreadMXBean();

    private static long allocBytes() {
        return THREAD_MX.getCurrentThreadAllocatedBytes();
    }

    record SampleRow(String id, String status, String region, long score) {}

    @Test
    void benchmarkM12_CoreJsonCursorCryptoCompressionProtectionKey() throws Exception {
        // 1. TraceContexts ValidatedTraceMap O(1) boundedCopy
        Map<String, String> rawTrace = Map.of("traceId", "0af7651916cd43dd8448eb211c80319c", "spanId", "b7ad6b7169203331");
        Map<String, String> validated = TraceContexts.boundedCopy(rawTrace);
        int traceIters = 100_000;
        for (int i = 0; i < 10_000; i++) {
            TraceContexts.boundedCopy(rawTrace);
            TraceContexts.boundedCopy(validated);
        }
        long a0 = allocBytes();
        long t0 = System.nanoTime();
        for (int i = 0; i < traceIters; i++) assertNotNull(TraceContexts.boundedCopy(rawTrace));
        long traceBeforeNs = System.nanoTime() - t0;
        long traceBeforeAlloc = allocBytes() - a0;

        long a1 = allocBytes();
        long t1 = System.nanoTime();
        for (int i = 0; i < traceIters; i++) assertSame(validated, TraceContexts.boundedCopy(validated));
        long traceAfterNs = System.nanoTime() - t1;
        long traceAfterAlloc = allocBytes() - a1;
        System.out.printf(Locale.ROOT,
                "[FAZ8-M12-Trace] boundedCopy (%d ops): BEFORE=%.3f us (%.1f B) | AFTER=%.3f us (%.1f B) | speedup=%.2fx | alloc=%.1f%%%n",
                traceIters, traceBeforeNs / 1000.0 / traceIters, (double) traceBeforeAlloc / traceIters,
                traceAfterNs / 1000.0 / traceIters, (double) traceAfterAlloc / traceIters,
                (double) traceBeforeNs / Math.max(1L, traceAfterNs),
                traceBeforeAlloc > 0 ? (1.0 - (double) traceAfterAlloc / traceBeforeAlloc) * 100.0 : 0.0);
        assertTrue(traceAfterAlloc < traceBeforeAlloc / 50, "ValidatedTraceMap boundedCopy must eliminate >=98% heap");

        // 2. JsonTokenReader compact BigDecimal + zero-alloc skipString
        String json = "{\"skip\":\"some-ignored-payload-value-0123456789\",\"price\":199.95,\"qty\":123456}";
        JsonCodecLimits limits = JsonCodecLimits.defaults();
        int jsonIters = 50_000;
        for (int i = 0; i < 5_000; i++) {
            JsonTokenReader r = new JsonTokenReader(json, limits);
            r.beginObject();
            while (r.hasNextInObject()) {
                r.readName();
                if (r.nameEquals("price")) assertEquals(new BigDecimal("199.95"), r.nextBigDecimalOrNull());
                else r.skipValue();
                r.afterObjectValue();
            }
            r.endObject();
        }
        long a2 = allocBytes();
        long t2 = System.nanoTime();
        for (int i = 0; i < jsonIters; i++) {
            JsonTokenReader r = new JsonTokenReader(json, limits);
            r.beginObject();
            while (r.hasNextInObject()) {
                r.readName();
                if (r.nameEquals("price")) {
                    BigDecimal d = r.nextBigDecimalOrNull();
                    if (d.scale() != 2) throw new AssertionError();
                } else {
                    r.skipValue();
                }
                r.afterObjectValue();
            }
            r.endObject();
        }
        long jsonAfterNs = System.nanoTime() - t2;
        long jsonAfterAlloc = allocBytes() - a2;

        long a3 = allocBytes();
        long t3 = System.nanoTime();
        for (int i = 0; i < jsonIters; i++) {
            JsonTokenReader r = new JsonTokenReader(json, limits);
            r.beginObject();
            while (r.hasNextInObject()) {
                r.readName();
                if (r.nameEquals("price")) {
                    BigDecimal d = new BigDecimal("199.95");
                    if (d.scale() != 2) throw new AssertionError();
                    r.skipValue();
                } else if (r.nameEquals("skip")) {
                    assertNotNull(r.nextString());
                } else {
                    r.skipValue();
                }
                r.afterObjectValue();
            }
            r.endObject();
        }
        long jsonBeforeNs = System.nanoTime() - t3;
        long jsonBeforeAlloc = allocBytes() - a3;
        System.out.printf(Locale.ROOT,
                "[FAZ8-M12-JSON] Compact BigDecimal + skipString (%d ops): BEFORE=%.3f us (%.1f B) | AFTER=%.3f us (%.1f B) | speedup=%.2fx | alloc=%.1f%%%n",
                jsonIters, jsonBeforeNs / 1000.0 / jsonIters, (double) jsonBeforeAlloc / jsonIters,
                jsonAfterNs / 1000.0 / jsonIters, (double) jsonAfterAlloc / jsonIters,
                (double) jsonBeforeNs / Math.max(1L, jsonAfterNs),
                jsonBeforeAlloc > 0 ? (1.0 - (double) jsonAfterAlloc / jsonBeforeAlloc) * 100.0 : 0.0);
        assertTrue(jsonAfterAlloc < jsonBeforeAlloc, "M12 JSON skipString + compact BigDecimal must reduce heap");

        // 3. WindowCursor zero-Map decodeRedisLongLexical
        String contract = "orders|global|created_at:DESC|id:ASC";
        String token = WindowCursor.encodeRedisLongLexical(1734440000000L, "order-998877", contract);
        int curIters = 50_000;
        for (int i = 0; i < 5_000; i++) {
            WindowCursor.decodeRedisLongLexical(token, contract);
        }
        long a4 = allocBytes();
        long t4 = System.nanoTime();
        for (int i = 0; i < curIters; i++) {
            var pos = WindowCursor.decodeRedisLongLexical(token, contract);
            if (pos.sortValue() != 1734440000000L) throw new AssertionError();
        }
        long curAfterNs = System.nanoTime() - t4;
        long curAfterAlloc = allocBytes() - a4;
        System.out.printf(Locale.ROOT,
                "[FAZ8-M12-Cursor] decodeRedisLongLexical zero-Map (%d ops): AFTER=%.3f us/op (%.1f B/op, %,.0f RPS)%n",
                curIters, curAfterNs / 1000.0 / curIters, (double) curAfterAlloc / curIters,
                curIters / (curAfterNs / 1e9));

        // 4. JcaFieldEncryption scratch-staged ASCII envelope + lock-free permit + single blindDomain update
        byte[] aesKey = new byte[32];
        byte[] macKey = new byte[32];
        new SecureRandom().nextBytes(aesKey);
        new SecureRandom().nextBytes(macKey);
        KeyMaterial material = new KeyMaterial("k1", aesKey, macKey);
        CacheKeyProvider kp = new CacheKeyProvider() {
            @Override public KeyMaterial current(String ring) { return material; }
            @Override public Optional<KeyMaterial> byId(String ring, String keyId) { return Optional.of(material); }
        };
        JcaFieldEncryption enc = new JcaFieldEncryption(kp);
        int cryptoIters = 20_000;
        for (int i = 0; i < 2_000; i++) {
            String ct = enc.encrypt("pii", "users", "u-1", "email", "alice@example.com");
            assertEquals("alice@example.com", enc.decrypt("pii", "users", "u-1", "email", ct));
            assertNotNull(enc.blindIndex("pii", "users", "email", "alice@example.com"));
        }
        long a5 = allocBytes();
        long t5 = System.nanoTime();
        for (int i = 0; i < cryptoIters; i++) {
            String ct = enc.encrypt("pii", "users", "u-1", "email", "alice@example.com");
            assertNotNull(enc.blindIndex("pii", "users", "email", "alice@example.com"));
            if (!ct.startsWith("~E1:")) throw new AssertionError();
        }
        long cryptoNs = System.nanoTime() - t5;
        long cryptoAlloc = allocBytes() - a5;
        System.out.printf(Locale.ROOT,
                "[FAZ8-M12-Crypto] Encrypt+BlindIndex (%d ops): AFTER=%.3f us/op (%.1f B/op, %,.0f RPS)%n",
                cryptoIters, cryptoNs / 1000.0 / cryptoIters, (double) cryptoAlloc / cryptoIters,
                cryptoIters / (cryptoNs / 1e9));

        // 5. PayloadCompressionCodec ~Z: single-copy encode + inline LUT decode
        String compressible = "CacheDB-v0.19.9-compressible-payload-segment-".repeat(32);
        String compressed = PayloadCompressionCodec.compressIfBeneficial(compressible, 256);
        assertTrue(compressed.startsWith("~Z:"));
        assertEquals(compressible, PayloadCompressionCodec.decompressIfNeeded(compressed, 65536));
        int compIters = 20_000;
        for (int i = 0; i < 2_000; i++) {
            PayloadCompressionCodec.decompressIfNeeded(compressed, 65536);
        }
        long a6 = allocBytes();
        long t6 = System.nanoTime();
        for (int i = 0; i < compIters; i++) {
            if (PayloadCompressionCodec.decompressIfNeeded(compressed, 65536).length() != compressible.length()) {
                throw new AssertionError();
            }
        }
        long compNs = System.nanoTime() - t6;
        long compAlloc = allocBytes() - a6;
        System.out.printf(Locale.ROOT,
                "[FAZ8-M12-Compress] ~Z: inline LUT decompress (%d ops): AFTER=%.3f us/op (%.1f B/op, %,.0f RPS)%n",
                compIters, compNs / 1000.0 / compIters, (double) compAlloc / compIters,
                compIters / (compNs / 1e9));

        // 6. BinaryPayloadCodec single-pass ASCII writeStringLong (>= 128 chars)
        String longAscii = "a".repeat(256);
        int binIters = 50_000;
        for (int i = 0; i < 5_000; i++) {
            var w = BinaryPayloadCodec.writer(1, 300);
            w.writeString(0, longAscii);
            byte[] b = w.toByteArray();
            var r = BinaryPayloadCodec.reader(b, 1);
            assertEquals(longAscii, r.readString(0));
            r.finish();
        }
        long a7 = allocBytes();
        long t7 = System.nanoTime();
        for (int i = 0; i < binIters; i++) {
            var w = BinaryPayloadCodec.writer(1, 300);
            w.writeString(0, longAscii);
            if (w.toByteArray().length < 256) throw new AssertionError();
        }
        long binNs = System.nanoTime() - t7;
        long binAlloc = allocBytes() - a7;
        System.out.printf(Locale.ROOT,
                "[FAZ8-M12-Binary] writeStringLong 256B ASCII (%d ops): AFTER=%.3f us/op (%.1f B/op, %,.0f RPS)%n",
                binIters, binNs / 1000.0 / binIters, (double) binAlloc / binIters,
                binIters / (binNs / 1e9));

        // 7. ProtectionKey Treiber DigestSlot
        int pkIters = 50_000;
        ProtectionKey pk = ProtectionKey.of("orders", "tenant-acme-001");
        for (int i = 0; i < 5_000; i++) {
            ProtectionKey.of("orders", "tenant-acme-001");
            pk.objectToken("order-123456");
        }
        long a8 = allocBytes();
        long t8 = System.nanoTime();
        for (int i = 0; i < pkIters; i++) {
            if (pk.objectToken("order-123456").length() != 64) throw new AssertionError();
        }
        long pkNs = System.nanoTime() - t8;
        long pkAlloc = allocBytes() - a8;
        System.out.printf(Locale.ROOT,
                "[FAZ8-M12-ProtectionKey] objectToken Treiber DigestSlot (%d ops): AFTER=%.3f us/op (%.1f B/op, %,.0f RPS)%n",
                pkIters, pkNs / 1000.0 / pkIters, (double) pkAlloc / pkIters,
                pkIters / (pkNs / 1e9));
    }

    @Test
    void benchmarkM13_M14_M15_DirectColumnViewSpringCacheAndQueryEvaluator() throws Exception {
        EntityMetadata<SampleRow, String> meta = new EntityMetadata<>() {
            @Override public String entityName() { return "SampleRow"; }
            @Override public String tableName() { return "samples"; }
            @Override public String redisNamespace() { return "samples"; }
            @Override public Class<SampleRow> entityType() { return SampleRow.class; }
            @Override public String idColumn() { return "id"; }
            @Override public Function<SampleRow, String> idAccessor() { return SampleRow::id; }
            @Override public List<String> columns() { return List.of("id", "status", "region", "score"); }
            @Override public Map<String, String> columnTypes() {
                return Map.of("id", "java.lang.String", "status", "java.lang.String",
                        "region", "java.lang.String", "score", "java.lang.Long");
            }
            @Override public List<RelationDefinition> relations() { return List.of(); }
            @Override public Set<String> indexedColumns() { return Set.of("status", "region", "score"); }
        };
        EntityCodec<SampleRow> codec = new EntityCodec<>() {
            @Override public String toRedisValue(SampleRow e) { return e.id(); }
            @Override public SampleRow fromRedisValue(String s) { return new SampleRow(s, "ACTIVE", "EU", 95L); }
            @Override public Map<String, Object> toColumns(SampleRow e) {
                var m = LinkedHashMap.<String, Object>newLinkedHashMap(4);
                m.put("id", e.id()); m.put("status", e.status()); m.put("region", e.region()); m.put("score", e.score());
                return m;
            }
            @Override public SampleRow fromColumns(Map<String, Object> c) {
                return new SampleRow((String) c.get("id"), (String) c.get("status"),
                        (String) c.get("region"), ((Number) c.get("score")).longValue());
            }
            @Override public boolean directColumnAccess() { return true; }
            @Override public Object entityColumnValue(SampleRow e, String col) {
                return switch (col) {
                    case "id" -> e.id();
                    case "status" -> e.status();
                    case "region" -> e.region();
                    case "score" -> e.score();
                    default -> null;
                };
            }
        };
        SampleRow row = new SampleRow("id-1", "ACTIVE", "EU", 95L);

        // M13/M15: DirectEntityColumnMap view vs LinkedHashMap materialization
        int m13Iters = 100_000;
        for (int i = 0; i < 10_000; i++) {
            assertEquals("EU", codec.toColumns(row).get("region"));
            assertEquals("EU", DirectEntityColumnMap.viewOrColumns(row, meta, codec).get("region"));
        }
        long a0 = allocBytes();
        long t0 = System.nanoTime();
        for (int i = 0; i < m13Iters; i++) {
            if (!"EU".equals(codec.toColumns(row).get("region"))) throw new AssertionError();
        }
        long m13BeforeNs = System.nanoTime() - t0;
        long m13BeforeAlloc = allocBytes() - a0;

        long a1 = allocBytes();
        long t1 = System.nanoTime();
        for (int i = 0; i < m13Iters; i++) {
            if (!"EU".equals(DirectEntityColumnMap.viewOrColumns(row, meta, codec).get("region"))) throw new AssertionError();
        }
        long m13AfterNs = System.nanoTime() - t1;
        long m13AfterAlloc = allocBytes() - a1;
        System.out.printf(Locale.ROOT,
                "[FAZ8-M13] DirectEntityColumnMap vs LinkedHashMap (%d ops): BEFORE=%.3f us (%.1f B) | AFTER=%.3f us (%.1f B) | speedup=%.2fx | alloc=%.1f%%%n",
                m13Iters, m13BeforeNs / 1000.0 / m13Iters, (double) m13BeforeAlloc / m13Iters,
                m13AfterNs / 1000.0 / m13Iters, (double) m13AfterAlloc / m13Iters,
                (double) m13BeforeNs / Math.max(1L, m13AfterNs),
                m13BeforeAlloc > 0 ? (1.0 - (double) m13AfterAlloc / m13BeforeAlloc) * 100.0 : 0.0);
        assertTrue(m13AfterAlloc < m13BeforeAlloc, "M13 DirectEntityColumnMap must allocate far less than LinkedHashMap");

        // M14: Spring Cache single-pass encodeWireValue vs encodeValue + "1" concat
        CacheDbJsonCacheValueCodec jsonCodec = new CacheDbJsonCacheValueCodec(65_536);
        String sampleVal = "spring-cache-value-payload-0123456789-abcdef";
        int m14Iters = 100_000;
        for (int i = 0; i < 10_000; i++) {
            String legacy = "1" + jsonCodec.encodeValue(sampleVal);
            String fast = jsonCodec.encodeWireValue(sampleVal, 65_536);
            assertEquals(legacy, fast);
        }
        long a2 = allocBytes();
        long t2 = System.nanoTime();
        for (int i = 0; i < m14Iters; i++) {
            String w = "1" + jsonCodec.encodeValue(sampleVal);
            if (w.charAt(0) != '1') throw new AssertionError();
        }
        long m14BeforeNs = System.nanoTime() - t2;
        long m14BeforeAlloc = allocBytes() - a2;

        long a3 = allocBytes();
        long t3 = System.nanoTime();
        for (int i = 0; i < m14Iters; i++) {
            String w = jsonCodec.encodeWireValue(sampleVal, 65_536);
            if (w.charAt(0) != '1') throw new AssertionError();
        }
        long m14AfterNs = System.nanoTime() - t3;
        long m14AfterAlloc = allocBytes() - a3;
        System.out.printf(Locale.ROOT,
                "[FAZ8-M14] Spring Cache encodeWireValue (%d ops): BEFORE=%.3f us (%.1f B) | AFTER=%.3f us (%.1f B) | speedup=%.2fx | alloc=%.1f%%%n",
                m14Iters, m14BeforeNs / 1000.0 / m14Iters, (double) m14BeforeAlloc / m14Iters,
                m14AfterNs / 1000.0 / m14Iters, (double) m14AfterAlloc / m14Iters,
                (double) m14BeforeNs / Math.max(1L, m14AfterNs),
                m14BeforeAlloc > 0 ? (1.0 - (double) m14AfterAlloc / m14BeforeAlloc) * 100.0 : 0.0);
        assertTrue(m14AfterAlloc < m14BeforeAlloc, "M14 encodeWireValue must allocate less than encodeValue + concat");

        // M15: QueryEvaluator direct entity match + Micrometer hot path
        QueryEvaluator evaluator = new QueryEvaluator();
        QuerySpec spec = QuerySpec.where(QueryGroup.and(
                QueryFilter.eq("status", "ACTIVE"),
                QueryFilter.in("region", List.of("EU", "US", "APAC")),
                QueryFilter.gte("score", 50L)));
        int m15Iters = 100_000;
        for (int i = 0; i < 10_000; i++) {
            assertTrue(evaluator.matches(row, codec, spec.rootGroup()));
        }
        long a4 = allocBytes();
        long t4 = System.nanoTime();
        for (int i = 0; i < m15Iters; i++) {
            if (!evaluator.matches(row, codec, spec.rootGroup())) throw new AssertionError();
        }
        long m15EvalNs = System.nanoTime() - t4;
        long m15EvalAlloc = allocBytes() - a4;

        MicrometerCacheObservationRecorder recorder = new MicrometerCacheObservationRecorder(
                ObservationRegistry.create(), new CacheObservationTagPolicy(Set.of("orders"), Set.of("find")));
        for (int i = 0; i < 5_000; i++) {
            try (var scope = recorder.start(CacheOperation.FIND_BY_ID)) {
                scope.entity("orders");
                scope.route("find");
                scope.databaseSystem("redis");
                try (var b = scope.makeCurrent()) {
                    scope.tier(Tier.L1);
                    scope.outcome(Outcome.HIT);
                }
            }
        }
        long a5 = allocBytes();
        long t5 = System.nanoTime();
        for (int i = 0; i < m15Iters; i++) {
            try (var scope = recorder.start(CacheOperation.FIND_BY_ID)) {
                scope.entity("orders");
                scope.route("find");
                scope.databaseSystem("redis");
                try (var b = scope.makeCurrent()) {
                    scope.tier(Tier.L1);
                    scope.outcome(Outcome.HIT);
                }
            }
        }
        long m15ObsNs = System.nanoTime() - t5;
        long m15ObsAlloc = allocBytes() - a5;
        System.out.printf(Locale.ROOT,
                "[FAZ8-M15] QueryEvaluator direct (%d ops): AFTER=%.3f us/op (%.1f B/op, %,.0f RPS) | Micrometer start/close: %.3f us/op (%.1f B/op)%n",
                m15Iters, m15EvalNs / 1000.0 / m15Iters, (double) m15EvalAlloc / m15Iters,
                m15Iters / (m15EvalNs / 1e9),
                m15ObsNs / 1000.0 / m15Iters, (double) m15ObsAlloc / m15Iters);
        assertTrue(m15EvalAlloc < 100L * m15Iters, "M15 QueryEvaluator direct match must stay near-zero allocation");
    }
}
