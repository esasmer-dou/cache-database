package com.reactor.cachedb.redis;

import java.nio.charset.StandardCharsets;
import redis.clients.jedis.util.SafeEncoder;

/**
 * Pre-encoded binary UTF-8 Redis key prefixes and zero-String ASCII/numeric encoding helpers.
 *
 * <p>Eliminates per-operation {@code String} concatenation and Jedis {@code SafeEncoder.encode}
 * scans on hot point-read, bulk-read, query, and write paths while matching standard UTF-8 key
 * bytes identically.
 */
final class RedisBinaryKeyPrefixes {
    static final byte[] EMPTY_BYTES = new byte[0];
    static final byte[] ZERO_BYTES = new byte[] {'0'};
    static final byte[] ONE_BYTES = new byte[] {'1'};
    static final byte[] NEG_ONE_BYTES = new byte[] {'-', '1'};
    static final byte[] NULL_MARKER_BYTES = "__NULL__".getBytes(StandardCharsets.UTF_8);
    static final byte[] TENANT_TAG_BYTES = "cachedb:tenant:v1".getBytes(StandardCharsets.UTF_8);
    static final byte[] TENANT_SUFFIX_BYTES = ":tenant".getBytes(StandardCharsets.UTF_8);

    private final byte[] entityPrefix;
    private final byte[] tombstonePrefix;
    private final byte[] versionPrefix;
    private final byte[] compactionPayloadPrefix;
    private final byte[] compactionPendingPrefix;
    private final byte[] compactionStatsKey;

    private RedisBinaryKeyPrefixes(
            byte[] entityPrefix,
            byte[] tombstonePrefix,
            byte[] versionPrefix,
            byte[] compactionPayloadPrefix,
            byte[] compactionPendingPrefix,
            byte[] compactionStatsKey) {
        this.entityPrefix = entityPrefix;
        this.tombstonePrefix = tombstonePrefix;
        this.versionPrefix = versionPrefix;
        this.compactionPayloadPrefix = compactionPayloadPrefix;
        this.compactionPendingPrefix = compactionPendingPrefix;
        this.compactionStatsKey = compactionStatsKey;
    }

    static RedisBinaryKeyPrefixes forStandardLayout(RedisKeyStrategy strategy, String namespace) {
        if (strategy == null
                || !StandardCharsets.UTF_8.equals(SafeEncoder.DEFAULT_CHARSET)
                || (strategy.getClass() != RedisKeyStrategy.class
                        && strategy.getClass() != ClusterHashTagKeyStrategy.class)) {
            return null;
        }
        return new RedisBinaryKeyPrefixes(
                encodeAsciiOrUtf8(strategy.entityKey(namespace, "")),
                encodeAsciiOrUtf8(strategy.tombstoneKey(namespace, "")),
                encodeAsciiOrUtf8(strategy.versionKey(namespace, "")),
                encodeAsciiOrUtf8(strategy.compactionPayloadKey(namespace, "")),
                encodeAsciiOrUtf8(strategy.compactionPendingKey(namespace, "")),
                encodeAsciiOrUtf8(strategy.compactionStatsKey(namespace)));
    }

    byte[] entityKey(Object id) {
        return encodeWithPrefix(entityPrefix, id);
    }

    byte[] tombstoneKey(Object id) {
        return encodeWithPrefix(tombstonePrefix, id);
    }

    byte[] versionKey(Object id) {
        return encodeWithPrefix(versionPrefix, id);
    }

    byte[] versionTenantKey(Object id) {
        return encodeWithPrefixAndSuffix(versionPrefix, id, TENANT_SUFFIX_BYTES);
    }

    byte[] compactionPayloadKey(Object id) {
        return encodeWithPrefix(compactionPayloadPrefix, id);
    }

    byte[] compactionPendingKey(Object id) {
        return encodeWithPrefix(compactionPendingPrefix, id);
    }

    byte[] compactionStatsKey() {
        return compactionStatsKey;
    }

    static byte[] encodeWithPrefix(byte[] prefix, Object id) {
        if (id instanceof Long l) {
            return encodeLongKey(prefix, l.longValue(), EMPTY_BYTES);
        }
        if (id instanceof Integer i) {
            return encodeLongKey(prefix, i.longValue(), EMPTY_BYTES);
        }
        String text = String.valueOf(id);
        return encodeStringWithPrefix(prefix, text, EMPTY_BYTES);
    }

    static byte[] encodeWithPrefixAndSuffix(byte[] prefix, Object id, byte[] suffix) {
        if (id instanceof Long l) {
            return encodeLongKey(prefix, l.longValue(), suffix);
        }
        if (id instanceof Integer i) {
            return encodeLongKey(prefix, i.longValue(), suffix);
        }
        return encodeStringWithPrefix(prefix, String.valueOf(id), suffix);
    }

