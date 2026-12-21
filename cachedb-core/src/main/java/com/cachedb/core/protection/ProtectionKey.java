package com.reactor.cachedb.core.protection;

import com.reactor.cachedb.core.codec.Utf8Length;
import java.nio.charset.StandardCharsets;
import java.security.DigestException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.concurrent.atomic.AtomicReferenceArray;

/** Pseudonymous scope and tenant keys. Raw identity is never retained here. */
public record ProtectionKey(String scopeToken, String tenantToken) implements Comparable<ProtectionKey> {
    private static final byte[] LOWER_HEX = "0123456789abcdef".getBytes(StandardCharsets.US_ASCII);
    private static final boolean[] LOWER_HEX_LUT = buildLowerHexLut();
    private static final int VT_POOL_SLOTS = 64;
    private static final int VT_POOL_MASK = VT_POOL_SLOTS - 1;
    private static final int VT_POOL_STRIDE_SHIFT = 4;
    private static final ThreadLocal<DigestHolder> PLATFORM_DIGEST = ThreadLocal.withInitial(DigestHolder::new);
    private static final AtomicReferenceArray<DigestSlot> VT_SLOT_POOL =
            new AtomicReferenceArray<>(VT_POOL_SLOTS << VT_POOL_STRIDE_SHIFT);

    private static boolean[] buildLowerHexLut() {
        boolean[] lut = new boolean[128];
        for (int c = '0'; c <= '9'; c++) lut[c] = true;
        for (int c = 'a'; c <= 'f'; c++) lut[c] = true;
        return lut;
    }

    private static final class DigestHolder {
        DigestSlot slot;
        boolean inUse;
    }

    private static final class DigestSlot {
        final MessageDigest digest = newSha256();
        final byte[] inScratch = new byte[512];
        final byte[] scopeScratch = new byte[129];
        final byte[] out32 = new byte[32];
        final byte[] hex64 = new byte[64];
        DigestHolder owner;
        int vtSlot = -1;
    }

    private static int vtStripe() {
        long tid = Thread.currentThread().threadId();
        return ((int) ((tid ^ (tid >>> 6)) & VT_POOL_MASK)) << VT_POOL_STRIDE_SHIFT;
    }

    private static int vtNextStripe(int slot) {
        return (((slot >>> VT_POOL_STRIDE_SHIFT) + 1) & VT_POOL_MASK) << VT_POOL_STRIDE_SHIFT;
    }

    private static DigestSlot borrowSlot() {
        if (!Thread.currentThread().isVirtual()) {
            DigestHolder holder = PLATFORM_DIGEST.get();
            if (!holder.inUse) {
                holder.inUse = true;
                DigestSlot slot = holder.slot;
                if (slot == null) {
                    slot = new DigestSlot();
                    slot.owner = holder;
                    holder.slot = slot;
                }
                return slot;
            }
        }
        int stripe = vtStripe();
        DigestSlot slot = VT_SLOT_POOL.getOpaque(stripe) != null ? VT_SLOT_POOL.getAndSet(stripe, null) : null;
        if (slot != null) {
            slot.vtSlot = stripe;
            return slot;
        }
        int alt = vtNextStripe(stripe);
        slot = VT_SLOT_POOL.getOpaque(alt) != null ? VT_SLOT_POOL.getAndSet(alt, null) : null;
        if (slot != null) {
            slot.vtSlot = alt;
            return slot;
        }
        slot = new DigestSlot();
        slot.vtSlot = stripe;
        return slot;
    }

    private static void releaseSlot(DigestSlot slot) {
        slot.digest.reset();
        DigestHolder owner = slot.owner;
        if (owner != null) {
            owner.inUse = false;
            return;
        }
        int stripe = slot.vtSlot;
        slot.vtSlot = -1;
        if (stripe >= 0) {
            if (!VT_SLOT_POOL.compareAndSet(stripe, null, slot)) {
                VT_SLOT_POOL.compareAndSet(vtNextStripe(stripe), null, slot);
            }
        }
    }

