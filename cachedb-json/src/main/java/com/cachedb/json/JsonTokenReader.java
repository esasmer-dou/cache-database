package com.reactor.cachedb.json;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.Objects;

/**
 * Strict RFC-8259 zero-copy JSON token reader over an in-memory {@link String}.
 *
 * <p>Eliminates Gson {@code JsonReader}'s 2.6 KiB per-call buffer/path-stack allocations,
 * field-name {@code String} allocations (via {@link #readName()} + {@link #nameEquals(String)}),
 * and numeric token {@code String} allocations for integral primitives/boxed values.
 */
public final class JsonTokenReader {
    private static final int MAX_DECIMAL_LONG_DIGITS = 18;
    private final String source;
    private final int length;
    private final JsonCodecLimits limits;
    private int pos;
    private int depth;
    private boolean expectComma;

    // Reusable zero-copy slice for the most recently parsed object property name.
    private int nameStart;
    private int nameEnd;
    private String escapedName;
    private StringBuilder scratch;

    public JsonTokenReader(String source, JsonCodecLimits limits) {
        this.source = Objects.requireNonNull(source, "source");
        this.length = source.length();
        this.limits = Objects.requireNonNull(limits, "limits");
    }

    private void skipWs() {
        int p = pos;
        int len = length;
        String s = source;
        while (p < len) {
            char c = s.charAt(p);
            if (c == ' ' || c == '\n' || c == '\r' || c == '\t') {
                p++;
            } else {
                break;
            }
        }
        pos = p;
    }

    public boolean isEndDocument() {
        skipWs();
        return pos == length;
    }

    public boolean isNull() throws IOException {
        skipWs();
        if (pos + 4 <= length
                && source.charAt(pos) == 'n'
                && source.charAt(pos + 1) == 'u'
                && source.charAt(pos + 2) == 'l'
                && source.charAt(pos + 3) == 'l') {
            if (pos + 4 < length && !isDelimiter(source.charAt(pos + 4))) {
                throw new IOException("Invalid JSON literal at position " + pos);
            }
            pos += 4;
            return true;
        }
        return false;
    }

    public void beginObject() throws IOException {
        skipWs();
        if (pos >= length || source.charAt(pos) != '{') {
            throw new IOException("Expected JSON '{' at position " + pos);
        }
        if (depth >= limits.maxDepth()) {
            throw new IOException("JSON nesting budget exceeded");
        }
        pos++;
        depth++;
        expectComma = false;
    }

    public boolean hasNextInObject() throws IOException {
        skipWs();
        if (pos >= length) {
            throw new IOException("Unterminated JSON object");
        }
        char c = source.charAt(pos);
        if (c == '}') {
            return false;
        }
        if (expectComma) {
            if (c != ',') {
                throw new IOException("Expected ',' or '}' in JSON object at position " + pos);
            }
            pos++;
            skipWs();
            if (pos >= length || source.charAt(pos) == '}') {
                throw new IOException("Trailing comma in JSON object at position " + pos);
            }
        }
        return true;
    }

    public void endObject() throws IOException {
        skipWs();
        if (pos >= length || source.charAt(pos) != '}') {
            throw new IOException("Expected JSON '}' at position " + pos);
        }
        pos++;
        depth--;
        expectComma = true;
    }

    public void beginArray() throws IOException {
        skipWs();
        if (pos >= length || source.charAt(pos) != '[') {
            throw new IOException("Expected JSON '[' at position " + pos);
        }
        if (depth >= limits.maxDepth()) {
            throw new IOException("JSON nesting budget exceeded");
        }
        pos++;
        depth++;
        expectComma = false;
    }

