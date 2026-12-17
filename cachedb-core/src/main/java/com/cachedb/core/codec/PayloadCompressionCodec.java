package com.reactor.cachedb.core.codec;

import com.reactor.cachedb.core.exception.CacheCodecException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

/**
 * Version-independent wire framing with pooled native zlib contexts (eliminating JNI malloc/free
 * contention under virtual threads) and raw binary compression without Base64 expansion.
 */
public final class PayloadCompressionCodec {
    public static final int MAX_PAYLOAD_BYTES = 16 * 1024 * 1024;
    public static final byte BINARY_MAGIC_0 = (byte) 0xCB;
    public static final byte BINARY_COMPRESSED_MAGIC_1 = (byte) 0x5A;
    private static final String PREFIX = "~Z:";
    private static final byte[] BASE64_ENCODE_TABLE =
            "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] BASE64_DECODE_LUT = buildBase64DecodeLut();
    private static final int SCRATCH_BLOCK_SIZE = 8192;

    private static byte[] buildBase64DecodeLut() {
        byte[] lut = new byte[128];
        Arrays.fill(lut, (byte) -1);
        for (int i = 0; i < BASE64_ENCODE_TABLE.length; i++) {
            lut[BASE64_ENCODE_TABLE[i]] = (byte) i;
        }
        return lut;
    }
    private static final int MAX_POOLED_CODECS = Math.max(8, Runtime.getRuntime().availableProcessors() * 2);
    private static final AtomicReference<DeflaterSlot> DEFLATER_STACK = new AtomicReference<>();
    private static final AtomicInteger DEFLATER_COUNT = new AtomicInteger();
    private static final AtomicReference<InflaterSlot> INFLATER_STACK = new AtomicReference<>();
    private static final AtomicInteger INFLATER_COUNT = new AtomicInteger();

    private static final class DeflaterSlot {
        final Deflater deflater = new Deflater(Deflater.BEST_SPEED);
        final byte[] scratch = new byte[SCRATCH_BLOCK_SIZE];
        DeflaterSlot next;
    }

    private static final class InflaterSlot {
        final Inflater inflater = new Inflater();
        final byte[] scratch = new byte[SCRATCH_BLOCK_SIZE];
        InflaterSlot next;
    }

    private PayloadCompressionCodec() {}

    private static DeflaterSlot borrowDeflater() {
        while (true) {
            DeflaterSlot head = DEFLATER_STACK.get();
            if (head == null) return new DeflaterSlot();
            if (DEFLATER_STACK.compareAndSet(head, head.next)) {
                DEFLATER_COUNT.decrementAndGet();
                head.next = null;
                return head;
            }
        }
    }

    private static void releaseDeflater(DeflaterSlot slot) {
        slot.deflater.reset();
        if (DEFLATER_COUNT.incrementAndGet() <= MAX_POOLED_CODECS) {
            while (true) {
                DeflaterSlot head = DEFLATER_STACK.get();
                slot.next = head;
                if (DEFLATER_STACK.compareAndSet(head, slot)) return;
            }
        } else {
            DEFLATER_COUNT.decrementAndGet();
            slot.deflater.end();
        }
    }

    private static InflaterSlot borrowInflater() {
        while (true) {
            InflaterSlot head = INFLATER_STACK.get();
            if (head == null) return new InflaterSlot();
            if (INFLATER_STACK.compareAndSet(head, head.next)) {
                INFLATER_COUNT.decrementAndGet();
                head.next = null;
                return head;
            }
        }
    }

    private static void releaseInflater(InflaterSlot slot) {
        slot.inflater.reset();
        if (INFLATER_COUNT.incrementAndGet() <= MAX_POOLED_CODECS) {
            while (true) {
                InflaterSlot head = INFLATER_STACK.get();
                slot.next = head;
                if (INFLATER_STACK.compareAndSet(head, slot)) return;
            }
        } else {
            INFLATER_COUNT.decrementAndGet();
            slot.inflater.end();
        }
    }

    /**
     * Raw binary DEFLATE framing without Base64 expansion:
     * {@code [0xCB, 0x5A, varint(uncompressedBytes), rawDeflateStream]}.
     */
    public static byte[] compressBytesIfBeneficial(byte[] input, int thresholdBytes) {
        if (input == null) throw new CacheCodecException("Null entity payload");
        return compressBytesIfBeneficial(input, 0, input.length, thresholdBytes);
    }

