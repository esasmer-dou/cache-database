package com.reactor.cachedb.spring.boot.snapshot;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.reactor.cachedb.core.codec.JsonArrayCodec;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.function.Function;

/** Preparation is disk-backed. Only one published batch is materialized as strings. */
final class SnapshotSpool implements AutoCloseable {
    record Entry(String id, long offset, int bytes, String partition, double score, String contentDigest, int storedBytes) {
        Entry(String id, long offset, int bytes, String partition, double score, String contentDigest) {
            this(id, offset, bytes, partition, score, contentDigest, bytes);
        }
        Entry(String id, long offset, int bytes, String partition, double score) {
            this(id, offset, bytes, partition, score, null);
        }
    }

    private static final HexFormat HEX = HexFormat.of();
    private static final int IO_BUFFER_BYTES = 64 * 1024;

    private static final class ExposedByteArrayOutputStream extends ByteArrayOutputStream {
        ExposedByteArrayOutputStream(int size) { super(size); }
        byte[] rawBuffer() { return buf; }
        int length() { return count; }
    }

    private final Path path;
    private final FileChannel channel;
    private final List<Entry> entries = new ArrayList<>();
    private long bytes;
    private byte[] readAheadBuf;
    private long readAheadStart = -1L;
    private int readAheadLen;

