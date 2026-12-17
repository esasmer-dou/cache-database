package com.reactor.cachedb.core.repository;

import com.reactor.cachedb.core.codec.LengthPrefixedPayloadCodec;
import com.reactor.cachedb.core.codec.Utf8Length;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/** Opaque, deterministic cursor carrying typed stable-sort values. */
public final class WindowCursor {
    private static final int MAX_TOKEN_LENGTH = 8_192;
    private static final int MAX_SORT_VALUES = 16;
    private static final String VERSION_KEY = "cachedb_cursor_version";
    private static final String CONTRACT_KEY = "cachedb_cursor_contract";
    private static final String CONTRACT_VERSION = "2";
    private static final String REDIS_LEXICAL_VERSION = "3-redis-score-lex-id";
    private static final String REDIS_LONG_LEXICAL_VERSION = "4-redis-long-lex-id";
    private static final int FINGERPRINT_CACHE_MAX = 1_024;
    private static final int MAX_POOLED_DIGESTS = Math.max(8, Runtime.getRuntime().availableProcessors() * 2);
    private static final Base64.Encoder URL_ENCODER = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder URL_DECODER = Base64.getUrlDecoder();
    private static final java.util.concurrent.atomic.AtomicReference<DigestSlot> DIGEST_POOL =
            new java.util.concurrent.atomic.AtomicReference<>();
    private static final java.util.concurrent.atomic.AtomicInteger DIGEST_POOL_SIZE =
            new java.util.concurrent.atomic.AtomicInteger();
    private static final java.util.concurrent.ConcurrentHashMap<String, String> CONTRACT_FINGERPRINT_CACHE =
            new java.util.concurrent.ConcurrentHashMap<>(64);

    private static final class DigestSlot {
        final MessageDigest digest = initSha256Prototype();
        DigestSlot next;
    }

    private static DigestSlot borrowDigest() {
        while (true) {
            DigestSlot head = DIGEST_POOL.get();
            if (head == null) return new DigestSlot();
            if (DIGEST_POOL.compareAndSet(head, head.next)) {
                DIGEST_POOL_SIZE.decrementAndGet();
                head.next = null;
                return head;
            }
        }
    }

    private static void releaseDigest(DigestSlot slot) {
        slot.digest.reset();
        if (DIGEST_POOL_SIZE.incrementAndGet() <= MAX_POOLED_DIGESTS) {
            while (true) {
                DigestSlot head = DIGEST_POOL.get();
                slot.next = head;
                if (DIGEST_POOL.compareAndSet(head, slot)) return;
            }
        } else {
            DIGEST_POOL_SIZE.decrementAndGet();
        }
    }

    private WindowCursor() {
    }

    public static String encode(Map<String, ?> values) {
        requireSortValues(values);
        LinkedHashMap<String, String> encoded = LinkedHashMap.newLinkedHashMap(values.size());
        values.forEach((key, value) -> encoded.put(requireKey(key), encodeValue(value)));
        return encodePayload(encoded);
    }

    public static String encode(Map<String, ?> values, String contract) {
        return encodeWithFingerprint(values, contractFingerprint(contract));
    }

    public static String contractFingerprint(String contract) {
        return fingerprint(contract);
    }

    /**
     * Computes a cursor contract fingerprint directly without inserting into the global
     * {@code CONTRACT_FINGERPRINT_CACHE}, preventing per-parameter Spring Data window queries
     * from thrashing the bounded route fingerprint cache.
     */
    public static String contractFingerprintUncached(String contract) {
        return computeFingerprint(contract);
    }

    public static String encodeWithFingerprint(Map<String, ?> values, String contractFingerprint) {
        requireSortValues(values);
        if (contractFingerprint == null || contractFingerprint.isBlank()) {
            throw new IllegalArgumentException("cursor contract fingerprint must not be blank");
        }
        LinkedHashMap<String, String> encoded = LinkedHashMap.newLinkedHashMap(values.size() + 2);
        encoded.put(VERSION_KEY, CONTRACT_VERSION);
        encoded.put(CONTRACT_KEY, contractFingerprint);
        values.forEach((key, value) -> {
            String normalizedKey = requireKey(key);
            if (VERSION_KEY.equals(normalizedKey) || CONTRACT_KEY.equals(normalizedKey)) {
                throw new IllegalArgumentException("Cursor sort field uses a reserved CacheDB name: " + normalizedKey);
            }
            encoded.put(normalizedKey, encodeValue(value));
        });
        return encodePayload(encoded);
    }

