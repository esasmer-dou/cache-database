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
        if (encodedValue != null && encodedValue.isEmpty() && "java.lang.String".equals(javaTypeName)) {
            if (emptyStringPolicy == OracleWriteBehindOptions.EmptyStringPolicy.REJECT) {
                throw new SQLException(
                        "Oracle converts an empty character value to NULL; configure NORMALIZE_TO_NULL explicitly or avoid empty strings",
                        "CDB03"
                );
            }
            statement.setNull(parameterIndex, Types.VARCHAR);
            return;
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
