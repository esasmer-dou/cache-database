package com.reactor.cachedb.json;

import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import com.google.gson.stream.JsonWriter;

import java.io.IOException;
import java.math.*;
import java.util.*;
import java.util.function.Function;

/** Helpers called directly by generated source; no reflective fallback for unknown types. */
public final class JsonValues {
    private JsonValues() {}

    @FunctionalInterface
    public interface Reader<T> {
        T read(JsonReader reader, JsonCodecLimits limits) throws IOException;
    }

    @FunctionalInterface
    public interface Writer<T> {
        void write(JsonWriter writer, T value, JsonCodecLimits limits) throws IOException;
    }

    public static boolean isNull(JsonReader reader) throws IOException {
        return JsonStrings.isNull(reader);
    }

    public static String string(JsonReader reader, JsonCodecLimits limits) throws IOException {
        return JsonStrings.read(reader, limits);
    }

    public static void string(JsonWriter writer, String value, JsonCodecLimits limits)
            throws IOException {
        JsonStrings.write(writer, value, limits);
    }

    private static void validString(String value, JsonCodecLimits limits) throws IOException {
        JsonStrings.validate(value, limits);
    }

    public static String number(JsonReader reader, JsonCodecLimits limits) throws IOException {
        if (isNull(reader)) return null;
        if (reader.peek() != JsonToken.NUMBER)
            throw new IOException("Expected JSON number at " + reader.getPath());
        String value = reader.nextString();
        if (value.length() > limits.maxNumberDigits())
            throw new IOException("JSON number budget exceeded");
        boundedExponent(value, limits);
        return value;
    }

    private static void boundedExponent(String value, JsonCodecLimits limits) throws IOException {
        int len = value.length();
        int expStart = -1;
        for (int i = 0; i < len; i++) {
            char c = value.charAt(i);
            if (c == 'e' || c == 'E') {
                expStart = i;
                break;
            }
        }
        if (expStart < 0) return;
        int magnitude = 0;
        for (int i = expStart + 1; i < len; i++) {
            char c = value.charAt(i);
            if (c == '+' || c == '-') continue;
            magnitude = magnitude * 10 + c - '0';
            if (magnitude > limits.maxNumberDigits())
                throw new IOException("JSON exponent budget exceeded");
        }
    }

    private static boolean isSimpleIntegerToken(String value) {
        int len = value.length();
        for (int i = 0; i < len; i++) {
            char c = value.charAt(i);
            if (c == '.' || c == 'e' || c == 'E') return false;
        }
        return true;
    }

    public static BigDecimal decimal(JsonReader reader, JsonCodecLimits limits) throws IOException {
        String value = number(reader, limits);
        return value == null ? null : new BigDecimal(value);
    }

    public static BigInteger bigInteger(JsonReader reader, JsonCodecLimits limits)
            throws IOException {
        String value = number(reader, limits);
        if (value == null) return null;
        // Do not expand an attacker-controlled decimal exponent into an unbounded integer.
        if (!isSimpleIntegerToken(value))
            throw new IOException("BigInteger requires an integer JSON token");
        return new BigInteger(value);
    }

    public static Long longValue(JsonReader reader, JsonCodecLimits limits) throws IOException {
        String value = number(reader, limits);
        return value == null
                ? null
                : !isSimpleIntegerToken(value) ? new BigDecimal(value).longValueExact() : Long.valueOf(value);
    }

    public static Integer integer(JsonReader reader, JsonCodecLimits limits) throws IOException {
        String value = number(reader, limits);
        return value == null
                ? null
                : !isSimpleIntegerToken(value)
                        ? new BigDecimal(value).intValueExact()
                        : Integer.valueOf(value);
    }

    public static Short shortValue(JsonReader reader, JsonCodecLimits limits) throws IOException {
        String value = number(reader, limits);
        if (value == null) return null;
        if (!isSimpleIntegerToken(value)) return new BigDecimal(value).shortValueExact();
        int parsed = Integer.parseInt(value);
        if (parsed < Short.MIN_VALUE || parsed > Short.MAX_VALUE)
            throw new ArithmeticException("Short overflow");
        return (short) parsed;
    }

