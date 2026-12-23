package com.reactor.cachedb.core.causal;

import com.reactor.cachedb.core.model.WriteReceipt;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/** Explicit bounded minimum-version requirements, not authentication or a distributed transaction. */
public final class CacheCausalContext {
    private static final int MAX_ENTRIES = 128, MAX_TOKEN = 4096;
    private static final Map<Key, Long> EMPTY_VALUES = Map.of();
    private static final ThreadLocal<Scope> CURRENT = new ThreadLocal<>();
    private record Key(String namespace, String id) {}
    private CacheCausalContext() {}

    private static Key key(String namespace, Object id) {
        String value = Objects.requireNonNull(id, "id").toString();
        if (namespace == null || namespace.isBlank() || namespace.length() > MAX_TOKEN || value.length() > MAX_TOKEN)
            throw new IllegalArgumentException("Invalid causal identity");
        checkUnicode(namespace); checkUnicode(value);
        return new Key(namespace, value);
    }

    public static Scope withMinVersion(String namespace, Object id, long version) {
        if (version <= 0) throw new IllegalArgumentException("Causal version must be positive");
        Key k = key(namespace, id);
        Scope existing = CURRENT.get();
        if (existing == null || existing.values.isEmpty()) {
            validateSingleEncodedLength(k.namespace, k.id, version);
            if (existing != null && existing.depth >= 64) throw new IllegalStateException("Causal scope nesting exceeds 64");
            Scope scope = new Scope(Map.of(k, version), existing, null, k.namespace, k.id, version);
            CURRENT.set(scope);
            return scope;
        }
        var values = new LinkedHashMap<>(existing.values);
        values.merge(k, version, Math::max);
        return bindValidated(values, true);
    }

    public static Scope withReceipt(String namespace, WriteReceipt<?, ?> receipt) {
        Objects.requireNonNull(receipt, "receipt");
        if (!receipt.redisNamespace().equals(namespace)) throw new IllegalArgumentException("Receipt namespace mismatch");
        return withMinVersion(namespace, receipt.id(), receipt.version());
    }

    public static long requiredVersion(String namespace, Object id) {
        Scope scope = CURRENT.get();
        if (scope == null || scope.values.isEmpty()) return 0;
        if (scope.singleNamespace != null) {
            String value = Objects.requireNonNull(id, "id").toString();
            if (!scope.singleNamespace.equals(namespace) || !scope.singleId.equals(value)) {
                if (namespace == null || namespace.isBlank() || namespace.length() > MAX_TOKEN || value.length() > MAX_TOKEN)
                    throw new IllegalArgumentException("Invalid causal identity");
                checkUnicode(namespace); checkUnicode(value);
                return 0L;
            }
            return scope.singleVersion;
        }
        return scope.values.getOrDefault(key(namespace, id), 0L);
    }

    /** Isolates subscriber requirements instead of merging a pooled worker's ambient token. */
    public static Scope empty() { return bindEmpty(); }

    public static Scope withToken(String token) {
        if (token == null || token.length() > MAX_TOKEN) throw new IllegalArgumentException("Invalid causal token size");
        Scope existing = CURRENT.get();
        if (token.isEmpty() && (existing == null || existing.values.isEmpty())) {
            return bindEmpty();
        }
        var values = currentValues();
        if (!token.isEmpty()) {
            int count = 0;
            int start = 0;
            while (start <= token.length()) {
                int semi = token.indexOf(';', start);
                int end = semi < 0 ? token.length() : semi;
                if (++count > MAX_ENTRIES) throw new IllegalArgumentException("Too many causal entries");
                int p1 = token.indexOf('|', start);
                int p2 = p1 < 0 || p1 >= end ? -1 : token.indexOf('|', p1 + 1);
                if (p1 < 0 || p2 < 0 || p2 >= end || token.indexOf('|', p2 + 1) >= 0 && token.indexOf('|', p2 + 1) < end)
                    throw new IllegalArgumentException("Malformed causal token");
                long version;
                try { version = Long.parseLong(token, p2 + 1, end, 10); }
                catch (NumberFormatException invalid) { throw new IllegalArgumentException("Invalid causal version", invalid); }
                if (version <= 0) throw new IllegalArgumentException("Causal version must be positive");
                values.merge(key(decodeSlice(token, start, p1), decodeSlice(token, p1 + 1, p2)), version, Math::max);
                if (semi < 0) break;
                start = semi + 1;
            }
        }
        return bindValidated(values, true);
    }

    public static boolean hasRequirements() {
        Scope scope = CURRENT.get();
        return scope != null && !scope.values.isEmpty();
    }

