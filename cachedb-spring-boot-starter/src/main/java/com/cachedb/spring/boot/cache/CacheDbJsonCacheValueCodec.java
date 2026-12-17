package com.reactor.cachedb.spring.boot.cache;

import com.reactor.cachedb.core.codec.CacheValueCodec;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.UUID;

/**
 * Strict RFC-8259 2-element string-array scalar JSON codec with zero Jackson allocation overhead:
 * no databinding, default typing, Class.forName, POJO discovery, synchronized StringWriter, or
 * 4 KiB Jackson TextBuffer allocations.
 */
public final class CacheDbJsonCacheValueCodec implements CacheValueCodec<Object> {
    private static final char[] HEX = "0123456789ABCDEF".toCharArray();
    private final int maxChars;

    public CacheDbJsonCacheValueCodec(int maxValueBytes) {
        if (maxValueBytes < 1 || maxValueBytes > CacheDbCacheConfiguration.MAX_VALUE_BYTES)
            throw new IllegalArgumentException("Invalid JSON budget");
        maxChars = maxValueBytes;
    }

    @Override
    public String encodeValue(Object value) throws IOException {
        return encodeInternal(value, false, maxChars);
    }

    /**
     * Single-pass encoder for Spring Cache wire frames ({@code "1" + json}) that validates both
     * Unicode well-formedness and the UTF-8 byte budget without allocating an intermediate JSON string
     * or running a second full-string validation scan.
     */
    String encodeWireValue(Object value, int maxWireUtf8Bytes) throws IOException {
        return encodeInternal(value, true, maxWireUtf8Bytes);
    }

    private String encodeInternal(Object value, boolean wirePrefix, int maxWireUtf8Bytes) throws IOException {
        String type;
        String text;
        if (value instanceof String v) { type = "string"; text = v; }
        else if (value instanceof Character v) { type = "char"; text = v.toString(); }
        else if (value instanceof Boolean v) { type = "boolean"; text = v ? "true" : "false"; }
        else if (value instanceof Byte v) { type = "byte"; text = v.toString(); }
        else if (value instanceof Short v) { type = "short"; text = v.toString(); }
        else if (value instanceof Integer v) { type = "int"; text = v.toString(); }
        else if (value instanceof Long v) { type = "long"; text = v.toString(); }
        else if (value instanceof Float v && Float.isFinite(v)) { type = "float"; text = v.toString(); }
        else if (value instanceof Double v && Double.isFinite(v)) { type = "double"; text = v.toString(); }
        else if (value instanceof UUID v) { type = "uuid"; text = v.toString(); }
        else if (value instanceof BigInteger v && v.getClass() == BigInteger.class && v.bitLength() <= 4096) {
            type = "bigint"; text = v.toString();
        } else if (value instanceof BigDecimal v && v.getClass() == BigDecimal.class
                && v.unscaledValue().bitLength() <= 4096) { type = "decimal"; text = v.toString(); }
        else throw new IOException("Default JSON cache codec accepts finite scalar values only; register CacheDbCacheCodec for this cache");
        int charBudget = wirePrefix ? Math.min(maxChars + 1, maxWireUtf8Bytes) : maxChars;
        if (text.length() > maxChars) throw new IOException("JSON cache value exceeds character budget");
        int prefixOverhead = (wirePrefix ? 1 : 0) + 2 + type.length() + 3; // [1]["type","
        int estimated = Math.min(charBudget, Math.max(32, text.length() + prefixOverhead + 2));
        StringBuilder sb = new StringBuilder(estimated);
        if (wirePrefix) sb.append('1');
        sb.append("[\"").append(type).append("\",\"");
        int utf8Bytes = prefixOverhead + 2; // includes closing "]
        int len = text.length();
        int runStart = 0;
        for (int i = 0; i < len; i++) {
            char c = text.charAt(i);
            if (c < 0x80) {
                if (c >= 0x20 && c != '"' && c != '\\') {
                    utf8Bytes++;
                    continue;
                }
                if (i > runStart) sb.append(text, runStart, i);
                switch (c) {
                    case '"' -> { sb.append("\\\""); utf8Bytes += 2; }
                    case '\\' -> { sb.append("\\\\"); utf8Bytes += 2; }
                    case '\b' -> { sb.append("\\b"); utf8Bytes += 2; }
                    case '\f' -> { sb.append("\\f"); utf8Bytes += 2; }
                    case '\n' -> { sb.append("\\n"); utf8Bytes += 2; }
                    case '\r' -> { sb.append("\\r"); utf8Bytes += 2; }
                    case '\t' -> { sb.append("\\t"); utf8Bytes += 2; }
                    default -> {
                        sb.append("\\u00");
                        sb.append(HEX[(c >>> 4) & 0xF]);
                        sb.append(HEX[c & 0xF]);
                        utf8Bytes += 6;
                    }
                }
                if (sb.length() > charBudget - 2 || (wirePrefix && utf8Bytes > maxWireUtf8Bytes)) {
                    throw new IOException("JSON cache value exceeds character budget");
                }
                runStart = i + 1;
            } else if (c < 0x800) {
                utf8Bytes += 2;
            } else if (Character.isHighSurrogate(c)) {
                if (i + 1 >= len || !Character.isLowSurrogate(text.charAt(i + 1))) {
                    throw new IllegalArgumentException("Unpaired UTF-16 surrogate in Spring Cache value");
                }
                i++;
                utf8Bytes += 4;
            } else if (Character.isLowSurrogate(c)) {
                throw new IllegalArgumentException("Unpaired UTF-16 surrogate in Spring Cache value");
            } else {
                utf8Bytes += 3;
            }
            if (wirePrefix && utf8Bytes > maxWireUtf8Bytes) {
                throw new IllegalArgumentException("Spring Cache value exceeds configured UTF-8 byte limit");
            }
        }
        if (runStart < len) {
            if (sb.length() + (len - runStart) > charBudget - 2) {
                throw new IOException("JSON cache value exceeds character budget");
            }
            sb.append(text, runStart, len);
        }
        sb.append("\"]");
        if (sb.length() > charBudget) throw new IOException("JSON cache value exceeds character budget");
        if (wirePrefix && utf8Bytes > maxWireUtf8Bytes) {
            throw new IllegalArgumentException("Spring Cache value exceeds configured UTF-8 byte limit");
        }
        return sb.toString();
    }

