package com.reactor.cachedb.json;

import java.io.IOException;
import java.io.Writer;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.Objects;

/**
 * Strict token output for generated DTOs. No raw JSON injection, formatter, reflection or registry.
 */
public final class JsonTokenWriter implements AutoCloseable {
    private static final int DOCUMENT = 0,
            DONE = 1,
            ARRAY_EMPTY = 2,
            ARRAY = 3,
            OBJECT_EMPTY = 4,
            OBJECT = 5,
            NAME = 6,
            NAME_COLON = 7;
    private static final String HEX = "0123456789abcdef";
    private final Writer target;
    private final StringBuilder directSink;
    private final int directMaxChars;
    private final JsonCodecLimits limits;
    private int[] scopes;
    private final char[] numBuf = new char[20];
    private int size = 1;
    private boolean closed;

    JsonTokenWriter(Writer target, JsonCodecLimits limits) {
        this.target = Objects.requireNonNull(target, "target");
        this.directSink = null;
        this.directMaxChars = 0;
        this.limits = Objects.requireNonNull(limits, "limits");
        scopes = new int[Math.min(16, limits.maxDepth() + 1)];
    }

    JsonTokenWriter(StringBuilder directSink, JsonCodecLimits limits) {
        this.target = null;
        this.directSink = Objects.requireNonNull(directSink, "directSink");
        this.limits = Objects.requireNonNull(limits, "limits");
        this.directMaxChars = limits.maxDocumentChars();
        scopes = new int[Math.min(16, limits.maxDepth() + 1)];
    }

    boolean usesLimits(JsonCodecLimits expected) {
        return limits.equals(expected);
    }

    /** Resets writer state for reuse across roots sharing the same output stream. */
    void reset() {
        size = 1;
        scopes[0] = DOCUMENT;
        closed = false;
    }

    private void emitChar(char c) throws IOException {
        if (directSink != null) {
            if (1 > directMaxChars - directSink.length()) {
                throw new IOException("JSON document character budget exceeded");
            }
            directSink.append(c);
        } else {
            target.write(c);
        }
    }

    private void emitString(String s) throws IOException {
        if (directSink != null) {
            if (s.length() > directMaxChars - directSink.length()) {
                throw new IOException("JSON document character budget exceeded");
            }
            directSink.append(s);
        } else {
            target.write(s);
        }
    }

    private void emitSubstring(String s, int offset, int length) throws IOException {
        if (directSink != null) {
            if (length > directMaxChars - directSink.length()) {
                throw new IOException("JSON document character budget exceeded");
            }
            directSink.append(s, offset, offset + length);
        } else {
            target.write(s, offset, length);
        }
    }

    private void emitChars(char[] data, int offset, int length) throws IOException {
        if (directSink != null) {
            if (length > directMaxChars - directSink.length()) {
                throw new IOException("JSON document character budget exceeded");
            }
            directSink.append(data, offset, length);
        } else {
            target.write(data, offset, length);
        }
    }

    private int top() {
        if (closed) throw new IllegalStateException("JSON writer is closed");
        return scopes[size - 1];
    }

    private void beforeValue() throws IOException {
        switch (top()) {
            case DOCUMENT -> scopes[size - 1] = DONE;
            case ARRAY_EMPTY -> scopes[size - 1] = ARRAY;
            case ARRAY -> emitChar(',');
            case NAME -> {
                emitChar(':');
                scopes[size - 1] = OBJECT;
            }
            case NAME_COLON -> scopes[size - 1] = OBJECT;
            default -> throw new IOException("JSON value is not allowed in this scope");
        }
    }

    private void begin(int scope, char token) throws IOException {
        if (size > limits.maxDepth()) throw new IOException("JSON nesting budget exceeded");
        beforeValue();
        if (size == scopes.length) {
            scopes = java.util.Arrays.copyOf(scopes, Math.min(limits.maxDepth() + 1, scopes.length * 2));
        }
        scopes[size++] = scope;
        emitChar(token);
    }

    public void beginArray() throws IOException {
        begin(ARRAY_EMPTY, '[');
    }

    public void beginObject() throws IOException {
        begin(OBJECT_EMPTY, '{');
    }

    public void endArray() throws IOException {
        int scope = top();
        if (scope != ARRAY_EMPTY && scope != ARRAY)
            throw new IOException("JSON array scope mismatch");
        size--;
        emitChar(']');
    }

    public void endObject() throws IOException {
        int scope = top();
        if (scope != OBJECT_EMPTY && scope != OBJECT)
            throw new IOException("JSON object scope mismatch");
        size--;
        emitChar('}');
    }