    private static String encodePayload(Map<String, String> encoded) {
        String token = URL_ENCODER.encodeToString(
                LengthPrefixedPayloadCodec.encode(encoded).getBytes(StandardCharsets.UTF_8)
        );
        if (token.length() > MAX_TOKEN_LENGTH) {
            throw new IllegalArgumentException("cursor exceeds " + MAX_TOKEN_LENGTH + " characters");
        }
        return token;
    }

    public static Map<String, Object> decode(String token) {
        return decodePayload(token, null, false);
    }

    public static Map<String, Object> decode(String token, String expectedContract) {
        return decodePayload(token, fingerprint(expectedContract), true);
    }

    /** Decodes a cursor token against an already-computed contract fingerprint without rehashing. */
    public static Map<String, Object> decodeWithFingerprint(String token, String expectedFingerprint) {
        if (expectedFingerprint == null || expectedFingerprint.isBlank()) {
            throw new IllegalArgumentException("cursor contract fingerprint must not be blank");
        }
        return decodePayload(token, expectedFingerprint, true);
    }

    private static Map<String, Object> decodePayload(String token, String expectedFingerprint, boolean requireContract) {
        return decodePayload(token, expectedFingerprint, requireContract, CONTRACT_VERSION);
    }

    private static Map<String, Object> decodePayload(
            String token, String expectedFingerprint, boolean requireContract, String expectedVersion
    ) {
        if (token == null || token.isBlank() || token.length() > MAX_TOKEN_LENGTH) {
            throw new IllegalArgumentException("cursor is blank or too large");
        }
        try {
            byte[] bytes = URL_DECODER.decode(token);
            String payload;
            if (REDIS_LEXICAL_VERSION.equals(expectedVersion) || REDIS_LONG_LEXICAL_VERSION.equals(expectedVersion)) {
                try { payload = StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString(); }
                catch (java.nio.charset.CharacterCodingException invalid) {
                    throw new IllegalArgumentException("Invalid Redis cursor UTF-8", invalid);
                }
            } else payload = new String(bytes, StandardCharsets.UTF_8);
            LinkedHashMap<String, Object> decoded = new LinkedHashMap<>();
            Map<String, String> fields;
            if (REDIS_LONG_LEXICAL_VERSION.equals(expectedVersion)) {
                fields = new LinkedHashMap<>();
                var cursor = LengthPrefixedPayloadCodec.cursor(payload);
                while (cursor.next()) {
                    String key = cursor.name();
                    if (fields.containsKey(key)) throw new IllegalArgumentException("Duplicate Long cursor field");
                    fields.put(key, cursor.value());
                }
            } else fields = LengthPrefixedPayloadCodec.decode(payload);
            String version = fields.get(VERSION_KEY);
            String actualFingerprint = fields.get(CONTRACT_KEY);
            boolean contractPresent = version != null || actualFingerprint != null;
            if (requireContract && (!expectedVersion.equals(version) || actualFingerprint == null)) {
                throw new CursorContractMismatchException(expectedFingerprint, actualFingerprint);
            }
            if (contractPresent && (!expectedVersion.equals(version) || actualFingerprint == null)) {
                throw new IllegalArgumentException("Unsupported CacheDB cursor contract format");
            }
            if (requireContract && !constantTimeEquals(expectedFingerprint, actualFingerprint)) {
                throw new CursorContractMismatchException(expectedFingerprint, actualFingerprint);
            }
            fields.forEach((key, value) -> {
                if (!VERSION_KEY.equals(key) && !CONTRACT_KEY.equals(key)) {
                    decoded.put(requireKey(key), decodeValue(value));
                }
            });
            if (decoded.isEmpty() || decoded.size() > MAX_SORT_VALUES) {
                throw new IllegalArgumentException("cursor has an invalid number of values");
            }
            return Map.copyOf(decoded);
        } catch (CursorContractMismatchException failure) {
            throw failure;
        } catch (IllegalArgumentException failure) {
            throw new IllegalArgumentException("Invalid CacheDB cursor", failure);
        }
    }

