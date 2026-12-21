package com.reactor.cachedb.spring.boot.cache;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.HexFormat;
import java.util.UUID;
import org.springframework.cache.interceptor.SimpleKey;

final class CacheDbCacheKeys {
    static final int MAX_INPUT_CHARS = 65536;
    private static final Base64.Encoder URL_ENCODER = Base64.getUrlEncoder().withoutPadding();
    private static final HexFormat HEX_FORMAT = HexFormat.of();
    private static final int MAX_POOLED_DIGESTS = Math.max(8, Runtime.getRuntime().availableProcessors() * 2);
    private static final java.util.concurrent.ConcurrentLinkedQueue<MessageDigest> SHA_256_POOL =
            new java.util.concurrent.ConcurrentLinkedQueue<>();
    private static final java.util.concurrent.atomic.AtomicInteger POOLED_COUNT =
            new java.util.concurrent.atomic.AtomicInteger();
    private CacheDbCacheKeys() {}

    private static MessageDigest borrowSha256() {
        MessageDigest md = SHA_256_POOL.poll();
        if (md != null) {
            POOLED_COUNT.decrementAndGet();
            return md;
        }
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException("SHA-256 unavailable", impossible); }
    }

    private static void releaseSha256(MessageDigest md) {
        md.reset();
        if (POOLED_COUNT.incrementAndGet() <= MAX_POOLED_DIGESTS) {
            SHA_256_POOL.offer(md);
        } else {
            POOLED_COUNT.decrementAndGet();
        }
    }

    static void checkName(String name) {
        if (!isValidName(name))
            throw new IllegalArgumentException("Cache name must be 1..128 ASCII letters/digits/._-");
    }

    private static boolean isValidName(String name) {
        if (name == null) return false;
        int len = name.length();
        if (len == 0 || len > 128) return false;
        for (int i = 0; i < len; i++) {
            char c = name.charAt(i);
            if (!((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')
                    || c == '_' || c == '.' || c == '-')) {
                return false;
            }
        }
        return true;
    }

    static String prefix(String prefix) {
        if (!isValidPrefix(prefix))
            throw new IllegalArgumentException("Spring Cache prefix must be 1..128 ASCII letters/digits/._:- (no hash tags)");
        return prefix;
    }

    private static boolean isValidPrefix(String prefix) {
        if (prefix == null) return false;
        int len = prefix.length();
        if (len == 0 || len > 128) return false;
        for (int i = 0; i < len; i++) {
            char c = prefix.charAt(i);
            if (!((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')
                    || c == '_' || c == '.' || c == ':' || c == '-')) {
                return false;
            }
        }
        return true;
    }

    /**
     * Returns {@code true} only for canonical immutable scalar key types whose {@code equals}/{@code hashCode}
     * are strictly injective with {@link #scalar(Object)} and cannot spoof or throw.
     */
    static boolean isFastRawKey(Object key) {
        if (key == null) return false;
        return key instanceof String
                || key instanceof Integer
                || key instanceof Long
                || key instanceof UUID
                || key instanceof Boolean
                || key instanceof Short
                || key instanceof Byte
                || key instanceof Character
                || (key instanceof SimpleKey simple && simple.getClass() == SimpleKey.class && simple.equals(SimpleKey.EMPTY));
    }

    /** Zero-allocation validation equivalent to {@link #scalar(Object)} for single-param KeyGenerator calls. */
    static void validateScalar(Object key) {
        if (key == null) throw new IllegalArgumentException("Null cache keys are not supported");
        if (key instanceof SimpleKey simple) {
            if (simple.getClass() == SimpleKey.class && simple.equals(SimpleKey.EMPTY)) return;
            throw new IllegalArgumentException("Opaque nonempty SimpleKey has no public parameter accessor; set @CacheConfig(keyGenerator=\"cacheDbKeyGenerator\") or return that bean from your existing CachingConfigurer.keyGenerator()");
        }
        if (key instanceof String text) {
            if (text.length() > MAX_INPUT_CHARS) throw new IllegalArgumentException("Cache key input exceeds 65536 characters");
            unicode(text);
            return;
        }
        if (key instanceof Integer || key instanceof Long || key instanceof UUID
                || key instanceof Boolean || key instanceof Short || key instanceof Byte) {
            return;
        }
        if (key instanceof Character ch) {
            if (Character.isSurrogate(ch)) throw new IllegalArgumentException("Malformed Unicode cache identity");
            return;
        }
        if (key instanceof Float number) {
            if (!Float.isFinite(number)) throw new IllegalArgumentException("Non-finite cache key");
            return;
        }
        if (key instanceof Double number) {
            if (!Double.isFinite(number)) throw new IllegalArgumentException("Non-finite cache key");
            return;
        }
        if (key instanceof BigInteger integer && integer.getClass() == BigInteger.class) {
            if (integer.bitLength() > 4096) throw new IllegalArgumentException("Numeric cache key exceeds 4096 bits");
            return;
        }
        if (key instanceof BigDecimal decimal && decimal.getClass() == BigDecimal.class) {
            if (decimal.unscaledValue().bitLength() > 4096) throw new IllegalArgumentException("Numeric cache key exceeds 4096 bits");
            if (decimal.toString().length() > MAX_INPUT_CHARS) throw new IllegalArgumentException("Cache key input exceeds 65536 characters");
            return;
        }
        throw new IllegalArgumentException("Unsupported cache key; use an explicit KeyGenerator returning String");
    }

    static String encode(Object key) {
        String raw = scalar(key);
        byte[] bytes = raw.getBytes(StandardCharsets.UTF_8);
        String encoded = bytes.length <= 768
                ? URL_ENCODER.encodeToString(bytes) : null;
        return encoded != null && encoded.length() <= 1024 ? encoded : "h:" + hash(bytes);
    }

    static String scalar(Object key) {
        if (key == null) throw new IllegalArgumentException("Null cache keys are not supported");
        if (key instanceof SimpleKey simple) {
            if (simple.getClass() == SimpleKey.class && simple.equals(SimpleKey.EMPTY)) return "empty:";
            throw new IllegalArgumentException("Opaque nonempty SimpleKey has no public parameter accessor; set @CacheConfig(keyGenerator=\"cacheDbKeyGenerator\") or return that bean from your existing CachingConfigurer.keyGenerator()");
        }
        String tag;
        String value;
        if (key instanceof String text) { tag = "s"; value = text; }
        else if (key instanceof Character character) { tag = "c"; value = character.toString(); }
        else if (key instanceof Boolean bool) { tag = "z"; value = bool.toString(); }
        else if (key instanceof Byte number) { tag = "b"; value = number.toString(); }
        else if (key instanceof Short number) { tag = "s16"; value = number.toString(); }
        else if (key instanceof Integer number) { tag = "i"; value = number.toString(); }
        else if (key instanceof Long number) { tag = "l"; value = number.toString(); }
        else if (key instanceof Float number) {
            if (!Float.isFinite(number)) throw new IllegalArgumentException("Non-finite cache key");
            tag = "f"; value = Float.toHexString(number);
        } else if (key instanceof Double number) {
            if (!Double.isFinite(number)) throw new IllegalArgumentException("Non-finite cache key");
            tag = "d"; value = Double.toHexString(number);
        } else if (key instanceof UUID uuid) { tag = "u"; value = uuid.toString(); }
        else if (key instanceof BigInteger integer && integer.getClass() == BigInteger.class) {
            if (integer.bitLength() > 4096) throw new IllegalArgumentException("Numeric cache key exceeds 4096 bits");
            tag = "bi"; value = integer.toString();
        } else if (key instanceof BigDecimal decimal && decimal.getClass() == BigDecimal.class) {
            if (decimal.unscaledValue().bitLength() > 4096) throw new IllegalArgumentException("Numeric cache key exceeds 4096 bits");
            tag = "bd"; value = decimal.toString();
        } else throw new IllegalArgumentException("Unsupported cache key; use an explicit KeyGenerator returning String");
        if (value.length() > MAX_INPUT_CHARS) throw new IllegalArgumentException("Cache key input exceeds 65536 characters");
        unicode(value);
        return tag + ":" + value;
    }

    static void unicode(String value) {
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (Character.isHighSurrogate(ch)) {
                if (++i == value.length() || !Character.isLowSurrogate(value.charAt(i)))
                    throw new IllegalArgumentException("Malformed Unicode cache identity");
            } else if (Character.isLowSurrogate(ch)) throw new IllegalArgumentException("Malformed Unicode cache identity");
        }
    }

    static String hash(String value) {
        return hash(value.getBytes(StandardCharsets.UTF_8));
    }
    private static String hash(byte[] value) {
        MessageDigest md = borrowSha256();
        try {
            return HEX_FORMAT.formatHex(md.digest(value));
        } finally {
            releaseSha256(md);
        }
    }
}
