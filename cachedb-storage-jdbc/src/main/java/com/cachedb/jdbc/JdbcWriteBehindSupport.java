package com.reactor.cachedb.jdbc;

import com.reactor.cachedb.core.model.OperationType;
import com.reactor.cachedb.core.queue.QueuedWriteOperation;
import com.reactor.cachedb.core.registry.EntityRegistry;

import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

public final class JdbcWriteBehindSupport {

    private static final byte DRIVER_OTHER = 0;
    private static final byte DRIVER_POSTGRES = 1;
    private static final byte DRIVER_MSSQL = 2;
    private static final byte DRIVER_ORACLE = 3;
    private static final byte DRIVER_WRAPPER = 4;
    private static final java.util.concurrent.ConcurrentHashMap<Class<?>, Byte> DRIVER_CLASS_CACHE =
            new java.util.concurrent.ConcurrentHashMap<>(16);

    private JdbcWriteBehindSupport() {
    }

    /**
     * Lock-free driver-family classification keyed by concrete {@link Class}. Direct driver
     * connections skip {@code connection.getMetaData()} completely; pooled wrappers unwrap once via
     * metadata and classify the physical connection's class without any global lock.
     */
    public static boolean isRealPostgres(java.sql.Connection connection) {
        return classifyDriver(connection) == DRIVER_POSTGRES;
    }

    public static boolean isRealSqlServer(java.sql.Connection connection) {
        return classifyDriver(connection) == DRIVER_MSSQL;
    }

    public static boolean isRealOracle(java.sql.Connection connection) {
        return classifyDriver(connection) == DRIVER_ORACLE;
    }

    public static java.sql.Connection physicalConnection(java.sql.Connection connection) {
        if (connection == null) return null;
        byte direct = classifyClass(connection.getClass());
        if (direct != DRIVER_WRAPPER) {
            return connection;
        }
        try {
            var md = connection.getMetaData();
            java.sql.Connection physical = md == null ? null : md.getConnection();
            return physical != null ? physical : connection;
        } catch (SQLException | RuntimeException ignored) {
            return connection;
        }
    }

    private static byte classifyDriver(java.sql.Connection connection) {
        if (connection == null) return DRIVER_OTHER;
        byte direct = classifyClass(connection.getClass());
        if (direct != DRIVER_WRAPPER) {
            return direct;
        }
        try {
            var md = connection.getMetaData();
            if (md == null) return DRIVER_OTHER;
            java.sql.Connection physical = md.getConnection();
            if (physical != null && physical != connection) {
                byte phys = classifyClass(physical.getClass());
                if (phys != DRIVER_WRAPPER) {
                    return phys;
                }
            }
            String product = md.getDatabaseProductName();
            if (product != null) {
                String lower = product.toLowerCase(java.util.Locale.ROOT);
                String physName = physical != null ? physical.getClass().getName() : "";
                String connName = connection.getClass().getName();
                if (lower.contains("postgresql") && (physName.contains("postgresql") || connName.contains("postgresql"))) {
                    return DRIVER_POSTGRES;
                }
                if (lower.contains("sql server") && (physName.contains("sqlserver") || connName.contains("sqlserver"))) {
                    return DRIVER_MSSQL;
                }
                if (lower.contains("oracle") && (physName.contains("oracle") || connName.contains("oracle"))) {
                    return DRIVER_ORACLE;
                }
            }
        } catch (SQLException | RuntimeException ignored) {
            // Fall through to DRIVER_OTHER
        }
        return DRIVER_OTHER;
    }

    private static byte classifyClass(Class<?> cls) {
        Byte cached = DRIVER_CLASS_CACHE.get(cls);
        if (cached != null) {
            return cached.byteValue();
        }
        String name = cls.getName();
        byte kind;
        if (name.startsWith("org.postgresql.")) {
            kind = DRIVER_POSTGRES;
        } else if (name.startsWith("com.microsoft.sqlserver.")) {
            kind = DRIVER_MSSQL;
        } else if (name.startsWith("oracle.jdbc.")) {
            kind = DRIVER_ORACLE;
        } else if (name.startsWith("org.h2.")) {
            kind = DRIVER_OTHER;
        } else {
            kind = DRIVER_WRAPPER;
        }
        if (DRIVER_CLASS_CACHE.size() < 128) {
            DRIVER_CLASS_CACHE.putIfAbsent(cls, kind);
        }
        return kind;
    }