    private static final String VERSION_PREFIX = LengthPrefixedPayloadCodec.fieldPrefix(VERSION_KEY);
    private static final String CONTRACT_PREFIX = LengthPrefixedPayloadCodec.fieldPrefix(CONTRACT_KEY);
    private static final String REDIS_SCORE_PREFIX = LengthPrefixedPayloadCodec.fieldPrefix("redis_score");
    private static final String REDIS_LONG_PREFIX = LengthPrefixedPayloadCodec.fieldPrefix("redis_long");
    private static final String REDIS_ID_PREFIX = LengthPrefixedPayloadCodec.fieldPrefix("redis_id");

    private static String encodeRawPayload(String encoded) {
        String token = URL_ENCODER.encodeToString(encoded.getBytes(StandardCharsets.UTF_8));
        if (token.length() > MAX_TOKEN_LENGTH) {
            throw new IllegalArgumentException("cursor exceeds " + MAX_TOKEN_LENGTH + " characters");
        }
        return token;
    }

    private static String decodeStrictUtf8(byte[] bytes) {
        for (int i = 0; i < bytes.length; i++) {
            if (bytes[i] < 0) {
                try {
                    return StandardCharsets.UTF_8.newDecoder()
                            .decode(java.nio.ByteBuffer.wrap(bytes))
                            .toString();
                } catch (java.nio.charset.CharacterCodingException invalid) {
                    throw new IllegalArgumentException("Invalid Redis cursor UTF-8", invalid);
                }
            }
        }
        return new String(bytes, StandardCharsets.US_ASCII);
    }

    /** Distinct wire contract; legacy typed cursors must never be reinterpreted as Redis order. */
    public static String encodeRedisLexical(double score, String id, String contract) {
        RedisLexicalPosition position = new RedisLexicalPosition(score, id);
        String fp = fingerprint(contract);
        String scoreVal = "D:" + position.score();
        String idVal = "S:" + position.id();
        StringBuilder sb = new StringBuilder(128 + idVal.length());
        LengthPrefixedPayloadCodec.appendField(sb, VERSION_PREFIX, REDIS_LEXICAL_VERSION);
        LengthPrefixedPayloadCodec.appendField(sb, CONTRACT_PREFIX, fp);
        LengthPrefixedPayloadCodec.appendField(sb, REDIS_SCORE_PREFIX, scoreVal);
        LengthPrefixedPayloadCodec.appendField(sb, REDIS_ID_PREFIX, idVal);
        return encodeRawPayload(sb.toString());
    }

    public static RedisLexicalPosition decodeRedisLexical(String token, String contract) {
        String expectedFp = fingerprint(contract);
        if (token == null || token.isBlank() || token.length() > MAX_TOKEN_LENGTH) {
            throw new IllegalArgumentException("cursor is blank or too large");
        }
        try {
            String payload = decodeStrictUtf8(URL_DECODER.decode(token));
            String version = null;
            String actualFp = null;
            String scoreRaw = null;
            String idRaw = null;
            int valueFields = 0;
            var cursor = LengthPrefixedPayloadCodec.cursor(payload);
            while (cursor.next()) {
                if (cursor.nameEquals(VERSION_KEY)) {
                    version = cursor.value();
                } else if (cursor.nameEquals(CONTRACT_KEY)) {
                    actualFp = cursor.value();
                } else if (cursor.nameEquals("redis_score")) {
                    if (scoreRaw == null) valueFields++;
                    scoreRaw = cursor.value();
                } else if (cursor.nameEquals("redis_id")) {
                    if (idRaw == null) valueFields++;
                    idRaw = cursor.value();
                } else {
                    requireKey(cursor.name());
                    decodeValue(cursor.value());
                    valueFields++;
                }
            }
            if (!REDIS_LEXICAL_VERSION.equals(version) || actualFp == null
                    || !constantTimeEquals(expectedFp, actualFp)) {
                throw new CursorContractMismatchException(expectedFp, actualFp);
            }
            if (valueFields != 2 || scoreRaw == null || idRaw == null
                    || !(decodeValue(scoreRaw) instanceof Double score)
                    || !(decodeValue(idRaw) instanceof String id)) {
                throw new IllegalArgumentException("Redis lexical cursor requires a Double score and String ID");
            }
            return new RedisLexicalPosition(score, id);
        } catch (CursorContractMismatchException failure) {
            throw failure;
        } catch (IllegalArgumentException failure) {
            throw new IllegalArgumentException("Invalid CacheDB cursor", failure);
        }
    }

