package com.reactor.cachedb.redis;

import static org.junit.jupiter.api.Assertions.*;

import com.reactor.cachedb.core.cache.CachePolicy;
import com.reactor.cachedb.core.cache.NearCachePolicy;
import com.reactor.cachedb.core.config.RedisGuardrailConfig;
import com.reactor.cachedb.core.config.WriteBehindConfig;
import com.reactor.cachedb.core.model.EntityMetadata;
import com.reactor.cachedb.core.model.OperationType;
import com.reactor.cachedb.core.model.RelationDefinition;
import com.reactor.cachedb.core.model.WriteOperation;
import com.reactor.cachedb.core.tenant.CacheTenantContext;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

/**
 * Exhaustive protocol contract test for {@link RedisUpsertTrailer} and
 * {@code /functions/cachedb-upsert-body.lua}.
 *
 * <p>Covers all 32 combinations of
 * {@code {compact, full} x {near-cache ON, OFF} x {non-tenant, legacy-tenant} x {hot-set ON, OFF} x {UPSERT, PATCH}}
 * across both String ({@code upsertArgs}) and Binary ({@code upsertBinaryArgs}) transports,
 * plus protected generation/runtime frames and malformed trailer rejection.
 */
class RedisUpsertTrailerContractTest {

    private static EntityMetadata<String, String> metadata(boolean tenantEnabled) {
        return new EntityMetadata<>() {
            @Override public String entityName() { return "Order"; }
            @Override public String tableName() { return "orders"; }
            @Override public String redisNamespace() { return "orders"; }
            @Override public Class<String> entityType() { return String.class; }
            @Override public String idColumn() { return "id"; }
            @Override public Function<String, String> idAccessor() { return s -> s; }
            @Override public List<String> columns() { return List.of("id", "status", "amount", "version"); }
            @Override public Map<String, String> columnTypes() {
                return Map.of(
                        "id", "java.lang.String",
                        "status", "java.lang.String",
                        "amount", "java.lang.Long",
                        "version", "java.lang.Long");
            }
            @Override public List<RelationDefinition> relations() { return List.of(); }
            @Override public Set<String> indexedColumns() { return Set.of("status", "amount"); }
            @Override public String tenantFieldName() { return tenantEnabled ? "tenant_id" : null; }
            @Override public String extractTenantId(String entity) { return tenantEnabled ? "tenant-alpha" : null; }
        };
    }

    private static List<String> baseStringKeys(boolean patch) {
        ArrayList<String> keys = new ArrayList<>(List.of(
                "app:orders:e:1",
                "app:orders:v:1",
                "app:orders:t:1",
                "app:orders:stream",
                "app:orders:cpay:1",
                "app:orders:cpend:1",
                "app:orders:cstream",
                "app:orders:cstats"));
        if (patch) {
            keys.add("app:orders:index:degraded");
        }
        return keys;
    }

    private static List<byte[]> toBytes(List<String> items) {
        ArrayList<byte[]> out = new ArrayList<>(items.size());
        for (String item : items) {
            out.add(item.getBytes(StandardCharsets.UTF_8));
        }
        return out;
    }