    public static String columnValue(QueuedWriteOperation operation, String columnName) {
        return operation.columns().get(columnName);
    }

    public static List<String> orderedColumnValues(QueuedWriteOperation operation, List<Map.Entry<String, String>> entries) {
        ArrayList<String> values = new ArrayList<>(entries.size());
        for (Map.Entry<String, String> entry : entries) {
            values.add(columnValue(operation, entry.getKey()));
        }
        return values;
    }

    public enum ColumnKind {
        STRING(java.sql.Types.VARCHAR),
        INT(java.sql.Types.INTEGER),
        LONG(java.sql.Types.BIGINT),
        BOOLEAN(java.sql.Types.BOOLEAN),
        DOUBLE(java.sql.Types.DOUBLE),
        BIG_DECIMAL(java.sql.Types.DECIMAL),
        FLOAT(java.sql.Types.REAL),
        SHORT(java.sql.Types.SMALLINT),
        BYTE(java.sql.Types.TINYINT),
        INSTANT(java.sql.Types.TIMESTAMP),
        LOCAL_DATE(java.sql.Types.DATE),
        LOCAL_DATE_TIME(java.sql.Types.TIMESTAMP),
        OFFSET_DATE_TIME(java.sql.Types.TIMESTAMP_WITH_TIMEZONE);

        private final int sqlType;

        ColumnKind(int sqlType) {
            this.sqlType = sqlType;
        }

        public int sqlType() {
            return sqlType;
        }

        public static ColumnKind fromTypeName(String typeName) {
            if (typeName == null) {
                return STRING;
            }
            return switch (typeName) {
                case "java.lang.String" -> STRING;
                case "int", "java.lang.Integer" -> INT;
                case "long", "java.lang.Long" -> LONG;
                case "boolean", "java.lang.Boolean" -> BOOLEAN;
                case "double", "java.lang.Double" -> DOUBLE;
                case "java.math.BigDecimal" -> BIG_DECIMAL;
                case "float", "java.lang.Float" -> FLOAT;
                case "short", "java.lang.Short" -> SHORT;
                case "byte", "java.lang.Byte" -> BYTE;
                case "java.time.Instant" -> INSTANT;
                case "java.time.LocalDate" -> LOCAL_DATE;
                case "java.time.LocalDateTime" -> LOCAL_DATE_TIME;
                case "java.time.OffsetDateTime" -> OFFSET_DATE_TIME;
                default -> STRING;
            };
        }
    }

    public static ColumnKind[] resolveColumnKinds(
            EntityRegistry entityRegistry,
            QueuedWriteOperation template,
            List<String> columnNames) {
        Map<String, String> types =
                entityRegistry == null
                        ? Map.of()
                        : entityRegistry
                                .find(template.entityName())
                                .map(binding -> binding.metadata().columnTypes())
                                .orElse(Map.of());
        String versionColumn = template.versionColumn();
        ColumnKind[] kinds = new ColumnKind[columnNames.size()];
        for (int i = 0; i < columnNames.size(); i++) {
            String columnName = columnNames.get(i);
            if (versionColumn != null && versionColumn.equals(columnName)) {
                kinds[i] = ColumnKind.LONG;
            } else {
                kinds[i] = ColumnKind.fromTypeName(types.get(columnName));
            }
        }
        return kinds;
    }

    public static void bindTypedValue(
            PreparedStatement statement,
            int parameterIndex,
            String value,
            ColumnKind kind) throws SQLException {
        if (value == null) {
            statement.setNull(parameterIndex, kind.sqlType());
            return;
        }
        switch (kind) {
            case STRING -> statement.setString(parameterIndex, value);
            case INT -> statement.setInt(parameterIndex, Integer.parseInt(value));
            case LONG -> statement.setLong(parameterIndex, Long.parseLong(value));
            case BOOLEAN -> statement.setBoolean(parameterIndex, Boolean.parseBoolean(value));
            case DOUBLE -> statement.setDouble(parameterIndex, Double.parseDouble(value));
            case BIG_DECIMAL -> statement.setBigDecimal(parameterIndex, new BigDecimal(value));
            case FLOAT -> statement.setFloat(parameterIndex, Float.parseFloat(value));
            case SHORT -> statement.setShort(parameterIndex, Short.parseShort(value));
            case BYTE -> statement.setByte(parameterIndex, Byte.parseByte(value));
            case INSTANT -> statement.setTimestamp(parameterIndex, java.sql.Timestamp.from(Instant.parse(value)));
            case LOCAL_DATE -> statement.setDate(parameterIndex, java.sql.Date.valueOf(LocalDate.parse(value)));
            case LOCAL_DATE_TIME -> statement.setTimestamp(parameterIndex, java.sql.Timestamp.valueOf(LocalDateTime.parse(value)));
            case OFFSET_DATE_TIME -> statement.setObject(parameterIndex, OffsetDateTime.parse(value));
        }
    }