    /** Checks only the bounded current scope; does not encode or copy its requirements. */
    public static boolean hasRequirements(String namespace) {
        Objects.requireNonNull(namespace, "namespace");
        Scope scope = CURRENT.get();
        if (scope == null || scope.values.isEmpty()) return false;
        if (scope.singleNamespace != null) {
            return scope.singleNamespace.equals(namespace);
        }
        for (Key identity : scope.values.keySet())
            if (identity.namespace.equals(namespace)) return true;
        return false;
    }

    public static String encodeToken() {
        Scope scope = CURRENT.get();
        if (scope == null || scope.values.isEmpty()) return "";
        String cached = scope.encodedToken;
        if (cached != null) return cached;
        String encoded = encode(scope.values);
        scope.encodedToken = encoded;
        return encoded;
    }

    private static LinkedHashMap<Key, Long> currentValues() {
        Scope scope = CURRENT.get();
        return scope == null || scope.values.isEmpty() ? new LinkedHashMap<>() : new LinkedHashMap<>(scope.values);
    }

    private static Scope bindEmpty() {
        Scope previous = CURRENT.get();
        if (previous != null && previous.depth >= 64) throw new IllegalStateException("Causal scope nesting exceeds 64");
        Scope scope = new Scope(EMPTY_VALUES, previous, "");
        CURRENT.set(scope);
        return scope;
    }

    private static Scope bindValidated(LinkedHashMap<Key, Long> ownedValues, boolean validateTokenLength) {
        if (ownedValues.isEmpty()) return bindEmpty();
        if (ownedValues.size() > MAX_ENTRIES) throw new IllegalArgumentException("Too many causal entries");
        if (validateTokenLength) {
            validateEncodedLength(ownedValues);
        }
        Scope previous = CURRENT.get();
        if (previous != null && previous.depth >= 64) throw new IllegalStateException("Causal scope nesting exceeds 64");
        if (ownedValues.size() == 1) {
            var only = ownedValues.entrySet().iterator().next();
            Key k = only.getKey();
            long v = only.getValue();
            Scope scope = new Scope(Map.of(k, v), previous, null, k.namespace, k.id, v);
            CURRENT.set(scope);
            return scope;
        }
        Scope scope = new Scope(Collections.unmodifiableMap(ownedValues), previous, null);
        CURRENT.set(scope);
        return scope;
    }

    /** Immutable snapshot of the current causal requirements for flat async context capture. */
    public static final class Snapshot {
        public static final Snapshot EMPTY = new Snapshot(EMPTY_VALUES, "");
        private final Map<Key, Long> values;
        private final String encodedToken;

        private Snapshot(Map<Key, Long> values, String encodedToken) {
            this.values = values;
            this.encodedToken = encodedToken;
        }

        public boolean isEmpty() {
            return values.isEmpty();
        }
    }

    public static Snapshot captureSnapshot() {
        Scope scope = CURRENT.get();
        if (scope == null || scope.values.isEmpty()) return Snapshot.EMPTY;
        return new Snapshot(scope.values, scope.encodedToken);
    }

    /** Restores a captured snapshot, returning {@code null} when both captured and ambient scopes are empty. */
    public static Scope restoreSnapshot(Snapshot snapshot) {
        if (snapshot == null || snapshot.values.isEmpty()) {
            return CURRENT.get() == null ? null : bindEmpty();
        }
        Scope previous = CURRENT.get();
        if (previous != null && previous.depth >= 64) throw new IllegalStateException("Causal scope nesting exceeds 64");
        Scope scope = new Scope(snapshot.values, previous, snapshot.encodedToken);
        CURRENT.set(scope);
        return scope;
    }

    private static Map<Key, Long> captureValues() {
        Scope scope = CURRENT.get();
        if (scope == null || scope.values.isEmpty()) return EMPTY_VALUES;
        return scope.values;
    }

    /** Captures bounded immutable requirements; an empty capture masks the worker's scope too. */
    public static Runnable wrap(Runnable task) {
        Objects.requireNonNull(task, "task");
        Map<Key, Long> captured = captureValues();
        if (captured.isEmpty()) {
            return () -> {
                if (CURRENT.get() == null) {
                    try { task.run(); }
                    finally { if (CURRENT.get() != null) CURRENT.remove(); }
                    return;
                }
                Scope scope = bindEmpty();
                try { task.run(); } finally { restore(scope); }
            };
        }
        return () -> {
            Scope previous = CURRENT.get();
            if (previous != null && previous.depth >= 64) throw new IllegalStateException("Causal scope nesting exceeds 64");
            Scope scope = new Scope(captured, previous, null);
            CURRENT.set(scope);
            try { task.run(); } finally { restore(scope); }
        };
    }

