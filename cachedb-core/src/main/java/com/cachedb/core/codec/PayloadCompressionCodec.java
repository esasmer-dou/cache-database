package com.reactor.cachedb.core.codec;

import com.reactor.cachedb.core.exception.CacheCodecException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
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
    private static final Base64.Encoder BASE64_ENCODER = Base64.getEncoder();
    private static final Base64.Decoder BASE64_DECODER = Base64.getDecoder();
    private static final int SCRATCH_BLOCK_SIZE = 8192;
    private static final int MAX_POOLED_CODECS = Math.max(8, Runtime.getRuntime().availableProcessors() * 2);
    private static final ConcurrentLinkedQueue<DeflaterSlot> DEFLATER_POOL = new ConcurrentLinkedQueue<>();
    private static final AtomicInteger DEFLATER_COUNT = new AtomicInteger();
    private static final ConcurrentLinkedQueue<InflaterSlot> INFLATER_POOL = new ConcurrentLinkedQueue<>();
    private static final AtomicInteger INFLATER_COUNT = new AtomicInteger();

    private static final class DeflaterSlot {
        final Deflater deflater = new Deflater(Deflater.BEST_SPEED);
        final byte[] scratch = new byte[SCRATCH_BLOCK_SIZE];
    }

    private static final class InflaterSlot {
        final Inflater inflater = new Inflater();
        final byte[] scratch = new byte[SCRATCH_BLOCK_SIZE];
    }

    private PayloadCompressionCodec() {}

    private static DeflaterSlot borrowDeflater() {
        DeflaterSlot slot = DEFLATER_POOL.poll();
        if (slot != null) {
            DEFLATER_COUNT.decrementAndGet();
            return slot;
        }
        return new DeflaterSlot();
    }

    private static void releaseDeflater(DeflaterSlot slot) {
        slot.deflater.reset();
        if (DEFLATER_COUNT.incrementAndGet() <= MAX_POOLED_CODECS) {
            DEFLATER_POOL.offer(slot);
        } else {
            DEFLATER_COUNT.decrementAndGet();
            slot.deflater.end();
        }
    }

    private static InflaterSlot borrowInflater() {
        InflaterSlot slot = INFLATER_POOL.poll();
        if (slot != null) {
            INFLATER_COUNT.decrementAndGet();
            return slot;
        }
        return new InflaterSlot();
    }

    private static void releaseInflater(InflaterSlot slot) {
        slot.inflater.reset();
        if (INFLATER_COUNT.incrementAndGet() <= MAX_POOLED_CODECS) {
            INFLATER_POOL.offer(slot);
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
        if (thresholdBytes < 0 || thresholdBytes > MAX_PAYLOAD_BYTES) {
            throw new IllegalArgumentException("Invalid compression threshold");
        }
        if (input.length > MAX_PAYLOAD_BYTES) throw new CacheCodecException("Payload exceeds byte budget");
        if (thresholdBytes == 0 || input.length < thresholdBytes) return input;
        DeflaterSlot slot = borrowDeflater();
        Deflater deflater = slot.deflater;
        try {
            deflater.setInput(input);
            deflater.finish();
            int headerMax = 2 + 5;
            byte[] out = input.length <= SCRATCH_BLOCK_SIZE ? slot.scratch : new byte[input.length];
            int pos = 2 + writeVarInt(out, 2, input.length);
            while (!deflater.finished()) {
                if (pos >= input.length - 1) {
                    return input;
                }
                int n = deflater.deflate(out, pos, input.length - pos);
                if (n == 0 && !deflater.finished()) {
                    return input;
                }
                pos += n;
            }
            if (pos >= input.length || pos <= headerMax - 4) {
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
        return payload != null
                && payload.length >= 4
                && payload[0] == BINARY_MAGIC_0
                && payload[1] == BINARY_COMPRESSED_MAGIC_1;
    }

    public static byte[] decompressBytesIfNeeded(byte[] payload, int maxBytes) {
        if (payload == null) throw new CacheCodecException("Null entity payload");
        if (maxBytes < 1 || maxBytes > MAX_PAYLOAD_BYTES) {
            throw new IllegalArgumentException("Invalid decode budget");
        }
        if (!isBinaryCompressed(payload)) {
            if (payload.length > maxBytes) throw new CacheCodecException("Payload exceeds byte budget");
            return payload;
        }
        int idx = 2;
        int uncompressedLen = 0;
        int shift = 0;
        while (true) {
            if (idx >= payload.length || shift > 28) {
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
            inflater.setInput(payload, idx, payload.length - idx);
            int offset = 0;
            while (!inflater.finished() && offset < uncompressedLen) {
                int n = inflater.inflate(output, offset, uncompressedLen - offset);
                if (n == 0 && !inflater.finished()) {
                    throw new CacheCodecException("Truncated or unsupported compression frame");
                }
                offset += n;
            }
            if (!inflater.finished() || offset != uncompressedLen || inflater.getRemaining() != 0) {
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
            return PREFIX + BASE64_ENCODER.encodeToString(Arrays.copyOf(out, outLen));
        } finally {
            releaseDeflater(slot);
        }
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
            byte[] encoded = new byte[payload.length() - PREFIX.length()];
            for (int i = 0; i < encoded.length; i++) {
                char c = payload.charAt(PREFIX.length() + i);
                if (c > 0x7F) throw new CacheCodecException("Invalid compressed Base64 character");
                encoded[i] = (byte) c;
            }
            byte[] input = BASE64_DECODER.decode(encoded);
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
