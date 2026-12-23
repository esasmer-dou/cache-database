package com.reactor.cachedb.mssql;

import com.reactor.cachedb.core.queue.QueuedWriteOperation;
import com.reactor.cachedb.jdbc.JdbcDatabaseDialect;

import java.util.List;
import java.util.Map;
import java.util.StringJoiner;

public final class MssqlDatabaseDialect implements JdbcDatabaseDialect {
    public static final int MSSQL_MAX_COLUMNS = 1_024;

    @Override
    public int maxColumnsInTable() { return MSSQL_MAX_COLUMNS; }

    @Override
    public int upsertParameterCount(QueuedWriteOperation operation) {
        return operation.columns().size() + (operation.columns().containsKey(operation.idColumn()) ? 1 : 2);
    }

    public static final int MSSQL_PARAMETER_LIMIT = 2_100;

    @Override
    public String name() {
        return "mssql";
    }

    @Override
    public int maxParametersPerStatement() {
        return MSSQL_PARAMETER_LIMIT;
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
        throw new UnsupportedOperationException("MSSQL flusher uses single-row version-guarded deletes by default");
    }

    @Override
    public String upsertSql(QueuedWriteOperation operation, List<Map.Entry<String, String>> entries) {
        return updateSql(operation, entries);
    }

    @Override
    public String upsertMultiRowSql(QueuedWriteOperation operation, List<Map.Entry<String, String>> entries, int rowCount) {
        throw new UnsupportedOperationException("MSSQL flusher uses update-exists-insert instead of multi-row MERGE");
    }

    public String updateSql(QueuedWriteOperation operation, List<Map.Entry<String, String>> entries) {
        StringJoiner updateSet = new StringJoiner(", ");
        for (Map.Entry<String, String> entry : entries) {
            if (!entry.getKey().equals(operation.idColumn())) {
                updateSet.add(entry.getKey() + " = ?");
            }
        }
        if (updateSet.length() == 0) {
            throw new IllegalArgumentException("MSSQL upsert requires at least one non-id column: " + operation.tableName());
        }
        return "UPDATE " + operation.tableName() + " WITH (UPDLOCK, HOLDLOCK)"
                + " SET " + updateSet
                + " WHERE " + operation.idColumn() + " = ?"
                + " AND (" + operation.versionColumn() + " IS NULL OR " + operation.versionColumn() + " <= ?)";
    }

    public String existsSql(QueuedWriteOperation operation) {
        return "SELECT 1 FROM " + operation.tableName() + " WITH (UPDLOCK, HOLDLOCK)"
                + " WHERE " + operation.idColumn() + " = ?";
    }

    public String insertSql(QueuedWriteOperation operation, List<Map.Entry<String, String>> entries) {
        StringJoiner insertColumns = new StringJoiner(", ");
        StringJoiner insertValues = new StringJoiner(", ");
        for (Map.Entry<String, String> entry : entries) {
            insertColumns.add(entry.getKey());
            insertValues.add("?");
        }
        return "INSERT INTO " + operation.tableName()
                + " (" + insertColumns + ") VALUES (" + insertValues + ")";
    }

    /** 1-RTT compound single-row version-guarded upsert (eliminates 3-RTT UPDATE+PROBE+INSERT). */
    String singleRowCompoundUpsertSql(QueuedWriteOperation operation, List<Map.Entry<String, String>> entries) {
        if (operation.versionColumn() == null) {
            return null;
        }
        String update = updateSql(operation, entries);
        StringJoiner insertColumns = new StringJoiner(", ");
        StringJoiner insertValues = new StringJoiner(", ");
        for (Map.Entry<String, String> entry : entries) {
            insertColumns.add(entry.getKey());
            insertValues.add("?");
        }
        return "SET NOCOUNT ON; " + update + "; "
                + "IF @@ROWCOUNT = 0 "
                + "INSERT INTO " + operation.tableName() + " (" + insertColumns + ") "
                + "SELECT " + insertValues + " WHERE NOT EXISTS ("
                + "SELECT 1 FROM " + operation.tableName() + " WITH (UPDLOCK, HOLDLOCK) "
                + "WHERE " + operation.idColumn() + " = ?);";
    }

    String currentVersionsSql(QueuedWriteOperation operation, int rowCount) {
        if (rowCount <= 0 || rowCount > MSSQL_PARAMETER_LIMIT / 2) {
            throw new IllegalArgumentException("MSSQL version probe row count must be between 1 and "
                    + (MSSQL_PARAMETER_LIMIT / 2) + ": " + rowCount);
        }
        StringJoiner rows = new StringJoiner(", ");
        for (int index = 0; index < rowCount; index++) {
            rows.add("(?, ?)");
        }
        return "SELECT source.operation_ordinal, target." + operation.versionColumn()
                + " FROM (VALUES " + rows + ") AS source(operation_ordinal, entity_id)"
                + " INNER JOIN " + operation.tableName() + " AS target WITH (UPDLOCK, HOLDLOCK)"
                + " ON target." + operation.idColumn() + " = source.entity_id";
    }

    String currentVersionsOpenJsonSql(QueuedWriteOperation operation, String sqlIdType) {
        String effectiveIdType = "NVARCHAR(MAX)".equals(sqlIdType) ? "NVARCHAR(450)" : sqlIdType;
        return "SELECT source.operation_ordinal, target." + operation.versionColumn()
                + " FROM OPENJSON(?) WITH (operation_ordinal INT '$.o', entity_id "
                + effectiveIdType + " '$.id') AS source"
                + " INNER JOIN " + operation.tableName() + " AS target WITH (UPDLOCK, HOLDLOCK)"
                + " ON target." + operation.idColumn() + " = source.entity_id";
    }