    @Override
    public Object decodeValue(String encoded) throws IOException {
        if (encoded == null) throw new IOException("Invalid JSON cache value shape");
        return decodeValue(encoded, 0);
    }

    /** Zero-substring offset decoder for {@code "1" + json} Spring Cache wire frames. */
    Object decodeValue(String wire, int offset) throws IOException {
        int len = wire.length();
        int available = len - offset;
        if (available < 0 || available > maxChars) {
            throw new IOException("JSON cache value exceeds character budget");
        }
        try {
            int[] pos = {skipWs(wire, offset, len)};
            if (pos[0] >= len || wire.charAt(pos[0]) != '[') {
                throw new IOException("Invalid JSON cache value shape");
            }
            pos[0] = skipWs(wire, pos[0] + 1, len);
            String type = readJsonString(wire, pos, len, 16, true);
            pos[0] = skipWs(wire, pos[0], len);
            if (pos[0] >= len || wire.charAt(pos[0]) != ',') {
                throw new IOException("Invalid JSON cache value shape");
            }
            pos[0] = skipWs(wire, pos[0] + 1, len);
            String text = readJsonString(wire, pos, len, maxChars, false);
            CacheDbCacheKeys.unicode(text);
            if (!type.equals("string") && text.length() > 2048) {
                throw new IOException("Scalar cache value exceeds numeric/identity budget");
            }
            pos[0] = skipWs(wire, pos[0], len);
            if (pos[0] >= len || wire.charAt(pos[0]) != ']') {
                throw new IOException("Invalid JSON cache value shape");
            }
            pos[0] = skipWs(wire, pos[0] + 1, len);
            if (pos[0] != len) {
                throw new IOException("Trailing JSON cache content");
            }
            return switch (type) {
                case "string" -> text;
                case "char" -> {
                    if (text.length() != 1) throw new IOException("Invalid character cache value");
                    yield text.charAt(0);
                }
                case "boolean" -> {
                    if (!text.equals("true") && !text.equals("false")) throw new IOException("Invalid boolean cache value");
                    yield Boolean.valueOf(text);
                }
                case "byte" -> Byte.valueOf(text);
                case "short" -> Short.valueOf(text);
                case "int" -> Integer.valueOf(text);
                case "long" -> Long.valueOf(text);
                case "float" -> {
                    Float v = Float.valueOf(text);
                    if (!Float.isFinite(v)) throw new IOException("Non-finite cache value");
                    yield v;
                }
                case "double" -> {
                    Double v = Double.valueOf(text);
                    if (!Double.isFinite(v)) throw new IOException("Non-finite cache value");
                    yield v;
                }
                case "bigint" -> {
                    BigInteger value = new BigInteger(numeric(text));
                    if (value.bitLength() > 4096) throw new IOException("Numeric cache value exceeds 4096 bits");
                    yield value;
                }
                case "decimal" -> {
                    BigDecimal value = new BigDecimal(numeric(text));
                    if (value.unscaledValue().bitLength() > 4096) throw new IOException("Numeric cache value exceeds 4096 bits");
                    yield value;
                }
                case "uuid" -> UUID.fromString(text);
                default -> throw new IOException("Unknown JSON cache value tag");
            };
        } catch (IllegalArgumentException invalid) {
            throw new IOException("Invalid scalar JSON cache value", invalid);
        }
    }

