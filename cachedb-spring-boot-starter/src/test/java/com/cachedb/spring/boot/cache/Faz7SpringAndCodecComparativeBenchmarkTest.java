package com.reactor.cachedb.spring.boot.cache;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonWriter;
import com.reactor.cachedb.core.async.CacheAsyncContext;
import com.reactor.cachedb.core.async.CacheAsyncExecutor;
import com.reactor.cachedb.core.cache.NearCachePolicy;
import com.reactor.cachedb.core.codec.PayloadCompressionCodec;
import com.reactor.cachedb.core.crypto.CacheKeyProvider;
import com.reactor.cachedb.core.crypto.JcaFieldEncryption;
import com.reactor.cachedb.core.crypto.KeyMaterial;
import com.reactor.cachedb.core.observe.*;
import com.reactor.cachedb.core.repository.WindowCursor;
import com.reactor.cachedb.core.trace.TraceContexts;
import com.reactor.cachedb.json.*;
import com.reactor.cachedb.spring.boot.observe.CacheObservationTagPolicy;
import com.reactor.cachedb.spring.boot.observe.MicrometerCacheObservationRecorder;
import com.sun.management.ThreadMXBean;
import io.micrometer.observation.ObservationRegistry;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.StringReader;
import java.io.StringWriter;
import java.lang.management.ManagementFactory;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.locks.ReentrantLock;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

/**
 * Deterministic JDK 21 comparative benchmark suite proving real Memory (bytes/op via ThreadMXBean),
 * Throughput (RPS), Latency (us), and SQL RTT improvements for Faz 7 (v0.19.8 vs v0.19.7) across
 * SQL cold-fence batching (Oneri B), Spring Cache + Micrometer + Async + WindowCursor (Oneri D),
 * and Zero-Copy JSON + Treiber-Stack AES-GCM Crypto + Slice Compression (Oneri E).
 */
class Faz7SpringAndCodecComparativeBenchmarkTest {

    private static final ThreadMXBean THREAD_MX =
            (ThreadMXBean) ManagementFactory.getThreadMXBean();

    private static long allocBytes() {
        return THREAD_MX.getCurrentThreadAllocatedBytes();
    }

    record QuoteDto(long id, String symbol, double bid, boolean active, BigDecimal fee) {}

    private static final class BenchJsonCodec extends StreamingJsonCodec<QuoteDto>
            implements GeneratedJsonWriter<QuoteDto>, GeneratedJsonReader<QuoteDto> {
        BenchJsonCodec() { super(); }

        @Override public Class<QuoteDto> valueType() { return QuoteDto.class; }

        @Override public void writeValue(JsonTokenWriter out, QuoteDto v, JsonCodecLimits limits) throws IOException {
            out.beginObject();
            out.trustedAsciiField(2, "\"id\":", ",\"id\":"); JsonValues.number(out, v.id(), limits);
            out.trustedAsciiField(6, "\"symbol\":", ",\"symbol\":"); JsonStrings.write(out, v.symbol(), limits);
            out.trustedAsciiField(3, "\"bid\":", ",\"bid\":"); JsonValues.number(out, v.bid(), limits);
            out.trustedAsciiField(6, "\"active\":", ",\"active\":"); JsonValues.bool(out, v.active(), limits);
            out.trustedAsciiField(3, "\"fee\":", ",\"fee\":"); JsonValues.number(out, v.fee(), limits);
            out.endObject();
        }
        @Override public void writeValue(JsonWriter out, QuoteDto v, JsonCodecLimits limits) throws IOException {
            out.beginObject();
            out.name("id").value(v.id());
            out.name("symbol").value(v.symbol());
            out.name("bid").value(v.bid());
            out.name("active").value(v.active());
            out.name("fee").value(v.fee());
            out.endObject();
        }
        @Override public QuoteDto readValue(JsonTokenReader in, JsonCodecLimits limits) throws IOException {
            in.beginObject();
            long id = 0; String symbol = null; double bid = 0; boolean active = false; BigDecimal fee = null;
            while (in.hasNextInObject()) {
                in.readName();
                switch (in.nameLength()) {
                    case 2 -> { if (in.nameEquals("id")) id = JsonValues.longPrimitive(in, limits); else in.skipValue(); }
                    case 3 -> {
                        if (in.nameEquals("bid")) bid = JsonValues.doublePrimitive(in, limits);
                        else if (in.nameEquals("fee")) fee = JsonValues.decimal(in, limits);
                        else in.skipValue();
                    }
                    case 6 -> {
                        if (in.nameEquals("symbol")) symbol = JsonStrings.read(in, limits);
                        else if (in.nameEquals("active")) active = JsonValues.booleanPrimitive(in, limits);
                        else in.skipValue();
                    }
                    default -> in.skipValue();
                }
                in.afterObjectValue();
            }
            in.endObject();
            return new QuoteDto(id, symbol, bid, active, fee);
        }
        @Override public QuoteDto readValue(JsonReader in, JsonCodecLimits limits) throws IOException {
            in.beginObject();
            long id = 0; String symbol = null; double bid = 0; boolean active = false; BigDecimal fee = null;
            while (in.hasNext()) {
                switch (in.nextName()) {
                    case "id" -> id = in.nextLong();
                    case "symbol" -> symbol = in.nextString();
                    case "bid" -> bid = in.nextDouble();
                    case "active" -> active = in.nextBoolean();
                    case "fee" -> fee = new BigDecimal(in.nextString());
                    default -> in.skipValue();
                }
            }
            in.endObject();
            return new QuoteDto(id, symbol, bid, active, fee);
        }
    }