    SnapshotSpool(Path directory) throws IOException {
        path = Files.createTempFile(directory, "cachedb-snapshot-", ".spool");
        try {
            channel =
                    FileChannel.open(
                            path,
                            StandardOpenOption.READ,
                            StandardOpenOption.WRITE,
                            StandardOpenOption.DELETE_ON_CLOSE);
        } catch (IOException failure) {
            try {
                Files.deleteIfExists(path);
            } catch (IOException cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    <R, V> void prepare(
            SnapshotPlan<R, V> plan, SnapshotRows rows, ObjectMapper mapper, Runnable check)
            throws IOException {
        prepare(
                plan,
                rows,
                plan.jsonCodec() != null
                        ? plan.jsonCodec()
                        : new JacksonJsonArrayCodec<>(mapper, plan.valueType()),
                check);
    }

    <R, V> void prepare(
            SnapshotPlan<R, V> plan, SnapshotRows rows, JsonArrayCodec<V> codec, Runnable check)
            throws IOException {
        Function<R, Iterable<V>> projection = plan.projection().apply(rows);
        try (RootWriter<R, V> writer = new RootWriter<>(plan, projection, codec, check)) {
            for (R root : rows.get(plan.roots())) writer.write(root);
        }
    }

    <R, V> void prepareStreaming(
            javax.sql.DataSource source,
            SnapshotPlan<R, V> plan,
            SnapshotSettings settings,
            ObjectMapper mapper,
            Runnable check,
            List<String> ids)
            throws IOException {
        prepareStreaming(
                source,
                plan,
                settings,
                plan.jsonCodec() != null
                        ? plan.jsonCodec()
                        : new JacksonJsonArrayCodec<>(mapper, plan.valueType()),
                check,
                ids);
    }

    <R, V> void prepareStreaming(
            javax.sql.DataSource source,
            SnapshotPlan<R, V> plan,
            SnapshotSettings settings,
            JsonArrayCodec<V> codec,
            Runnable check,
            List<String> ids)
            throws IOException {
        try (RootWriter<R, V> writer =
                new RootWriter<>(plan, plan.projection().apply(null), codec, check)) {
            SnapshotJdbcReader.stream(
                    source,
                    plan,
                    settings,
                    check,
                    ids,
                    root -> {
                        try {
                            writer.write(root);
                        } catch (IOException failure) {
                            throw new UncheckedIOException(failure);
                        }
                    });
        }
    }

    private final class RootWriter<R, V> implements AutoCloseable {
        private final SnapshotPlan<R, V> plan;
        private final Function<R, Iterable<V>> projection;
        private final Runnable check;
        private final OutputStream counted;
        private final ExposedByteArrayOutputStream compressBuffer;
        private final BufferedOutputStream compressedFileOut;
        private long compressedFilePos;
        private final JsonArrayCodec.ArrayEncoder<V> encoder;
        private final Set<String> ids = new HashSet<>();
        private int roots;
        private final java.security.MessageDigest digest;

        RootWriter(
                SnapshotPlan<R, V> plan,
                Function<R, Iterable<V>> projection,
                JsonArrayCodec<V> codec,
                Runnable check)
                throws IOException {
            this.plan = plan;
            this.projection = projection;
            this.check = check;
            digest = plan.contentReuse() ? SnapshotPublication.sha256() : null;
            this.compressBuffer = plan.spoolCompressionThresholdBytes() > 0
                    ? new ExposedByteArrayOutputStream(Math.max(4096, plan.spoolCompressionThresholdBytes()))
                    : null;
            this.compressedFileOut = compressBuffer != null
                    ? new BufferedOutputStream(Channels.newOutputStream(channel), IO_BUFFER_BYTES)
                    : null;
            this.compressedFilePos = compressBuffer != null ? channel.position() : 0L;
            OutputStream sink = compressBuffer != null
                    ? compressBuffer
                    : new BufferedOutputStream(Channels.newOutputStream(channel), IO_BUFFER_BYTES);
            counted =
                    new FilterOutputStream(sink) {
                        long checked;

                        private void checkpoint() {
                            if (bytes - checked >= 65536) {
                                check.run();
                                checked = bytes;
                            }
                        }

                        @Override
                        public void write(int value) throws IOException {
                            out.write(value);
                            if (digest != null) digest.update((byte) value);
                            bytes++;
                            checkpoint();
                        }

                        @Override
                        public void write(byte[] data, int offset, int length) throws IOException {
                            out.write(data, offset, length);
                            if (digest != null) digest.update(data, offset, length);
                            bytes += length;
                            checkpoint();
                        }
                    };
            encoder = codec.openEncoder(counted, check);
        }

        void write(R root) throws IOException {
            if ((roots++ & 63) == 0) check.run();
            String id = Objects.requireNonNull(plan.id().apply(root), "Null snapshot root id");
            if (id.isBlank() || id.length() > 512 || id.indexOf('\n') >= 0 || !ids.add(id))
                throw new IllegalStateException("Invalid or duplicate snapshot root identity");
            long start = bytes;
            long fileStart = start;
            if (compressBuffer != null) {
                compressBuffer.reset();
                fileStart = compressedFilePos;
            }
            if (digest != null) {
                digest.reset();
                digest.update(id.getBytes(StandardCharsets.UTF_8));
                digest.update((byte) 0);
            }
            encoder.writeArray(
                    Objects.requireNonNull(projection.apply(root), "Null snapshot projection"));
            long length = bytes - start;
            if (length > Integer.MAX_VALUE - 8L)
                throw new IllegalStateException("Snapshot response exceeds Java String capacity");
            int storedBytes = (int) length;
            if (compressBuffer != null) {
                counted.flush();
                byte[] rawBuf = compressBuffer.rawBuffer();
                int rawLen = compressBuffer.length();
                byte[] payloadToWrite = rawBuf;
                int payloadLen = rawLen;
                if (rawLen >= plan.spoolCompressionThresholdBytes()
                        && rawLen <= com.reactor.cachedb.core.codec.PayloadCompressionCodec.MAX_PAYLOAD_BYTES) {
                    byte[] compressed = com.reactor.cachedb.core.codec.PayloadCompressionCodec
                            .compressBytesIfBeneficial(rawBuf, 0, rawLen, plan.spoolCompressionThresholdBytes());
                    if (compressed != rawBuf) {
                        payloadToWrite = compressed;
                        payloadLen = compressed.length;
                        storedBytes = compressed.length;
                    }
                }
                compressedFileOut.write(payloadToWrite, 0, payloadLen);
                compressedFilePos += payloadLen;
            }
            String partition =
                    plan.indexSpec() == null
                            ? null
                            : SnapshotIndexSpec.partition(
                                    plan.indexSpec().partitionBy().apply(root));
            double score =
                    plan.indexSpec() == null ? 0 : plan.indexSpec().scoreBy().applyAsDouble(root);
            if (!Double.isFinite(score))
                throw new IllegalArgumentException("Snapshot score must be finite");
            entries.add(new Entry(id, fileStart, (int) length, partition, score,
                    digest == null ? null : HEX.formatHex(digest.digest()), storedBytes));
        }

        public void close() throws IOException {
            encoder.close();
            counted.flush();
            if (compressedFileOut != null) {
                compressedFileOut.flush();
            }
            check.run();
        }
    }

    List<Entry> entries() {
        return entries;
    }

    long bytes() {
        return bytes;
    }

    String read(Entry entry, Runnable check) throws IOException {
        int len = entry.storedBytes();
        long offset = entry.offset();
        // Fast sequential read-ahead path for entries <= 64 KiB: avoids per-entry ByteBuffer & syscall.
        if (len <= IO_BUFFER_BYTES) {
            byte[] buf = ensureReadAhead(offset, len, check);
            int rel = (int) (offset - readAheadStart);
            if (len == entry.bytes()) {
                return new String(buf, rel, len, StandardCharsets.UTF_8);
            }
            if (com.reactor.cachedb.core.codec.PayloadCompressionCodec.isBinaryCompressed(buf, rel, len)) {
                byte[] plain = com.reactor.cachedb.core.codec.PayloadCompressionCodec.decompressBytesIfNeeded(
                        buf, rel, len, com.reactor.cachedb.core.codec.PayloadCompressionCodec.MAX_PAYLOAD_BYTES);
                return new String(plain, StandardCharsets.UTF_8);
            }
            return com.reactor.cachedb.core.codec.PayloadCompressionCodec.decompressIfNeeded(
                    new String(buf, rel, len, StandardCharsets.UTF_8),
                    com.reactor.cachedb.core.codec.PayloadCompressionCodec.MAX_PAYLOAD_BYTES);
        }
        byte[] raw = readRawBytes(offset, len, check);
        if (len == entry.bytes()) {
            return new String(raw, StandardCharsets.UTF_8);
        }
        if (com.reactor.cachedb.core.codec.PayloadCompressionCodec.isBinaryCompressed(raw)) {
            byte[] plain = com.reactor.cachedb.core.codec.PayloadCompressionCodec.decompressBytesIfNeeded(
                    raw, com.reactor.cachedb.core.codec.PayloadCompressionCodec.MAX_PAYLOAD_BYTES);
            return new String(plain, StandardCharsets.UTF_8);
        }
        return com.reactor.cachedb.core.codec.PayloadCompressionCodec.decompressIfNeeded(
                new String(raw, StandardCharsets.UTF_8),
                com.reactor.cachedb.core.codec.PayloadCompressionCodec.MAX_PAYLOAD_BYTES);
    }

    private byte[] ensureReadAhead(long offset, int length, Runnable check) throws IOException {
        check.run();
        if (readAheadBuf != null && readAheadStart >= 0L
                && offset >= readAheadStart && offset + length <= readAheadStart + readAheadLen) {
            return readAheadBuf;
        }
        if (readAheadBuf == null) {
            readAheadBuf = new byte[IO_BUFFER_BYTES];
        }
        ByteBuffer dst = ByteBuffer.wrap(readAheadBuf);
        int filled = 0;
        while (filled < length) {
            check.run();
            int n = channel.read(dst, offset + filled);
            if (n <= 0) throw new EOFException("Incomplete snapshot spool");
            filled += n;
        }
        // Opportunistically top off any remaining bytes if file had more without blocking?
        // channel.read already filled up to IO_BUFFER_BYTES in a single OS read syscall!
        readAheadStart = offset;
        readAheadLen = filled;
        return readAheadBuf;
    }

    private byte[] readRawBytes(long offset, int length, Runnable check) throws IOException {
        check.run();
        ByteBuffer buffer = ByteBuffer.allocate(length);
        while (buffer.hasRemaining()) {
            check.run();
            if (channel.read(buffer, offset + buffer.position()) <= 0)
                throw new EOFException("Incomplete snapshot spool");
        }
        return buffer.array();
    }

    @Override
    public void close() throws IOException {
        try {
            channel.close();
        } finally {
            Files.deleteIfExists(path);
        }
    }
}