    public static Byte byteValue(JsonReader reader, JsonCodecLimits limits) throws IOException {
        String value = number(reader, limits);
        if (value == null) return null;
        if (!isSimpleIntegerToken(value)) return new BigDecimal(value).byteValueExact();
        int parsed = Integer.parseInt(value);
        if (parsed < Byte.MIN_VALUE || parsed > Byte.MAX_VALUE)
            throw new ArithmeticException("Byte overflow");
        return (byte) parsed;
    }

    public static int intPrimitive(JsonReader reader, JsonCodecLimits limits) throws IOException {
        String value = number(reader, limits);
        if (value == null) return 0;
        return !isSimpleIntegerToken(value) ? new BigDecimal(value).intValueExact() : Integer.parseInt(value);
    }

    public static long longPrimitive(JsonReader reader, JsonCodecLimits limits) throws IOException {
        String value = number(reader, limits);
        if (value == null) return 0L;
        return !isSimpleIntegerToken(value) ? new BigDecimal(value).longValueExact() : Long.parseLong(value);
    }

    public static short shortPrimitive(JsonReader reader, JsonCodecLimits limits) throws IOException {
        String value = number(reader, limits);
        if (value == null) return 0;
        if (!isSimpleIntegerToken(value)) return new BigDecimal(value).shortValueExact();
        int parsed = Integer.parseInt(value);
        if (parsed < Short.MIN_VALUE || parsed > Short.MAX_VALUE)
            throw new ArithmeticException("Short overflow");
        return (short) parsed;
    }

    public static byte bytePrimitive(JsonReader reader, JsonCodecLimits limits) throws IOException {
        String value = number(reader, limits);
        if (value == null) return 0;
        if (!isSimpleIntegerToken(value)) return new BigDecimal(value).byteValueExact();
        int parsed = Integer.parseInt(value);
        if (parsed < Byte.MIN_VALUE || parsed > Byte.MAX_VALUE)
            throw new ArithmeticException("Byte overflow");
        return (byte) parsed;
    }

    public static double doublePrimitive(JsonReader reader, JsonCodecLimits limits) throws IOException {
        String token = number(reader, limits);
        if (token == null) return 0D;
        double value = Double.parseDouble(token);
        if (!Double.isFinite(value)) throw new IOException("Non-finite JSON number");
        return value;
    }

    public static float floatPrimitive(JsonReader reader, JsonCodecLimits limits) throws IOException {
        String token = number(reader, limits);
        if (token == null) return 0F;
        float value = Float.parseFloat(token);
        if (!Float.isFinite(value)) throw new IOException("Non-finite JSON number");
        return value;
    }

    public static boolean booleanPrimitive(JsonReader reader, JsonCodecLimits limits) throws IOException {
        return !isNull(reader) && reader.nextBoolean();
    }

    public static char charPrimitive(JsonReader reader, JsonCodecLimits limits) throws IOException {
        Character c = character(reader, limits);
        return c == null ? '\0' : c.charValue();
    }

    public static Double doubleValue(JsonReader reader, JsonCodecLimits limits) throws IOException {
        String token = number(reader, limits);
        if (token == null) return null;
        double value = Double.parseDouble(token);
        if (!Double.isFinite(value)) throw new IOException("Non-finite JSON number");
        return value;
    }

    public static Float floatValue(JsonReader reader, JsonCodecLimits limits) throws IOException {
        String token = number(reader, limits);
        if (token == null) return null;
        float value = Float.parseFloat(token);
        if (!Float.isFinite(value)) throw new IOException("Non-finite JSON number");
        return value;
    }

    public static Boolean bool(JsonReader reader, JsonCodecLimits limits) throws IOException {
        return isNull(reader) ? null : reader.nextBoolean();
    }

    private static boolean fractional(String value) {
        return value.indexOf('.') >= 0 || value.indexOf('e') >= 0 || value.indexOf('E') >= 0;
    }

    public static <T> T mappedString(
            JsonReader reader, JsonCodecLimits limits, Function<String, T> decode)
            throws IOException {
        String value = string(reader, limits);
        return value == null ? null : decode.apply(value);
    }

    public static void bool(JsonWriter writer, Boolean value, JsonCodecLimits limits)
            throws IOException {
        writer.value(value);
    }