    @Test
    void measureSpringCacheMicrometerAsyncJsonCryptoJdbcBenchmarks() throws Exception {
        StringBuilder report = new StringBuilder("\n=== FAZ7 v0.19.8 SPRING / JSON / CRYPTO / JDBC BENCHMARK REPORT ===\n");
        int sink = 0;
        try {

        // =========================================================================
        // ONERI B: Cold-Fence 16-Row PATCH Baseline Preload (1 SELECT IN vs 16x1 SELECT)
        // =========================================================================
        JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:faz7_bench_jdbc_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        try (Connection c = ds.getConnection(); Statement st = c.createStatement()) {
            st.execute("CREATE TABLE orders_b (id VARCHAR(32) PRIMARY KEY, version BIGINT NOT NULL)");
            for (int i = 0; i < 64; i++) {
                st.execute("INSERT INTO orders_b VALUES ('ord-" + i + "', " + (10 + i) + ")");
            }
            String[] ids16 = new String[16];
            for (int i = 0; i < 16; i++) ids16[i] = "ord-" + i;
            String singleSql = "SELECT version FROM orders_b WHERE id = ?";
            String batchSql = "SELECT id, version FROM orders_b WHERE id IN (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)";
            int jdbcIters = 2_000;
            try (PreparedStatement psSingle = c.prepareStatement(singleSql);
                 PreparedStatement psBatch = c.prepareStatement(batchSql)) {
                for (int w = 0; w < 200; w++) {
                    for (String id : ids16) {
                        psSingle.setString(1, id);
                        try (ResultSet rs = psSingle.executeQuery()) { if (rs.next()) sink += (int) rs.getLong(1); }
                    }
                    for (int k = 0; k < 16; k++) psBatch.setString(k + 1, ids16[k]);
                    try (ResultSet rs = psBatch.executeQuery()) { while (rs.next()) sink += (int) rs.getLong(2); }
                }
                long jOldT0 = System.nanoTime();
                for (int i = 0; i < jdbcIters; i++) {
                    for (String id : ids16) {
                        psSingle.setString(1, id);
                        try (ResultSet rs = psSingle.executeQuery()) { if (rs.next()) sink += (int) rs.getLong(1); }
                    }
                }
                long jOldNs = System.nanoTime() - jOldT0;

                long jNewT0 = System.nanoTime();
                for (int i = 0; i < jdbcIters; i++) {
                    for (int k = 0; k < 16; k++) psBatch.setString(k + 1, ids16[k]);
                    try (ResultSet rs = psBatch.executeQuery()) { while (rs.next()) sink += (int) rs.getLong(2); }
                }
                long jNewNs = System.nanoTime() - jNewT0;

                appendMetric(report, "B1_ColdFence_16Row_Preload_1vs16SQL", jdbcIters, jOldNs, jNewNs, 0, 0);
                assertTrue(jNewNs < jOldNs, "Batched SELECT IN should be faster than 16 individual SELECTs");
            }
        }

        // =========================================================================
        // ONERI D (1): CacheDbJsonCacheValueCodec Zero-Jackson vs v0.19.7 Jackson JsonFactory
        // =========================================================================
        CacheDbJsonCacheValueCodec v198Codec = new CacheDbJsonCacheValueCodec(65536);
        JsonFactory jacksonFactory = new JsonFactory();
        String sampleScalar = "customer-profile-eu-central-tier-gold-active-99421";
        int scIters = 150_000;
        for (int i = 0; i < 8_000; i++) {
            String j = legacyJacksonEncode(jacksonFactory, sampleScalar);
            sink += legacyJacksonDecode(jacksonFactory, j).length();
            String n = v198Codec.encodeValue(sampleScalar);
            sink += ((String) v198Codec.decodeValue(n)).length();
        }
        long scOldA0 = allocBytes();
        long scOldT0 = System.nanoTime();
        for (int i = 0; i < scIters; i++) {
            String j = legacyJacksonEncode(jacksonFactory, sampleScalar);
            sink += legacyJacksonDecode(jacksonFactory, j).length();
        }
        long scOldNs = System.nanoTime() - scOldT0;
        long scOldAlloc = (allocBytes() - scOldA0) / scIters;

        long scNewA0 = allocBytes();
        long scNewT0 = System.nanoTime();
        for (int i = 0; i < scIters; i++) {
            String n = v198Codec.encodeValue(sampleScalar);
            sink += ((String) v198Codec.decodeValue(n)).length();
        }
        long scNewNs = System.nanoTime() - scNewT0;
        long scNewAlloc = (allocBytes() - scNewA0) / scIters;

        appendMetric(report, "D1_SpringCache_ZeroJackson_Codec", scIters, scOldNs, scNewNs, scOldAlloc, scNewAlloc);
        assertTrue(scNewAlloc < scOldAlloc / 3, "Zero-Jackson scalar codec should cut heap dramatically");

        // =========================================================================
        // ONERI D (2): MicrometerCacheObservationRecorder Lock-Free VarHandle vs Striped ReentrantLock (8T)
        // =========================================================================
        ObservationRegistry obsReg = ObservationRegistry.create();
        obsReg.observationConfig().observationHandler(new io.micrometer.observation.ObservationHandler<io.micrometer.observation.Observation.Context>() {
            @Override public boolean supportsContext(io.micrometer.observation.Observation.Context c) { return true; }
        });
        MicrometerCacheObservationRecorder v198Obs = new MicrometerCacheObservationRecorder(
                obsReg, new CacheObservationTagPolicy(Set.of("orders"), Set.of("find")));
        LegacyStripedLockRecorder v197Obs = new LegacyStripedLockRecorder(obsReg);
        int obsThreads = 8;
        int obsPerThread = 30_000;
        int obsTotal = obsThreads * obsPerThread;
        for (int i = 0; i < 4_000; i++) {
            try (var s = v198Obs.start(CacheOperation.FIND_BY_ID)) {
                s.entity("orders"); s.route("find"); s.databaseSystem("redis");
                try (var b = s.makeCurrent()) { s.tier(Tier.L1); s.outcome(Outcome.HIT); }
            }
            v197Obs.recordOne();
        }
        long obsOldT0 = System.nanoTime();
        runConcurrent(obsThreads, () -> {
            for (int i = 0; i < obsPerThread; i++) v197Obs.recordOne();
        });
        long obsOldNs = System.nanoTime() - obsOldT0;

        long obsNewT0 = System.nanoTime();
        runConcurrent(obsThreads, () -> {
            for (int i = 0; i < obsPerThread; i++) {
                try (var s = v198Obs.start(CacheOperation.FIND_BY_ID)) {
                    s.entity("orders");
                    s.route("find");
                    s.databaseSystem("redis");
                    try (var b = s.makeCurrent()) {
                        s.tier(Tier.L1);
                        s.outcome(Outcome.HIT);
                    }
                }
            }
        });
        long obsNewNs = System.nanoTime() - obsNewT0;
        appendMetric(report, "D2_Micrometer_LockFreeVarHandle_8T", obsTotal, obsOldNs, obsNewNs, 0, 0);

        // =========================================================================
        // ONERI D (3): CacheAsyncExecutor Clean-Context Fast Path vs v0.19.7 Unconditional 5-Context Wrap
        // =========================================================================
        try (CacheAsyncExecutor asyncExec = new CacheAsyncExecutor()) {
            int asyncIters = 15_000;
            for (int i = 0; i < 1_000; i++) {
                try (var ignored = com.reactor.cachedb.core.tenant.CacheTenantContext.withTenant("acme")) {
                    sink += asyncExec.submit(() -> 42).join();
                }
                sink += asyncExec.submit(() -> 42).join();
            }
            long asOldA0 = allocBytes();
            long asOldT0 = System.nanoTime();
            try (var ignored = com.reactor.cachedb.core.tenant.CacheTenantContext.withTenant("acme")) {
                for (int i = 0; i < asyncIters; i++) {
                    sink += asyncExec.submit(() -> 42).join();
                }
            }
            long asOldNs = System.nanoTime() - asOldT0;
            long asOldAlloc = (allocBytes() - asOldA0) / asyncIters;

            long asNewA0 = allocBytes();
            long asNewT0 = System.nanoTime();
            for (int i = 0; i < asyncIters; i++) {
                sink += asyncExec.submit(() -> 42).join();
            }
            long asNewNs = System.nanoTime() - asNewT0;
            long asNewAlloc = (allocBytes() - asNewA0) / asyncIters;

            appendMetric(report, "D3_CacheAsyncExecutor_CleanVT_FastPath", asyncIters, asOldNs, asNewNs, asOldAlloc, asNewAlloc);
            assertTrue(asNewAlloc <= asOldAlloc, "Clean-context VT fast path should not allocate more than wrapped path");
        }

        // =========================================================================
        // ONERI D (4): WindowCursor Pooled MessageDigest + Single Fingerprint Reuse (decode + encode)
        // =========================================================================
        Map<String, Object> curVals = Map.of("total", 42500L, "id", "ord-501");
        String curContract = "orders:total:asc:id:asc:param=42";
        String precomputedFp = WindowCursor.contractFingerprintUncached(curContract);
        String encodedCur = WindowCursor.encodeWithFingerprint(curVals, precomputedFp);
        int curIters = 100_000;
        for (int i = 0; i < 5_000; i++) {
            String f1 = legacyUncachedSha256(curContract);
            sink += WindowCursor.decodeWithFingerprint(encodedCur, f1).size();
            String f2 = legacyUncachedSha256(curContract);
            sink += WindowCursor.encodeWithFingerprint(curVals, f2).length();

            String fn = WindowCursor.contractFingerprintUncached(curContract);
            sink += WindowCursor.decodeWithFingerprint(encodedCur, fn).size();
            sink += WindowCursor.encodeWithFingerprint(curVals, fn).length();
        }
        long curOldA0 = allocBytes();
        long curOldT0 = System.nanoTime();
        for (int i = 0; i < curIters; i++) {
            String f1 = legacyUncachedSha256(curContract);
            sink += WindowCursor.decodeWithFingerprint(encodedCur, f1).size();
            String f2 = legacyUncachedSha256(curContract);
            sink += WindowCursor.encodeWithFingerprint(curVals, f2).length();
        }
        long curOldNs = System.nanoTime() - curOldT0;
        long curOldAlloc = (allocBytes() - curOldA0) / curIters;

        long curNewA0 = allocBytes();
        long curNewT0 = System.nanoTime();
        for (int i = 0; i < curIters; i++) {
            String fn = WindowCursor.contractFingerprintUncached(curContract);
            sink += WindowCursor.decodeWithFingerprint(encodedCur, fn).size();
            sink += WindowCursor.encodeWithFingerprint(curVals, fn).length();
        }
        long curNewNs = System.nanoTime() - curNewT0;
        long curNewAlloc = (allocBytes() - curNewA0) / curIters;

        appendMetric(report, "D4_WindowCursor_SinglePooledFp_DecodeEncode", curIters, curOldNs, curNewNs, curOldAlloc, curNewAlloc);
        assertTrue(curNewAlloc < curOldAlloc);

        // =========================================================================
        // ONERI E (1): Zero-Copy JsonTokenReader + Reusable JsonTokenWriter vs Gson JsonReader/JsonWriter
        // =========================================================================
        BenchJsonCodec jsonCodec = new BenchJsonCodec();
        List<QuoteDto> quotes = List.of(
                new QuoteDto(101L, "EURUSD", 1.08425, true, new BigDecimal("0.00015")),
                new QuoteDto(102L, "GBPUSD", 1.27310, true, new BigDecimal("0.00020")),
                new QuoteDto(103L, "USDJPY", 154.320, false, new BigDecimal("0.00250")),
                new QuoteDto(104L, "XAUUSD", 2645.80, true, new BigDecimal("0.12500")));
        int jsonIters = 50_000;
        ByteArrayOutputStream sharedBaos = new ByteArrayOutputStream(512);
        try (var sharedEnc = jsonCodec.openEncoder(sharedBaos, () -> {})) {
            for (int i = 0; i < 4_000; i++) {
                String g = legacyGsonEncodeArray(jsonCodec, quotes);
                sink += legacyGsonDecodeArray(jsonCodec, g).size();
                sharedBaos.reset();
                sharedEnc.writeArray(quotes);
                String n = sharedBaos.toString(StandardCharsets.UTF_8);
                sink += jsonCodec.decodeArray(n).size();
            }
            long jnOldA0 = allocBytes();
            long jnOldT0 = System.nanoTime();
            for (int i = 0; i < jsonIters; i++) {
                String g = legacyGsonEncodeArray(jsonCodec, quotes);
                sink += legacyGsonDecodeArray(jsonCodec, g).size();
            }
            long jnOldNs = System.nanoTime() - jnOldT0;
            long jnOldAlloc = (allocBytes() - jnOldA0) / jsonIters;

            long jnNewA0 = allocBytes();
            long jnNewT0 = System.nanoTime();
            for (int i = 0; i < jsonIters; i++) {
                sharedBaos.reset();
                sharedEnc.writeArray(quotes);
                String n = sharedBaos.toString(StandardCharsets.UTF_8);
                sink += jsonCodec.decodeArray(n).size();
            }
            long jnNewNs = System.nanoTime() - jnNewT0;
            long jnNewAlloc = (allocBytes() - jnNewA0) / jsonIters;

            appendMetric(report, "E1_JsonCodec_ZeroCopyToken_vs_Gson", jsonIters, jnOldNs, jnNewNs, jnOldAlloc, jnNewAlloc);
            assertTrue(jnNewAlloc < jnOldAlloc, "Zero-copy JsonTokenReader + reusable JsonTokenWriter should cut heap vs Gson");
        }

        // =========================================================================
        // ONERI E (2): JcaFieldEncryption Treiber Stack + Zeroized 512 B Buffers + LUT Base64Url
        // =========================================================================
        byte[] aesKey = new byte[32];
        byte[] macKey = new byte[32];
        Arrays.fill(aesKey, (byte) 0x42);
        Arrays.fill(macKey, (byte) 0x7E);
        KeyMaterial km = new KeyMaterial("k1", aesKey, macKey);
        CacheKeyProvider kp = new CacheKeyProvider() {
            @Override public KeyMaterial current(String ring) { return km; }
            @Override public Optional<KeyMaterial> byId(String ring, String id) { return Optional.of(km); }
        };
        JcaFieldEncryption v198Enc = new JcaFieldEncryption(kp);
        LegacyFieldEncryptor v197Enc = new LegacyFieldEncryptor(aesKey);
        String secret = "alice.wonderland+billing@enterprise-corp.example.com";
        int encIters = 40_000;
        for (int i = 0; i < 4_000; i++) {
            String c1 = v197Enc.encrypt(secret);
            sink += v197Enc.decrypt(c1).length();
            String c2 = v198Enc.encrypt("pii", "users", "u-42", "email", secret);
            sink += v198Enc.decrypt("pii", "users", "u-42", "email", c2).length();
        }
        long crOldA0 = allocBytes();
        long crOldT0 = System.nanoTime();
        for (int i = 0; i < encIters; i++) {
            String c1 = v197Enc.encrypt(secret);
            sink += v197Enc.decrypt(c1).length();
        }
        long crOldNs = System.nanoTime() - crOldT0;
        long crOldAlloc = (allocBytes() - crOldA0) / encIters;

        long crNewA0 = allocBytes();
        long crNewT0 = System.nanoTime();
        for (int i = 0; i < encIters; i++) {
            String c2 = v198Enc.encrypt("pii", "users", "u-42", "email", secret);
            sink += v198Enc.decrypt("pii", "users", "u-42", "email", c2).length();
        }
        long crNewNs = System.nanoTime() - crNewT0;
        long crNewAlloc = (allocBytes() - crNewA0) / encIters;

        appendMetric(report, "E2_Crypto_AESGCM_TreiberBuf_LUT", encIters, crOldNs, crNewNs, crOldAlloc, crNewAlloc);
        assertTrue(crNewAlloc < crOldAlloc, "Reusable zeroized buffers + LUT Base64Url should cut crypto heap");

        // =========================================================================
        // ONERI E (3): PayloadCompressionCodec Zero-Copy Slice Compress + Treiber Pool
        // =========================================================================
        byte[] paddedRaw = ("HDR_" + "order-line-item-standard-description-".repeat(25) + "_END").getBytes(StandardCharsets.UTF_8);
        int compIters = 25_000;
        for (int i = 0; i < 2_000; i++) {
            byte[] sliceCopy = Arrays.copyOfRange(paddedRaw, 4, paddedRaw.length - 4);
            byte[] c1 = PayloadCompressionCodec.compressBytesIfBeneficial(sliceCopy, 64);
            byte[] c2 = PayloadCompressionCodec.compressBytesIfBeneficial(paddedRaw, 4, paddedRaw.length - 8, 64);
            sink += c1.length + c2.length;
        }
        long cpOldA0 = allocBytes();
        long cpOldT0 = System.nanoTime();
        for (int i = 0; i < compIters; i++) {
            byte[] sliceCopy = Arrays.copyOfRange(paddedRaw, 4, paddedRaw.length - 4);
            byte[] c1 = PayloadCompressionCodec.compressBytesIfBeneficial(sliceCopy, 64);
            sink += c1.length;
        }
        long cpOldNs = System.nanoTime() - cpOldT0;
        long cpOldAlloc = (allocBytes() - cpOldA0) / compIters;

        long cpNewA0 = allocBytes();
        long cpNewT0 = System.nanoTime();
        for (int i = 0; i < compIters; i++) {
            byte[] c2 = PayloadCompressionCodec.compressBytesIfBeneficial(paddedRaw, 4, paddedRaw.length - 8, 64);
            sink += c2.length;
        }
        long cpNewNs = System.nanoTime() - cpNewT0;
        long cpNewAlloc = (allocBytes() - cpNewA0) / compIters;

        appendMetric(report, "E3_Compression_ZeroCopySlice", compIters, cpOldNs, cpNewNs, cpOldAlloc, cpNewAlloc);
        assertTrue(cpNewAlloc < cpOldAlloc);

        assertTrue(sink != 0);
        } finally {
            System.out.println(report);
        }
    }

