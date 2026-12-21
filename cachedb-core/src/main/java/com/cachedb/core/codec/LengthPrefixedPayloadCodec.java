package com.reactor.cachedb.core.codec;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

public final class LengthPrefixedPayloadCodec {
    public static final int MAX_FIELDS = 4096;
    public static final int MAX_PAYLOAD_CHARS = 8 * 1024 * 1024;

    private LengthPrefixedPayloadCodec() {
    }

    public static String encode(Map<String, String> values) {
        Objects.requireNonNull(values, "values");
        if (values.size() > MAX_FIELDS) throw new IllegalArgumentException("Too many payload fields");
        StringBuilder builder = new StringBuilder(Math.min(4096, values.size() * 24));
        for (Map.Entry<String, String> entry : values.entrySet()) {
            appendField(builder, fieldPrefix(entry.getKey()), entry.getValue());
        }
        return builder.toString();
    }

    public static Map<String, String> decode(String payload) {
        LinkedHashMap<String, String> values = new LinkedHashMap<>();
        Cursor cursor = cursor(payload);
        while (cursor.next()) values.put(cursor.name(), cursor.value());
        return values;
    }

    /** Legacy wire format is consecutive length-prefixed segments, including the -1:null sentinel. */
    public static String fieldPrefix(String name) {
        return name == null ? "-1:" : name.length() + ":" + name;
    }

    public static void appendField(StringBuilder target, String namePrefix, String value) {
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(namePrefix, "namePrefix");
        int length = value == null ? -1 : value.length();
        int digits = digitCount(length);
        long total = (long) target.length() + namePrefix.length() + digits + 1 + Math.max(0, length);
        if (total > MAX_PAYLOAD_CHARS) throw new IllegalArgumentException("Payload exceeds character limit");
        target.append(namePrefix).append(length).append(':');
        if (value != null) target.append(value);
    }

    /** Appends name and value directly without allocating an intermediate {@code fieldPrefix(name)} String. */
    public static void appendNamedField(StringBuilder target, String name, String value) {
        Objects.requireNonNull(target, "target");
        int nameLen = name == null ? -1 : name.length();
        int valLen = value == null ? -1 : value.length();
        long total = (long) target.length()
                + digitCount(nameLen) + 1 + Math.max(0, nameLen)
                + digitCount(valLen) + 1 + Math.max(0, valLen);
        if (total > MAX_PAYLOAD_CHARS) throw new IllegalArgumentException("Payload exceeds character limit");
        target.append(nameLen).append(':');
        if (name != null) target.append(name);
        target.append(valLen).append(':');
        if (value != null) target.append(value);
    }

    public static void appendLongField(StringBuilder target, String namePrefix, long value) {
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(namePrefix, "namePrefix");
        int valueLen = stringSize(value);
        int digits = digitCount(valueLen);
        long total = (long) target.length() + namePrefix.length() + digits + 1 + valueLen;
        if (total > MAX_PAYLOAD_CHARS) throw new IllegalArgumentException("Payload exceeds character limit");
        target.append(namePrefix).append(valueLen).append(':').append(value);
    }

    public static void appendIntField(StringBuilder target, String namePrefix, int value) {
        appendLongField(target, namePrefix, value);
    }

    public static void appendBooleanField(StringBuilder target, String namePrefix, boolean value) {
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(namePrefix, "namePrefix");
        int valueLen = value ? 4 : 5;
        long total = (long) target.length() + namePrefix.length() + 2 + valueLen;
        if (total > MAX_PAYLOAD_CHARS) throw new IllegalArgumentException("Payload exceeds character limit");
        target.append(namePrefix).append(value ? "4:true" : "5:false");
    }

    private static int digitCount(int length) {
        if (length < 0) return 2;
        int digits = 1;
        for (int remaining = length; remaining >= 10; remaining /= 10) digits++;
        return digits;
    }

    private static int stringSize(long x) {
        int d = 1;
        if (x >= 0) {
            d = 0;
            x = -x;
        }
        long p = -10;
        for (int i = 1; i < 19; i++) {
            if (x > p) return i + d;
            p = 10 * p;
        }
        return 19 + d;
    }

    public static Cursor cursor(String payload) {
        return new Cursor(payload);
    }

    /** One forward pass; zero-allocation slice comparators and primitive parsers avoid substrings. */
    public static final class Cursor {
        private final String payload;
        private int position;
        private int fields;
        private int nameStart, nameEnd, valueStart, valueEnd;
        private boolean current;

