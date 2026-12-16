package com.reactor.cachedb.core.model;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;

/** Scalar JDBC conversions used by compile-time source record bindings. No reflection. */
public final class SourceValues {
    private SourceValues() {}

    public static <V> V read(Map<String, Object> row, String column, Class<V> type) {
        Object value = row.get(column);
        if (value == null) {
            if (!row.containsKey(column))
                throw new IllegalArgumentException("Missing source column: " + column);
            return null;
        }
        return convert(value, column, type);
    }

    /** Direct value conversion avoiding Map lookups when column ordinals are pre-resolved. */
    public static <V> V convert(Object value, String column, Class<V> type) {
        if (value == null) return null;
        if (type.isInstance(value) && type != Float.class) return type.cast(value);
        Object converted;
        if (type == String.class) converted = value.toString();
        else if (type == UUID.class && value instanceof byte[] bytes) {
            if (bytes.length != 16)
                throw new IllegalArgumentException("UUID requires 16 bytes: " + column);
            var buffer = java.nio.ByteBuffer.wrap(bytes);
            converted = new UUID(buffer.getLong(), buffer.getLong());
        } else if (type == UUID.class) converted = UUID.fromString(value.toString());
        else if (type == Boolean.class && value instanceof Number number) {
            int flag = exactInt(number);
            if (flag != 0 && flag != 1)
                throw new IllegalArgumentException("Expected boolean 0/1: " + column);
            converted = flag == 1;
        } else if (value instanceof Number number && type == Integer.class)
            converted = exactInt(number);
        else if (value instanceof Number number && type == Long.class)
            converted = exactLong(number);
        else if (value instanceof Number number && type == Short.class)
            converted = exactShort(number);
        else if (value instanceof Number number && type == Byte.class)
            converted = exactByte(number);
        else if (value instanceof Number number && type == BigInteger.class)
            converted = exactBigInteger(number);
        else if (value instanceof Number number && type == Float.class) {
            float result = number.floatValue();
            if (!Float.isFinite(result)
                    || (result == 0f && !isZeroNumber(number)))
                throw new ArithmeticException("Float overflow or underflow: " + column);
            converted = result;
        } else if (value instanceof Number number && type == Double.class)
            converted = number.doubleValue();
        else if (value instanceof Number number && type == BigDecimal.class)
            converted = toBigDecimal(number);
        else if (value instanceof Timestamp timestamp && type == LocalDateTime.class)
            converted = timestamp.toLocalDateTime();
        else if (value instanceof Timestamp timestamp && type == Instant.class)
            converted = timestamp.toInstant();
        else if (value instanceof Timestamp timestamp && type == OffsetDateTime.class)
            converted = timestamp.toInstant().atOffset(ZoneOffset.UTC);
        else if (value instanceof Instant instant && type == OffsetDateTime.class)
            converted = instant.atOffset(ZoneOffset.UTC);
        else if (value instanceof String text && type == OffsetDateTime.class)
            converted = OffsetDateTime.parse(text);
        else if (value instanceof java.sql.Time time && type == LocalTime.class)
            converted = time.toLocalTime();
        else if (value instanceof Timestamp time && type == LocalTime.class)
            converted = time.toLocalDateTime().toLocalTime();
        else if (value instanceof java.sql.Date date && type == LocalDate.class)
            converted = date.toLocalDate();
        else
            throw new IllegalArgumentException(
                    "Unsupported source value type for column: " + column);
        return type.cast(converted);
    }

    private static int exactInt(Number number) {
        if (number instanceof Integer i) return i;
        if (number instanceof Short s) return s.intValue();
        if (number instanceof Byte b) return b.intValue();
        if (number instanceof Long l) return Math.toIntExact(l);
        if (number instanceof BigDecimal bd) return bd.intValueExact();
        if (number instanceof BigInteger bi) return bi.intValueExact();
        return new BigDecimal(number.toString()).intValueExact();
    }

    private static long exactLong(Number number) {
        if (number instanceof Long l) return l;
        if (number instanceof Integer i) return i.longValue();
        if (number instanceof Short s) return s.longValue();
        if (number instanceof Byte b) return b.longValue();
        if (number instanceof BigDecimal bd) return bd.longValueExact();
        if (number instanceof BigInteger bi) return bi.longValueExact();
        return new BigDecimal(number.toString()).longValueExact();
    }

