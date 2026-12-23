package com.reactor.cachedb.json;

import com.google.gson.Strictness;
import com.google.gson.stream.JsonWriter;
import com.reactor.cachedb.core.codec.JsonArrayCodec;

import java.io.*;
import java.util.Collection;
import java.util.Objects;

/** Kept off the decode-only initialization path. One UTF-8 encoder is shared across roots. */
final class JsonArrayEncoding {
    private static final int VT_POOL_SLOTS = 64;
    private static final int VT_POOL_MASK = VT_POOL_SLOTS - 1;
    private static final int VT_POOL_STRIDE_SHIFT = 4;
    private static final int MAX_RETAINED_CAPACITY = 16_384;
    private static final ThreadLocal<EncodeHolder> PLATFORM_SLOTS = ThreadLocal.withInitial(EncodeHolder::new);
    private static final java.util.concurrent.atomic.AtomicReferenceArray<SingleEncodeSlot> VT_SLOT_POOL =
            new java.util.concurrent.atomic.AtomicReferenceArray<>(VT_POOL_SLOTS << VT_POOL_STRIDE_SHIFT);

    private static final class EncodeHolder {
        SingleEncodeSlot slot;
        boolean inUse;
    }

    private static final class SingleEncodeSlot {
        final StringBuilder sb = new StringBuilder(256);
        JsonTokenWriter tokenWriter;
        EncodeHolder owner;
        int vtSlot = -1;
    }

    private static int vtStripe() {
        long tid = Thread.currentThread().threadId();
        return ((int) ((tid ^ (tid >>> 6)) & VT_POOL_MASK)) << VT_POOL_STRIDE_SHIFT;
    }

    private static int vtNextStripe(int slot) {
        return (((slot >>> VT_POOL_STRIDE_SHIFT) + 1) & VT_POOL_MASK) << VT_POOL_STRIDE_SHIFT;
    }

    private static SingleEncodeSlot borrowSlot() {
        if (!Thread.currentThread().isVirtual()) {
            EncodeHolder holder = PLATFORM_SLOTS.get();
            if (!holder.inUse) {
                holder.inUse = true;
                SingleEncodeSlot slot = holder.slot;
                if (slot == null) {
                    slot = new SingleEncodeSlot();
                    slot.owner = holder;
                    holder.slot = slot;
                }
                return slot;
            }
        }
        int stripe = vtStripe();
        SingleEncodeSlot slot = VT_SLOT_POOL.getOpaque(stripe) != null ? VT_SLOT_POOL.getAndSet(stripe, null) : null;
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
        slot = new SingleEncodeSlot();
        slot.vtSlot = stripe;
        return slot;
    }

    private static void releaseSlot(SingleEncodeSlot slot) {
        boolean oversized = slot.sb.capacity() > MAX_RETAINED_CAPACITY;
        EncodeHolder owner = slot.owner;
        if (owner != null) {
            if (oversized) {
                owner.slot = null;
            } else {
                slot.sb.setLength(0);
            }
            owner.inUse = false;
            return;
        }
        int stripe = slot.vtSlot;
        slot.vtSlot = -1;
        if (oversized || stripe < 0) {
            return;
        }
        slot.sb.setLength(0);
        if (!VT_SLOT_POOL.compareAndSet(stripe, null, slot)) {
            VT_SLOT_POOL.compareAndSet(vtNextStripe(stripe), null, slot);
        }
    }

    private JsonArrayEncoding() {}

    static <V> String encodeSingle(StreamingJsonCodec<V> codec, JsonCodecLimits limits, V value)
            throws IOException {
        Objects.requireNonNull(value, "value");
        if (codec instanceof GeneratedJsonWriter<?> direct) {
            // JsonTokenWriter already validates every Unicode surrogate and appends directly to StringBuilder.
            SingleEncodeSlot slot = borrowSlot();
            try {
                slot.sb.setLength(0);
                JsonTokenWriter writer = slot.tokenWriter;
                if (writer == null || !writer.usesLimits(limits)) {
                    writer = new JsonTokenWriter(slot.sb, limits);
                    slot.tokenWriter = writer;
                } else {
                    writer.reset();
                }
                @SuppressWarnings("unchecked")
                GeneratedJsonWriter<V> generated = (GeneratedJsonWriter<V>) direct;
                generated.writeValue(writer, value, limits);
                writer.close();
                return slot.sb.toString();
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
                            // Bypass anonymous Writer wrapper: JsonTokenWriter writes directly to JsonUtf8Writer.
                            writer = new JsonTokenWriter(utf8, limits);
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