    @Test
    void all32StringAndBinaryTrailerCombinationsMatchLuaProtocol() {
        RedisGuardrailConfig guardrails = RedisGuardrailConfig.defaults();
        WriteBehindConfig writeBehind = WriteBehindConfig.defaults();
        RedisFunctionExecutor.HotSetFusion hotSet = new RedisFunctionExecutor.HotSetFusion(
                "app:orders:hot",
                "app:orders:hot".getBytes(StandardCharsets.US_ASCII),
                1_700_000_000_000L,
                2_048,
                true);
        byte[] rawPayload = new byte[] {0x02, 0x00, 0x7F, (byte) 0xFF, 0x41, 0x42};

        int stringCases = 0;
        int binaryCases = 0;

        for (boolean compact : new boolean[] {false, true}) {
            RedisFunctionArgsMapper mapper = new RedisFunctionArgsMapper()
                    .withCompactBinaryStream(compact);
            for (boolean nearCache : new boolean[] {false, true}) {
                CachePolicy policy = nearCache
                        ? CachePolicy.builder()
                                .nearCachePolicy(new NearCachePolicy(1024, 30, 1024 * 1024))
                                .build()
                        : CachePolicy.defaults();
                for (boolean tenantEnabled : new boolean[] {false, true}) {
                    EntityMetadata<String, String> meta = metadata(tenantEnabled);
                    for (boolean hotSetEnabled : new boolean[] {false, true}) {
                        for (OperationType opType : new OperationType[] {OperationType.UPSERT, OperationType.PATCH}) {
                            boolean isPatch = opType == OperationType.PATCH;
                            Map<String, Object> cols = new LinkedHashMap<>();
                            cols.put("id", "ord-42");
                            cols.put("status", "PAID");
                            if (!isPatch) {
                                cols.put("amount", 9900L);
                            }
                            if (tenantEnabled) {
                                cols.put("tenant_id", "tenant-alpha");
                            }
                            WriteOperation<String, String> op = new WriteOperation<>(
                                    opType, meta, "ord-42", cols, "{\"id\":\"ord-42\"}", 1L, Instant.now());

                            Runnable verifyOne = () -> {
                                // --- String path ---
                                List<String> sKeys = baseStringKeys(isPatch);
                                List<String> sArgs = mapper.upsertArgs(op, policy, guardrails, writeBehind, true, -1L);
                                int expectedHotKeyIdx = -1;
                                if (hotSetEnabled) {
                                    expectedHotKeyIdx = sKeys.size() + 1;
                                    sKeys = RedisUpsertTrailer.appendHotSetKeyString(sKeys, hotSet);
                                    sArgs = RedisUpsertTrailer.appendHotSetArgsString(sArgs, expectedHotKeyIdx, hotSet);
                                }
                                if (tenantEnabled) {
                                    ArrayList<String> withTenant = new ArrayList<>(sKeys);
                                    withTenant.add(sKeys.get(1) + ":tenant");
                                    sKeys = withTenant;
                                }
                                RedisUpsertTrailer.ParsedTrailer parsedStr =
                                        RedisUpsertTrailer.parseAndValidate(sKeys, sArgs);
                                assertParsed(parsedStr, sKeys, compact, nearCache, tenantEnabled,
                                        hotSetEnabled, expectedHotKeyIdx, opType);

                                // --- Binary path ---
                                List<byte[]> bKeys = toBytes(baseStringKeys(isPatch));
                                List<byte[]> bArgs = mapper.upsertBinaryArgs(
                                        rawPayload, op, policy, guardrails, writeBehind, true, -1L);
                                int expectedBinHotKeyIdx = -1;
                                if (hotSetEnabled) {
                                    expectedBinHotKeyIdx = bKeys.size() + 1;
                                    bKeys = RedisUpsertTrailer.appendHotSetKeyBytes(bKeys, hotSet);
                                    bArgs = RedisUpsertTrailer.appendHotSetArgsBytes(bArgs, expectedBinHotKeyIdx, hotSet);
                                }
                                if (tenantEnabled) {
                                    ArrayList<byte[]> withTenant = new ArrayList<>(bKeys);
                                    withTenant.add((baseStringKeys(isPatch).get(1) + ":tenant")
                                            .getBytes(StandardCharsets.UTF_8));
                                    bKeys = withTenant;
                                }
                                RedisUpsertTrailer.ParsedTrailer parsedBin =
                                        RedisUpsertTrailer.parseAndValidateBinary(bKeys, bArgs);
                                assertParsed(parsedBin, sKeys, compact, nearCache, tenantEnabled,
                                        hotSetEnabled, expectedBinHotKeyIdx, opType);
                            };

                            if (tenantEnabled) {
                                try (var ignored = CacheTenantContext.withTenant("tenant-alpha")) {
                                    verifyOne.run();
                                }
                            } else {
                                verifyOne.run();
                            }
                            stringCases++;
                            binaryCases++;
                        }
                    }
                }
            }
        }
        assertEquals(32, stringCases);
        assertEquals(32, binaryCases);
    }