    public ProtectionKey {
        token(scopeToken); token(tenantToken);
    }
    public static ProtectionKey of(String scope, String tenant) {
        if (!isValidScope(scope)) invalid();
        checkTenant(tenant);
        DigestSlot slot = borrowSlot();
        try {
            // Scope is validated ASCII (1..128 bytes); encode once and reuse for both digests.
            int scopeLen = scope.length();
            byte[] scopeBuf = slot.scopeScratch;
            for (int i = 0; i < scopeLen; i++) {
                scopeBuf[i] = (byte) scope.charAt(i);
            }
            slot.digest.update(scopeBuf, 0, scopeLen);
            String scopeTok = finishHex(slot);
            slot.digest.reset();
            scopeBuf[scopeLen] = 0;
            slot.digest.update(scopeBuf, 0, scopeLen + 1);
            updateStrictUtf8(slot, tenant);
            String tenantTok = finishHex(slot);
            return new ProtectionKey(scopeTok, tenantTok);
        } finally {
            releaseSlot(slot);
        }
    }
    public static String hash(String input) {
        if (input == null || input.length() > 4096) invalid();
        DigestSlot slot = borrowSlot();
        try {
            updateStrictUtf8(slot, input);
            return finishHex(slot);
        } finally {
            releaseSlot(slot);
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
        if (Utf8Length.of(canonicalId) > 1024L) invalid();
        DigestSlot slot = borrowSlot();
        try {
            updateAscii(slot, scopeToken);
            slot.digest.update((byte) ':');
            updateAscii(slot, tenantToken);
            slot.digest.update((byte) ':');
            updateStrictUtf8(slot, canonicalId);
            return finishHex(slot);
        } finally {
            releaseSlot(slot);
        }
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
        boolean[] lut = LOWER_HEX_LUT;
        for (int i = 0; i < 64; i++) {
            char c = value.charAt(i);
            if (c >= 128 || !lut[c]) return false;
        }
        return true;
    }
    private static void updateAscii(DigestSlot slot, String input) {
        byte[] buf = slot.inScratch;
        int len = input.length();
        int pos = 0;
        for (int i = 0; i < len; i++) {
            if (pos == buf.length) {
                slot.digest.update(buf, 0, pos);
                pos = 0;
            }
            buf[pos++] = (byte) input.charAt(i);
        }
        if (pos > 0) {
            slot.digest.update(buf, 0, pos);
        }
    }
    private static void updateStrictUtf8(DigestSlot slot, String input) {
        byte[] buf = slot.inScratch;
        int len = input.length();
        int pos = 0;
        for (int i = 0; i < len; i++) {
            if (pos > buf.length - 4) {
                slot.digest.update(buf, 0, pos);
                pos = 0;
            }
            char c = input.charAt(i);
            if (c < 0x80) {
                buf[pos++] = (byte) c;
            } else if (c < 0x800) {
                buf[pos++] = (byte) (0xC0 | (c >>> 6));
                buf[pos++] = (byte) (0x80 | (c & 0x3F));
            } else if (Character.isHighSurrogate(c)) {
                if (++i == len) invalid();
                char low = input.charAt(i);
                if (!Character.isLowSurrogate(low)) invalid();
                int cp = Character.toCodePoint(c, low);
                buf[pos++] = (byte) (0xF0 | (cp >>> 18));
                buf[pos++] = (byte) (0x80 | ((cp >>> 12) & 0x3F));
                buf[pos++] = (byte) (0x80 | ((cp >>> 6) & 0x3F));
                buf[pos++] = (byte) (0x80 | (cp & 0x3F));
            } else if (Character.isLowSurrogate(c)) {
                invalid();
            } else {
                buf[pos++] = (byte) (0xE0 | (c >>> 12));
                buf[pos++] = (byte) (0x80 | ((c >>> 6) & 0x3F));
                buf[pos++] = (byte) (0x80 | (c & 0x3F));
            }
        }
        if (pos > 0) {
            slot.digest.update(buf, 0, pos);
        }
    }
    private static String finishHex(DigestSlot slot) {
        try {
            slot.digest.digest(slot.out32, 0, 32);
        } catch (DigestException impossible) {
            throw new IllegalStateException("SHA-256 digest failed", impossible);
        }
        byte[] raw = slot.out32;
        byte[] hex = slot.hex64;
        for (int i = 0; i < 32; i++) {
            int v = raw[i] & 0xFF;
            hex[i << 1] = LOWER_HEX[v >>> 4];
            hex[(i << 1) | 1] = LOWER_HEX[v & 0x0F];
        }
        return new String(hex, 0, 64, StandardCharsets.US_ASCII);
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
