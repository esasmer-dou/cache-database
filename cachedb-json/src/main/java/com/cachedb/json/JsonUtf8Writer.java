package com.reactor.cachedb.json;

import java.io.IOException;
import java.io.OutputStream;
import java.io.Writer;
import java.util.Objects;

/** One bounded UTF-8 buffer, retaining JDK replacement and split-surrogate/flush semantics. */
final class JsonUtf8Writer extends Writer {
    private static final int BUFFER_SIZE = 8192;
    private static final int MAX_POOLED = Math.max(8, Runtime.getRuntime().availableProcessors() * 2);
    private static final java.util.concurrent.atomic.AtomicReference<BufferNode> POOL =
            new java.util.concurrent.atomic.AtomicReference<>();
    private static final java.util.concurrent.atomic.AtomicInteger POOL_COUNT =
            new java.util.concurrent.atomic.AtomicInteger();

    private static final class BufferNode {
        final byte[] buf = new byte[BUFFER_SIZE];
        BufferNode next;
    }

    private static BufferNode borrowBuffer() {
        while (true) {
            BufferNode head = POOL.get();
            if (head == null) return new BufferNode();
            if (POOL.compareAndSet(head, head.next)) {
                POOL_COUNT.decrementAndGet();
                head.next = null;
                return head;
            }
        }
    }

    private static void releaseBuffer(BufferNode node) {
        if (node == null) return;
        if (POOL_COUNT.incrementAndGet() <= MAX_POOLED) {
            while (true) {
                BufferNode head = POOL.get();
                node.next = head;
                if (POOL.compareAndSet(head, node)) return;
            }
        } else {
            POOL_COUNT.decrementAndGet();
        }
    }

    private final OutputStream target;
    private BufferNode node;
    private byte[] bytes;
    private int count;
    private char highSurrogate;

    JsonUtf8Writer(OutputStream target) {
        this.target = Objects.requireNonNull(target);
        this.node = borrowBuffer();
        this.bytes = node.buf;
    }

    @Override
    public void write(int value) throws IOException {
        emit((char) value);
    }

    @Override
    public void write(String value, int offset, int length) throws IOException {
        Objects.checkFromIndexSize(offset, length, value.length());
        int end = offset + length;
        int i = offset;
        if (highSurrogate == 0) {
            while (i < end) {
                int space = bytes.length - count;
                if (space < 4) {
                    flush();
                    space = bytes.length;
                }
                int limit = Math.min(end, i + space);
                while (i < limit) {
                    char c = value.charAt(i);
                    if (c >= 0x80) {
                        break;
                    }
                    bytes[count++] = (byte) c;
                    i++;
                }
                if (i < end && (count <= bytes.length - 4)) {
                    emit(value.charAt(i++));
                    if (highSurrogate != 0) {
                        break;
                    }
                }
            }
        }
        while (i < end) {
            emit(value.charAt(i++));
        }
    }

    @Override
    public void write(char[] value, int offset, int length) throws IOException {
        Objects.checkFromIndexSize(offset, length, value.length);
        int end = offset + length;
        int i = offset;
        if (highSurrogate == 0) {
            while (i < end) {
                int space = bytes.length - count;
                if (space < 4) {
                    flush();
                    space = bytes.length;
                }
                int limit = Math.min(end, i + space);
                while (i < limit) {
                    char c = value[i];
                    if (c >= 0x80) {
                        break;
                    }
                    bytes[count++] = (byte) c;
                    i++;
                }
                if (i < end && (count <= bytes.length - 4)) {
                    emit(value[i++]);
                    if (highSurrogate != 0) {
                        break;
                    }
                }
            }
        }
        while (i < end) {
            emit(value[i++]);
        }
    }

    private void emit(char c) throws IOException {
        // At most four bytes: a pair, or one replacement byte plus a three-byte BMP value.
        if (count > bytes.length - 4) flush();
        if (highSurrogate == 0 && c < 0x800) {
            if (c >= 0x80) bytes[count++] = (byte) (0xc0 | c >>> 6);
            bytes[count++] = (byte) (c < 0x80 ? c : 0x80 | (c & 0x3f));
        } else {
            emitMultibyte(c);
        }
    }

    private void emitMultibyte(char c) {
        if (highSurrogate != 0) {
            if (Character.isLowSurrogate(c)) {
                int point = Character.toCodePoint(highSurrogate, c);
                bytes[count++] = (byte) (0xf0 | point >>> 18);
                bytes[count++] = (byte) (0x80 | (point >>> 12 & 0x3f));
                bytes[count++] = (byte) (0x80 | (point >>> 6 & 0x3f));
                bytes[count++] = (byte) (0x80 | (point & 0x3f));
                highSurrogate = 0;
                return;
            }
            bytes[count++] = '?';
            highSurrogate = 0;
        }
        if (c < 0x80) {
            bytes[count++] = (byte) c;
        } else if (c < 0x800) {
            bytes[count++] = (byte) (0xc0 | c >>> 6);
            bytes[count++] = (byte) (0x80 | (c & 0x3f));
        } else if (Character.isHighSurrogate(c)) {
            highSurrogate = c;
        } else if (Character.isLowSurrogate(c)) {
            bytes[count++] = '?';
        } else {
            bytes[count++] = (byte) (0xe0 | c >>> 12);
            bytes[count++] = (byte) (0x80 | (c >>> 6 & 0x3f));
            bytes[count++] = (byte) (0x80 | (c & 0x3f));
        }
    }

    @Override
    public void flush() throws IOException {
        if (count != 0) {
            target.write(bytes, 0, count);
            count = 0;
        }
    }

    void releaseOnly() {
        count = 0;
        BufferNode owned = node;
        if (owned != null) {
            node = null;
            releaseBuffer(owned);
        }
    }

    @Override
    public void close() throws IOException {
        // Like the previous encoder's flush-only lifecycle, retain a trailing high surrogate.
        // Never flush/close the borrowed target; the array encoder owns failure/closed state.
        try {
            flush();
        } finally {
            BufferNode owned = node;
            if (owned != null) {
                node = null;
                releaseBuffer(owned);
            }
        }
    }
}
