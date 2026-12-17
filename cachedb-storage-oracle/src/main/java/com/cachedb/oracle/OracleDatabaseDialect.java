package com.reactor.cachedb.oracle;

import com.reactor.cachedb.core.queue.QueuedWriteOperation;
import com.reactor.cachedb.jdbc.JdbcDatabaseDialect;

import java.util.List;
import java.util.Map;
import java.util.StringJoiner;

public final class OracleDatabaseDialect implements JdbcDatabaseDialect {
    public static final int ORACLE_STANDARD_MAX_COLUMNS = 1_000;
    public static final int ORACLE_EXTENDED_MAX_COLUMNS = 4_096;

    @Override
    public int maxColumnsInTable() { return ORACLE_STANDARD_MAX_COLUMNS; }

    private static final int SAFE_PARAMETER_LIMIT = 65_535;

    @Override
    public String name() {
        return "oracle";
    }

    @Override
    public int maxParametersPerStatement() {
        return SAFE_PARAMETER_LIMIT;
    }

    @Override
    public boolean supportsMultiRowUpsert() {
        return false;
    }

    @Override
    public String deleteSql(QueuedWriteOperation operation) {
        return "DELETE FROM " + operation.tableName()
                + " WHERE " + operation.idColumn() + " = ?"
                + " AND (" + operation.versionColumn() + " IS NULL OR " + operation.versionColumn() + " <= ?)";
    }

    @Override
    public String deleteMultiRowSql(QueuedWriteOperation operation, int rowCount) {
        throw new UnsupportedOperationException("Oracle flusher uses JDBC prepared-statement batching for deletes");
    }

    @Override
    public String upsertSql(QueuedWriteOperation operation, List<Map.Entry<String, String>> entries) {
        StringJoiner sourceColumns = new StringJoiner(", ");
        StringJoiner updateSet = new StringJoiner(", ");
        StringJoiner insertColumns = new StringJoiner(", ");
        StringJoiner insertValues = new StringJoiner(", ");
        for (Map.Entry<String, String> entry : entries) {
            String column = entry.getKey();
            sourceColumns.add("? " + column);
            insertColumns.add(column);
            insertValues.add("source." + column);
            if (!column.equals(operation.idColumn())) {
                updateSet.add("target." + column + " = source." + column);
            }
        }
        if (updateSet.length() == 0) {
            throw new IllegalArgumentException("Oracle upsert requires at least one non-id column: " + operation.tableName());
        }
        return "MERGE INTO " + operation.tableName() + " target"
                + " USING (SELECT " + sourceColumns + " FROM dual) source"
                + " ON (target." + operation.idColumn() + " = source." + operation.idColumn() + ")"
                + " WHEN MATCHED THEN UPDATE SET " + updateSet
                + " WHERE target." + operation.versionColumn() + " IS NULL"
                + " OR source." + operation.versionColumn() + " > target." + operation.versionColumn()
                + " WHEN NOT MATCHED THEN INSERT (" + insertColumns + ")"
                + " VALUES (" + insertValues + ")";
    }

    @Override
    public String upsertMultiRowSql(
            QueuedWriteOperation operation,
            List<Map.Entry<String, String>> entries,
            int rowCount
    ) {
        throw new UnsupportedOperationException("Oracle flusher uses JDBC batching of version-guarded MERGE statements");
    }

    /** 1-RTT set-based PL/SQL JSON_TABLE MERGE (up to 32 KB direct VARCHAR2 bind without temp CLOB). */
    String upsertJsonTablePlsql(QueuedWriteOperation operation, List<String> colNames, String[] jsonTypes) {
        String idCol = operation.idColumn();
        String verCol = operation.versionColumn();
        if (verCol == null) {
            return null;
        }
        StringJoiner jsonCols = new StringJoiner(", ");
        StringJoiner updateSet = new StringJoiner(", ");
        StringJoiner insertCols = new StringJoiner(", ");
        StringJoiner insertVals = new StringJoiner(", ");
        String idAlias = null;
        String verAlias = null;
        for (int i = 0; i < colNames.size(); i++) {
            String col = colNames.get(i);
            String alias = "c" + i;
            jsonCols.add(alias + " " + jsonTypes[i] + " PATH '$." + alias + "'");
            insertCols.add(col);
            insertVals.add("s." + alias);
            if (col.equals(idCol)) {
                idAlias = alias;
            } else {
                updateSet.add("t." + col + " = s." + alias);
            }
            if (col.equals(verCol)) {
                verAlias = alias;
            }
        }
        if (idAlias == null || verAlias == null || updateSet.length() == 0) {
            return null;
        }
        return "BEGIN MERGE INTO " + operation.tableName() + " t "
                + "USING (SELECT * FROM JSON_TABLE(?, '$[*]' COLUMNS (" + jsonCols + "))) s "
                + "ON (t." + idCol + " = s." + idAlias + ") "
                + "WHEN MATCHED THEN UPDATE SET " + updateSet
                + " WHERE t." + verCol + " IS NULL OR s." + verAlias + " > t." + verCol + " "
                + "WHEN NOT MATCHED THEN INSERT (" + insertCols + ") VALUES (" + insertVals + "); END;";
    }

    /** 1-RTT set-based PL/SQL JSON_TABLE DELETE returning affected row count via OUT parameter. */
    String deleteJsonTablePlsql(QueuedWriteOperation operation, String idJsonType) {
        String verCol = operation.versionColumn();
        if (verCol == null) {
            return null;
        }
        return "BEGIN DELETE FROM " + operation.tableName() + " t "
                + "WHERE EXISTS (SELECT 1 FROM JSON_TABLE(?, '$[*]' COLUMNS ("
                + "id " + idJsonType + " PATH '$.id', v NUMBER(19) PATH '$.v')) s "
                + "WHERE t." + operation.idColumn() + " = s.id "
                + "AND (t." + verCol + " IS NULL OR t." + verCol + " <= s.v)); "
                + "? := SQL%ROWCOUNT; END;";
    }

    @Override
    public String sqlCastType(String javaTypeName) {
        return switch (javaTypeName) {
            case "int", "java.lang.Integer" -> "NUMBER(10)";
            case "long", "java.lang.Long" -> "NUMBER(19)";
            case "boolean", "java.lang.Boolean" -> "NUMBER(1)";
            case "double", "java.lang.Double" -> "BINARY_DOUBLE";
            case "float", "java.lang.Float" -> "BINARY_FLOAT";
            case "short", "java.lang.Short" -> "NUMBER(5)";
            case "byte", "java.lang.Byte" -> "NUMBER(3)";
            case "java.math.BigDecimal" -> "NUMBER";
            case "java.math.BigInteger" -> "NUMBER(38,0)";
            case "java.time.Instant", "java.time.OffsetDateTime" -> "TIMESTAMP WITH TIME ZONE";
            case "java.time.LocalDate" -> "DATE";
            case "java.time.LocalDateTime" -> "TIMESTAMP";
            default -> "VARCHAR2(4000 CHAR)";
        };
    }
}