    private static void assertParsed(
            RedisUpsertTrailer.ParsedTrailer parsed,
            List<String> keys,
            boolean compact,
            boolean nearCache,
            boolean tenantEnabled,
            boolean hotSetEnabled,
            int expectedHotKeyIdx,
            OperationType opType) {
        String label = "compact=" + compact + ", near=" + nearCache + ", tenant=" + tenantEnabled
                + ", hot=" + hotSetEnabled + ", op=" + opType;
        assertTrue(parsed.valid(), "Expected valid trailer for [" + label + "] but got error: " + parsed.error());
        assertEquals(compact, parsed.compactMode(), label);
        assertEquals(opType.name(), parsed.operationType(), label);
        assertFalse(parsed.hasGeneration(), "Non-protected trailer must never parse as generation: " + label);
        if (nearCache) {
            assertEquals("cachedb:near-invalidation", parsed.invalidationChannel(), label);
            assertFalse(parsed.invalidationMessage().isEmpty(), label);
        } else {
            assertEquals("", parsed.invalidationChannel(), label);
            assertEquals("", parsed.invalidationMessage(), label);
        }
        if (tenantEnabled) {
            assertEquals("tenant-alpha", parsed.tenant(), label);
            assertEquals(keys.size(), parsed.tenantKeyIndexLua1(), label);
            assertTrue(keys.get(parsed.tenantKeyIndexLua1() - 1).endsWith(":tenant"), label);
        } else {
            assertNull(parsed.tenant(), label);
        }
        if (hotSetEnabled) {
            assertTrue(parsed.hasHotSet(), label);
            assertEquals(expectedHotKeyIdx, parsed.hotKeyIndexLua1(), label);
            assertEquals("app:orders:hot", keys.get(parsed.hotKeyIndexLua1() - 1), label);
            assertEquals(1_700_000_000_000L, parsed.hotNowMillis(), label);
            assertEquals(2_048, parsed.hotEntityLimit(), label);
            assertTrue(parsed.hotLruEvict(), label);
        } else {
            assertFalse(parsed.hasHotSet(), label);
        }
    }

    @Test
    void validatesProtectedGenerationAndRuntimeFramesAndRejectsMalformedTrailers() {
        RedisFunctionArgsMapper mapper = new RedisFunctionArgsMapper();
        EntityMetadata<String, String> meta = metadata(true);
        WriteOperation<String, String> op = new WriteOperation<>(
                OperationType.UPSERT, meta, "ord-9",
                Map.of("id", "ord-9", "status", "OPEN", "tenant_id", "tenant-alpha"),
                "{\"id\":\"ord-9\"}", 1L, Instant.now());

        List<String> args;
        try (var ignored = CacheTenantContext.withTenant("tenant-alpha")) {
            args = new ArrayList<>(mapper.upsertArgs(
                    op, CachePolicy.defaults(), RedisGuardrailConfig.defaults(),
                    WriteBehindConfig.defaults(), true, -1L));
        }

        // Valid protected generation + runtime frame
        List<String> keys = new ArrayList<>(baseStringKeys(false));
        keys.add("app:orders:gen");     // 9
        keys.add("app:orders:alloc");   // 10
        keys.add("app:orders:next");    // 11
        keys.add("app:orders:runtime"); // 12
        keys.add("app:orders:v:1:tenant"); // 13 (last!)

        String hex64 = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
        List<String> validGenArgs = new ArrayList<>(args);
        validGenArgs.addAll(List.of(
                RedisUpsertTrailer.GENERATION_MARKER, "9", "42", hex64, hex64,
                RedisUpsertTrailer.VERSION_RANGE_MARKER, "10", "11",
                RedisUpsertTrailer.RUNTIME_MARKER, "12", "rt-1"));
        RedisUpsertTrailer.ParsedTrailer ok = RedisUpsertTrailer.parseAndValidate(keys, validGenArgs);
        assertTrue(ok.valid(), "Valid protected generation+runtime frame rejected: " + ok.error());
        assertTrue(ok.hasGeneration());
        assertEquals(9, ok.generationKeyIndexLua1());
        assertEquals(10, ok.allocatorKeyIndexLua1());
        assertEquals(11, ok.counterKeyIndexLua1());
        assertTrue(ok.hasRuntime());
        assertEquals(12, ok.runtimeKeyIndexLua1());
        assertEquals(13, ok.tenantKeyIndexLua1());
        assertFalse(ok.hasHotSet());

        // Malformed marker at trailerIndex + 9 must be rejected as generation protocol invalid
        List<String> badMarkerArgs = new ArrayList<>(args);
        badMarkerArgs.add("cachedb:unknown:v99");
        RedisUpsertTrailer.ParsedTrailer badGen = RedisUpsertTrailer.parseAndValidate(keys, badMarkerArgs);
        assertFalse(badGen.valid());
        assertEquals("CacheDB generation protocol invalid", badGen.error());

        // Malformed runtime marker must be rejected with CDB_RUNTIME_INCOMPLETE
        List<String> badRuntimeArgs = new ArrayList<>(validGenArgs);
        badRuntimeArgs.set(badRuntimeArgs.size() - 3, "cachedb:runtime:bad");
        RedisUpsertTrailer.ParsedTrailer badRt = RedisUpsertTrailer.parseAndValidate(keys, badRuntimeArgs);
        assertFalse(badRt.valid());
        assertEquals("CDB_RUNTIME_INCOMPLETE", badRt.error());

        // Out-of-bounds hotKeyIndex must NOT enable hot-set
        List<String> nonTenantKeys = baseStringKeys(false);
        List<String> oobHotArgs = new ArrayList<>(mapper.upsertArgs(
                new WriteOperation<>(OperationType.UPSERT, metadata(false), "ord-1",
                        Map.of("id", "ord-1", "status", "OPEN"), "{}", 1L, Instant.now()),
                CachePolicy.defaults(), RedisGuardrailConfig.defaults(), WriteBehindConfig.defaults(), true, -1L));
        oobHotArgs = RedisUpsertTrailer.appendHotSetArgsString(
                oobHotArgs, 99, new RedisFunctionExecutor.HotSetFusion("h", new byte[] {'h'}, 100L, 10, true));
        RedisUpsertTrailer.ParsedTrailer oob = RedisUpsertTrailer.parseAndValidate(nonTenantKeys, oobHotArgs);
        assertTrue(oob.valid());
        assertFalse(oob.hasHotSet(), "Out-of-bounds hotKeyIndex (> kc) must be ignored safely");
    }