    /** Exact Long position; never encode a rounded Redis double as a Long continuation. */
    public static String encodeRedisLongLexical(long sortValue, String id, String contract) {
        RedisLongPosition position = new RedisLongPosition(sortValue, id);
        String fp = fingerprint(contract);
        String longVal = "L:" + position.sortValue();
        String idVal = "S:" + position.id();
        StringBuilder sb = new StringBuilder(128 + idVal.length());
        LengthPrefixedPayloadCodec.appendField(sb, VERSION_PREFIX, REDIS_LONG_LEXICAL_VERSION);
        LengthPrefixedPayloadCodec.appendField(sb, CONTRACT_PREFIX, fp);
        LengthPrefixedPayloadCodec.appendField(sb, REDIS_LONG_PREFIX, longVal);
        LengthPrefixedPayloadCodec.appendField(sb, REDIS_ID_PREFIX, idVal);
        return encodeRawPayload(sb.toString());
    }

    public static RedisLongPosition decodeRedisLongLexical(String token, String contract) {
        String expectedFp = fingerprint(contract);
        if (token == null || token.isBlank() || token.length() > MAX_TOKEN_LENGTH) {
            throw new IllegalArgumentException("cursor is blank or too large");
        }
        try {
            String payload = decodeStrictUtf8(URL_DECODER.decode(token));
            String version = null;
            String actualFp = null;
            String longRaw = null;
            String idRaw = null;
            int valueFields = 0;
            var cursor = LengthPrefixedPayloadCodec.cursor(payload);
            while (cursor.next()) {
                if (cursor.nameEquals(VERSION_KEY)) {
                    if (version != null) throw new IllegalArgumentException("Duplicate Long cursor field");
                    version = cursor.value();
                } else if (cursor.nameEquals(CONTRACT_KEY)) {
                    if (actualFp != null) throw new IllegalArgumentException("Duplicate Long cursor field");
                    actualFp = cursor.value();
                } else if (cursor.nameEquals("redis_long")) {
                    if (longRaw != null) throw new IllegalArgumentException("Duplicate Long cursor field");
                    longRaw = cursor.value();
                    valueFields++;
                } else if (cursor.nameEquals("redis_id")) {
                    if (idRaw != null) throw new IllegalArgumentException("Duplicate Long cursor field");
                    idRaw = cursor.value();
                    valueFields++;
                } else {
                    throw new IllegalArgumentException("Redis Long cursor requires an exact Long value and String ID");
                }
            }
            if (!REDIS_LONG_LEXICAL_VERSION.equals(version) || actualFp == null
                    || !constantTimeEquals(expectedFp, actualFp)) {
                throw new CursorContractMismatchException(expectedFp, actualFp);
            }
            if (valueFields != 2 || longRaw == null || idRaw == null
                    || longRaw.length() < 3 || longRaw.charAt(0) != 'L' || longRaw.charAt(1) != ':'
                    || idRaw.length() < 2 || idRaw.charAt(0) != 'S' || idRaw.charAt(1) != ':') {
                throw new IllegalArgumentException("Redis Long cursor requires an exact Long value and String ID");
            }
            long sortVal = parseCanonicalLong(longRaw);
            String id = idRaw.substring(2);
            return new RedisLongPosition(sortVal, id);
        } catch (CursorContractMismatchException failure) {
            throw failure;
        } catch (IllegalArgumentException failure) {
            throw new IllegalArgumentException("Invalid CacheDB cursor", failure);
        }
    }

    public record RedisLongPosition(long sortValue, String id) {
        public RedisLongPosition { requireRedisId(id); }
    }

