package com.reactor.cachedb.json;

import com.google.gson.Strictness;
import com.google.gson.stream.JsonWriter;
import com.reactor.cachedb.core.codec.JsonArrayCodec;

import java.io.*;
import java.util.Collection;
import java.util.Objects;

/** Kept off the decode-only initialization path. One UTF-8 encoder is shared across roots. */
final class JsonArrayEncoding {
    private static final int MAX_POOLED_SLOTS = Math.max(8, Runtime.getRuntime().availableProcessors() * 2);
    private static final int MAX_RETAINED_CAPACITY = 16_384;
    private static final java.util.concurrent.atomic.AtomicReference<SingleEncodeSlot> SLOT_POOL =
            new java.util.concurrent.atomic.AtomicReference<>();
    private static final java.util.concurrent.atomic.AtomicInteger SLOT_COUNT =
            new java.util.concurrent.atomic.AtomicInteger();

    private static final class SingleEncodeSlot {
        final BoundedStringBuilderWriter bounded = new BoundedStringBuilderWriter(0, true);
        JsonTokenWriter tokenWriter;
        SingleEncodeSlot next;
    }

    private static SingleEncodeSlot borrowSlot() {
        while (true) {
            SingleEncodeSlot head = SLOT_POOL.get();
            if (head == null) return new SingleEncodeSlot();
            if (SLOT_POOL.compareAndSet(head, head.next)) {
                SLOT_COUNT.decrementAndGet();
                head.next = null;
                return head;
            }
        }
    }

    private static void releaseSlot(SingleEncodeSlot slot) {
        if (slot.bounded.sb.capacity() > MAX_RETAINED_CAPACITY) {
            return;
        }
        slot.bounded.reset(0);
        if (SLOT_COUNT.incrementAndGet() <= MAX_POOLED_SLOTS) {
            while (true) {
                SingleEncodeSlot head = SLOT_POOL.get();
                slot.next = head;
                if (SLOT_POOL.compareAndSet(head, slot)) return;
            }
        } else {
            SLOT_COUNT.decrementAndGet();
        }
    }

    private JsonArrayEncoding() {}

    static <V> String encodeSingle(StreamingJsonCodec<V> codec, JsonCodecLimits limits, V value)
            throws IOException {
        Objects.requireNonNull(value, "value");
        if (codec instanceof GeneratedJsonWriter<?> direct) {
            // JsonTokenWriter already validates every Unicode surrogate before writing.
            SingleEncodeSlot slot = borrowSlot();
            try {
                slot.bounded.reset(limits.maxDocumentChars());
                JsonTokenWriter writer = slot.tokenWriter;
                if (writer == null || !writer.usesLimits(limits)) {
                    writer = new JsonTokenWriter(slot.bounded, limits);
                    slot.tokenWriter = writer;
                } else {
                    writer.reset();
                }
                @SuppressWarnings("unchecked")
                GeneratedJsonWriter<V> generated = (GeneratedJsonWriter<V>) direct;
                generated.writeValue(writer, value, limits);
                writer.close();
                return slot.bounded.finishString();
            } finally {
                releaseSlot(slot);
            }
        }
        BoundedStringBuilderWriter bounded = new BoundedStringBuilderWriter(limits.maxDocumentChars(), false);
        JsonWriter writer = new DepthLimitedWriter(bounded, limits.maxDepth());
        writer.setStrictness(Strictness.STRICT);
        writer.setSerializeNulls(true);
        codec.writeValue(writer, value, limits);
        writer.flush();
        return bounded.finishString();
    }

    private static final class BoundedStringBuilderWriter extends Writer {
        private final StringBuilder sb = new StringBuilder(256);
        private int maxChars;
        private final boolean prevalidatedSurrogates;
        private char highSurrogate;

        BoundedStringBuilderWriter(int maxChars, boolean prevalidatedSurrogates) {
            this.maxChars = maxChars;
            this.prevalidatedSurrogates = prevalidatedSurrogates;
        }

        void reset(int nextMaxChars) {
            sb.setLength(0);
            maxChars = nextMaxChars;
            highSurrogate = 0;
        }

        private void account(int length) throws IOException {
            if (length > maxChars - sb.length()) {
                throw new IOException("JSON document character budget exceeded");
            }
        }

        @Override
        public void write(String text, int offset, int length) throws IOException {
            Objects.checkFromIndexSize(offset, length, text.length());
            account(length);
            int end = offset + length;
            if (prevalidatedSurrogates) {
                sb.append(text, offset, end);
                return;
            }
            if (highSurrogate == 0) {
                boolean clean = true;
                for (int i = offset; i < end; i++) {
                    if (Character.isSurrogate(text.charAt(i))) {
                        clean = false;
                        break;
                    }
                }
                if (clean) {
                    sb.append(text, offset, end);
                    return;
                }
            }
            for (int i = offset; i < end; i++) {
                appendSanitized(text.charAt(i));
            }
        }

        @Override
        public void write(char[] data, int offset, int length) throws IOException {
            Objects.checkFromIndexSize(offset, length, data.length);
            account(length);
            if (prevalidatedSurrogates) {
                sb.append(data, offset, length);
                return;
            }
            int end = offset + length;
            if (highSurrogate == 0) {
                boolean clean = true;
                for (int i = offset; i < end; i++) {
                    if (Character.isSurrogate(data[i])) {
                        clean = false;
                        break;
                    }
                }
                if (clean) {
                    sb.append(data, offset, length);
                    return;
                }
            }
            for (int i = offset; i < end; i++) {
                appendSanitized(data[i]);
            }
        }

