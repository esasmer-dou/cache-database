package com.reactor.cachedb.core.codec;

import com.reactor.cachedb.core.exception.CacheCodecException;
import java.io.ByteArrayOutputStream;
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
    private static final int MAX_POOLED_CODECS = Math.max(8, Runtime.getRuntime().availableProcessors() * 2);
    private static final ConcurrentLinkedQueue<Deflater> DEFLATER_POOL = new ConcurrentLinkedQueue<>();
    private static final AtomicInteger DEFLATER_COUNT = new AtomicInteger();
    private static final ConcurrentLinkedQueue<Inflater> INFLATER_POOL = new ConcurrentLinkedQueue<>();
    private static final AtomicInteger INFLATER_COUNT = new AtomicInteger();

    private PayloadCompressionCodec() {}

    private static Deflater borrowDeflater() {
        Deflater deflater = DEFLATER_POOL.poll();
        if (deflater != null) {
            DEFLATER_COUNT.decrementAndGet();
            deflater.reset();
            return deflater;
        }
        return new Deflater(Deflater.BEST_SPEED);
    }

    private static void releaseDeflater(Deflater deflater) {
        deflater.reset();
        if (DEFLATER_COUNT.incrementAndGet() <= MAX_POOLED_CODECS) {
            DEFLATER_POOL.offer(deflater);
        } else {
            DEFLATER_COUNT.decrementAndGet();
            deflater.end();
        }
    }

    private static Inflater borrowInflater() {
        Inflater inflater = INFLATER_POOL.poll();
        if (inflater != null) {
            INFLATER_COUNT.decrementAndGet();
            inflater.reset();
            return inflater;
        }
        return new Inflater();
    }

    private static void releaseInflater(Inflater inflater) {
        inflater.reset();
        if (INFLATER_COUNT.incrementAndGet() <= MAX_POOLED_CODECS) {
            INFLATER_POOL.offer(inflater);
        } else {
            INFLATER_COUNT.decrementAndGet();
            inflater.end();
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
        Deflater deflater = borrowDeflater();
        try {
            deflater.setInput(input);
            deflater.finish();
            int headerMax = 2 + 5;
            byte[] out = new byte[input.length];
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
            releaseDeflater(deflater);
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
        Inflater inflater = borrowInflater();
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
            releaseInflater(inflater);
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
        Deflater deflater = borrowDeflater();
        try {
            deflater.setInput(input);
            deflater.finish();
            var output = new ByteArrayOutputStream(Math.min(input.length, 8192));
            byte[] block = new byte[Math.min(8192, input.length)];
            while (!deflater.finished()) {
                int n = deflater.deflate(block);
                if (n == 0) throw new CacheCodecException("Compression made no progress");
                output.write(block, 0, n);
                if (3L + 4L * ((output.size() + 2L) / 3L) >= input.length) return payload;
            }
            return PREFIX + Base64.getEncoder().encodeToString(output.toByteArray());
        } finally {
            releaseDeflater(deflater);
        }
    }

    public static String decompressIfNeeded(String payload, int maxBytes) {
        if (payload == null) throw new CacheCodecException("Null entity payload");
        if (maxBytes < 1 || maxBytes > MAX_PAYLOAD_BYTES) throw new IllegalArgumentException("Invalid decode budget");
        if (!payload.startsWith(PREFIX)) return payload;
        if (payload.length() > 4L * ((maxBytes + 2L) / 3L) + PREFIX.length())
            throw new CacheCodecException("Compressed frame exceeds input budget");
        Inflater inflater = borrowInflater();
        try {
            byte[] encoded = new byte[payload.length() - PREFIX.length()];
            for (int i = 0; i < encoded.length; i++) {
                char c = payload.charAt(PREFIX.length() + i);
                if (c > 0x7F) throw new CacheCodecException("Invalid compressed Base64 character");
                encoded[i] = (byte) c;
            }
            byte[] input = Base64.getDecoder().decode(encoded);
            inflater.setInput(input);
            var output = new ByteArrayOutputStream(Math.min(maxBytes, Math.max(256, input.length * 2)));
            byte[] block = new byte[Math.min(8192, maxBytes)];
            while (!inflater.finished()) {
                int n = inflater.inflate(block);
                if (n > maxBytes - output.size()) throw new CacheCodecException("Decompressed payload exceeds byte budget");
                if (n == 0 && !inflater.finished()) throw new CacheCodecException("Truncated or unsupported compression frame");
                output.write(block, 0, n);
            }
            if (inflater.getRemaining() != 0) throw new CacheCodecException("Trailing compressed data");
            return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(output.toByteArray())).toString();
        } catch (DataFormatException | IllegalArgumentException | CharacterCodingException failure) {
            throw new CacheCodecException("Invalid compressed payload", failure);
        } finally {
            releaseInflater(inflater);
        }
    }
}