    public static void bool(JsonWriter writer, boolean value, JsonCodecLimits limits)
            throws IOException {
        writer.value(value);
    }

    public static void character(JsonWriter writer, Character value, JsonCodecLimits limits)
            throws IOException {
        string(writer, value == null ? null : value.toString(), limits);
    }

    public static Character character(JsonReader reader, JsonCodecLimits limits)
            throws IOException {
        String value = string(reader, limits);
        if (value == null) return null;
        if (value.length() != 1) throw new IOException("Expected one JSON character");
        return value.charAt(0);
    }

    public static void number(JsonWriter writer, Number value, JsonCodecLimits limits)
            throws IOException {
        numberToken(value, limits);
        writer.value(value);
    }

    static String numberToken(Number value, JsonCodecLimits limits) throws IOException {
        if (value != null) {
            // Bound magnitude before decimal conversion can allocate a huge temporary string.
            long bits = 4L * limits.maxNumberDigits();
            if (value instanceof BigInteger integer && integer.bitLength() > bits
                    || value instanceof BigDecimal decimal
                            && ((decimal.precision() > 18 && decimal.unscaledValue().bitLength() > bits)
                                    || Math.abs((long) decimal.scale())
                                            > 2L * limits.maxNumberDigits())
                    || value instanceof Double d && !Double.isFinite(d)
                    || value instanceof Float f && !Float.isFinite(f))
                throw new IOException("Invalid or oversized JSON number");
            String token = value.toString();
            if (token.length() > limits.maxNumberDigits())
                throw new IOException("JSON number budget exceeded");
            boundedExponent(token, limits);
            return token;
        }
        return null;
    }

    public static void number(JsonWriter writer, long value, JsonCodecLimits limits)
            throws IOException {
        if (limits.maxNumberDigits() < 20
                && Long.toString(value).length() > limits.maxNumberDigits())
            throw new IOException("JSON number budget exceeded");
        writer.value(value);
    }

    public static void number(JsonWriter writer, double value, JsonCodecLimits limits)
            throws IOException {
        validDouble(value, limits);
        writer.value(value);
    }

    private static void validDouble(double value, JsonCodecLimits limits) throws IOException {
        if (!Double.isFinite(value)) throw new IOException("Invalid or oversized JSON number");
        if (limits.maxNumberDigits() < 325) {
            String token = Double.toString(value);
            if (token.length() > limits.maxNumberDigits())
                throw new IOException("JSON number budget exceeded");
            boundedExponent(token, limits);
        }
    }

    public static void number(JsonWriter writer, float value, JsonCodecLimits limits)
            throws IOException {
        validFloat(value, limits);
        writer.value(value);
    }

    private static void validFloat(float value, JsonCodecLimits limits) throws IOException {
        if (!Float.isFinite(value)) throw new IOException("Invalid or oversized JSON number");
        if (limits.maxNumberDigits() < 46) {
            String token = Float.toString(value);
            if (token.length() > limits.maxNumberDigits())
                throw new IOException("JSON number budget exceeded");
            boundedExponent(token, limits);
        }
    }

    public static <T> List<T> list(JsonReader reader, JsonCodecLimits limits, Reader<T> decoder)
            throws IOException {
        if (isNull(reader)) return null;
        reader.beginArray();
        List<T> result = new ArrayList<>();
        while (reader.hasNext()) {
            if (result.size() >= limits.maxArrayElements())
                throw new IOException("JSON array element budget exceeded");
            result.add(decoder.read(reader, limits));
        }
        reader.endArray();
        return result;
    }

    public static <T> void list(
            JsonWriter writer, List<T> values, JsonCodecLimits limits, Writer<T> encoder)
            throws IOException {
        if (values == null) {
            writer.nullValue();
            return;
        }
        if (values.size() > limits.maxArrayElements())
            throw new IOException("JSON array element budget exceeded");
        writer.beginArray();
        for (T value : values) encoder.write(writer, value, limits);
        writer.endArray();
    }