    static byte[] encodeLongKey(byte[] prefix, long value, byte[] suffix) {
        int digits = decimalLength(value);
        int pLen = prefix.length;
        int sLen = suffix.length;
        byte[] out = new byte[pLen + digits + sLen];
        System.arraycopy(prefix, 0, out, 0, pLen);
        writeDecimalBytes(out, pLen + digits, value);
        if (sLen > 0) {
            System.arraycopy(suffix, 0, out, pLen + digits, sLen);
        }
        return out;
    }

    static byte[] encodeLongAscii(long value) {
        if (value == 0L) return ZERO_BYTES;
        if (value == 1L) return ONE_BYTES;
        if (value == -1L) return NEG_ONE_BYTES;
        int digits = decimalLength(value);
        byte[] out = new byte[digits];
        writeDecimalBytes(out, digits, value);
        return out;
    }

    private static byte[] encodeStringWithPrefix(byte[] prefix, String text, byte[] suffix) {
        int len = text.length();
        int pLen = prefix.length;
        int sLen = suffix.length;
        for (int i = 0; i < len; i++) {
            if (text.charAt(i) > 0x7F) {
                byte[] utf8 = text.getBytes(StandardCharsets.UTF_8);
                byte[] out = new byte[pLen + utf8.length + sLen];
                System.arraycopy(prefix, 0, out, 0, pLen);
                System.arraycopy(utf8, 0, out, pLen, utf8.length);
                if (sLen > 0) System.arraycopy(suffix, 0, out, pLen + utf8.length, sLen);
                return out;
            }
        }
        byte[] out = new byte[pLen + len + sLen];
        System.arraycopy(prefix, 0, out, 0, pLen);
        for (int i = 0; i < len; i++) {
            out[pLen + i] = (byte) text.charAt(i);
        }
        if (sLen > 0) {
            System.arraycopy(suffix, 0, out, pLen + len, sLen);
        }
        return out;
    }

    static byte[] encodeAsciiOrUtf8(String value) {
        if (value == null || value.isEmpty()) return EMPTY_BYTES;
        int len = value.length();
        if (len == 1) {
            char c = value.charAt(0);
            if (c == '0') return ZERO_BYTES;
            if (c == '1') return ONE_BYTES;
        }
        for (int i = 0; i < len; i++) {
            if (value.charAt(i) > 0x7F) {
                return value.getBytes(StandardCharsets.UTF_8);
            }
        }
        byte[] out = new byte[len];
        for (int i = 0; i < len; i++) {
            out[i] = (byte) value.charAt(i);
        }
        return out;
    }

    static byte[] encodeObjectValue(Object value) {
        if (value == null) return NULL_MARKER_BYTES;
        if (value instanceof String s) return encodeAsciiOrUtf8(s);
        if (value instanceof Long l) return encodeLongAscii(l.longValue());
        if (value instanceof Integer i) return encodeLongAscii(i.longValue());
        return encodeAsciiOrUtf8(String.valueOf(value));
    }

    static long parseAsciiLong(byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            return 0L;
        }
        int i = 0;
        boolean negative = false;
        if (bytes[0] == '-') {
            negative = true;
            i = 1;
            if (bytes.length == 1) {
                throw new NumberFormatException("Invalid negative number");
            }
        }
        long result = 0L;
        for (; i < bytes.length; i++) {
            int digit = bytes[i] - '0';
            if (digit < 0 || digit > 9) {
                return Long.parseLong(new String(bytes, StandardCharsets.UTF_8));
            }
            result = result * 10L + digit;
        }
        return negative ? -result : result;
    }

    private static int decimalLength(long value) {
        if (value == Long.MIN_VALUE) return 20;
        int len = 1;
        long abs = value;
        if (value < 0L) {
            len++;
            abs = -value;
        }
        long p = 10L;
        for (int i = 1; i < 19; i++) {
            if (abs < p) return len;
            len++;
            p *= 10L;
        }
        return len;
    }

    private static void writeDecimalBytes(byte[] out, int endExclusive, long value) {
        if (value == Long.MIN_VALUE) {
            String s = Long.toString(Long.MIN_VALUE);
            int start = endExclusive - s.length();
            for (int i = 0; i < s.length(); i++) {
                out[start + i] = (byte) s.charAt(i);
            }
            return;
        }
        boolean neg = value < 0L;
        long v = neg ? -value : value;
        int pos = endExclusive;
        do {
            long q = v / 10L;
            out[--pos] = (byte) ('0' + (v - q * 10L));
            v = q;
        } while (v != 0L);
        if (neg) {
            out[--pos] = '-';
        }
    }
}