    public boolean hasNextInArray() throws IOException {
        skipWs();
        if (pos >= length) {
            throw new IOException("Unterminated JSON array");
        }
        char c = source.charAt(pos);
        if (c == ']') {
            return false;
        }
        if (expectComma) {
            if (c != ',') {
                throw new IOException("Expected ',' or ']' in JSON array at position " + pos);
            }
            pos++;
            skipWs();
            if (pos >= length || source.charAt(pos) == ']') {
                throw new IOException("Trailing comma in JSON array at position " + pos);
            }
        }
        return true;
    }

    public void afterArrayElement() {
        expectComma = true;
    }

    public void afterObjectValue() {
        expectComma = true;
    }

    public void endArray() throws IOException {
        skipWs();
        if (pos >= length || source.charAt(pos) != ']') {
            throw new IOException("Expected JSON ']' at position " + pos);
        }
        pos++;
        depth--;
        expectComma = true;
    }

    /**
     * Scans the next object property name and trailing colon without allocating a {@link String}
     * when the property name contains no backslash escape sequences.
     */
    public void readName() throws IOException {
        skipWs();
        if (pos >= length || source.charAt(pos) != '"') {
            throw new IOException("Expected JSON property name at position " + pos);
        }
        int start = pos + 1;
        int p = start;
        String s = source;
        int len = length;
        boolean hasEscape = false;
        while (p < len) {
            char c = s.charAt(p);
            if (c == '"') {
                break;
            }
            if (c == '\\') {
                hasEscape = true;
                break;
            }
            if (c < 0x20) {
                throw new IOException("Unescaped control character in JSON string");
            }
            if (c >= Character.MIN_SURROGATE && c <= Character.MAX_SURROGATE) {
                if (Character.isHighSurrogate(c)) {
                    if (++p >= len || !Character.isLowSurrogate(s.charAt(p))) {
                        throw new IOException("Unpaired JSON surrogate");
                    }
                } else {
                    throw new IOException("Unpaired JSON surrogate");
                }
            }
            p++;
        }
        if (!hasEscape) {
            if (p >= len) {
                throw new IOException("Unterminated JSON string");
            }
            if (p - start > limits.maxDocumentChars()) {
                throw new IOException("JSON string budget exceeded");
            }
            nameStart = start;
            nameEnd = p;
            escapedName = null;
            pos = p + 1;
        } else {
            escapedName = readEscapedString(start, p);
            nameStart = 0;
            nameEnd = escapedName.length();
        }
        skipWs();
        if (pos >= length || source.charAt(pos) != ':') {
            throw new IOException("Expected ':' after JSON property name at position " + pos);
        }
        pos++;
    }

    public int nameLength() {
        return nameEnd - nameStart;
    }

    public boolean nameEquals(String expected) {
        int len = expected.length();
        if (nameEnd - nameStart != len) {
            return false;
        }
        if (escapedName != null) {
            return escapedName.equals(expected);
        }
        return source.regionMatches(nameStart, expected, 0, len);
    }

    public String currentNameString() {
        if (escapedName != null) {
            return escapedName;
        }
        return source.substring(nameStart, nameEnd);
    }

    public String nextName() throws IOException {
        readName();
        return currentNameString();
    }

    public String nextStringOrNull() throws IOException {
        if (isNull()) return null;
        return nextString();
    }

    public String nextString() throws IOException {
        skipWs();
        if (pos >= length || source.charAt(pos) != '"') {
            throw new IOException("Expected JSON string at position " + pos);
        }
        int start = pos + 1;
        int p = start;
        String s = source;
        int len = length;
        while (p < len) {
            char c = s.charAt(p);
            if (c == '"') {
                if (p - start > limits.maxDocumentChars()) {
                    throw new IOException("JSON string budget exceeded");
                }
                pos = p + 1;
                return s.substring(start, p);
            }
            if (c == '\\') {
                return readEscapedString(start, p);
            }
            if (c < 0x20) {
                throw new IOException("Unescaped control character in JSON string");
            }
            if (c >= Character.MIN_SURROGATE && c <= Character.MAX_SURROGATE) {
                if (Character.isHighSurrogate(c)) {
                    if (++p >= len || !Character.isLowSurrogate(s.charAt(p))) {
                        throw new IOException("Unpaired JSON surrogate");
                    }
                } else {
                    throw new IOException("Unpaired JSON surrogate");
                }
            }
            p++;
        }
        throw new IOException("Unterminated JSON string");
    }