        @Override
        public void write(int ch) throws IOException {
            account(1);
            if (prevalidatedSurrogates) {
                sb.append((char) ch);
                return;
            }
            appendSanitized((char) ch);
        }

        private void appendSanitized(char c) {
            if (highSurrogate != 0) {
                if (Character.isLowSurrogate(c)) {
                    sb.append(highSurrogate).append(c);
                    highSurrogate = 0;
                    return;
                }
                sb.append('?');
                highSurrogate = 0;
            }
            if (Character.isHighSurrogate(c)) {
                highSurrogate = c;
            } else if (Character.isLowSurrogate(c)) {
                sb.append('?');
            } else {
                sb.append(c);
            }
        }

        String finishString() {
            if (highSurrogate != 0) {
                sb.append('?');
                highSurrogate = 0;
            }
            return sb.toString();
        }

        @Override
        public void flush() {}

        @Override
        public void close() {}
    }

    static <V> JsonArrayCodec.ArrayEncoder<V> open(
            StreamingJsonCodec<V> codec,
            JsonCodecLimits limits,
            OutputStream target,
            Runnable checkpoint) {
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(checkpoint, "checkpoint");
        JsonUtf8Writer utf8 = new JsonUtf8Writer(target);
        return new JsonArrayCodec.ArrayEncoder<>() {
            private boolean closed, failed;
            private long chars;
            private int visitedValues;
            private JsonTokenWriter reusableTokenWriter;
            private final Writer bounded =
                    new Writer() {
                        private void account(int length) throws IOException {
                            if (length > limits.maxDocumentChars() - chars)
                                throw new IOException("JSON document character budget exceeded");
                            chars += length;
                        }

                        @Override
                        public void write(char[] data, int offset, int length) throws IOException {
                            account(length);
                            utf8.write(data, offset, length);
                        }

                        @Override
                        public void write(String value, int offset, int length) throws IOException {
                            account(length);
                            utf8.write(value, offset, length);
                        }

                        @Override
                        public void write(int value) throws IOException {
                            account(1);
                            utf8.write(value);
                        }

                        @Override
                        public void flush() throws IOException {
                            utf8.flush();
                        }

                        @Override
                        public void close() throws IOException {
                            flush();
                        }
                    };

            @Override
            public void writeArray(Iterable<? extends V> values) throws IOException {
                if (closed || failed)
                    throw new IllegalStateException("JSON encoder is closed or failed");
                try {
                    Objects.requireNonNull(values, "values");
                    chars = 0;
                    if (values instanceof Collection<?> collection && collection.isEmpty()) {
                        bounded.write("[]");
                        bounded.flush();
                        return;
                    }
                    if (codec instanceof GeneratedJsonWriter<?> direct) {
                        @SuppressWarnings("unchecked")
                        GeneratedJsonWriter<V> generated = (GeneratedJsonWriter<V>) direct;
                        JsonTokenWriter writer = reusableTokenWriter;
                        if (writer == null) {
                            writer = new JsonTokenWriter(bounded, limits);
                            reusableTokenWriter = writer;
                        } else {
                            writer.reset();
                        }
                        writer.beginArray();
                        int count = 0;
                        for (V value : values) {
                            if (count++ >= limits.maxArrayElements())
                                throw new IOException("JSON array element budget exceeded");
                            if ((visitedValues++ & 255) == 0) checkpoint.run();
                            generated.writeValue(
                                    writer,
                                    Objects.requireNonNull(value, "Null snapshot value"),
                                    limits);
                        }
                        writer.endArray();
                        writer.flush();
                        return;
                    }
                    JsonWriter writer = new DepthLimitedWriter(bounded, limits.maxDepth());
                    writer.setStrictness(Strictness.STRICT);
                    writer.setSerializeNulls(true);
                    writer.beginArray();
                    int count = 0;
                    for (V value : values) {
                        if (count++ >= limits.maxArrayElements())
                            throw new IOException("JSON array element budget exceeded");
                        if ((visitedValues++ & 255) == 0) checkpoint.run();
                        codec.writeValue(
                                writer,
                                Objects.requireNonNull(value, "Null snapshot value"),
                                limits);
                    }
                    writer.endArray();
                    writer.flush();
                } catch (IOException | RuntimeException failure) {
                    failed = true;
                    throw failure;
                }
            }

            @Override
            public void close() throws IOException {
                if (!closed) {
                    closed = true;
                    if (!failed) utf8.close();
                    else utf8.releaseOnly();
                }
            }
        };
    }

    private static final class DepthLimitedWriter extends JsonWriter {
        private final int limit;
        private int depth;

        DepthLimitedWriter(Writer target, int limit) {
            super(target);
            this.limit = limit;
        }

        private void enter() throws IOException {
            if (depth >= limit) throw new IOException("JSON nesting budget exceeded");
            depth++;
        }

        @Override
        public JsonWriter beginArray() throws IOException {
            enter();
            return super.beginArray();
        }

        @Override
        public JsonWriter beginObject() throws IOException {
            enter();
            return super.beginObject();
        }

        @Override
        public JsonWriter endArray() throws IOException {
            super.endArray();
            depth--;
            return this;
        }

        @Override
        public JsonWriter endObject() throws IOException {
            super.endObject();
            depth--;
            return this;
        }
    }
}