    @Test
    void luaUpsertAndFunctionsScriptsStayInStructuralParityWithTrailerConstants() throws Exception {
        String upsertLua = readResource("/functions/cachedb-upsert-body.lua");
        String functionsLua = readResource("/functions/cachedb-functions.lua");
        String deleteLua = readResource("/functions/cachedb-delete-body.lua");

        // Exact marker parity
        assertTrue(upsertLua.contains("'" + RedisUpsertTrailer.HOTSET_MARKER + "'"));
        assertTrue(upsertLua.contains("'" + RedisUpsertTrailer.TENANT_MARKER + "'"));
        assertTrue(upsertLua.contains("'" + RedisUpsertTrailer.GENERATION_MARKER + "'"));
        assertTrue(upsertLua.contains("'" + RedisUpsertTrailer.VERSION_RANGE_MARKER + "'"));
        assertTrue(upsertLua.contains("'" + RedisUpsertTrailer.RUNTIME_MARKER + "'"));

        // Exact offset parity
        assertTrue(upsertLua.contains("local trailerIndex = 21 + (columnCount * 2)"));
        assertTrue(upsertLua.contains("argAt(trailerIndex + 7)"));
        assertTrue(upsertLua.contains("argAt(trailerIndex + 9)"));
        assertTrue(upsertLua.contains("argAt(trailerIndex + 14)"));
        assertTrue(upsertLua.contains("argAt(trailerIndex + 17)"));

        // Guard against the Lua falsy-nil/false ternary trap across ALL core Lua templates
        for (Map.Entry<String, String> entry : Map.of(
                "cachedb-upsert-body.lua", upsertLua,
                "cachedb-functions.lua", functionsLua,
                "cachedb-delete-body.lua", deleteLua).entrySet()) {
            assertFalse(entry.getValue().contains("and nil or"),
                    entry.getKey() + " must never use Lua's broken 'and nil or' ternary pattern");
            assertFalse(entry.getValue().contains("and false or"),
                    entry.getKey() + " must never use Lua's broken 'and false or' ternary pattern");
        }
    }

    private static String readResource(String path) throws Exception {
        try (InputStream in = RedisUpsertTrailerContractTest.class.getResourceAsStream(path)) {
            assertNotNull(in, "Missing Lua resource: " + path);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