    private String readEscapedString(int start, int firstSlash) throws IOException {
        StringBuilder sb = scratch;
        if (sb == null) {
            sb = new StringBuilder(Math.max(32, (firstSlash - start) + 16));
            scratch = sb;
        } else {
            sb.setLength(0);
        }
        String s = source;
        int len = length;
        sb.append(s, start, firstSlash);
        int p = firstSlash;
        int maxChars = limits.maxDocumentChars();
        while (p < len) {
            char c = s.charAt(p++);
            if (c == '"') {
                String decoded = sb.toString();
                JsonStrings.validate(decoded, limits);
                pos = p;
                return decoded;
            }
            if (c == '\\') {
                if (p >= len) throw new IOException("Unterminated JSON escape");
                char esc = s.charAt(p++);
                switch (esc) {
                    case '"' -> sb.append('"');
                    case '\\' -> sb.append('\\');
                    case '/' -> sb.append('/');
                    case 'b' -> sb.append('\b');
                    case 'f' -> sb.append('\f');
                    case 'n' -> sb.append('\n');
                    case 'r' -> sb.append('\r');
                    case 't' -> sb.append('\t');
                    case 'u' -> {
                        if (p + 4 > len) throw new IOException("Truncated JSON unicode escape");
                        int code = (hex(s.charAt(p)) << 12)
                                | (hex(s.charAt(p + 1)) << 8)
                                | (hex(s.charAt(p + 2)) << 4)
                                | hex(s.charAt(p + 3));
                        p += 4;
                        sb.append((char) code);
                    }
                    default -> throw new IOException("Invalid JSON escape sequence");
                }
            } else if (c < 0x20) {
                throw new IOException("Unescaped control character in JSON string");
            } else {
                sb.append(c);
            }
            if (sb.length() > maxChars) {
                throw new IOException("JSON string budget exceeded");
            }
        }
        throw new IOException("Unterminated JSON string");
    }

    public boolean nextBooleanPrimitive() throws IOException {
        if (isNull()) return false;
        return readBoolean();
    }

    public Boolean nextBooleanOrNull() throws IOException {
        if (isNull()) return null;
        return readBoolean();
    }

    private boolean readBoolean() throws IOException {
        skipWs();
        if (pos + 4 <= length
                && source.charAt(pos) == 't'
                && source.charAt(pos + 1) == 'r'
                && source.charAt(pos + 2) == 'u'
                && source.charAt(pos + 3) == 'e') {
            if (pos + 4 < length && !isDelimiter(source.charAt(pos + 4))) {
                throw new IOException("Invalid JSON boolean at position " + pos);
            }
            pos += 4;
            return true;
        }
        if (pos + 5 <= length
                && source.charAt(pos) == 'f'
                && source.charAt(pos + 1) == 'a'
                && source.charAt(pos + 2) == 'l'
                && source.charAt(pos + 3) == 's'
                && source.charAt(pos + 4) == 'e') {
            if (pos + 5 < length && !isDelimiter(source.charAt(pos + 5))) {
                throw new IOException("Invalid JSON boolean at position " + pos);
            }
            pos += 5;
            return false;
        }
        throw new IOException("Expected JSON boolean at position " + pos);
    }

