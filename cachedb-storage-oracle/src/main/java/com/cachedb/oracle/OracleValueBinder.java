package com.reactor.cachedb.oracle;

import com.reactor.cachedb.jdbc.JdbcWriteBehindSupport;

import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;

final class OracleValueBinder {
    private OracleValueBinder() {
    }

    static void bind(
            PreparedStatement statement,
            int parameterIndex,
            String encodedValue,
            String javaTypeName,
            OracleWriteBehindOptions.EmptyStringPolicy emptyStringPolicy
    ) throws SQLException {
        JdbcWriteBehindSupport.ColumnKind kind = javaTypeName == null
                ? null
                : JdbcWriteBehindSupport.ColumnKind.fromTypeName(javaTypeName);
        bind(statement, parameterIndex, encodedValue, kind, javaTypeName, emptyStringPolicy);
    }

    static void bind(
            PreparedStatement statement,
            int parameterIndex,
            String encodedValue,
            JdbcWriteBehindSupport.ColumnKind kind,
            String javaTypeName,
            OracleWriteBehindOptions.EmptyStringPolicy emptyStringPolicy
    ) throws SQLException {
        boolean isString = kind == JdbcWriteBehindSupport.ColumnKind.STRING
                && "java.lang.String".equals(javaTypeName);
        if (encodedValue != null && encodedValue.isEmpty() && isString) {
            if (emptyStringPolicy == OracleWriteBehindOptions.EmptyStringPolicy.REJECT) {
                throw new SQLException(
                        "Oracle converts an empty character value to NULL; configure NORMALIZE_TO_NULL explicitly or avoid empty strings",
                        "CDB03"
                );
            }
            statement.setNull(parameterIndex, Types.VARCHAR);
            return;
        }
        if (encodedValue == null) {
            statement.setNull(parameterIndex, kind != null ? sqlTypeFor(kind, javaTypeName) : sqlTypeFor(javaTypeName));
            return;
        }
        if (kind != null && javaTypeName != null) {
            switch (kind) {
                case STRING -> {
                    if ("java.lang.String".equals(javaTypeName)) {
                        statement.setString(parameterIndex, encodedValue);
                        return;
                    }
                }
                case INT -> {
                    statement.setInt(parameterIndex, Integer.parseInt(encodedValue));
                    return;
                }
                case LONG -> {
                    statement.setLong(parameterIndex, Long.parseLong(encodedValue));
                    return;
                }
                case SHORT -> {
                    statement.setShort(parameterIndex, Short.parseShort(encodedValue));
                    return;
                }
                case BYTE -> {
                    statement.setByte(parameterIndex, Byte.parseByte(encodedValue));
                    return;
                }
                case DOUBLE -> {
                    statement.setDouble(parameterIndex, Double.parseDouble(encodedValue));
                    return;
                }
                case FLOAT -> {
                    statement.setFloat(parameterIndex, Float.parseFloat(encodedValue));
                    return;
                }
                case BOOLEAN -> {
                    statement.setInt(parameterIndex, Boolean.parseBoolean(encodedValue) ? 1 : 0);
                    return;
                }
                case BIG_DECIMAL -> {
                    statement.setBigDecimal(parameterIndex, new java.math.BigDecimal(encodedValue));
                    return;
                }
                case INSTANT -> {
                    statement.setObject(parameterIndex, OffsetDateTime.ofInstant(Instant.parse(encodedValue), ZoneOffset.UTC));
                    return;
                }
                case OFFSET_DATE_TIME -> {
                    statement.setObject(parameterIndex, OffsetDateTime.parse(encodedValue));
                    return;
                }
                case LOCAL_DATE -> {
                    statement.setObject(parameterIndex, java.time.LocalDate.parse(encodedValue));
                    return;
                }
                case LOCAL_DATE_TIME -> {
                    statement.setObject(parameterIndex, java.time.LocalDateTime.parse(encodedValue));
                    return;
                }
            }
        }
        Object value = JdbcWriteBehindSupport.convertValue(encodedValue, javaTypeName);
        if (value == null) {
            statement.setNull(parameterIndex, sqlTypeFor(javaTypeName));
            return;
        }
        if (value instanceof Boolean booleanValue) {
            statement.setInt(parameterIndex, booleanValue ? 1 : 0);
            return;
        }
        if (value instanceof Instant instant) {
            statement.setObject(parameterIndex, OffsetDateTime.ofInstant(instant, ZoneOffset.UTC));
            return;
        }
        statement.setObject(parameterIndex, value);
    }

    private static int sqlTypeFor(JdbcWriteBehindSupport.ColumnKind kind, String rawTypeName) {
        return switch (kind) {
            case BYTE, SHORT, INT, BOOLEAN -> Types.INTEGER;
            case LONG -> Types.BIGINT;
            case FLOAT -> Types.FLOAT;
            case DOUBLE -> Types.DOUBLE;
            case BIG_DECIMAL -> Types.NUMERIC;
            case LOCAL_DATE -> Types.DATE;
            case LOCAL_DATE_TIME -> Types.TIMESTAMP;
            case INSTANT, OFFSET_DATE_TIME -> Types.TIMESTAMP_WITH_TIMEZONE;
            case STRING -> "java.time.LocalTime".equals(rawTypeName) ? Types.TIME : Types.VARCHAR;
        };
    }

    private static int sqlTypeFor(String javaTypeName) {
        if (javaTypeName == null) return Types.VARCHAR;
        return switch (javaTypeName) {
            case "byte", "java.lang.Byte", "short", "java.lang.Short",
                    "int", "java.lang.Integer", "boolean", "java.lang.Boolean" -> Types.INTEGER;
            case "long", "java.lang.Long" -> Types.BIGINT;
            case "float", "java.lang.Float" -> Types.FLOAT;
            case "double", "java.lang.Double" -> Types.DOUBLE;
            case "java.math.BigDecimal" -> Types.NUMERIC;
            case "java.time.LocalDate" -> Types.DATE;
            case "java.time.LocalTime" -> Types.TIME;
            case "java.time.LocalDateTime" -> Types.TIMESTAMP;
            case "java.time.Instant", "java.time.OffsetDateTime" -> Types.TIMESTAMP_WITH_TIMEZONE;
            default -> Types.VARCHAR;
        };
    }
}