    public static void bindUpsert(
            PreparedStatement statement,
            QueuedWriteOperation operation,
            EntityRegistry entityRegistry,
            List<Map.Entry<String, String>> entries
    ) throws SQLException {
        Map<String, String> types =
                entityRegistry == null
                        ? Map.of()
                        : entityRegistry
                                .find(operation.entityName())
                                .map(binding -> binding.metadata().columnTypes())
                                .orElse(Map.of());
        String versionColumn = operation.versionColumn();
        for (int i = 0; i < entries.size(); i++) {
            String key = entries.get(i).getKey();
            String value = operation.columns().get(key);
            ColumnKind kind =
                    versionColumn != null && versionColumn.equals(key)
                            ? ColumnKind.LONG
                            : ColumnKind.fromTypeName(types.get(key));
            if (kind == ColumnKind.INSTANT || kind == ColumnKind.LOCAL_DATE || kind == ColumnKind.LOCAL_DATE_TIME) {
                if (value == null) {
                    statement.setNull(i + 1, kind.sqlType());
                } else {
                    statement.setObject(i + 1, convertValue(value, types.getOrDefault(key, "java.lang.String")));
                }
            } else {
                bindTypedValue(statement, i + 1, value, kind);
            }
        }
    }

    public static Object convertValue(String value, String typeName) {
        if (value == null) {
            return null;
        }

        return switch (typeName) {
            case "java.lang.String" -> value;
            case "int", "java.lang.Integer" -> Integer.valueOf(value);
            case "long", "java.lang.Long" -> Long.valueOf(value);
            case "boolean", "java.lang.Boolean" -> Boolean.valueOf(value);
            case "double", "java.lang.Double" -> Double.valueOf(value);
            case "java.math.BigDecimal" -> new BigDecimal(value);
            case "float", "java.lang.Float" -> Float.valueOf(value);
            case "short", "java.lang.Short" -> Short.valueOf(value);
            case "byte", "java.lang.Byte" -> Byte.valueOf(value);
            case "java.time.Instant" -> Instant.parse(value);
            case "java.time.LocalDate" -> LocalDate.parse(value);
            case "java.time.LocalDateTime" -> LocalDateTime.parse(value);
            case "java.time.OffsetDateTime" -> OffsetDateTime.parse(value);
            default -> value;
        };
    }

    public static String columnType(EntityRegistry entityRegistry, QueuedWriteOperation operation, String columnName) {
        if (operation.versionColumn() != null && operation.versionColumn().equals(columnName)) {
            return "java.lang.Long";
        }
        if (entityRegistry == null) {
            return "java.lang.String";
        }
        return entityRegistry.find(operation.entityName())
                .map(binding -> binding.metadata().columnTypes().get(columnName))
                .orElse("java.lang.String");
    }

    public static List<List<QueuedWriteOperation>> partitionDistinctIdentityBatches(
            Collection<QueuedWriteOperation> operations,
            int rowLimitOverride
    ) {
        int rowLimit = Math.max(1, rowLimitOverride);
        ArrayList<List<QueuedWriteOperation>> partitions = new ArrayList<>();
        ArrayList<QueuedWriteOperation> current = new ArrayList<>(Math.min(rowLimit, operations.size()));
        LinkedHashSet<EntityOperationKey> seenKeys = new LinkedHashSet<>();
        for (QueuedWriteOperation operation : operations) {
            EntityOperationKey key = EntityOperationKey.of(operation);
            if (!current.isEmpty() && (current.size() >= rowLimit || seenKeys.contains(key))) {
                partitions.add(List.copyOf(current));
                current.clear();
                seenKeys.clear();
            }
            current.add(operation);
            seenKeys.add(key);
        }
        if (!current.isEmpty()) {
            partitions.add(List.copyOf(current));
        }
        return partitions;
    }

    private record EntityOperationKey(OperationType type, String tableName, String id) {
        private static EntityOperationKey of(QueuedWriteOperation operation) {
            return new EntityOperationKey(operation.type(), operation.tableName(), operation.id());
        }
    }
}