    /** Scans a strict RFC-8259 number and returns packed (end << 1) | (fractional ? 1 : 0). */
    private int scanNumber(int start) throws IOException {
        String s = source;
        int len = length;
        int p = start;
        if (p < len && s.charAt(p) == '-') p++;
        if (p >= len) throw new IOException("Expected JSON number at position " + start);
        char first = s.charAt(p);
        if (first == '0') {
            p++;
            if (p < len && isDigit(s.charAt(p))) {
                throw new IOException("Leading zero in JSON number at position " + start);
            }
        } else if (first >= '1' && first <= '9') {
            p++;
            while (p < len && isDigit(s.charAt(p))) p++;
        } else {
            throw new IOException("Expected JSON number at position " + start);
        }
        boolean fractional = false;
        if (p < len && s.charAt(p) == '.') {
            fractional = true;
            p++;
            int fracStart = p;
            while (p < len && isDigit(s.charAt(p))) p++;
            if (p == fracStart) throw new IOException("Invalid JSON fraction at position " + start);
        }
        if (p < len && (s.charAt(p) == 'e' || s.charAt(p) == 'E')) {
            fractional = true;
            p++;
            if (p < len && (s.charAt(p) == '+' || s.charAt(p) == '-')) p++;
            int expStart = p;
            int magnitude = 0;
            int maxDigits = limits.maxNumberDigits();
            while (p < len && isDigit(s.charAt(p))) {
                magnitude = magnitude * 10 + (s.charAt(p++) - '0');
                if (magnitude > maxDigits) {
                    throw new IOException("JSON exponent budget exceeded");
                }
            }
            if (p == expStart) throw new IOException("Invalid JSON exponent at position " + start);
        }
        if (p - start > limits.maxNumberDigits()) {
            throw new IOException("JSON number budget exceeded");
        }
        if (p < len && !isDelimiter(s.charAt(p))) {
            throw new IOException("Invalid trailing character in JSON number at position " + p);
        }
        pos = p;
        return (p << 1) | (fractional ? 1 : 0);
    }

    public long nextLongPrimitive() throws IOException {
        if (isNull()) return 0L;
        return readExactLong();
    }

    public Long nextLongOrNull() throws IOException {
        if (isNull()) return null;
        return readExactLong();
    }

    private long readExactLong() throws IOException {
        skipWs();
        int start = pos;
        int packed = scanNumber(start);
        int end = packed >>> 1;
        boolean fractional = (packed & 1) != 0;
        if (fractional) {
            return new BigDecimal(source.substring(start, end)).longValueExact();
        }
        return parseDecimalLong(start, end);
    }

    public int nextIntPrimitive() throws IOException {
        if (isNull()) return 0;
        long v = readExactLong();
        if (v < Integer.MIN_VALUE || v > Integer.MAX_VALUE) {
            throw new ArithmeticException("Integer overflow");
        }
        return (int) v;
    }

    public Integer nextIntegerOrNull() throws IOException {
        if (isNull()) return null;
        long v = readExactLong();
        if (v < Integer.MIN_VALUE || v > Integer.MAX_VALUE) {
            throw new ArithmeticException("Integer overflow");
        }
        return (int) v;
    }

    public short nextShortPrimitive() throws IOException {
        if (isNull()) return 0;
        long v = readExactLong();
        if (v < Short.MIN_VALUE || v > Short.MAX_VALUE) {
            throw new ArithmeticException("Short overflow");
        }
        return (short) v;
    }

    public Short nextShortOrNull() throws IOException {
        if (isNull()) return null;
        long v = readExactLong();
        if (v < Short.MIN_VALUE || v > Short.MAX_VALUE) {
            throw new ArithmeticException("Short overflow");
        }
        return (short) v;
    }

    public byte nextBytePrimitive() throws IOException {
        if (isNull()) return 0;
        long v = readExactLong();
        if (v < Byte.MIN_VALUE || v > Byte.MAX_VALUE) {
            throw new ArithmeticException("Byte overflow");
        }
        return (byte) v;
    }

    public Byte nextByteOrNull() throws IOException {
        if (isNull()) return null;
        long v = readExactLong();
        if (v < Byte.MIN_VALUE || v > Byte.MAX_VALUE) {
            throw new ArithmeticException("Byte overflow");
        }
        return (byte) v;
    }