    public static <V> java.util.concurrent.Callable<V> wrap(java.util.concurrent.Callable<V> task) {
        Objects.requireNonNull(task, "task");
        Map<Key, Long> captured = captureValues();
        if (captured.isEmpty()) {
            return () -> {
                if (CURRENT.get() == null) {
                    return task.call();
                }
                Scope scope = bindEmpty();
                try { return task.call(); } finally { restore(scope); }
            };
        }
        return () -> {
            Scope previous = CURRENT.get();
            if (previous != null && previous.depth >= 64) throw new IllegalStateException("Causal scope nesting exceeds 64");
            Scope scope = new Scope(captured, previous, null);
            CURRENT.set(scope);
            try { return task.call(); } finally { restore(scope); }
        };
    }

    public static <V> java.util.function.Supplier<V> wrap(java.util.function.Supplier<V> task) {
        Objects.requireNonNull(task, "task");
        Map<Key, Long> captured = captureValues();
        if (captured.isEmpty()) {
            return () -> {
                if (CURRENT.get() == null) {
                    return task.get();
                }
                Scope scope = bindEmpty();
                try { return task.get(); } finally { restore(scope); }
            };
        }
        return () -> {
            Scope previous = CURRENT.get();
            if (previous != null && previous.depth >= 64) throw new IllegalStateException("Causal scope nesting exceeds 64");
            Scope scope = new Scope(captured, previous, null);
            CURRENT.set(scope);
            try { return task.get(); } finally { restore(scope); }
        };
    }

    private static void restore(Scope scope) {
        scope.closed = true;
        if (scope.previous == null) CURRENT.remove(); else CURRENT.set(scope.previous);
    }

    /** Restores a captured async scope unconditionally, scrubbing any leaked inner scopes. */
    public static void restoreForce(Scope scope) {
        if (scope != null) {
            restore(scope);
        } else if (CURRENT.get() != null) {
            CURRENT.remove();
        }
    }

    private static void validateSingleEncodedLength(String namespace, String id, long version) {
        int len = urlEncodedLength(namespace) + 1 + urlEncodedLength(id) + 1 + positiveLongDigits(version);
        if (len > MAX_TOKEN) throw new IllegalArgumentException("Causal token exceeds 4096 characters");
    }

    private static void validateEncodedLength(Map<Key, Long> values) {
        int total = 0;
        boolean first = true;
        for (Map.Entry<Key, Long> entry : values.entrySet()) {
            if (!first) total++;
            first = false;
            Key k = entry.getKey();
            total += urlEncodedLength(k.namespace) + 1 + urlEncodedLength(k.id) + 1
                    + positiveLongDigits(entry.getValue());
            if (total > MAX_TOKEN) throw new IllegalArgumentException("Causal token exceeds 4096 characters");
        }
    }

    private static int positiveLongDigits(long v) {
        int d = 1;
        while (v >= 10L) { v /= 10L; d++; }
        return d;
    }

    private static boolean isUrlSafe(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                || c == '-' || c == '_' || c == '.' || c == '*';
    }

    private static int urlEncodedLength(String value) {
        int len = 0;
        for (int i = 0, n = value.length(); i < n; i++) {
            char c = value.charAt(i);
            if (isUrlSafe(c) || c == ' ') {
                len += 1;
            } else if (c < 0x80) {
                len += 3;
            } else if (c < 0x800) {
                len += 6;
            } else if (Character.isHighSurrogate(c) && i + 1 < n && Character.isLowSurrogate(value.charAt(i + 1))) {
                len += 12;
                i++;
            } else {
                len += 9;
            }
        }
        return len;
    }

    private static String encode(Map<Key, Long> values) {
        if (values.isEmpty()) return "";
        if (values.size() == 1) {
            var only = values.entrySet().iterator().next();
            StringBuilder sb = new StringBuilder(48);
            appendUrlEncoded(sb, only.getKey().namespace);
            sb.append('|');
            appendUrlEncoded(sb, only.getKey().id);
            sb.append('|').append(only.getValue().longValue());
            if (sb.length() > MAX_TOKEN) throw new IllegalArgumentException("Causal token exceeds 4096 characters");
            return sb.toString();
        }
        @SuppressWarnings("unchecked")
        Map.Entry<Key, Long>[] entries = values.entrySet().toArray(new Map.Entry[0]);
        java.util.Arrays.sort(entries, (a, b) -> {
            int c = a.getKey().namespace.compareTo(b.getKey().namespace);
            return c != 0 ? c : a.getKey().id.compareTo(b.getKey().id);
        });
        StringBuilder token = new StringBuilder(entries.length * 32);
        for (int i = 0; i < entries.length; i++) {
            if (i > 0) token.append(';');
            var entry = entries[i];
            appendUrlEncoded(token, entry.getKey().namespace);
            token.append('|');
            appendUrlEncoded(token, entry.getKey().id);
            token.append('|').append(entry.getValue().longValue());
            if (token.length() > MAX_TOKEN) throw new IllegalArgumentException("Causal token exceeds 4096 characters");
        }
        return token.toString();
    }