    public static <T> Map<String, T> map(
            JsonReader reader, JsonCodecLimits limits, Reader<T> decoder) throws IOException {
        if (isNull(reader)) return null;
        reader.beginObject();
        Map<String, T> result = new LinkedHashMap<>();
        int count = 0;
        while (reader.hasNext()) {
            if (++count > limits.maxArrayElements())
                throw new IOException("JSON map entry budget exceeded");
            String key = reader.nextName();
            validString(key, limits);
            result.put(key, decoder.read(reader, limits));
        }
        reader.endObject();
        return result;
    }

    public static <T> void map(
            JsonWriter writer, Map<String, T> values, JsonCodecLimits limits, Writer<T> encoder)
            throws IOException {
        if (values == null) {
            writer.nullValue();
            return;
        }
        if (values.size() > limits.maxArrayElements())
            throw new IOException("JSON map entry budget exceeded");
        writer.beginObject();
        for (Map.Entry<String, T> entry : values.entrySet()) {
            validString(Objects.requireNonNull(entry.getKey(), "JSON map key"), limits);
            writer.name(entry.getKey());
            encoder.write(writer, entry.getValue(), limits);
        }
        writer.endObject();
    }

    @FunctionalInterface
    public interface TokenWriter<T> {
        void write(JsonTokenWriter writer, T value, JsonCodecLimits limits) throws IOException;
    }

    @FunctionalInterface
    public interface TokenReader<T> {
        T read(JsonTokenReader reader, JsonCodecLimits limits) throws IOException;
    }

    public static String string(JsonTokenReader reader, JsonCodecLimits limits) throws IOException {
        return reader.nextStringOrNull();
    }

    public static BigDecimal decimal(JsonTokenReader reader, JsonCodecLimits limits) throws IOException {
        return reader.nextBigDecimalOrNull();
    }

    public static BigInteger bigInteger(JsonTokenReader reader, JsonCodecLimits limits) throws IOException {
        return reader.nextBigIntegerOrNull();
    }

    public static Long longValue(JsonTokenReader reader, JsonCodecLimits limits) throws IOException {
        return reader.nextLongOrNull();
    }

    public static Integer integer(JsonTokenReader reader, JsonCodecLimits limits) throws IOException {
        return reader.nextIntegerOrNull();
    }

    public static Short shortValue(JsonTokenReader reader, JsonCodecLimits limits) throws IOException {
        return reader.nextShortOrNull();
    }

    public static Byte byteValue(JsonTokenReader reader, JsonCodecLimits limits) throws IOException {
        return reader.nextByteOrNull();
    }

    public static Double doubleValue(JsonTokenReader reader, JsonCodecLimits limits) throws IOException {
        return reader.nextDoubleOrNull();
    }

    public static Float floatValue(JsonTokenReader reader, JsonCodecLimits limits) throws IOException {
        return reader.nextFloatOrNull();
    }

    public static Boolean bool(JsonTokenReader reader, JsonCodecLimits limits) throws IOException {
        return reader.nextBooleanOrNull();
    }

    public static Character character(JsonTokenReader reader, JsonCodecLimits limits) throws IOException {
        String value = reader.nextStringOrNull();
        if (value == null) return null;
        if (value.length() != 1) throw new IOException("Expected one JSON character");
        return value.charAt(0);
    }

    public static int intPrimitive(JsonTokenReader reader, JsonCodecLimits limits) throws IOException {
        return reader.nextIntPrimitive();
    }

    public static long longPrimitive(JsonTokenReader reader, JsonCodecLimits limits) throws IOException {
        return reader.nextLongPrimitive();
    }

    public static short shortPrimitive(JsonTokenReader reader, JsonCodecLimits limits) throws IOException {
        return reader.nextShortPrimitive();
    }

    public static byte bytePrimitive(JsonTokenReader reader, JsonCodecLimits limits) throws IOException {
        return reader.nextBytePrimitive();
    }

    public static double doublePrimitive(JsonTokenReader reader, JsonCodecLimits limits) throws IOException {
        return reader.nextDoublePrimitive();
    }

    public static float floatPrimitive(JsonTokenReader reader, JsonCodecLimits limits) throws IOException {
        return reader.nextFloatPrimitive();
    }

    public static boolean booleanPrimitive(JsonTokenReader reader, JsonCodecLimits limits) throws IOException {
        return reader.nextBooleanPrimitive();
    }