    public double nextDoublePrimitive() throws IOException {
        if (isNull()) return 0D;
        return readDouble();
    }

    public Double nextDoubleOrNull() throws IOException {
        if (isNull()) return null;
        return readDouble();
    }

    private double readDouble() throws IOException {
        skipWs();
        int start = pos;
        int packed = scanNumber(start);
        int end = packed >>> 1;
        double value = Double.parseDouble(source.substring(start, end));
        if (!Double.isFinite(value)) throw new IOException("Non-finite JSON number");
        return value;
    }

    public float nextFloatPrimitive() throws IOException {
        if (isNull()) return 0F;
        return readFloat();
    }

    public Float nextFloatOrNull() throws IOException {
        if (isNull()) return null;
        return readFloat();
    }

    private float readFloat() throws IOException {
        skipWs();
        int start = pos;
        int packed = scanNumber(start);
        int end = packed >>> 1;
        float value = Float.parseFloat(source.substring(start, end));
        if (!Float.isFinite(value)) throw new IOException("Non-finite JSON number");
        return value;
    }

    public BigDecimal nextBigDecimalOrNull() throws IOException {
        if (isNull()) return null;
        skipWs();
        int start = pos;
        int packed = scanNumber(start);
        int end = packed >>> 1;
        // Fast path for non-exponent decimals fitting in 18 significant digits: zero String/BigInteger alloc.
        if (end - start <= MAX_DECIMAL_LONG_DIGITS + 2) {
            BigDecimal fast = tryParseCompactBigDecimal(start, end);
            if (fast != null) return fast;
        }
        return new BigDecimal(source.substring(start, end));
    }

    private BigDecimal tryParseCompactBigDecimal(int start, int end) {
        String s = source;
        int p = start;
        boolean neg = s.charAt(p) == '-';
        if (neg) p++;
        long unscaled = 0L;
        int digits = 0;
        int scale = 0;
        boolean seenDot = false;
        while (p < end) {
            char c = s.charAt(p++);
            if (c == '.') {
                seenDot = true;
            } else if (c >= '0' && c <= '9') {
                if (++digits > MAX_DECIMAL_LONG_DIGITS) return null;
                unscaled = unscaled * 10L + (c - '0');
                if (seenDot) scale++;
            } else {
                // Scientific notation ('e'/'E') -> delegate to BigDecimal(String).
                return null;
            }
        }
        return BigDecimal.valueOf(neg ? -unscaled : unscaled, scale);
    }

    public BigInteger nextBigIntegerOrNull() throws IOException {
        if (isNull()) return null;
        skipWs();
        int start = pos;
        int packed = scanNumber(start);
        int end = packed >>> 1;
        if ((packed & 1) != 0) {
            throw new IOException("BigInteger requires an integer JSON token");
        }
        int digits = end - (source.charAt(start) == '-' ? start + 1 : start);
        if (digits <= MAX_DECIMAL_LONG_DIGITS) {
            return BigInteger.valueOf(parseDecimalLong(start, end));
        }
        return new BigInteger(source.substring(start, end));
    }

    public void skipValue() throws IOException {
        skipWs();
        if (pos >= length) throw new IOException("Unexpected end of JSON input");
        char c = source.charAt(pos);
        switch (c) {
            case '{' -> {
                beginObject();
                while (hasNextInObject()) {
                    readName();
                    skipValue();
                    afterObjectValue();
                }
                endObject();
            }
            case '[' -> {
                beginArray();
                while (hasNextInArray()) {
                    skipValue();
                    afterArrayElement();
                }
                endArray();
            }
            case '"' -> skipString();
            case 't', 'f' -> readBoolean();
            case 'n' -> {
                if (!isNull()) throw new IOException("Invalid JSON literal at position " + pos);
            }
            default -> scanNumber(pos);
        }
    }