    /** 1-RTT set-based OPENJSON bulk delete preserving version-guarded idempotency. */
    String deleteOpenJsonSql(QueuedWriteOperation operation, String sqlIdType) {
        String effectiveIdType = "NVARCHAR(MAX)".equals(sqlIdType) ? "NVARCHAR(450)" : sqlIdType;
        return "DELETE target FROM " + operation.tableName() + " AS target WITH (UPDLOCK, HOLDLOCK)"
                + " INNER JOIN OPENJSON(?) WITH (id " + effectiveIdType + " '$.id', v BIGINT '$.v') AS source"
                + " ON target." + operation.idColumn() + " = source.id"
                + " WHERE target." + operation.versionColumn() + " IS NULL"
                + " OR target." + operation.versionColumn() + " <= source.v";
    }

    /** 1-RTT set-based OPENJSON bulk upsert (UPDATE + INSERT WHERE NOT EXISTS) with version guard and PK-indexed staging table. */
    String upsertOpenJsonSql(QueuedWriteOperation operation, List<String> colNames, String[] sqlTypes) {
        String idCol = operation.idColumn();
        String verCol = operation.versionColumn();
        StringJoiner tableCols = new StringJoiner(", ");
        StringJoiner jsonCols = new StringJoiner(", ");
        StringJoiner updateSet = new StringJoiner(", ");
        StringJoiner insertCols = new StringJoiner(", ");
        StringJoiner insertSelect = new StringJoiner(", ");
        String idAlias = null;
        String verAlias = null;
        for (int i = 0; i < colNames.size(); i++) {
            String col = colNames.get(i);
            String alias = "c" + i;
            String sqlType = sqlTypes[i];
            if (col.equals(idCol)) {
                idAlias = alias;
                if ("NVARCHAR(MAX)".equals(sqlType)) {
                    sqlType = "NVARCHAR(450)";
                }
                tableCols.add(alias + " " + sqlType + " NOT NULL PRIMARY KEY");
            } else {
                tableCols.add(alias + " " + sqlType);
                updateSet.add("t." + col + " = s." + alias);
            }
            jsonCols.add(alias + " " + sqlType + " '$." + alias + "'");
            insertCols.add(col);
            insertSelect.add("s." + alias);
            if (col.equals(verCol)) {
                verAlias = alias;
            }
        }
        if (idAlias == null || verAlias == null || updateSet.length() == 0) {
            return null;
        }
        return "SET NOCOUNT ON; "
                + "DECLARE @src TABLE (" + tableCols + "); "
                + "DECLARE @n INT; "
                + "INSERT INTO @src SELECT * FROM OPENJSON(?) WITH (" + jsonCols + "); "
                + "SET @n = @@ROWCOUNT; "
                + "UPDATE t SET " + updateSet
                + " FROM " + operation.tableName() + " AS t WITH (UPDLOCK, HOLDLOCK)"
                + " INNER JOIN @src AS s ON t." + idCol + " = s." + idAlias
                + " WHERE t." + verCol + " IS NULL OR t." + verCol + " <= s." + verAlias + "; "
                + "IF @@ROWCOUNT < @n "
                + "INSERT INTO " + operation.tableName() + " (" + insertCols + ")"
                + " SELECT " + insertSelect + " FROM @src AS s"
                + " WHERE NOT EXISTS ("
                + "SELECT 1 FROM " + operation.tableName() + " AS t WITH (UPDLOCK, HOLDLOCK)"
                + " WHERE t." + idCol + " = s." + idAlias + ");";
    }

    /** 1-RTT set-based OPENJSON bulk PATCH preserving version-guarded idempotency. */
    String patchOpenJsonSql(
            String tableName,
            String idCol,
            String verCol,
            List<String> changeCols,
            String[] changeSqlTypes,
            String idSqlType) {
        if (changeCols.isEmpty() || verCol == null || idSqlType == null) {
            return null;
        }
        String effectiveIdType = "NVARCHAR(MAX)".equals(idSqlType) ? "NVARCHAR(450)" : idSqlType;
        StringJoiner jsonCols = new StringJoiner(", ");
        jsonCols.add("id " + effectiveIdType + " '$.id'");
        jsonCols.add("v BIGINT '$.v'");
        StringJoiner setClause = new StringJoiner(", ");
        for (int i = 0; i < changeCols.size(); i++) {
            String alias = "c" + i;
            jsonCols.add(alias + " " + changeSqlTypes[i] + " '$." + alias + "'");
            setClause.add("t." + changeCols.get(i) + " = s." + alias);
        }
        setClause.add("t." + verCol + " = s.v");
        return "UPDATE t SET " + setClause
                + " FROM " + tableName + " AS t WITH (UPDLOCK, HOLDLOCK)"
                + " INNER JOIN OPENJSON(?) WITH (" + jsonCols + ") AS s"
                + " ON t." + idCol + " = s.id"
                + " WHERE t." + verCol + " IS NULL OR t." + verCol + " <= s.v";
    }

    @Override
    public String sqlCastType(String javaTypeName) {
        return switch (javaTypeName) {
            case "int", "java.lang.Integer" -> "INT";
            case "long", "java.lang.Long" -> "BIGINT";
            case "boolean", "java.lang.Boolean" -> "BIT";
            case "double", "java.lang.Double" -> "FLOAT";
            case "float", "java.lang.Float" -> "REAL";
            case "short", "java.lang.Short" -> "SMALLINT";
            case "byte", "java.lang.Byte" -> "TINYINT";
            case "java.time.Instant", "java.time.OffsetDateTime" -> "DATETIMEOFFSET";
            case "java.time.LocalDate", "java.time.LocalDateTime" -> "DATETIME2";
            default -> "NVARCHAR(MAX)";
        };
    }
}