        private Cursor(String payload) {
            this.payload = Objects.requireNonNull(payload, "payload");
            if (payload.length() > MAX_PAYLOAD_CHARS) throw new IllegalArgumentException("Payload exceeds character limit");
        }

        public boolean next() {
            current = false;
            if (position == payload.length()) return false;
            if (++fields > MAX_FIELDS) throw new IllegalArgumentException("Too many payload fields");
            int length = segmentLength();
            nameStart = length == -1 ? -1 : position;
            nameEnd = position + Math.max(0, length);
            position = nameEnd;
            length = segmentLength();
            valueStart = length == -1 ? -1 : position;
            valueEnd = position + Math.max(0, length);
            position = valueEnd;
            current = true;
            return true;
        }

        private int segmentLength() {
            int separator = payload.indexOf(':', position);
            if (separator <= position) throw new IllegalArgumentException("Malformed payload length");
            int length = Integer.parseInt(payload, position, separator, 10);
            position = separator + 1;
            if (length < -1 || length > payload.length() - position) throw new IllegalArgumentException("Malformed payload segment");
            return length;
        }

        public boolean hasName() {
            requireCurrent();
            return nameStart != -1;
        }

        public int nameLength() {
            requireCurrent();
            return nameStart == -1 ? -1 : nameEnd - nameStart;
        }

        public char nameFirstChar() {
            requireCurrent();
            return nameStart == -1 || nameStart == nameEnd ? '\0' : payload.charAt(nameStart);
        }

        public boolean nameEquals(String expected) {
            requireCurrent();
            if (nameStart == -1 || expected == null) return nameStart == -1 && expected == null;
            int len = nameEnd - nameStart;
            return len == expected.length() && payload.regionMatches(nameStart, expected, 0, len);
        }

        public boolean isValueNull() {
            requireCurrent();
            return valueStart == -1;
        }

        public int parseIntValue() {
            requireCurrent();
            return valueStart == -1 ? 0 : Integer.parseInt(payload, valueStart, valueEnd, 10);
        }

        public Integer parseBoxedIntValue() {
            requireCurrent();
            return valueStart == -1 ? null : Integer.valueOf(Integer.parseInt(payload, valueStart, valueEnd, 10));
        }

        public long parseLongValue() {
            requireCurrent();
            return valueStart == -1 ? 0L : Long.parseLong(payload, valueStart, valueEnd, 10);
        }

        public Long parseBoxedLongValue() {
            requireCurrent();
            return valueStart == -1 ? null : Long.valueOf(Long.parseLong(payload, valueStart, valueEnd, 10));
        }

        public short parseShortValue() {
            requireCurrent();
            if (valueStart == -1) return 0;
            int parsed = Integer.parseInt(payload, valueStart, valueEnd, 10);
            if (parsed < Short.MIN_VALUE || parsed > Short.MAX_VALUE) {
                throw new NumberFormatException("Value out of range for short");
            }
            return (short) parsed;
        }

        public Short parseBoxedShortValue() {
            requireCurrent();
            return valueStart == -1 ? null : Short.valueOf(parseShortValue());
        }

        public byte parseByteValue() {
            requireCurrent();
            if (valueStart == -1) return 0;
            int parsed = Integer.parseInt(payload, valueStart, valueEnd, 10);
            if (parsed < Byte.MIN_VALUE || parsed > Byte.MAX_VALUE) {
                throw new NumberFormatException("Value out of range for byte");
            }
            return (byte) parsed;
        }

        public Byte parseBoxedByteValue() {
            requireCurrent();
            return valueStart == -1 ? null : Byte.valueOf(parseByteValue());
        }

        public boolean parseBooleanValue() {
            requireCurrent();
            if (valueStart == -1) return false;
            int len = valueEnd - valueStart;
            return len == 4 && payload.regionMatches(true, valueStart, "true", 0, 4);
        }

        public Boolean parseBoxedBooleanValue() {
            requireCurrent();
            return valueStart == -1 ? null : Boolean.valueOf(parseBooleanValue());
        }

        public String name() {
            requireCurrent();
            return nameStart == -1 ? null : payload.substring(nameStart, nameEnd);
        }

        public String value() {
            requireCurrent();
            return valueStart == -1 ? null : payload.substring(valueStart, valueEnd);
        }

        private void requireCurrent() {
            if (!current) throw new IllegalStateException("Cursor is not on a field");
        }
    }
}