    private static short exactShort(Number number) {
        if (number instanceof Short s) return s;
        if (number instanceof Byte b) return b.shortValue();
        if (number instanceof Integer i) {
            if (i < Short.MIN_VALUE || i > Short.MAX_VALUE) throw new ArithmeticException("Short overflow");
            return i.shortValue();
        }
        if (number instanceof Long l) {
            if (l < Short.MIN_VALUE || l > Short.MAX_VALUE) throw new ArithmeticException("Short overflow");
            return l.shortValue();
        }
        if (number instanceof BigDecimal bd) return bd.shortValueExact();
        if (number instanceof BigInteger bi) return bi.shortValueExact();
        return new BigDecimal(number.toString()).shortValueExact();
    }

    private static byte exactByte(Number number) {
        if (number instanceof Byte b) return b;
        if (number instanceof Integer i) {
            if (i < Byte.MIN_VALUE || i > Byte.MAX_VALUE) throw new ArithmeticException("Byte overflow");
            return i.byteValue();
        }
        if (number instanceof Short s) {
            if (s < Byte.MIN_VALUE || s > Byte.MAX_VALUE) throw new ArithmeticException("Byte overflow");
            return s.byteValue();
        }
        if (number instanceof Long l) {
            if (l < Byte.MIN_VALUE || l > Byte.MAX_VALUE) throw new ArithmeticException("Byte overflow");
            return l.byteValue();
        }
        if (number instanceof BigDecimal bd) return bd.byteValueExact();
        if (number instanceof BigInteger bi) return bi.byteValueExact();
        return new BigDecimal(number.toString()).byteValueExact();
    }

    private static BigInteger exactBigInteger(Number number) {
        if (number instanceof BigInteger bi) return bi;
        if (number instanceof Long l) return BigInteger.valueOf(l);
        if (number instanceof Integer i) return BigInteger.valueOf(i);
        if (number instanceof Short s) return BigInteger.valueOf(s);
        if (number instanceof Byte b) return BigInteger.valueOf(b);
        if (number instanceof BigDecimal bd) return bd.toBigIntegerExact();
        return new BigDecimal(number.toString()).toBigIntegerExact();
    }

    private static BigDecimal toBigDecimal(Number number) {
        if (number instanceof BigDecimal bd) return bd;
        if (number instanceof Long l) return BigDecimal.valueOf(l);
        if (number instanceof Integer i) return BigDecimal.valueOf(i);
        if (number instanceof Short s) return BigDecimal.valueOf(s);
        if (number instanceof Byte b) return BigDecimal.valueOf(b);
        if (number instanceof BigInteger bi) return new BigDecimal(bi);
        return new BigDecimal(number.toString());
    }

    private static boolean isZeroNumber(Number number) {
        if (number instanceof BigDecimal bd) return bd.signum() == 0;
        if (number instanceof BigInteger bi) return bi.signum() == 0;
        if (number instanceof Double d) return d == 0.0d;
        if (number instanceof Float f) return f == 0.0f;
        if (number instanceof Long l) return l == 0L;
        if (number instanceof Integer i) return i == 0;
        return new BigDecimal(number.toString()).signum() == 0;
    }

    /** The generated resolver performs enum lookup without reflective enum discovery. */
    public static <E> E readEnum(
            Map<String, Object> row, String column, Function<String, E> enumResolver) {
        Objects.requireNonNull(enumResolver, "enumResolver");
        if (!row.containsKey(column))
            throw new IllegalArgumentException("Missing source column: " + column);
        return convertEnum(row.get(column), column, enumResolver);
    }

    /** Direct enum conversion avoiding Map lookups when column ordinals are pre-resolved. */
    public static <E> E convertEnum(
            Object value, String column, Function<String, E> enumResolver) {
        Objects.requireNonNull(enumResolver, "enumResolver");
        if (value == null) return null;
        return enumResolver.apply(value instanceof Enum<?> e ? e.name() : value.toString());
    }
}