    private static final char[] HEX_UPPER = "0123456789ABCDEF".toCharArray();

    private static void appendUrlEncoded(StringBuilder sb, String value) {
        for (int i = 0, n = value.length(); i < n; i++) {
            char c = value.charAt(i);
            if (isUrlSafe(c)) {
                sb.append(c);
            } else if (c == ' ') {
                sb.append('+');
            } else if (c < 0x80) {
                appendPct(sb, c);
            } else if (c < 0x800) {
                appendPct(sb, 0xC0 | (c >> 6));
                appendPct(sb, 0x80 | (c & 0x3F));
            } else if (Character.isHighSurrogate(c) && i + 1 < n && Character.isLowSurrogate(value.charAt(i + 1))) {
                int cp = Character.toCodePoint(c, value.charAt(++i));
                appendPct(sb, 0xF0 | (cp >> 18));
                appendPct(sb, 0x80 | ((cp >> 12) & 0x3F));
                appendPct(sb, 0x80 | ((cp >> 6) & 0x3F));
                appendPct(sb, 0x80 | (cp & 0x3F));
            } else {
                appendPct(sb, 0xE0 | (c >> 12));
                appendPct(sb, 0x80 | ((c >> 6) & 0x3F));
                appendPct(sb, 0x80 | (c & 0x3F));
            }
        }
    }

    private static void appendPct(StringBuilder sb, int b) {
        sb.append('%').append(HEX_UPPER[(b >>> 4) & 0xF]).append(HEX_UPPER[b & 0xF]);
    }

    private static void checkUnicode(String value) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (Character.isHighSurrogate(c)) {
                if (++i == value.length() || !Character.isLowSurrogate(value.charAt(i))) throw new IllegalArgumentException("Invalid causal Unicode");
            } else if (Character.isLowSurrogate(c)) throw new IllegalArgumentException("Invalid causal Unicode");
        }
    }

    private static String decodeSlice(String value, int start, int end) {
        int len = end - start;
        boolean special = false;
        for (int i = start; i < end; i++) {
            char c = value.charAt(i);
            if (c > 127) throw new IllegalArgumentException("Causal identities must be URL encoded");
            if (c == '%' || c == '+') {
                special = true;
            }
        }
        if (!special) {
            return value.substring(start, end);
        }
        byte[] buf = new byte[len];
        int pos = 0;
        boolean nonAscii = false;
        for (int i = start; i < end; i++) {
            char c = value.charAt(i);
            if (c == '%') {
                if (i + 2 >= end) throw new IllegalArgumentException("Malformed causal encoding");
                int high = Character.digit(value.charAt(++i), 16), low = Character.digit(value.charAt(++i), 16);
                if (high < 0 || low < 0) throw new IllegalArgumentException("Malformed causal encoding");
                int b = (high << 4) | low;
                if (b >= 0x80) nonAscii = true;
                buf[pos++] = (byte) b;
            } else {
                buf[pos++] = (byte) (c == '+' ? ' ' : c);
            }
        }
        if (!nonAscii) {
            return new String(buf, 0, pos, StandardCharsets.US_ASCII);
        }
        try { return StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(buf, 0, pos)).toString(); }
        catch (java.nio.charset.CharacterCodingException invalid) { throw new IllegalArgumentException("Invalid causal UTF-8", invalid); }
    }

    public static final class Scope implements AutoCloseable {
        private final Map<Key, Long> values;
        private final Scope previous;
        private final Thread owner = Thread.currentThread();
        private final int depth;
        private final String singleNamespace;
        private final String singleId;
        private final long singleVersion;
        private volatile String encodedToken;
        private boolean closed;
        private Scope(Map<Key, Long> values, Scope previous, String encodedToken) {
            this(values, previous, encodedToken, null, null, 0L);
        }
        private Scope(
                Map<Key, Long> values,
                Scope previous,
                String encodedToken,
                String singleNamespace,
                String singleId,
                long singleVersion) {
            this.values = values;
            this.previous = previous;
            this.depth = previous == null ? 1 : previous.depth + 1;
            this.encodedToken = encodedToken;
            this.singleNamespace = singleNamespace;
            this.singleId = singleId;
            this.singleVersion = singleVersion;
        }
        @Override public void close() {
            if (Thread.currentThread() != owner) throw new IllegalStateException("Causal scope belongs to another thread");
            if (closed) return;
            if (CURRENT.get() != this) throw new IllegalStateException("Causal scopes must close in reverse order");
            closed = true;
            if (previous == null) CURRENT.remove(); else CURRENT.set(previous);
        }
    }
}