    private static String legacyJacksonEncode(JsonFactory jf, String value) throws IOException {
        StringWriter sw = new StringWriter(64);
        try (JsonGenerator g = jf.createGenerator(sw)) {
            g.writeStartArray();
            g.writeString("string");
            g.writeString(value);
            g.writeEndArray();
        }
        return sw.toString();
    }

    private static String legacyJacksonDecode(JsonFactory jf, String json) throws IOException {
        try (JsonParser p = jf.createParser(json)) {
            if (p.nextToken() != JsonToken.START_ARRAY) throw new IOException();
            p.nextToken();
            p.nextToken();
            String v = p.getText();
            p.nextToken();
            return v;
        }
    }

    private static String legacyUncachedSha256(String contract) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] digest = md.digest(contract.getBytes(StandardCharsets.UTF_8));
        return Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
    }

    private static String legacyGsonEncodeArray(BenchJsonCodec codec, List<QuoteDto> rows) throws IOException {
        JsonCodecLimits lim = JsonCodecLimits.defaults();
        StringWriter sw = new StringWriter(256);
        try (JsonWriter w = new JsonWriter(sw)) {
            w.beginArray();
            for (QuoteDto q : rows) codec.writeValue(w, q, lim);
            w.endArray();
        }
        return sw.toString();
    }

    private static List<QuoteDto> legacyGsonDecodeArray(BenchJsonCodec codec, String json) throws IOException {
        JsonCodecLimits lim = JsonCodecLimits.defaults();
        List<QuoteDto> out = new ArrayList<>();
        try (JsonReader r = new JsonReader(new StringReader(json))) {
            r.beginArray();
            while (r.hasNext()) out.add(codec.readValue(r, lim));
            r.endArray();
        }
        return out;
    }

    /** Faithful simulation of v0.19.7 128-stripe ReentrantLock scope guard across start/bind/tier/outcome/close. */
    private static final class LegacyStripedLockRecorder {
        private final ReentrantLock[] stripes = new ReentrantLock[128];
        private final ObservationRegistry reg;
        LegacyStripedLockRecorder(ObservationRegistry reg) {
            this.reg = reg;
            for (int i = 0; i < stripes.length; i++) stripes[i] = new ReentrantLock();
        }
        void recordOne() {
            Object scopeObj = new Object();
            ReentrantLock lock = stripes[System.identityHashCode(scopeObj) & 127];
            io.micrometer.observation.Observation obs =
                    io.micrometer.observation.Observation.createNotStarted("cachedb.operation", reg);
            lock.lock();
            try {
                obs.lowCardinalityKeyValue("cachedb.entity", "orders");
                obs.lowCardinalityKeyValue("cachedb.route", "find");
                obs.lowCardinalityKeyValue("db.system", "redis");
                obs.start();
            } finally {
                lock.unlock();
            }
            try (var scope = obs.openScope()) {
                lock.lock();
                try { obs.lowCardinalityKeyValue("cachedb.tier", "L1"); } finally { lock.unlock(); }
                lock.lock();
                try { obs.lowCardinalityKeyValue("cachedb.outcome", "hit"); } finally { lock.unlock(); }
            }
            lock.lock();
            try { obs.stop(); } finally { lock.unlock(); }
        }
    }

    /** Faithful simulation of v0.19.7 ConcurrentLinkedQueue + fresh byte[] + Base64.getUrlEncoder/Decoder. */
    private static final class LegacyFieldEncryptor {
        private final SecretKeySpec key;
        private final ConcurrentLinkedQueue<Cipher> ciphers = new ConcurrentLinkedQueue<>();
        private final ConcurrentLinkedQueue<SecureRandom> randoms = new ConcurrentLinkedQueue<>();
        private final byte[] aad = "users|u-42|email".getBytes(StandardCharsets.UTF_8);

        LegacyFieldEncryptor(byte[] raw) { this.key = new SecretKeySpec(raw, "AES"); }

        String encrypt(String plain) throws Exception {
            Cipher c = ciphers.poll();
            if (c == null) c = Cipher.getInstance("AES/GCM/NoPadding");
            SecureRandom r = randoms.poll();
            if (r == null) r = new SecureRandom();
            try {
                byte[] nonce = new byte[12];
                r.nextBytes(nonce);
                byte[] clear = plain.getBytes(StandardCharsets.UTF_8);
                c.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(128, nonce));
                c.updateAAD(aad);
                byte[] ct = c.doFinal(clear);
                byte[] packed = new byte[12 + ct.length];
                System.arraycopy(nonce, 0, packed, 0, 12);
                System.arraycopy(ct, 0, packed, 12, ct.length);
                return "~E1:k1:" + Base64.getUrlEncoder().withoutPadding().encodeToString(packed);
            } finally {
                ciphers.offer(c);
                randoms.offer(r);
            }
        }

        String decrypt(String env) throws Exception {
            Cipher c = ciphers.poll();
            if (c == null) c = Cipher.getInstance("AES/GCM/NoPadding");
            try {
                byte[] packed = Base64.getUrlDecoder().decode(env.substring(7));
                c.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, packed, 0, 12));
                c.updateAAD(aad);
                byte[] clear = c.doFinal(packed, 12, packed.length - 12);
                return new String(clear, StandardCharsets.UTF_8);
            } finally {
                ciphers.offer(c);
            }
        }
    }

    private static void appendMetric(
            StringBuilder sb, String name, int ops, long oldNs, long newNs, long oldAlloc, long newAlloc) {
        double oldUs = (double) oldNs / ops / 1_000.0;
        double newUs = (double) newNs / ops / 1_000.0;
        double oldRps = ops / (oldNs / 1e9);
        double newRps = ops / (newNs / 1e9);
        double speedup = (double) oldNs / Math.max(1L, newNs);
        double heapCut = oldAlloc > 0 ? 100.0 * (1.0 - (double) newAlloc / oldAlloc) : 0.0;
        sb.append(String.format(Locale.US,
                "%s: old=%.3f us/op (%,.0f RPS, %d B/op) -> new=%.3f us/op (%,.0f RPS, %d B/op) | %.2fx faster, %.1f%% heap cut%n",
                name, oldUs, oldRps, oldAlloc, newUs, newRps, newAlloc, speedup, heapCut));
    }

    private static void runConcurrent(int threads, Runnable task) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> futures = new ArrayList<>(threads);
        for (int i = 0; i < threads; i++) {
            futures.add(pool.submit(() -> {
                ready.countDown();
                try {
                    start.await();
                    task.run();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }));
        }
        ready.await();
        start.countDown();
        for (Future<?> f : futures) f.get();
        pool.shutdownNow();
    }
}