    public void name(String name) throws IOException {
        Objects.requireNonNull(name, "name");
        int scope = top();
        if (scope != OBJECT_EMPTY && scope != OBJECT)
            throw new IOException("JSON field name is not allowed in this scope");
        if (name.length() > limits.maxDocumentChars())
            throw new IOException("JSON string budget exceeded");
        int firstSpecial = scanAndValidateString(name);
        if (scope == OBJECT) emitChar(',');
        writeScannedString(name, firstSpecial);
        scopes[size - 1] = NAME;
    }

    /** Fast path for compile-time ASCII record component names that need no escaping or surrogate scan. */
    public void trustedAsciiName(String rawName, String prequoted) throws IOException {
        int scope = top();
        if (scope != OBJECT_EMPTY && scope != OBJECT)
            throw new IOException("JSON field name is not allowed in this scope");
        if (rawName.length() > limits.maxDocumentChars())
            throw new IOException("JSON string budget exceeded");
        if (scope == OBJECT) emitChar(',');
        emitString(prequoted);
        scopes[size - 1] = NAME;
    }

    /**
     * Fused fast path for compile-time ASCII record fields emitting {@code "name":} or
     * {@code ,"name":} in a single write call.
     */
    public void trustedAsciiField(int rawNameLen, String firstFieldWithColon, String nextFieldWithColon)
            throws IOException {
        int scope = top();
        if (scope != OBJECT_EMPTY && scope != OBJECT)
            throw new IOException("JSON field name is not allowed in this scope");
        if (rawNameLen > limits.maxDocumentChars())
            throw new IOException("JSON string budget exceeded");
        emitString(scope == OBJECT ? nextFieldWithColon : firstFieldWithColon);
        scopes[size - 1] = NAME_COLON;
    }

    /** Fast path for pre-validated plain ASCII strings (UUID, ISO-8601 temporals, ASCII enum names). */
    public void trustedAsciiString(String value) throws IOException {
        if (value == null) {
            nullValue();
            return;
        }
        if (value.length() > limits.maxDocumentChars())
            throw new IOException("JSON string budget exceeded");
        beforeValue();
        emitChar('"');
        emitString(value);
        emitChar('"');
    }

    /** Fast path for compile-time pre-quoted plain ASCII literals (e.g. {@code "\"ACTIVE\""}). */
    public void trustedPreQuotedString(String prequoted) throws IOException {
        if (prequoted == null) {
            nullValue();
            return;
        }
        if (prequoted.length() - 2 > limits.maxDocumentChars())
            throw new IOException("JSON string budget exceeded");
        beforeValue();
        emitString(prequoted);
    }

    /** Fast path for already-validated canonical JSON number tokens (Double/Float/BigDecimal/BigInteger). */
    public void trustedNumber(String token) throws IOException {
        if (token.length() > limits.maxNumberDigits())
            throw new IOException("JSON number budget exceeded");
        beforeValue();
        emitString(token);
    }

    public void nullValue() throws IOException {
        beforeValue();
        emitString("null");
    }

    public void value(boolean value) throws IOException {
        beforeValue();
        emitString(value ? "true" : "false");
    }

    public void value(Boolean value) throws IOException {
        if (value == null) nullValue();
        else value(value.booleanValue());
    }

    public void value(String value) throws IOException {
        if (value == null) {
            nullValue();
            return;
        }
        if (value.length() > limits.maxDocumentChars())
            throw new IOException("JSON string budget exceeded");
        int firstSpecial = scanAndValidateString(value);
        beforeValue();
        writeScannedString(value, firstSpecial);
    }

    public void value(Number value) throws IOException {
        value(value, limits);
    }

    void value(Number value, JsonCodecLimits numberLimits) throws IOException {
        if (value == null) {
            nullValue();
            return;
        }
        if (value instanceof Integer || value instanceof Long || value instanceof Short || value instanceof Byte) {
            value(value.longValue());
            return;
        }
        if (value instanceof BigDecimal || value instanceof BigInteger
                || value instanceof Double || value instanceof Float) {
            trustedNumber(JsonValues.numberToken(value, numberLimits));
            return;
        }
        number(JsonValues.numberToken(value, numberLimits));
    }

    public void value(long value) throws IOException {
        if (value == Long.MIN_VALUE) {
            if (20 > limits.maxNumberDigits()) throw new IOException("JSON number budget exceeded");
            beforeValue();
            emitString("-9223372036854775808");
            return;
        }
        int p = 20;
        boolean neg = value < 0;
        long v = neg ? -value : value;
        do {
            numBuf[--p] = (char) ('0' + (v % 10));
            v /= 10;
        } while (v != 0);
        if (neg) numBuf[--p] = '-';
        int len = 20 - p;
        if (len > limits.maxNumberDigits()) throw new IOException("JSON number budget exceeded");
        beforeValue();
        emitChars(numBuf, p, len);
    }