    /** Zero-copy slice variant returning {@code input} unchanged when compression does not shrink. */
    public static byte[] compressBytesIfBeneficial(byte[] input, int offset, int length, int thresholdBytes) {
        if (input == null) throw new CacheCodecException("Null entity payload");
        if (offset < 0 || length < 0 || offset + length > input.length) {
            throw new CacheCodecException("Invalid payload slice");
        }
        if (thresholdBytes < 0 || thresholdBytes > MAX_PAYLOAD_BYTES) {
            throw new IllegalArgumentException("Invalid compression threshold");
        }
        if (length > MAX_PAYLOAD_BYTES) throw new CacheCodecException("Payload exceeds byte budget");
        if (thresholdBytes == 0 || length < thresholdBytes) return input;
        DeflaterSlot slot = borrowDeflater();
        Deflater deflater = slot.deflater;
        try {
            deflater.setInput(input, offset, length);
            deflater.finish();
            int headerMax = 2 + 5;
            byte[] out = length <= SCRATCH_BLOCK_SIZE ? slot.scratch : new byte[length];
            int pos = 2 + writeVarInt(out, 2, length);
            while (!deflater.finished()) {
                if (pos >= length - 1) {
                    return input;
                }
                int n = deflater.deflate(out, pos, length - pos);
                if (n == 0 && !deflater.finished()) {
                    return input;
                }
                pos += n;
            }
            if (pos >= length || pos <= headerMax - 4) {
                return input;
            }
            out[0] = BINARY_MAGIC_0;
            out[1] = BINARY_COMPRESSED_MAGIC_1;
            return Arrays.copyOf(out, pos);
        } finally {
            releaseDeflater(slot);
        }
    }

    public static boolean isBinaryCompressed(byte[] payload) {
        return payload != null && isBinaryCompressed(payload, 0, payload.length);
    }

    public static boolean isBinaryCompressed(byte[] payload, int offset, int length) {
        return payload != null
                && offset >= 0
                && length >= 4
                && offset + length <= payload.length
                && payload[offset] == BINARY_MAGIC_0
                && payload[offset + 1] == BINARY_COMPRESSED_MAGIC_1;
    }

    public static byte[] decompressBytesIfNeeded(byte[] payload, int maxBytes) {
        if (payload == null) throw new CacheCodecException("Null entity payload");
        return decompressBytesIfNeeded(payload, 0, payload.length, maxBytes);
    }

    public static byte[] decompressBytesIfNeeded(byte[] payload, int offset, int length, int maxBytes) {
        if (payload == null) throw new CacheCodecException("Null entity payload");
        if (offset < 0 || length < 0 || offset + length > payload.length) {
            throw new CacheCodecException("Invalid payload slice");
        }
        if (maxBytes < 1 || maxBytes > MAX_PAYLOAD_BYTES) {
            throw new IllegalArgumentException("Invalid decode budget");
        }
        if (!isBinaryCompressed(payload, offset, length)) {
            if (length > maxBytes) throw new CacheCodecException("Payload exceeds byte budget");
            return (offset == 0 && length == payload.length)
                    ? payload
                    : Arrays.copyOfRange(payload, offset, offset + length);
        }
        int end = offset + length;
        int idx = offset + 2;
        int uncompressedLen = 0;
        int shift = 0;
        while (true) {
            if (idx >= end || shift > 28) {
                throw new CacheCodecException("Malformed binary compression header");
            }
            int b = payload[idx++] & 0xFF;
            uncompressedLen |= (b & 0x7F) << shift;
            if ((b & 0x80) == 0) break;
            shift += 7;
        }
        if (uncompressedLen < 0 || uncompressedLen > maxBytes) {
            throw new CacheCodecException("Decompressed payload exceeds byte budget");
        }
        byte[] output = new byte[uncompressedLen];
        InflaterSlot slot = borrowInflater();
        Inflater inflater = slot.inflater;
        try {
            inflater.setInput(payload, idx, end - idx);
            int outOffset = 0;
            while (!inflater.finished() && outOffset < uncompressedLen) {
                int n = inflater.inflate(output, outOffset, uncompressedLen - outOffset);
                if (n == 0 && !inflater.finished()) {
                    throw new CacheCodecException("Truncated or unsupported compression frame");
                }
                outOffset += n;
            }
            if (!inflater.finished() || outOffset != uncompressedLen || inflater.getRemaining() != 0) {
                throw new CacheCodecException("Invalid compressed payload length or trailing data");
            }
            return output;
        } catch (DataFormatException failure) {
            throw new CacheCodecException("Invalid compressed payload", failure);
        } finally {
            releaseInflater(slot);
        }
    }

