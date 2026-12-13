package com.reactor.cachedb.core.protection;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.concurrent.atomic.AtomicReferenceArray;

/** Pseudonymous scope and tenant keys. Raw identity is never retained here. */
public record ProtectionKey(String scopeToken, String tenantToken) implements Comparable<ProtectionKey> {
    private static final HexFormat HEX = HexFormat.of();
    private static final int VT_POOL_SLOTS = 64;
    private static final int VT_POOL_MASK = VT_POOL_SLOTS - 1;
    private static final int VT_POOL_STRIDE_SHIFT = 4; // 64-byte cache-line spacing
    private static final ThreadLocal<MessageDigest> PLATFORM_SHA256 = new ThreadLocal<>();
    private static final AtomicReferenceArray<MessageDigest> VT_SHA256_POOL =
            new AtomicReferenceArray<>(VT_POOL_SLOTS << VT_POOL_STRIDE_SHIFT);

    public ProtectionKey {
        token(scopeToken); token(tenantToken);
    }
    public static ProtectionKey of(String scope, String tenant) {
        if (!isValidScope(scope)) invalid();
        checkTenant(tenant);
        return new ProtectionKey(hash(scope), hash(scope + "\0" + tenant));
    }
    public static String hash(String input) {
        if (input == null || input.length() > 4096) invalid();
        byte[] utf8 = encodeStrictUtf8(input);
        boolean virtual = Thread.currentThread().isVirtual();
        int vtSlot = -1;
        MessageDigest digest;
        if (virtual) {
            long tid = Thread.currentThread().threadId();
            vtSlot = ((int) ((tid ^ (tid >>> 6)) & VT_POOL_MASK)) << VT_POOL_STRIDE_SHIFT;
            digest = VT_SHA256_POOL.getAndSet(vtSlot, null);
            if (digest == null) digest = newSha256();
            else digest.reset();
        } else {
            digest = PLATFORM_SHA256.get();
            if (digest == null) {
                digest = newSha256();
                PLATFORM_SHA256.set(digest);
            } else {
                digest.reset();
            }
        }
        try {
            return HEX.formatHex(digest.digest(utf8));
        } finally {
            if (vtSlot >= 0) {
                digest.reset();
                VT_SHA256_POOL.compareAndSet(vtSlot, null, digest);
            }
        }
    }
    public static String token(String value) {
        if (!isValidHexToken(value)) invalid();
        return value;
    }
    public static void checkTenant(String value) {
        if (value == null || value.isBlank() || value.length() > 256) invalid();
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (Character.isISOControl(c)) invalid();
            if (Character.isHighSurrogate(c)) {
                if (++i == value.length() || !Character.isLowSurrogate(value.charAt(i))) invalid();
            } else if (Character.isLowSurrogate(c)) invalid();
        }
    }
    /** Canonical typed-ID hash for the bounded purge-only worklist, never a foreground identity reservation. */
    public String objectToken(String canonicalId) {
        if (canonicalId == null || canonicalId.isEmpty() || canonicalId.length() > 1024) invalid();
        // hash() validates Unicode before any identity is accepted.
        String value = scopeToken + ":" + tenantToken + ":" + canonicalId;
        String token = hash(value);
        byte[] bytes = canonicalId.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > 1024) invalid();
        return token;
    }
    /** Logical suffix only; the configured key strategy must co-locate control keys with guarded FCALL keys. */
    public String progressKeySuffix() { return "purge:" + scopeToken + ":" + tenantToken; }
    @Override public int compareTo(ProtectionKey other) {
        int scope = scopeToken.compareTo(other.scopeToken);
        return scope == 0 ? tenantToken.compareTo(other.tenantToken) : scope;
    }
    private static boolean isValidScope(String scope) {
        if (scope == null) return false;
        int len = scope.length();
        if (len < 1 || len > 128) return false;
        for (int i = 0; i < len; i++) {
            char c = scope.charAt(i);
            boolean ok = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')
                    || (c >= '0' && c <= '9') || c == '.' || c == '_' || c == ':' || c == '-';
            if (!ok) return false;
        }
        return true;
    }
    private static boolean isValidHexToken(String value) {
        if (value == null || value.length() != 64) return false;
        for (int i = 0; i < 64; i++) {
            char c = value.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) return false;
        }
        return true;
    }
    private static byte[] encodeStrictUtf8(String input) {
        int len = input.length();
        boolean ascii = true;
        for (int i = 0; i < len; i++) {
            char c = input.charAt(i);
            if (c >= 0x80) {
                ascii = false;
                if (Character.isHighSurrogate(c)) {
                    if (++i == len || !Character.isLowSurrogate(input.charAt(i))) invalid();
                } else if (Character.isLowSurrogate(c)) {
                    invalid();
                }
            }
        }
        if (ascii) {
            byte[] out = new byte[len];
            for (int i = 0; i < len; i++) out[i] = (byte) input.charAt(i);
            return out;
        }
        return input.getBytes(StandardCharsets.UTF_8);
    }
    private static MessageDigest newSha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable");
        }
    }
    private static void invalid() { throw new ProtectionException(ProtectionException.Code.INVALID_REQUEST); }
}