    /** Zero-allocation RFC-8259 string skipper preserving all escape, surrogate, and budget checks. */
    private void skipString() throws IOException {
        int start = pos + 1;
        int p = start;
        String s = source;
        int len = length;
        int maxChars = limits.maxDocumentChars();
        int decodedLen = 0;
        while (p < len) {
            char c = s.charAt(p);
            if (c == '"') {
                if (p - start > maxChars) throw new IOException("JSON string budget exceeded");
                pos = p + 1;
                return;
            }
            if (c == '\\') {
                // Validate escaped string without allocating unless surrogate validation needs tracking.
                decodedLen = p - start;
                char pendingHigh = 0;
                while (p < len) {
                    char ch = s.charAt(p++);
                    if (ch == '"') {
                        if (pendingHigh != 0) throw new IOException("Unpaired JSON surrogate");
                        pos = p;
                        return;
                    }
                    char resolved;
                    if (ch == '\\') {
                        if (p >= len) throw new IOException("Unterminated JSON escape");
                        char esc = s.charAt(p++);
                        switch (esc) {
                            case '"', '\\', '/', 'b', 'f', 'n', 'r', 't' -> resolved = esc;
                            case 'u' -> {
                                if (p + 4 > len) throw new IOException("Truncated JSON unicode escape");
                                resolved = (char) ((hex(s.charAt(p)) << 12)
                                        | (hex(s.charAt(p + 1)) << 8)
                                        | (hex(s.charAt(p + 2)) << 4)
                                        | hex(s.charAt(p + 3)));
                                p += 4;
                            }
                            default -> throw new IOException("Invalid JSON escape sequence");
                        }
                    } else if (ch < 0x20) {
                        throw new IOException("Unescaped control character in JSON string");
                    } else {
                        resolved = ch;
                    }
                    if (pendingHigh != 0) {
                        if (!Character.isLowSurrogate(resolved)) {
                            throw new IOException("Unpaired JSON surrogate");
                        }
                        pendingHigh = 0;
                    } else if (Character.isHighSurrogate(resolved)) {
                        pendingHigh = resolved;
                    } else if (Character.isLowSurrogate(resolved)) {
                        throw new IOException("Unpaired JSON surrogate");
                    }
                    if (++decodedLen > maxChars) throw new IOException("JSON string budget exceeded");
                }
                throw new IOException("Unterminated JSON string");
            }
            if (c < 0x20) {
                throw new IOException("Unescaped control character in JSON string");
            }
            if (c >= Character.MIN_SURROGATE && c <= Character.MAX_SURROGATE) {
                if (Character.isHighSurrogate(c)) {
                    if (++p >= len || !Character.isLowSurrogate(s.charAt(p))) {
                        throw new IOException("Unpaired JSON surrogate");
                    }
                } else {
                    throw new IOException("Unpaired JSON surrogate");
                }
            }
            p++;
        }
        throw new IOException("Unterminated JSON string");
    }

    private long parseDecimalLong(int start, int end) {
        String s = source;
        boolean negative = s.charAt(start) == '-';
        int p = negative ? start + 1 : start;
        int digits = end - p;
        if (digits <= MAX_DECIMAL_LONG_DIGITS) {
            long acc = 0L;
            while (p < end) {
                acc = acc * 10L + (s.charAt(p++) - '0');
            }
            return negative ? -acc : acc;
        }
        return Long.parseLong(s, start, end, 10);
    }

    private static boolean isDigit(char c) {
        return c >= '0' && c <= '9';
    }

    private static boolean isDelimiter(char c) {
        return c == ' ' || c == '\n' || c == '\r' || c == '\t' || c == ',' || c == ']' || c == '}';
    }

    private static int hex(char c) throws IOException {
        if (c >= '0' && c <= '9') return c - '0';
        if (c >= 'a' && c <= 'f') return c - 'a' + 10;
        if (c >= 'A' && c <= 'F') return c - 'A' + 10;
        throw new IOException("Invalid hex digit in JSON unicode escape");
    }
}