    private static int writeVarInt(byte[] target, int offset, int value) {
        int v = value;
        int written = 0;
        while ((v & ~0x7F) != 0) {
            target[offset + written++] = (byte) ((v & 0x7F) | 0x80);
            v >>>= 7;
        }
        target[offset + written++] = (byte) v;
        return written;
    }

    public static String compressIfBeneficial(String payload, int thresholdBytes) {
        if (payload == null) throw new CacheCodecException("Null entity payload");
        if (thresholdBytes < 0 || thresholdBytes > MAX_PAYLOAD_BYTES) throw new IllegalArgumentException("Invalid compression threshold");
        if (thresholdBytes == 0) return payload;
        long utf8Bytes = Utf8Length.of(payload);
        if (utf8Bytes > MAX_PAYLOAD_BYTES) throw new CacheCodecException("Payload exceeds byte budget");
        if (utf8Bytes < thresholdBytes) return payload;
        byte[] input = payload.getBytes(StandardCharsets.UTF_8);
        DeflaterSlot slot = borrowDeflater();
        Deflater deflater = slot.deflater;
        try {
            deflater.setInput(input);
            deflater.finish();
            int maxUseful = (int) Math.max(0L, ((long) input.length - 4L) * 3L / 4L);
            if (maxUseful <= 0) return payload;
            byte[] out = maxUseful <= SCRATCH_BLOCK_SIZE ? slot.scratch : new byte[maxUseful];
            int outLen = 0;
            while (!deflater.finished()) {
                if (outLen >= maxUseful) return payload;
                int n = deflater.deflate(out, outLen, maxUseful - outLen);
                if (n == 0 && !deflater.finished()) return payload;
                outLen += n;
                if (3L + 4L * ((outLen + 2L) / 3L) >= input.length) return payload;
            }
            return encodePrefixedBase64(out, outLen);
        } finally {
            releaseDeflater(slot);
        }
    }

    private static String encodePrefixedBase64(byte[] src, int len) {
        int b64Len = ((len + 2) / 3) * 4;
        byte[] dst = new byte[3 + b64Len];
        dst[0] = '~';
        dst[1] = 'Z';
        dst[2] = ':';
        int full = (len / 3) * 3;
        int s = 0;
        int d = 3;
        while (s < full) {
            int bits = ((src[s++] & 0xFF) << 16) | ((src[s++] & 0xFF) << 8) | (src[s++] & 0xFF);
            dst[d++] = BASE64_ENCODE_TABLE[(bits >>> 18) & 0x3F];
            dst[d++] = BASE64_ENCODE_TABLE[(bits >>> 12) & 0x3F];
            dst[d++] = BASE64_ENCODE_TABLE[(bits >>> 6) & 0x3F];
            dst[d++] = BASE64_ENCODE_TABLE[bits & 0x3F];
        }
        int rem = len - full;
        if (rem == 1) {
            int b0 = src[s] & 0xFF;
            dst[d++] = BASE64_ENCODE_TABLE[b0 >>> 2];
            dst[d++] = BASE64_ENCODE_TABLE[(b0 << 4) & 0x3F];
            dst[d++] = '=';
            dst[d] = '=';
        } else if (rem == 2) {
            int b0 = src[s] & 0xFF;
            int b1 = src[s + 1] & 0xFF;
            dst[d++] = BASE64_ENCODE_TABLE[b0 >>> 2];
            dst[d++] = BASE64_ENCODE_TABLE[((b0 << 4) | (b1 >>> 4)) & 0x3F];
            dst[d++] = BASE64_ENCODE_TABLE[(b1 << 2) & 0x3F];
            dst[d] = '=';
        }
        return new String(dst, StandardCharsets.US_ASCII);
    }

