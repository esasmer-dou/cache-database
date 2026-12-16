package com.reactor.cachedb.json;

import com.google.gson.Strictness;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import com.google.gson.stream.JsonWriter;
import com.reactor.cachedb.core.codec.JsonArrayCodec;
import java.io.*;
import java.util.*;

/** Token streaming only: no Gson databinding, reflection, registries or runtime type discovery. */
public abstract class StreamingJsonCodec<V> implements JsonArrayCodec<V>, com.reactor.cachedb.core.codec.CacheValueCodec<V> {
    private final JsonCodecLimits limits;

    protected StreamingJsonCodec() {
        this(JsonCodecLimits.defaults());
    }

    protected StreamingJsonCodec(JsonCodecLimits limits) {
        this.limits = Objects.requireNonNull(limits);
    }

    public abstract V readValue(JsonReader reader, JsonCodecLimits limits) throws IOException;

    public abstract void writeValue(JsonWriter writer, V value, JsonCodecLimits limits)
            throws IOException;

    public final V decodeValue(String json) throws IOException {
        Objects.requireNonNull(json, "json");
        if (json.length() > limits.maxDocumentChars()) throw new IOException("JSON document character budget exceeded");
        if (this instanceof GeneratedJsonReader<?> direct) {
            @SuppressWarnings("unchecked")
            GeneratedJsonReader<V> generated = (GeneratedJsonReader<V>) direct;
            try {
                JsonTokenReader reader = new JsonTokenReader(json, limits);
                V result = generated.readValue(reader, limits);
                if (!reader.isEndDocument()) throw new IOException("Trailing JSON content");
                return result;
            } catch (RuntimeException failure) {
                throw new IOException("Invalid JSON value", failure);
            }
        }
        try (JsonReader reader = new JsonReader(new UnsynchronizedStringReader(json))) {
            reader.setStrictness(Strictness.STRICT);
            reader.setNestingLimit(limits.maxDepth());
            V result = readValue(reader, limits);
            if (reader.peek() != JsonToken.END_DOCUMENT) throw new IOException("Trailing JSON content");
            return result;
        } catch (RuntimeException failure) { throw new IOException("Invalid JSON value", failure); }
    }

    public final String encodeValue(V value) throws IOException {
        return JsonArrayEncoding.encodeSingle(this, limits, Objects.requireNonNull(value));
    }

    @Override
    public final List<V> decodeArray(String json) throws IOException {
        Objects.requireNonNull(json, "json");
        if (json.length() > limits.maxDocumentChars())
            throw new IOException("JSON document character budget exceeded");
        if (json.equals("[]")) return List.of();
        if (this instanceof GeneratedJsonReader<?> direct) {
            @SuppressWarnings("unchecked")
            GeneratedJsonReader<V> generated = (GeneratedJsonReader<V>) direct;
            try {
                JsonTokenReader reader = new JsonTokenReader(json, limits);
                reader.beginArray();
                int est = Math.min(limits.maxArrayElements(), Math.min(4096, Math.max(16, json.length() / 48)));
                List<V> values = new ArrayList<>(est);
                while (reader.hasNextInArray()) {
                    if (values.size() >= limits.maxArrayElements())
                        throw new IOException("JSON array element budget exceeded");
                    values.add(Objects.requireNonNull(generated.readValue(reader, limits), "Null snapshot value"));
                    reader.afterArrayElement();
                }
                reader.endArray();
                if (!reader.isEndDocument()) throw new IOException("Trailing JSON content");
                return Collections.unmodifiableList(values);
            } catch (RuntimeException failure) {
                throw new IOException("Invalid JSON array for " + valueType().getName(), failure);
            }
        }
        try (JsonReader reader = new JsonReader(new UnsynchronizedStringReader(json))) {
            reader.setStrictness(Strictness.STRICT);
            reader.setNestingLimit(limits.maxDepth());
            reader.beginArray();
            int est = Math.min(limits.maxArrayElements(), Math.min(4096, Math.max(16, json.length() / 48)));
            List<V> values = new ArrayList<>(est);
            while (reader.hasNext()) {
                if (values.size() >= limits.maxArrayElements())
                    throw new IOException("JSON array element budget exceeded");
                values.add(
                        Objects.requireNonNull(readValue(reader, limits), "Null snapshot value"));
            }
            reader.endArray();
            if (reader.peek() != JsonToken.END_DOCUMENT)
                throw new IOException("Trailing JSON content");
            return Collections.unmodifiableList(values);
        } catch (RuntimeException failure) {
            throw new IOException("Invalid JSON array for " + valueType().getName(), failure);
        }
    }

    /** Lock-free single-thread Reader over a String (avoids java.io.StringReader synchronized overhead). */
    private static final class UnsynchronizedStringReader extends Reader {
        private final String source;
        private final int length;
        private int next;

        private UnsynchronizedStringReader(String source) {
            this.source = source;
            this.length = source.length();
        }

        @Override
        public int read(char[] cbuf, int off, int len) {
            if (len == 0) return 0;
            if (next >= length) return -1;
            int n = Math.min(length - next, len);
            source.getChars(next, next + n, cbuf, off);
            next += n;
            return n;
        }

        @Override
        public int read() {
            return next >= length ? -1 : source.charAt(next++);
        }

        @Override
        public void close() {}
    }

    @Override
    public final ArrayEncoder<V> openEncoder(OutputStream target, Runnable checkpoint) {
        return JsonArrayEncoding.open(this, limits, target, checkpoint);
    }
}
