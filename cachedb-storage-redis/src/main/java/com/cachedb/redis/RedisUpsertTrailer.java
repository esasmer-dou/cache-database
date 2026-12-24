package com.reactor.cachedb.redis;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Single source of truth for the canonical {@code cachedb-upsert-body.lua} trailer frame layout.
 *
 * <p>Mirrors the 1-indexed Lua {@code cachedb_upsert_slice} argument offsets:
 * <ul>
 *   <li>{@code ARGV[20]} (0-indexed {@value #COLUMN_COUNT_ARG_INDEX}): {@code columnCount}</li>
 *   <li>{@code trailerIndex = 21 + 2 * columnCount} (0-indexed {@code 20 + 2 * columnCount}): {@code expectedVersion}</li>
 *   <li>{@code +1..+4}: dependencyNamespace, dependencyId, dependencyVersion, traceMetadata</li>
 *   <li>{@code +5..+6}: invalidationChannel, invalidationMessage (padded with {@code ""} when absent before later sections)</li>
 *   <li>{@code +7..+8}: {@code "cachedb:tenant:v1"}, {@code tenant} (or {@code "cachedb:hotset:v1"} at {@code +7} when non-tenant)</li>
 *   <li>{@code +9..+16}: {@code "cachedb:generation:v1"}, gi, gen, tenantToken, scope, {@code "cachedb:version-range:v1"}, ai, ci
 *       (or {@code "cachedb:hotset:v1"} at {@code +9} when legacy tenant + hot-set fusion)</li>
 *   <li>{@code +17..+19}: optional {@code "cachedb:runtime:v1"}, ri, runtimeId</li>
 * </ul>
 */
final class RedisUpsertTrailer {

    static final int COLUMN_COUNT_ARG_INDEX = 19;
    static final int TRAILER_BASE_0 = 20;
    static final int INVALIDATION_CHANNEL_OFFSET = 5;
    static final int INVALIDATION_MESSAGE_OFFSET = 6;
    static final int TENANT_OR_HOTSET_OFFSET = 7;
    static final int TENANT_VALUE_OFFSET = 8;
    static final int GENERATION_OR_HOTSET_OFFSET = 9;
    static final int VERSION_RANGE_OFFSET = 14;
    static final int RUNTIME_OFFSET = 17;

    static final String HOTSET_MARKER = "cachedb:hotset:v1";
    static final String TENANT_MARKER = "cachedb:tenant:v1";
    static final String GENERATION_MARKER = "cachedb:generation:v1";
    static final String VERSION_RANGE_MARKER = "cachedb:version-range:v1";
    static final String RUNTIME_MARKER = "cachedb:runtime:v1";

    static final byte[] HOTSET_MARKER_BYTES = HOTSET_MARKER.getBytes(StandardCharsets.US_ASCII);
    static final byte[] ZERO_BYTE = new byte[] {'0'};
    static final byte[] ONE_BYTE = new byte[] {'1'};

    private static final String LONG_MAX_TEXT = Long.toString(Long.MAX_VALUE);

    private RedisUpsertTrailer() {}

    static List<String> appendHotSetKeyString(
            List<String> baseKeys, RedisFunctionExecutor.HotSetFusion hotSet) {
        ArrayList<String> out = new ArrayList<>(baseKeys.size() + 1);
        out.addAll(baseKeys);
        out.add(hotSet.hotSetKey());
        return out;
    }

    static List<String> appendHotSetArgsString(
            List<String> baseArgs, int hotKeyIndex, RedisFunctionExecutor.HotSetFusion hotSet) {
        int colCount = baseArgs.size() > COLUMN_COUNT_ARG_INDEX
                ? Integer.parseInt(baseArgs.get(COLUMN_COUNT_ARG_INDEX))
                : 0;
        // Align trailerIndex + 7 (Lua 1-indexed) = 27 + 2 * colCount (0-indexed) even when near-cache invalidation is absent.
        int minBeforeHotSet = TRAILER_BASE_0 + TENANT_OR_HOTSET_OFFSET + (colCount * 2);
        int padding = Math.max(0, minBeforeHotSet - baseArgs.size());
        ArrayList<String> out = new ArrayList<>(baseArgs.size() + padding + 5);
        out.addAll(baseArgs);
        for (int i = 0; i < padding; i++) {
            out.add("");
        }
        out.add(HOTSET_MARKER);
        out.add(Integer.toString(hotKeyIndex));
        out.add(Long.toString(hotSet.nowMillis()));
        out.add(Integer.toString(hotSet.hotEntityLimit()));
        out.add(hotSet.lruEvict() ? "1" : "0");
        return out;
    }

    static List<byte[]> appendHotSetKeyBytes(
            List<byte[]> baseKeys, RedisFunctionExecutor.HotSetFusion hotSet) {
        ArrayList<byte[]> out = new ArrayList<>(baseKeys.size() + 1);
        out.addAll(baseKeys);
        out.add(hotSet.hotSetKeyBytes());
        return out;
    }

    static List<byte[]> appendHotSetArgsBytes(
            List<byte[]> baseArgs, int hotKeyIndex, RedisFunctionExecutor.HotSetFusion hotSet) {
        int colCount = baseArgs.size() > COLUMN_COUNT_ARG_INDEX
                ? (int) RedisBinaryKeyPrefixes.parseAsciiLong(baseArgs.get(COLUMN_COUNT_ARG_INDEX))
                : 0;
        int minBeforeHotSet = TRAILER_BASE_0 + TENANT_OR_HOTSET_OFFSET + (colCount * 2);
        int padding = Math.max(0, minBeforeHotSet - baseArgs.size());
        ArrayList<byte[]> out = new ArrayList<>(baseArgs.size() + padding + 5);
        out.addAll(baseArgs);
        for (int i = 0; i < padding; i++) {
            out.add(RedisBinaryKeyPrefixes.EMPTY_BYTES);
        }
        out.add(HOTSET_MARKER_BYTES);
        out.add(RedisBinaryKeyPrefixes.encodeLongAscii(hotKeyIndex));
        out.add(RedisBinaryKeyPrefixes.encodeLongAscii(hotSet.nowMillis()));
        out.add(RedisBinaryKeyPrefixes.encodeLongAscii(hotSet.hotEntityLimit()));
        out.add(hotSet.lruEvict() ? ONE_BYTE : ZERO_BYTE);
        return out;
    }

    record ParsedTrailer(
            int columnCount,
            int trailerIndexLua1,
            boolean compactMode,
            String operationType,
            boolean cacheEntity,
            String invalidationChannel,
            String invalidationMessage,
            String tenant,
            int tenantKeyIndexLua1,
            boolean hasGeneration,
            int generationKeyIndexLua1,
            int allocatorKeyIndexLua1,
            int counterKeyIndexLua1,
            boolean hasRuntime,
            int runtimeKeyIndexLua1,
            boolean hasHotSet,
            int hotKeyIndexLua1,
            long hotNowMillis,
            int hotEntityLimit,
            boolean hotLruEvict,
            String error) {
        boolean valid() {
            return error == null;
        }
    }

    static ParsedTrailer parseAndValidate(List<String> keys, List<String> args) {
        int kc = keys.size();
        int ac = args.size();
        if (kc < 8 || ac < 20) {
            return errorTrailer("Invalid upsert frame size");
        }
        String compactFlag = args.get(7);
        boolean compactMode = "1C".equals(compactFlag) || "0C".equals(compactFlag);
        boolean cacheEntity = "1".equals(args.get(1));
        String operationType = args.get(9);
        int colCount = Integer.parseInt(args.get(COLUMN_COUNT_ARG_INDEX));
        int trailerIndex = 21 + (colCount * 2); // Lua 1-indexed

        String invalidationChannel = nonNull(argAtLua1(args, trailerIndex + INVALIDATION_CHANNEL_OFFSET));
        String invalidationMessage = nonNull(argAtLua1(args, trailerIndex + INVALIDATION_MESSAGE_OFFSET));

        String at7 = argAtLua1(args, trailerIndex + TENANT_OR_HOTSET_OFFSET);
        String at9 = argAtLua1(args, trailerIndex + GENERATION_OR_HOTSET_OFFSET);
        boolean isHotSetAt7 = HOTSET_MARKER.equals(at7);
        boolean isHotSetAt9 = TENANT_MARKER.equals(at7) && HOTSET_MARKER.equals(at9);

        String genMarker = (isHotSetAt7 || isHotSetAt9) ? null : at9;
        boolean hasGeneration = false;
        int gi = -1;
        int ai = -1;
        int ci = -1;
        if (genMarker != null && !genMarker.isEmpty()) {
            Integer giVal = parseExactInt(argAtLua1(args, trailerIndex + 10));
            String generation = argAtLua1(args, trailerIndex + 11);
            String tenantToken = argAtLua1(args, trailerIndex + 12);
            String generationScope = argAtLua1(args, trailerIndex + 13);
            Integer aiVal = parseExactInt(argAtLua1(args, trailerIndex + 15));
            Integer ciVal = parseExactInt(argAtLua1(args, trailerIndex + 16));
            if (!GENERATION_MARKER.equals(genMarker)
                    || !VERSION_RANGE_MARKER.equals(argAtLua1(args, trailerIndex + VERSION_RANGE_OFFSET))
                    || giVal == null || aiVal == null || ciVal == null
                    || giVal < 9 || aiVal < 9 || ciVal < 9
                    || giVal >= kc || aiVal >= kc || ciVal >= kc
                    || giVal.equals(aiVal) || giVal.equals(ciVal) || aiVal.equals(ciVal)
                    || !isPositiveLongDecimal(generation)
                    || !isHex64(tenantToken)
                    || !isHex64(generationScope)
                    || !TENANT_MARKER.equals(at7)) {
                return errorTrailer("CacheDB generation protocol invalid");
            }
            hasGeneration = true;
            gi = giVal;
            ai = aiVal;
            ci = ciVal;
        }

        String tenant = null;
        int tenantKeyIndexLua1 = -1;
        if (TENANT_MARKER.equals(at7)) {
            tenant = argAtLua1(args, trailerIndex + TENANT_VALUE_OFFSET);
            if (tenant == null) {
                return errorTrailer(hasGeneration
                        ? "CDB_TENANT_OWNER_MIGRATION_REQUIRED"
                        : "CacheDB tenant access denied");
            }
            tenantKeyIndexLua1 = kc;
        }

        boolean hasRuntime = false;
        int ri = -1;
        String runtimeMarker = argAtLua1(args, trailerIndex + RUNTIME_OFFSET);
        if (runtimeMarker != null) {
            Integer riVal = parseExactInt(argAtLua1(args, trailerIndex + 18));
            if (!hasGeneration
                    || !RUNTIME_MARKER.equals(runtimeMarker)
                    || riVal == null
                    || riVal < 9 || riVal >= kc
                    || riVal == gi || riVal == ai || riVal == ci
                    || ac != trailerIndex + 19) {
                return errorTrailer("CDB_RUNTIME_INCOMPLETE");
            }
            hasRuntime = true;
            ri = riVal;
        }

        boolean hasHotSet = false;
        int hotKeyIndex = -1;
        long hotNowMs = 0L;
        int hotLimit = 0;
        boolean hotLruEvict = false;
        Integer hotMarkerIdx = null;
        if (genMarker == null || genMarker.isEmpty()) {
            hotMarkerIdx = TENANT_MARKER.equals(at7)
                    ? trailerIndex + GENERATION_OR_HOTSET_OFFSET
                    : trailerIndex + TENANT_OR_HOTSET_OFFSET;
        }
        if (hotMarkerIdx != null && HOTSET_MARKER.equals(argAtLua1(args, hotMarkerIdx))) {
            Integer hki = parseExactInt(argAtLua1(args, hotMarkerIdx + 1));
            Long hNow = parseExactLong(argAtLua1(args, hotMarkerIdx + 2));
            Integer hLim = parseExactInt(argAtLua1(args, hotMarkerIdx + 3));
            if (hki != null && hki >= 9 && hki <= kc && hNow != null && hLim != null) {
                hasHotSet = true;
                hotKeyIndex = hki;
                hotNowMs = hNow;
                hotLimit = hLim;
                hotLruEvict = "1".equals(argAtLua1(args, hotMarkerIdx + 4));
            }
        }

        return new ParsedTrailer(
                colCount,
                trailerIndex,
                compactMode,
                operationType,
                cacheEntity,
                invalidationChannel,
                invalidationMessage,
                tenant,
                tenantKeyIndexLua1,
                hasGeneration,
                gi,
                ai,
                ci,
                hasRuntime,
                ri,
                hasHotSet,
                hotKeyIndex,
                hotNowMs,
                hotLimit,
                hotLruEvict,
                null);
    }

    static ParsedTrailer parseAndValidateBinary(List<byte[]> keys, List<byte[]> args) {
        ArrayList<String> strKeys = new ArrayList<>(keys.size());
        for (int i = 0; i < keys.size(); i++) {
            strKeys.add(new String(keys.get(i), StandardCharsets.UTF_8));
        }
        ArrayList<String> strArgs = new ArrayList<>(args.size());
        for (int i = 0; i < args.size(); i++) {
            // Skip raw binary entity payload (index 0) and compact _b value (index 21) to avoid lossy UTF-8 replacement
            if (i == 0) {
                strArgs.add("<binary-payload>");
            } else {
                strArgs.add(new String(args.get(i), StandardCharsets.ISO_8859_1));
            }
        }
        return parseAndValidate(strKeys, strArgs);
    }

    private static String argAtLua1(List<String> args, int luaIdx1) {
        int zeroIdx = luaIdx1 - 1;
        return zeroIdx >= 0 && zeroIdx < args.size() ? args.get(zeroIdx) : null;
    }

    private static String nonNull(String value) {
        return value == null ? "" : value;
    }

    private static Integer parseExactInt(String value) {
        if (value == null || value.isEmpty()) return null;
        try {
            return Integer.valueOf(value);
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static Long parseExactLong(String value) {
        if (value == null || value.isEmpty()) return null;
        try {
            return Long.valueOf(value);
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static boolean isPositiveLongDecimal(String value) {
        if (value == null || value.isEmpty() || value.length() > 19 || value.charAt(0) < '1' || value.charAt(0) > '9') {
            return false;
        }
        for (int i = 1; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < '0' || c > '9') return false;
        }
        return value.length() < 19 || value.compareTo(LONG_MAX_TEXT) <= 0;
    }

    private static boolean isHex64(String value) {
        if (value == null || value.length() != 64) return false;
        for (int i = 0; i < 64; i++) {
            char c = value.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) return false;
        }
        return true;
    }

    private static ParsedTrailer errorTrailer(String error) {
        return new ParsedTrailer(
                0, 0, false, "", false, "", "", null, -1,
                false, -1, -1, -1, false, -1,
                false, -1, 0L, 0, false, error);
    }
}