    private static byte[] decodePrefixedBase64(String payload, int start) {
        int len = payload.length() - start;
        if (len == 0) return new byte[0];
        if ((len & 3) != 0) throw new IllegalArgumentException("Invalid Base64 length");
        int pad = 0;
        int end = payload.length();
        if (payload.charAt(end - 1) == '=') {
            pad = 1;
            if (payload.charAt(end - 2) == '=') pad = 2;
        }
        int outLen = ((len >>> 2) * 3) - pad;
        byte[] out = new byte[outLen];
        int mainEnd = pad == 0 ? end : end - 4;
        int s = start;
        int d = 0;
        while (s < mainEnd) {
            int c0 = b64Val(payload.charAt(s++));
            int c1 = b64Val(payload.charAt(s++));
            int c2 = b64Val(payload.charAt(s++));
            int c3 = b64Val(payload.charAt(s++));
            int bits = (c0 << 18) | (c1 << 12) | (c2 << 6) | c3;
            out[d++] = (byte) (bits >>> 16);
            out[d++] = (byte) (bits >>> 8);
            out[d++] = (byte) bits;
        }
        if (pad == 1) {
            int c0 = b64Val(payload.charAt(s++));
            int c1 = b64Val(payload.charAt(s++));
            int c2 = b64Val(payload.charAt(s));
            out[d++] = (byte) ((c0 << 2) | (c1 >>> 4));
            out[d] = (byte) ((c1 << 4) | (c2 >>> 2));
        } else if (pad == 2) {
            int c0 = b64Val(payload.charAt(s++));
            int c1 = b64Val(payload.charAt(s));
            out[d] = (byte) ((c0 << 2) | (c1 >>> 4));
        }
        return out;
    }

    private static int b64Val(char c) {
        if (c < 128) {
            int v = BASE64_DECODE_LUT[c];
            if (v >= 0) return v;
        }
        throw new CacheCodecException("Invalid compressed Base64 character");
    }

    public static String decompressIfNeeded(String payload, int maxBytes) {
        if (payload == null) throw new CacheCodecException("Null entity payload");
        if (maxBytes < 1 || maxBytes > MAX_PAYLOAD_BYTES) throw new IllegalArgumentException("Invalid decode budget");
        if (!payload.startsWith(PREFIX)) return payload;
        if (payload.length() > 4L * ((maxBytes + 2L) / 3L) + PREFIX.length())
            throw new CacheCodecException("Compressed frame exceeds input budget");
        InflaterSlot slot = borrowInflater();
        Inflater inflater = slot.inflater;
        try {
            byte[] input = decodePrefixedBase64(payload, PREFIX.length());
            inflater.setInput(input);
            byte[] out = new byte[Math.min(maxBytes, Math.max(256, input.length * 2))];
            int outLen = 0;
            byte[] block = slot.scratch;
            int blockCap = Math.min(block.length, maxBytes);
            while (!inflater.finished()) {
                int n = inflater.inflate(block, 0, blockCap);
                if (n > maxBytes - outLen) throw new CacheCodecException("Decompressed payload exceeds byte budget");
                if (n == 0 && !inflater.finished()) throw new CacheCodecException("Truncated or unsupported compression frame");
                if (outLen + n > out.length) {
                    int next = Math.min(maxBytes, Math.max(outLen + n, out.length << 1));
                    out = Arrays.copyOf(out, next);
                }
                System.arraycopy(block, 0, out, outLen, n);
                outLen += n;
            }
            if (inflater.getRemaining() != 0) throw new CacheCodecException("Trailing compressed data");
            boolean ascii = true;
            for (int i = 0; i < outLen; i++) {
                if (out[i] < 0) {
                    ascii = false;
                    break;
                }
            }
            if (ascii) {
                return new String(out, 0, outLen, StandardCharsets.US_ASCII);
            }
            return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(out, 0, outLen)).toString();
        } catch (DataFormatException | IllegalArgumentException | CharacterCodingException failure) {
            throw new CacheCodecException("Invalid compressed payload", failure);
        } finally {
            releaseInflater(slot);
        }
    }
}
