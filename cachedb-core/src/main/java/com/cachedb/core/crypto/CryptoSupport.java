package com.reactor.cachedb.core.crypto;

import static com.reactor.cachedb.core.crypto.CacheEncryptionException.Code.*;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import javax.crypto.Cipher;
import javax.crypto.Mac;

/** Strict bounded framing, deliberately unlike replacement-based legacy UTF-8 codecs. */
final class CryptoSupport {
    static final int MAX_NAME_CHARS = 64;
    static final int MAX_NAMESPACE_BYTES = 1024;
    static final int MAX_ID_BYTES = 1024;
    static final int MAX_COLUMN_BYTES = 128;
    private static final byte[] PIPE = new byte[] {'|'};
    private static final byte[] BLIND_PREFIX = "CacheDB:blind-index:v1|".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] BASE64URL_ALPHABET =
            "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] BASE64URL_DECODE_LUT = buildBase64UrlDecodeLut();

    private static byte[] buildBase64UrlDecodeLut() {
        byte[] lut = new byte[128];
        java.util.Arrays.fill(lut, (byte) -1);
        for (int i = 0; i < BASE64URL_ALPHABET.length; i++) {
            lut[BASE64URL_ALPHABET[i]] = (byte) i;
        }
        return lut;
    }

    private CryptoSupport() {}

    static void name(String value) {
        if (value == null || value.isEmpty() || value.length() > MAX_NAME_CHARS || !alphaNumeric(value.charAt(0))) {
            throw new CacheEncryptionException(INVALID_CONFIGURATION);
        }
        for (int i = 1; i < value.length(); i++) {
            char c = value.charAt(i);
            if (!alphaNumeric(c) && c != '.' && c != '_' && c != '-') {
                throw new CacheEncryptionException(INVALID_CONFIGURATION);
            }
        }
    }

    static void nameSlice(String value, int start, int end) {
        int len = end - start;
        if (len <= 0 || len > MAX_NAME_CHARS || !alphaNumeric(value.charAt(start))) {
            throw new CacheEncryptionException(INVALID_CONFIGURATION);
        }
        for (int i = start + 1; i < end; i++) {
            char c = value.charAt(i);
            if (!alphaNumeric(c) && c != '.' && c != '_' && c != '-') {
                throw new CacheEncryptionException(INVALID_CONFIGURATION);
            }
        }
    }

    private static boolean alphaNumeric(char c) {
        return c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9';
    }

    static int textLength(String value, int maxBytes) {
        if (value == null) throw new CacheEncryptionException(INVALID_TEXT);
        if (value.length() > maxBytes) throw new CacheEncryptionException(FIELD_LIMIT);
        int bytes = 0;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < 0x80) bytes++;
            else if (c < 0x800) bytes += 2;
            else if (Character.isHighSurrogate(c)) {
                if (++i >= value.length() || !Character.isLowSurrogate(value.charAt(i))) {
                    throw new CacheEncryptionException(INVALID_TEXT);
                }
                bytes += 4;
            } else {
                if (Character.isLowSurrogate(c)) throw new CacheEncryptionException(INVALID_TEXT);
                bytes += 3;
            }
            if (bytes > maxBytes) throw new CacheEncryptionException(FIELD_LIMIT);
        }
        return bytes;
    }

    static void component(String value, int maxBytes) {
        componentLength(value, maxBytes);
    }

    static int componentLength(String value, int maxBytes) {
        if (value == null || value.isEmpty() || value.length() > maxBytes) {
            throw new CacheEncryptionException(INVALID_CONTEXT);
        }
        int bytes = 0;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '|' || c < 0x20 || c == 0x7f) throw new CacheEncryptionException(INVALID_CONTEXT);
            if (c < 0x80) bytes++;
            else if (c < 0x800) bytes += 2;
            else if (Character.isHighSurrogate(c)) {
                if (++i >= value.length()) throw new CacheEncryptionException(INVALID_CONTEXT);
                char low = value.charAt(i);
                if (!Character.isLowSurrogate(low)) throw new CacheEncryptionException(INVALID_CONTEXT);
                bytes += 4;
            } else {
                if (Character.isLowSurrogate(c)) throw new CacheEncryptionException(INVALID_CONTEXT);
                bytes += 3;
            }
            if (bytes > maxBytes) throw new CacheEncryptionException(INVALID_CONTEXT);
        }
        return bytes;
    }

    static void context(String namespace, String id, String column) {
        component(namespace, MAX_NAMESPACE_BYTES);
        component(id, MAX_ID_BYTES);
        component(column, MAX_COLUMN_BYTES);
    }

    static byte[] aad(String namespace, String id, String column) {
        return (namespace + '|' + id + '|' + column).getBytes(StandardCharsets.UTF_8);
    }

    /** Encodes validated {@code namespace|id|} into {@code dst} (capacity >= MAX_NAMESPACE_BYTES + MAX_ID_BYTES + 2). */
    static int encodeAadPrefix(String namespace, String id, byte[] dst) {
        int pos = encodeUtf8Into(namespace, dst, 0);
        dst[pos++] = (byte) '|';
        pos = encodeUtf8Into(id, dst, pos);
        dst[pos++] = (byte) '|';
        return pos;
    }

    private static final byte[] TENANT_TAG_BYTES = ":tenant:".getBytes(StandardCharsets.US_ASCII);

    /**
     * Encodes validated {@code base:tenant:<base64url(utf8(tenant))>} directly into {@code dst}
     * without allocating any intermediate {@code String} or {@code byte[]}.
     * {@code scratch} must have length >= 512; returns {@code ((long) scratchUsed << 32) | writtenLen}.
     */
    static long encodeTenantNamespaceInto(String base, String tenant, byte[] dst, byte[] scratch) {
        int pos = encodeUtf8Into(base, dst, 0);
        System.arraycopy(TENANT_TAG_BYTES, 0, dst, pos, TENANT_TAG_BYTES.length);
        pos += TENANT_TAG_BYTES.length;
        int tenantUtf8Len = encodeUtf8Into(tenant, scratch, 0);
        encodeBase64Url(scratch, 0, tenantUtf8Len, dst, pos);
        int b64Len = (tenantUtf8Len / 3) * 4 + (tenantUtf8Len % 3 == 0 ? 0 : (tenantUtf8Len % 3) + 1);
        pos += b64Len;
        return (((long) tenantUtf8Len) << 32) | (pos & 0xFFFFFFFFL);
    }

    /**
     * Encodes validated {@code base:tenant:<base64url(utf8(tenant))>|id|} directly into {@code dst}
     * without allocating any intermediate {@code String} or {@code byte[]}.
     * Returns {@code ((long) scratchUsed << 32) | writtenLen}.
     */
    static long encodeTenantAadPrefix(String base, String tenant, String id, byte[] dst, byte[] scratch) {
        long nsPacked = encodeTenantNamespaceInto(base, tenant, dst, scratch);
        int scratchUsed = (int) (nsPacked >>> 32);
        int pos = (int) nsPacked;
        dst[pos++] = (byte) '|';
        pos = encodeUtf8Into(id, dst, pos);
        dst[pos++] = (byte) '|';
        return (((long) scratchUsed) << 32) | (pos & 0xFFFFFFFFL);
    }

    static int updateBlindDomainBytes(Mac mac, String keyRing, byte[] nsBytes, int nsLen, String column, byte[] scratch) {
        int pos = BLIND_PREFIX.length;
        System.arraycopy(BLIND_PREFIX, 0, scratch, 0, pos);
        int maxUsed = pos;
        pos = writeMacUtf8(mac, keyRing, scratch, pos);
        if (pos > maxUsed) maxUsed = pos;
        if (pos == scratch.length) {
            mac.update(scratch, 0, pos);
            pos = 0;
            maxUsed = scratch.length;
        }
        scratch[pos++] = (byte) '|';
        if (pos > maxUsed) maxUsed = pos;
        mac.update(scratch, 0, pos);
        mac.update(nsBytes, 0, nsLen);
        scratch[0] = (byte) '|';
        pos = 1;
        int afterCol = writeMacUtf8(mac, column, scratch, pos);
        if (afterCol < pos) maxUsed = scratch.length;
        else if (afterCol > maxUsed) maxUsed = afterCol;
        pos = afterCol;
        if (pos == scratch.length) {
            mac.update(scratch, 0, pos);
            pos = 0;
            maxUsed = scratch.length;
        }
        scratch[pos++] = (byte) '|';
        if (pos > maxUsed) maxUsed = pos;
        mac.update(scratch, 0, pos);
        return maxUsed;
    }

    /** Encodes validated {@code column} (<= MAX_COLUMN_BYTES = 128) into {@code scratch} and updates AAD in one call. */
    static int updateAadColumn(Cipher cipher, String column, byte[] scratch) {
        int len = encodeUtf8Into(column, scratch, 0);
        cipher.updateAAD(scratch, 0, len);
        return len;
    }

    private static int encodeUtf8Into(String value, byte[] dst, int pos) {
        int len = value.length();
        for (int i = 0; i < len; i++) {
            char c = value.charAt(i);
            if (c < 0x80) {
                dst[pos++] = (byte) c;
            } else if (c < 0x800) {
                dst[pos++] = (byte) (0xc0 | (c >>> 6));
                dst[pos++] = (byte) (0x80 | (c & 0x3f));
            } else if (Character.isHighSurrogate(c)) {
                int cp = Character.toCodePoint(c, value.charAt(++i));
                dst[pos++] = (byte) (0xf0 | (cp >>> 18));
                dst[pos++] = (byte) (0x80 | ((cp >>> 12) & 0x3f));
                dst[pos++] = (byte) (0x80 | ((cp >>> 6) & 0x3f));
                dst[pos++] = (byte) (0x80 | (cp & 0x3f));
            } else {
                dst[pos++] = (byte) (0xe0 | (c >>> 12));
                dst[pos++] = (byte) (0x80 | ((c >>> 6) & 0x3f));
                dst[pos++] = (byte) (0x80 | (c & 0x3f));
            }
        }
        return pos;
    }

    static int updateAad(Cipher cipher, String namespace, String id, String column, byte[] scratch) {
        int maxUsed = 0;
        int pos = writeUtf8(namespace, scratch, 0, cipher);
        if (pos > maxUsed) maxUsed = pos;
        if (pos == scratch.length) {
            cipher.updateAAD(scratch, 0, pos);
            pos = 0;
            maxUsed = scratch.length;
        }
        scratch[pos++] = (byte) '|';
        if (pos > maxUsed) maxUsed = pos;
        int afterId = writeUtf8(id, scratch, pos, cipher);
        if (afterId < pos) maxUsed = scratch.length;
        else if (afterId > maxUsed) maxUsed = afterId;
        pos = afterId;
        if (pos == scratch.length) {
            cipher.updateAAD(scratch, 0, pos);
            pos = 0;
            maxUsed = scratch.length;
        }
        scratch[pos++] = (byte) '|';
        if (pos > maxUsed) maxUsed = pos;
        int afterCol = writeUtf8(column, scratch, pos, cipher);
        if (afterCol < pos) maxUsed = scratch.length;
        else if (afterCol > maxUsed) maxUsed = afterCol;
        pos = afterCol;
        if (pos > 0) {
            cipher.updateAAD(scratch, 0, pos);
        }
        return maxUsed;
    }

    private static int appendByte(byte b, byte[] scratch, int pos, Cipher cipher) {
        if (pos == scratch.length) {
            cipher.updateAAD(scratch, 0, pos);
            pos = 0;
        }
        scratch[pos++] = b;
        return pos;
    }

    private static int writeUtf8(String s, byte[] scratch, int pos, Cipher cipher) {
        for (int i = 0; i < s.length(); i++) {
            if (pos > scratch.length - 4) {
                cipher.updateAAD(scratch, 0, pos);
                pos = 0;
            }
            char c = s.charAt(i);
            if (c < 0x80) scratch[pos++] = (byte) c;
            else if (c < 0x800) {
                scratch[pos++] = (byte) (0xc0 | c >>> 6);
                scratch[pos++] = (byte) (0x80 | c & 0x3f);
            } else if (Character.isHighSurrogate(c)) {
                int cp = Character.toCodePoint(c, s.charAt(++i));
                scratch[pos++] = (byte) (0xf0 | cp >>> 18);
                scratch[pos++] = (byte) (0x80 | cp >>> 12 & 0x3f);
                scratch[pos++] = (byte) (0x80 | cp >>> 6 & 0x3f);
                scratch[pos++] = (byte) (0x80 | cp & 0x3f);
            } else {
                scratch[pos++] = (byte) (0xe0 | c >>> 12);
                scratch[pos++] = (byte) (0x80 | c >>> 6 & 0x3f);
                scratch[pos++] = (byte) (0x80 | c & 0x3f);
            }
        }
        return pos;
    }

    static byte[] blindDomain(String keyRing, String namespace, String column) {
        return ("CacheDB:blind-index:v1|" + keyRing + '|' + namespace + '|' + column + '|')
                .getBytes(StandardCharsets.UTF_8);
    }

    static int updateBlindDomain(Mac mac, String keyRing, String namespace, String column, byte[] scratch) {
        int pos = BLIND_PREFIX.length;
        System.arraycopy(BLIND_PREFIX, 0, scratch, 0, pos);
        int maxUsed = pos;
        pos = writeMacUtf8(mac, keyRing, scratch, pos);
        if (pos > maxUsed) maxUsed = pos;
        if (pos == scratch.length) {
            mac.update(scratch, 0, pos);
            pos = 0;
            maxUsed = scratch.length;
        }
        scratch[pos++] = (byte) '|';
        if (pos > maxUsed) maxUsed = pos;
        int afterNs = writeMacUtf8(mac, namespace, scratch, pos);
        if (afterNs < pos) maxUsed = scratch.length;
        else if (afterNs > maxUsed) maxUsed = afterNs;
        pos = afterNs;
        if (pos == scratch.length) {
            mac.update(scratch, 0, pos);
            pos = 0;
            maxUsed = scratch.length;
        }
        scratch[pos++] = (byte) '|';
        if (pos > maxUsed) maxUsed = pos;
        int afterCol = writeMacUtf8(mac, column, scratch, pos);
        if (afterCol < pos) maxUsed = scratch.length;
        else if (afterCol > maxUsed) maxUsed = afterCol;
        pos = afterCol;
        if (pos == scratch.length) {
            mac.update(scratch, 0, pos);
            pos = 0;
            maxUsed = scratch.length;
        }
        scratch[pos++] = (byte) '|';
        if (pos > maxUsed) maxUsed = pos;
        mac.update(scratch, 0, pos);
        return maxUsed;
    }

    private static int writeMacUtf8(Mac mac, String value, byte[] scratch, int used) {
        for (int i = 0; i < value.length(); i++) {
            if (used > scratch.length - 4) {
                mac.update(scratch, 0, used);
                used = 0;
            }
            char c = value.charAt(i);
            if (c < 0x80) scratch[used++] = (byte) c;
            else if (c < 0x800) {
                scratch[used++] = (byte) (0xc0 | c >>> 6);
                scratch[used++] = (byte) (0x80 | c & 0x3f);
            } else if (Character.isHighSurrogate(c)) {
                int cp = Character.toCodePoint(c, value.charAt(++i));
                scratch[used++] = (byte) (0xf0 | cp >>> 18);
                scratch[used++] = (byte) (0x80 | cp >>> 12 & 0x3f);
                scratch[used++] = (byte) (0x80 | cp >>> 6 & 0x3f);
                scratch[used++] = (byte) (0x80 | cp & 0x3f);
            } else {
                scratch[used++] = (byte) (0xe0 | c >>> 12);
                scratch[used++] = (byte) (0x80 | c >>> 6 & 0x3f);
                scratch[used++] = (byte) (0x80 | c & 0x3f);
            }
        }
        return used;
    }

    static int updateMacUtf8(Mac mac, String value, byte[] scratch) {
        int used = 0;
        int maxUsed = 0;
        for (int i = 0; i < value.length(); i++) {
            if (used > scratch.length - 4) {
                mac.update(scratch, 0, used);
                maxUsed = Math.max(maxUsed, used);
                used = 0;
            }
            char c = value.charAt(i);
            if (c < 0x80) scratch[used++] = (byte) c;
            else if (c < 0x800) {
                scratch[used++] = (byte) (0xc0 | c >>> 6);
                scratch[used++] = (byte) (0x80 | c & 0x3f);
            } else if (Character.isHighSurrogate(c)) {
                int cp = Character.toCodePoint(c, value.charAt(++i));
                scratch[used++] = (byte) (0xf0 | cp >>> 18);
                scratch[used++] = (byte) (0x80 | cp >>> 12 & 0x3f);
                scratch[used++] = (byte) (0x80 | cp >>> 6 & 0x3f);
                scratch[used++] = (byte) (0x80 | cp & 0x3f);
            } else {
                scratch[used++] = (byte) (0xe0 | c >>> 12);
                scratch[used++] = (byte) (0x80 | c >>> 6 & 0x3f);
                scratch[used++] = (byte) (0x80 | c & 0x3f);
            }
        }
        if (used > 0) {
            mac.update(scratch, 0, used);
            if (used > maxUsed) maxUsed = used;
        }
        return maxUsed;
    }

    static int encodeUtf8(String value, byte[] dst) {
        int pos = 0;
        int len = value.length();
        for (int i = 0; i < len; i++) {
            char c = value.charAt(i);
            if (c < 0x80) {
                dst[pos++] = (byte) c;
            } else if (c < 0x800) {
                dst[pos++] = (byte) (0xc0 | (c >>> 6));
                dst[pos++] = (byte) (0x80 | (c & 0x3f));
            } else if (Character.isHighSurrogate(c)) {
                int cp = Character.toCodePoint(c, value.charAt(++i));
                dst[pos++] = (byte) (0xf0 | (cp >>> 18));
                dst[pos++] = (byte) (0x80 | ((cp >>> 12) & 0x3f));
                dst[pos++] = (byte) (0x80 | ((cp >>> 6) & 0x3f));
                dst[pos++] = (byte) (0x80 | (cp & 0x3f));
            } else {
                dst[pos++] = (byte) (0xe0 | (c >>> 12));
                dst[pos++] = (byte) (0x80 | ((c >>> 6) & 0x3f));
                dst[pos++] = (byte) (0x80 | (c & 0x3f));
            }
        }
        return pos;
    }

    static void encodeBase64Url(byte[] src, byte[] dst, int dstOffset) {
        encodeBase64Url(src, 0, src.length, dst, dstOffset);
    }

    static void encodeBase64Url(byte[] src, int srcOffset, int len, byte[] dst, int dstOffset) {
        int full = (len / 3) * 3;
        int s = srcOffset;
        int endFull = srcOffset + full;
        int d = dstOffset;
        while (s < endFull) {
            int bits = ((src[s++] & 0xFF) << 16) | ((src[s++] & 0xFF) << 8) | (src[s++] & 0xFF);
            dst[d++] = BASE64URL_ALPHABET[(bits >>> 18) & 0x3F];
            dst[d++] = BASE64URL_ALPHABET[(bits >>> 12) & 0x3F];
            dst[d++] = BASE64URL_ALPHABET[(bits >>> 6) & 0x3F];
            dst[d++] = BASE64URL_ALPHABET[bits & 0x3F];
        }
        int rem = len - full;
        if (rem == 1) {
            int b0 = src[s] & 0xFF;
            dst[d++] = BASE64URL_ALPHABET[b0 >>> 2];
            dst[d] = BASE64URL_ALPHABET[(b0 << 4) & 0x3F];
        } else if (rem == 2) {
            int b0 = src[s] & 0xFF;
            int b1 = src[s + 1] & 0xFF;
            dst[d++] = BASE64URL_ALPHABET[b0 >>> 2];
            dst[d++] = BASE64URL_ALPHABET[((b0 << 4) | (b1 >>> 4)) & 0x3F];
            dst[d] = BASE64URL_ALPHABET[(b1 << 2) & 0x3F];
        }
    }

    private static int base64UrlSextet(char c) {
        if (c < 128) {
            int v = BASE64URL_DECODE_LUT[c];
            if (v >= 0) return v;
        }
        throw new CacheEncryptionException(INVALID_ENVELOPE);
    }

    static int decodedBase64UrlLength(String value, int start) {
        int length = value.length() - start;
        // 12-byte nonce + 16-byte tag alone require 38 unpadded Base64url characters.
        if (length < 38 || length % 4 == 1) throw new CacheEncryptionException(INVALID_ENVELOPE);
        return (length * 3) >>> 2;
    }

    static int decodeCanonicalBase64UrlInto(String value, int start, byte[] out) {
        int length = value.length() - start;
        if (length < 38 || length % 4 == 1) throw new CacheEncryptionException(INVALID_ENVELOPE);
        int outLen = (length * 3) >>> 2;
        int quads = length & ~3;
        int s = start;
        int d = 0;
        int endFull = start + quads;
        while (s < endFull) {
            int c0 = base64UrlSextet(value.charAt(s++));
            int c1 = base64UrlSextet(value.charAt(s++));
            int c2 = base64UrlSextet(value.charAt(s++));
            int c3 = base64UrlSextet(value.charAt(s++));
            int bits = (c0 << 18) | (c1 << 12) | (c2 << 6) | c3;
            out[d++] = (byte) (bits >>> 16);
            out[d++] = (byte) (bits >>> 8);
            out[d++] = (byte) bits;
        }
        int rem = length - quads;
        if (rem == 2) {
            int c0 = base64UrlSextet(value.charAt(s++));
            int c1 = base64UrlSextet(value.charAt(s));
            if ((c1 & 15) != 0) throw new CacheEncryptionException(INVALID_ENVELOPE);
            out[d] = (byte) ((c0 << 2) | (c1 >>> 4));
        } else if (rem == 3) {
            int c0 = base64UrlSextet(value.charAt(s++));
            int c1 = base64UrlSextet(value.charAt(s++));
            int c2 = base64UrlSextet(value.charAt(s));
            if ((c2 & 3) != 0) throw new CacheEncryptionException(INVALID_ENVELOPE);
            out[d++] = (byte) ((c0 << 2) | (c1 >>> 4));
            out[d] = (byte) ((c1 << 4) | (c2 >>> 2));
        }
        return outLen;
    }

    static byte[] decodeCanonicalBase64Url(String value, int start, Base64.Decoder decoder) {
        int outLen = decodedBase64UrlLength(value, start);
        byte[] out = new byte[outLen];
        decodeCanonicalBase64UrlInto(value, start, out);
        return out;
    }

    static void canonicalBase64Url(String value, int start) {
        int length = value.length() - start;
        if (length < 38 || length % 4 == 1) throw new CacheEncryptionException(INVALID_ENVELOPE);
        int last = 0;
        for (int i = start; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c >= 'A' && c <= 'Z') last = c - 'A';
            else if (c >= 'a' && c <= 'z') last = c - 'a' + 26;
            else if (c >= '0' && c <= '9') last = c - '0' + 52;
            else if (c == '-') last = 62;
            else if (c == '_') last = 63;
            else throw new CacheEncryptionException(INVALID_ENVELOPE);
        }
        if ((length % 4 == 2 && (last & 15) != 0) || (length % 4 == 3 && (last & 3) != 0)) {
            throw new CacheEncryptionException(INVALID_ENVELOPE);
        }
    }
}