    public static char charPrimitive(JsonTokenReader reader, JsonCodecLimits limits) throws IOException {
        Character c = character(reader, limits);
        return c == null ? '\0' : c.charValue();
    }

    public static <T> T mappedString(
            JsonTokenReader reader, JsonCodecLimits limits, Function<String, T> decode)
            throws IOException {
        String value = reader.nextStringOrNull();
        return value == null ? null : decode.apply(value);
    }

    public static <E extends Enum<E>> E enumValue(
            JsonTokenReader reader, JsonCodecLimits limits, E[] values) throws IOException {
        return reader.nextEnumOrNull(values);
    }

    public static java.util.UUID uuid(JsonTokenReader reader, JsonCodecLimits limits) throws IOException {
        return reader.nextUuidOrNull();
    }

    public static java.time.Instant instant(JsonTokenReader reader, JsonCodecLimits limits) throws IOException {
        return reader.nextInstantOrNull();
    }

    public static java.time.LocalDate localDate(JsonTokenReader reader, JsonCodecLimits limits) throws IOException {
        return reader.nextLocalDateOrNull();
    }

    public static java.time.LocalTime localTime(JsonTokenReader reader, JsonCodecLimits limits) throws IOException {
        return reader.nextLocalTimeOrNull();
    }

    public static java.time.LocalDateTime localDateTime(JsonTokenReader reader, JsonCodecLimits limits) throws IOException {
        return reader.nextLocalDateTimeOrNull();
    }

    public static java.time.OffsetDateTime offsetDateTime(JsonTokenReader reader, JsonCodecLimits limits) throws IOException {
        return reader.nextOffsetDateTimeOrNull();
    }

    public static <T> List<T> list(JsonTokenReader reader, JsonCodecLimits limits, TokenReader<T> decoder)
            throws IOException {
        if (reader.isNull()) return null;
        reader.beginArray();
        List<T> result = new ArrayList<>();
        while (reader.hasNextInArray()) {
            if (result.size() >= limits.maxArrayElements())
                throw new IOException("JSON array element budget exceeded");
            result.add(decoder.read(reader, limits));
            reader.afterArrayElement();
        }
        reader.endArray();
        return result;
    }

    public static <T> Map<String, T> map(
            JsonTokenReader reader, JsonCodecLimits limits, TokenReader<T> decoder) throws IOException {
        if (reader.isNull()) return null;
        reader.beginObject();
        Map<String, T> result = new LinkedHashMap<>();
        int count = 0;
        while (reader.hasNextInObject()) {
            if (++count > limits.maxArrayElements())
                throw new IOException("JSON map entry budget exceeded");
            String key = reader.nextName();
            result.put(key, decoder.read(reader, limits));
            reader.afterObjectValue();
        }
        reader.endObject();
        return result;
    }

    public static void string(JsonTokenWriter writer, String value, JsonCodecLimits limits)
            throws IOException {
        JsonStrings.write(writer, value, limits);
    }

    /** Fast path for pre-validated ASCII string values (UUID, ISO-8601 temporals). */
    public static void trustedAsciiString(JsonTokenWriter writer, String value, JsonCodecLimits limits)
            throws IOException {
        if (value != null && value.length() > limits.maxDocumentChars()) {
            throw new IOException("JSON string budget exceeded");
        }
        writer.trustedAsciiString(value);
    }

    public static void uuid(JsonTokenWriter writer, java.util.UUID value, JsonCodecLimits limits)
            throws IOException {
        writer.value(value);
    }

    public static void instant(JsonTokenWriter writer, java.time.Instant value, JsonCodecLimits limits)
            throws IOException {
        writer.value(value);
    }

    public static void localDate(JsonTokenWriter writer, java.time.LocalDate value, JsonCodecLimits limits)
            throws IOException {
        writer.value(value);
    }

    public static void localTime(JsonTokenWriter writer, java.time.LocalTime value, JsonCodecLimits limits)
            throws IOException {
        writer.value(value);
    }

    public static void localDateTime(JsonTokenWriter writer, java.time.LocalDateTime value, JsonCodecLimits limits)
            throws IOException {
        writer.value(value);
    }