    private static void requireRedisId(String id) {
        if (id == null || id.isEmpty() || id.length() > 4096)
            throw new IllegalArgumentException("Invalid Redis lexical ID");
        if (strictUtf8Length(id) > 4096)
            throw new IllegalArgumentException("Cursor ID exceeds 4096 UTF-8 bytes");
    }

    public record RedisLexicalPosition(double score, String id) {
        public RedisLexicalPosition {
            if (!Double.isFinite(score) || id == null || id.isEmpty() || id.length() > 4096)
                throw new IllegalArgumentException("Invalid Redis lexical position");
            if (strictUtf8Length(id) > 4096)
                throw new IllegalArgumentException("Cursor ID exceeds 4096 UTF-8 bytes");
            if (score == 0d) score = 0d;
        }
    }

    private static int strictUtf8Length(String value) {
        int bytes = 0;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < 0x80) {
                bytes++;
            } else if (c < 0x800) {
                bytes += 2;
            } else if (Character.isHighSurrogate(c)) {
                if (i + 1 >= value.length() || !Character.isLowSurrogate(value.charAt(i + 1))) {
                    throw new IllegalArgumentException("Invalid cursor Unicode");
                }
                bytes += 4;
                i++;
            } else if (Character.isLowSurrogate(c)) {
                throw new IllegalArgumentException("Invalid cursor Unicode");
            } else {
                bytes += 3;
            }
        }
        return bytes;
    }

    private static void requireSortValues(Map<String, ?> values) {
        if (values == null || values.isEmpty() || values.size() > MAX_SORT_VALUES) {
            throw new IllegalArgumentException("cursor requires between 1 and " + MAX_SORT_VALUES + " sort values");
        }
    }

    private static boolean constantTimeEquals(String a, String b) {
        int len = a.length();
        if (len != b.length()) {
            return false;
        }
        int diff = 0;
        for (int i = 0; i < len; i++) {
            diff |= a.charAt(i) ^ b.charAt(i);
        }
        return diff == 0;
    }

    private static String computeFingerprint(String contract) {
        if (contract == null || contract.isBlank() || contract.length() > 4_096) {
            throw new IllegalArgumentException("cursor contract must contain between 1 and 4096 characters");
        }
        DigestSlot slot = borrowDigest();
        try {
            return URL_ENCODER.encodeToString(
                    slot.digest.digest(contract.getBytes(StandardCharsets.UTF_8))
            );
        } finally {
            releaseDigest(slot);
        }
    }

    private static String fingerprint(String contract) {
        if (contract == null || contract.isBlank() || contract.length() > 4_096) {
            throw new IllegalArgumentException("cursor contract must contain between 1 and 4096 characters");
        }
        String cached = CONTRACT_FINGERPRINT_CACHE.get(contract);
        if (cached != null) {
            return cached;
        }
        String computed = computeFingerprint(contract);
        if (CONTRACT_FINGERPRINT_CACHE.size() >= FINGERPRINT_CACHE_MAX) {
            int evict = FINGERPRINT_CACHE_MAX >>> 2;
            var it = CONTRACT_FINGERPRINT_CACHE.keySet().iterator();
            while (evict-- > 0 && it.hasNext()) {
                it.next();
                it.remove();
            }
        }
        CONTRACT_FINGERPRINT_CACHE.putIfAbsent(contract, computed);
        return computed;
    }

    private static MessageDigest initSha256Prototype() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException failure) {
            throw new ExceptionInInitializerError(failure);
        }
    }

    private static String encodeValue(Object value) {
        if (value == null) {
            throw new IllegalArgumentException("Cursor values must not be null");
        }
        if (value instanceof String item) return "S:" + item;
        if (value instanceof Integer item) return "I:" + item;
        if (value instanceof Long item) return "L:" + item;
        if (value instanceof Short item) return "H:" + item;
        if (value instanceof Byte item) return "Y:" + item;
        if (value instanceof Double item) return "D:" + item;
        if (value instanceof Float item) return "F:" + item;
        if (value instanceof BigDecimal item) return "M:" + item.toPlainString();
        if (value instanceof Boolean item) return "B:" + item;
        if (value instanceof Instant item) return "T:" + item;
        if (value instanceof LocalDate item) return "A:" + item;
        if (value instanceof LocalDateTime item) return "C:" + item;
        if (value instanceof OffsetDateTime item) return "O:" + item;
        if (value instanceof UUID item) return "U:" + item;
        if (value instanceof Enum<?> item) return "E:" + item.name();
        throw new IllegalArgumentException("Unsupported cursor value type: " + value.getClass().getName());
    }

    private static Object decodeValue(String encoded) {
        if (encoded == null || encoded.length() < 2 || encoded.charAt(1) != ':') {
            throw new IllegalArgumentException("Malformed cursor value");
        }
        return switch (encoded.charAt(0)) {
            case 'S', 'E' -> encoded.substring(2);
            case 'I' -> Integer.valueOf(parseCanonicalInt(encoded, Integer.MIN_VALUE, Integer.MAX_VALUE));
            case 'L' -> Long.valueOf(parseCanonicalLong(encoded));
            case 'H' -> Short.valueOf((short) parseCanonicalInt(encoded, Short.MIN_VALUE, Short.MAX_VALUE));
            case 'Y' -> Byte.valueOf((byte) parseCanonicalInt(encoded, Byte.MIN_VALUE, Byte.MAX_VALUE));
            case 'D' -> Double.valueOf(encoded.substring(2));
            case 'F' -> Float.valueOf(encoded.substring(2));
            case 'M' -> new BigDecimal(encoded.substring(2));
            case 'B' -> parseBooleanSlice(encoded);
            case 'T' -> Instant.parse(encoded.substring(2));
            case 'A' -> LocalDate.parse(encoded.substring(2));
            case 'C' -> LocalDateTime.parse(encoded.substring(2));
            case 'O' -> OffsetDateTime.parse(encoded.substring(2));
            case 'U' -> UUID.fromString(encoded.substring(2));
            default -> throw new IllegalArgumentException("Unknown cursor value type");
        };
    }

    private static int parseCanonicalInt(String encoded, int min, int max) {
        checkCanonicalIntegerSlice(encoded);
        int parsed = Integer.parseInt(encoded, 2, encoded.length(), 10);
        if (parsed < min || parsed > max) {
            throw new IllegalArgumentException("Cursor integer out of range");
        }
        return parsed;
    }

    private static long parseCanonicalLong(String encoded) {
        checkCanonicalIntegerSlice(encoded);
        return Long.parseLong(encoded, 2, encoded.length(), 10);
    }

    private static void checkCanonicalIntegerSlice(String encoded) {
        int len = encoded.length() - 2;
        if (len <= 0) throw new IllegalArgumentException("Empty integer cursor value");
        char first = encoded.charAt(2);
        if (first == '+') throw new IllegalArgumentException("Non-canonical integer cursor sign");
        if (first == '0' && len > 1) throw new IllegalArgumentException("Leading zero in integer cursor");
        if (first == '-' && (len == 1 || encoded.charAt(3) == '0')) {
            throw new IllegalArgumentException("Non-canonical negative integer cursor");
        }
    }

    private static String requireKey(String key) {
        if (key == null || key.isEmpty()) {
            throw new IllegalArgumentException("Invalid cursor field: " + key);
        }
        char first = key.charAt(0);
        if (!((first >= 'A' && first <= 'Z') || (first >= 'a' && first <= 'z') || first == '_')) {
            throw new IllegalArgumentException("Invalid cursor field: " + key);
        }
        for (int i = 1; i < key.length(); i++) {
            char c = key.charAt(i);
            if (!((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_')) {
                throw new IllegalArgumentException("Invalid cursor field: " + key);
            }
        }
        return key;
    }

    private static Boolean parseBooleanSlice(String encoded) {
        if (encoded.length() == 6 && encoded.regionMatches(2, "true", 0, 4)) {
            return Boolean.TRUE;
        }
        if (encoded.length() == 7 && encoded.regionMatches(2, "false", 0, 5)) {
            return Boolean.FALSE;
        }
        throw new IllegalArgumentException("Malformed boolean cursor value");
    }
}