    private static void appendEscaped(StringBuilder sb, String text, int maxChars) throws IOException {
        int len = text.length();
        int runStart = 0;
        for (int i = 0; i < len; i++) {
            char c = text.charAt(i);
            if (c >= 0x20 && c != '"' && c != '\\') {
                continue;
            }
            if (i > runStart) {
                sb.append(text, runStart, i);
            }
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    sb.append("\\u00");
                    sb.append(HEX[(c >>> 4) & 0xF]);
                    sb.append(HEX[c & 0xF]);
                }
            }
            if (sb.length() > maxChars - 2) {
                throw new IOException("JSON cache value exceeds character budget");
            }
            runStart = i + 1;
        }
        if (runStart < len) {
            if (sb.length() + (len - runStart) > maxChars - 2) {
                throw new IOException("JSON cache value exceeds character budget");
            }
            sb.append(text, runStart, len);
        }
    }

    private static int skipWs(String s, int i, int len) {
        while (i < len) {
            char c = s.charAt(i);
            if (c == ' ' || c == '\t' || c == '\r' || c == '\n') i++;
            else break;
        }
        return i;
    }

    private static String readJsonString(String s, int[] posRef, int len, int maxDecoded, boolean isTag) throws IOException {
        int i = posRef[0];
        if (i >= len || s.charAt(i) != '"') {
            throw new IOException("Invalid JSON cache value shape");
        }
        int start = ++i;
        // Fast path: no backslash escapes — zero StringBuilder allocation.
        while (i < len) {
            char c = s.charAt(i);
            if (c == '"') {
                int decodedLen = i - start;
                if (decodedLen > maxDecoded) {
                    throw new IOException(isTag ? "Invalid JSON cache value tag length" : "JSON cache value exceeds character budget");
                }
                posRef[0] = i + 1;
                return s.substring(start, i);
            }
            if (c == '\\') {
                break;
            }
            if (c < 0x20) {
                throw new IOException("Unescaped control character in JSON string");
            }
            i++;
        }
        if (i >= len) {
            throw new IOException("Unterminated JSON string");
        }
        StringBuilder sb = new StringBuilder(Math.min(maxDecoded, Math.max(32, (i - start) + 16)));
        sb.append(s, start, i);
        while (i < len) {
            char c = s.charAt(i++);
            if (c == '"') {
                if (sb.length() > maxDecoded) {
                    throw new IOException(isTag ? "Invalid JSON cache value tag length" : "JSON cache value exceeds character budget");
                }
                posRef[0] = i;
                return sb.toString();
            }
            if (c == '\\') {
                if (i >= len) throw new IOException("Unterminated JSON escape");
                char esc = s.charAt(i++);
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
                        if (i + 4 > len) throw new IOException("Truncated unicode escape in JSON string");
                        int cp = (hexDigit(s.charAt(i)) << 12)
                                | (hexDigit(s.charAt(i + 1)) << 8)
                                | (hexDigit(s.charAt(i + 2)) << 4)
                                | hexDigit(s.charAt(i + 3));
                        i += 4;
                        sb.append((char) cp);
                    }
                    default -> throw new IOException("Invalid JSON escape sequence");
                }
            } else if (c < 0x20) {
                throw new IOException("Unescaped control character in JSON string");
            } else {
                sb.append(c);
            }
            if (sb.length() > maxDecoded) {
                throw new IOException(isTag ? "Invalid JSON cache value tag length" : "JSON cache value exceeds character budget");
            }
        }
        throw new IOException("Unterminated JSON string");
    }

    private static int hexDigit(char c) throws IOException {
        if (c >= '0' && c <= '9') return c - '0';
        if (c >= 'a' && c <= 'f') return c - 'a' + 10;
        if (c >= 'A' && c <= 'F') return c - 'A' + 10;
        throw new IOException("Invalid hex digit in JSON unicode escape");
    }

    private static String numeric(String value) throws IOException {
        if (value.length() > 2048) throw new IOException("Numeric cache value exceeds budget");
        return value;
    }
}