    public void value(double value) throws IOException {
        if (!Double.isFinite(value)) throw new IOException("Invalid JSON number");
        String token = Double.toString(value);
        if (limits.maxNumberDigits() < 325) {
            number(token);
        } else {
            beforeValue();
            emitString(token);
        }
    }

    public void value(float value) throws IOException {
        if (!Float.isFinite(value)) throw new IOException("Invalid JSON number");
        String token = Float.toString(value);
        if (limits.maxNumberDigits() < 46) {
            number(token);
        } else {
            beforeValue();
            emitString(token);
        }
    }

    private void number(String token) throws IOException {
        if (token.length() > limits.maxNumberDigits())
            throw new IOException("JSON number budget exceeded");
        int i = 0, length = token.length();
        if (i < length && token.charAt(i) == '-') i++;
        if (i >= length) throw new IOException("Invalid JSON number");
        char first = token.charAt(i++);
        if (first == '0') {
            /* A leading zero must not be followed by another integer digit. */
        } else if (first >= '1' && first <= '9') {
            while (i < length && digit(token.charAt(i))) i++;
        } else throw new IOException("Invalid JSON number");
        if (i < length && token.charAt(i) == '.') {
            int begin = ++i;
            while (i < length && digit(token.charAt(i))) i++;
            if (begin == i) throw new IOException("Invalid JSON fraction");
        }
        if (i < length && (token.charAt(i) == 'e' || token.charAt(i) == 'E')) {
            i++;
            if (i < length && (token.charAt(i) == '+' || token.charAt(i) == '-')) i++;
            int begin = i, magnitude = 0;
            while (i < length && digit(token.charAt(i))) {
                magnitude = magnitude * 10 + token.charAt(i++) - '0';
                if (magnitude > limits.maxNumberDigits())
                    throw new IOException("JSON exponent budget exceeded");
            }
            if (begin == i) throw new IOException("Invalid JSON exponent");
        }
        if (i != length) throw new IOException("Invalid JSON number");
        beforeValue();
        emitString(token);
    }

    private static boolean digit(char value) {
        return value >= '0' && value <= '9';
    }

    private static int scanAndValidateString(String value) throws IOException {
        int len = value.length();
        // Fast single-pass scan: validate surrogates while detecting whether escaping is needed.
        int firstSpecial = -1;
        for (int i = 0; i < len; i++) {
            char c = value.charAt(i);
            if (c < 0x20 || c == '"' || c == '\\' || c == '\u2028' || c == '\u2029') {
                if (firstSpecial < 0) firstSpecial = i;
            } else if (c >= Character.MIN_SURROGATE && c <= Character.MAX_SURROGATE) {
                if (Character.isHighSurrogate(c)) {
                    if (++i >= len || !Character.isLowSurrogate(value.charAt(i))) {
                        throw new IOException("Unpaired Unicode surrogate in JSON string");
                    }
                } else {
                    throw new IOException("Unpaired Unicode surrogate in JSON string");
                }
            }
        }
        return firstSpecial;
    }

    private void writeScannedString(String value, int firstSpecial) throws IOException {
        int len = value.length();
        emitChar('"');
        if (firstSpecial < 0) {
            emitString(value);
            emitChar('"');
            return;
        }
        int plain = 0;
        for (int i = firstSpecial; i < len; i++) {
            char c = value.charAt(i);
            if (c >= 32 && c != '"' && c != '\\' && c != '\u2028' && c != '\u2029') continue;
            if (i > plain) emitSubstring(value, plain, i - plain);
            switch (c) {
                case '"' -> emitString("\\\"");
                case '\\' -> emitString("\\\\");
                case '\b' -> emitString("\\b");
                case '\f' -> emitString("\\f");
                case '\n' -> emitString("\\n");
                case '\r' -> emitString("\\r");
                case '\t' -> emitString("\\t");
                case '\u2028' -> emitString("\\u2028");
                case '\u2029' -> emitString("\\u2029");
                default -> {
                    emitString("\\u00");
                    emitChar(HEX.charAt(c >>> 4));
                    emitChar(HEX.charAt(c & 15));
                }
            }
            plain = i + 1;
        }
        if (len > plain) emitSubstring(value, plain, len - plain);
        emitChar('"');
    }

    public void flush() throws IOException {
        top();
        if (target != null) {
            target.flush();
        }
    }

    @Override
    public void close() throws IOException {
        if (closed) return;
        if (size != 1 || scopes[0] != DONE) throw new IOException("Incomplete JSON document");
        closed = true;
        if (target != null) {
            target.flush();
        }
    }
}