    public static void offsetDateTime(JsonTokenWriter writer, java.time.OffsetDateTime value, JsonCodecLimits limits)
            throws IOException {
        writer.value(value);
    }

    /** Pre-quotes plain ASCII enum names once at class initialization; returns {@code null} if any constant needs escaping. */
    public static String[] preQuoteEnumConstants(Enum<?>[] constants) {
        String[] quoted = new String[constants.length];
        for (int i = 0; i < constants.length; i++) {
            String name = constants[i].name();
            for (int j = 0; j < name.length(); j++) {
                char c = name.charAt(j);
                if (c < 0x20 || c >= 0x7F || c == '"' || c == '\\') {
                    return null;
                }
            }
            quoted[i] = "\"" + name + "\"";
        }
        return quoted;
    }

    /** Emits an enum constant using a pre-quoted ASCII lookup table when available. */
    public static void enumValue(
            JsonTokenWriter writer, Enum<?> value, String[] prequoted, JsonCodecLimits limits)
            throws IOException {
        if (value == null) {
            writer.nullValue();
            return;
        }
        if (prequoted != null) {
            String literal = prequoted[value.ordinal()];
            if (literal.length() - 2 > limits.maxDocumentChars()) {
                throw new IOException("JSON string budget exceeded");
            }
            writer.trustedPreQuotedString(literal);
            return;
        }
        JsonStrings.write(writer, value.name(), limits);
    }

    public static void bool(JsonTokenWriter writer, Boolean value, JsonCodecLimits limits)
            throws IOException {
        writer.value(value);
    }

    public static void bool(JsonTokenWriter writer, boolean value, JsonCodecLimits limits)
            throws IOException {
        writer.value(value);
    }

    public static void character(JsonTokenWriter writer, Character value, JsonCodecLimits limits)
            throws IOException {
        string(writer, value == null ? null : value.toString(), limits);
    }

    public static void number(JsonTokenWriter writer, Number value, JsonCodecLimits limits)
            throws IOException {
        writer.value(value, limits);
    }

    public static void number(JsonTokenWriter writer, long value, JsonCodecLimits limits)
            throws IOException {
        writer.value(value);
    }

    public static void number(JsonTokenWriter writer, double value, JsonCodecLimits limits)
            throws IOException {
        if (!Double.isFinite(value)) throw new IOException("Invalid or oversized JSON number");
        String token = Double.toString(value);
        if (limits.maxNumberDigits() < 325) {
            if (token.length() > limits.maxNumberDigits())
                throw new IOException("JSON number budget exceeded");
            boundedExponent(token, limits);
        }
        writer.trustedNumber(token);
    }

    public static void number(JsonTokenWriter writer, float value, JsonCodecLimits limits)
            throws IOException {
        if (!Float.isFinite(value)) throw new IOException("Invalid or oversized JSON number");
        String token = Float.toString(value);
        if (limits.maxNumberDigits() < 46) {
            if (token.length() > limits.maxNumberDigits())
                throw new IOException("JSON number budget exceeded");
            boundedExponent(token, limits);
        }
        writer.trustedNumber(token);
    }

    public static <T> void list(
            JsonTokenWriter writer, List<T> values, JsonCodecLimits limits, TokenWriter<T> encoder)
            throws IOException {
        if (values == null) {
            writer.nullValue();
            return;
        }
        if (values.size() > limits.maxArrayElements())
            throw new IOException("JSON array element budget exceeded");
        writer.beginArray();
        for (T value : values) encoder.write(writer, value, limits);
        writer.endArray();
    }

    public static <T> void map(
            JsonTokenWriter writer,
            Map<String, T> values,
            JsonCodecLimits limits,
            TokenWriter<T> encoder)
            throws IOException {
        if (values == null) {
            writer.nullValue();
            return;
        }
        if (values.size() > limits.maxArrayElements())
            throw new IOException("JSON map entry budget exceeded");
        writer.beginObject();
        for (var entry : values.entrySet()) {
            validString(Objects.requireNonNull(entry.getKey(), "JSON map key"), limits);
            writer.name(entry.getKey());
            encoder.write(writer, entry.getValue(), limits);
        }
        writer.endObject();
    }
}
