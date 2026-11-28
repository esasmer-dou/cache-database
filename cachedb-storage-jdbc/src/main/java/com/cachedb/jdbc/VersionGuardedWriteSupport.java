package com.reactor.cachedb.jdbc;

import com.reactor.cachedb.core.model.OperationType;
import com.reactor.cachedb.core.queue.QueuedWriteOperation;
import com.reactor.cachedb.core.registry.EntityRegistry;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

public final class VersionGuardedWriteSupport {

    private VersionGuardedWriteSupport() {
    }

    public static void verifySingleOutcome(
            Connection connection,
            EntityRegistry entityRegistry,
            QueuedWriteOperation operation,
            int affectedRows
    ) throws SQLException {
        verifySingleOutcome(connection, entityRegistry, operation, affectedRows, 30);
    }

    public static void verifySingleOutcome(
            Connection connection,
            EntityRegistry entityRegistry,
            QueuedWriteOperation operation,
            int affectedRows,
            int queryTimeoutSeconds
    ) throws SQLException {
        if (affectedRows > 0 || affectedRows == Statement.SUCCESS_NO_INFO) {
            return;
        }
        if (affectedRows == Statement.EXECUTE_FAILED) {
            throw new SQLException("JDBC batch execution failed for entity=" + operation.entityName() + ", id=" + operation.id());
        }
        Long currentVersion = currentVersion(connection, entityRegistry, operation, queryTimeoutSeconds);
        if (isDurablySatisfied(operation, currentVersion)) {
            return;
        }
        throw outcomeMismatch(operation, currentVersion);
    }

    public static void verifyBatchOutcome(
            Connection connection,
            EntityRegistry entityRegistry,
            List<QueuedWriteOperation> operations,
            int[] affectedRows
    ) throws SQLException {
        verifyBatchOutcome(connection, entityRegistry, operations, affectedRows, 30);
    }

    public static void verifyBatchOutcome(
            Connection connection,
            EntityRegistry entityRegistry,
            List<QueuedWriteOperation> operations,
            int[] affectedRows,
            int queryTimeoutSeconds
    ) throws SQLException {
        if (affectedRows == null || affectedRows.length != operations.size()) {
            throw new SQLException(
                    "JDBC batch returned an unexpected result count: expected=" + operations.size()
                            + ", actual=" + (affectedRows == null ? "null" : affectedRows.length)
            );
        }
        ArrayList<QueuedWriteOperation> unresolved = null;
        for (int index = 0; index < operations.size(); index++) {
            int outcome = affectedRows[index];
            if (outcome > 0 || outcome == Statement.SUCCESS_NO_INFO) {
                continue;
            }
            if (outcome == Statement.EXECUTE_FAILED) {
                QueuedWriteOperation failed = operations.get(index);
                throw new SQLException("JDBC batch execution failed for entity=" + failed.entityName() + ", id=" + failed.id());
            }
            if (unresolved == null) {
                unresolved = new ArrayList<>(operations.size() - index);
            }
            unresolved.add(operations.get(index));
        }
        if (unresolved != null) {
            verifyUnresolvedOperations(connection, entityRegistry, unresolved, queryTimeoutSeconds);
        }
    }

    public static void verifyAggregateOutcome(
            Connection connection,
            EntityRegistry entityRegistry,
            List<QueuedWriteOperation> operations,
            int affectedRows
    ) throws SQLException {
        verifyAggregateOutcome(connection, entityRegistry, operations, affectedRows, 30);
    }

    public static void verifyAggregateOutcome(
            Connection connection,
            EntityRegistry entityRegistry,
            List<QueuedWriteOperation> operations,
            int affectedRows,
            int queryTimeoutSeconds
    ) throws SQLException {
        if (affectedRows == operations.size() || affectedRows == Statement.SUCCESS_NO_INFO) {
            return;
        }
        if (affectedRows < 0 || affectedRows > operations.size()) {
            throw new SQLException(
                    "Version-guarded statement returned an invalid affected-row count: expected at most="
                            + operations.size() + ", actual=" + affectedRows
            );
        }
        verifyUnresolvedOperations(connection, entityRegistry, operations, queryTimeoutSeconds);
    }

    private static void verifyUnresolvedOperations(
            Connection connection,
            EntityRegistry entityRegistry,
            List<QueuedWriteOperation> unresolved,
            int queryTimeoutSeconds
    ) throws SQLException {
        if (unresolved.isEmpty()) {
            return;
        }
        if (unresolved.size() == 1 || !sameLookupShape(unresolved)) {
            for (QueuedWriteOperation operation : unresolved) {
                Long currentVersion = currentVersion(connection, entityRegistry, operation, queryTimeoutSeconds);
                if (!isDurablySatisfied(operation, currentVersion)) {
                    throw outcomeMismatch(operation, currentVersion);
                }
            }
            return;
        }
        QueuedWriteOperation template = unresolved.get(0);
        String idType = JdbcWriteBehindSupport.columnType(entityRegistry, template, template.idColumn());
        int timeout = Math.max(1, queryTimeoutSeconds);
        for (int start = 0; start < unresolved.size(); start += 500) {
            List<QueuedWriteOperation> chunk = unresolved.subList(start, Math.min(start + 500, unresolved.size()));
            String sql = "SELECT " + template.idColumn() + ", " + template.versionColumn()
                    + " FROM " + template.tableName()
                    + " WHERE " + template.idColumn() + " IN ("
                    + String.join(",", java.util.Collections.nCopies(chunk.size(), "?")) + ")";
            java.util.HashMap<String, Long> versionsById = java.util.HashMap.newHashMap(chunk.size());
            boolean fallbackSingle = false;
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                if (statement == null) {
                    fallbackSingle = true;
                } else {
                    statement.setQueryTimeout(timeout);
                    statement.setFetchSize(chunk.size());
                    for (int i = 0; i < chunk.size(); i++) {
                        statement.setObject(i + 1, JdbcWriteBehindSupport.convertValue(chunk.get(i).id(), idType));
                    }
                    try (ResultSet rs = statement.executeQuery()) {
                        if (rs == null) {
                            fallbackSingle = true;
                        } else {
                            while (rs.next()) {
                                Object rawId = rs.getObject(1);
                                if (rawId != null) {
                                    long ver = rs.getLong(2);
                                    versionsById.put(canonicalIdKey(rawId), rs.wasNull() ? null : ver);
                                }
                            }
                        }
                    }
                }
            }
            if (fallbackSingle) {
                for (QueuedWriteOperation operation : chunk) {
                    Long currentVersion = currentVersion(connection, entityRegistry, operation, queryTimeoutSeconds);
                    if (!isDurablySatisfied(operation, currentVersion)) {
                        throw outcomeMismatch(operation, currentVersion);
                    }
                }
                continue;
            }
            for (QueuedWriteOperation operation : chunk) {
                Object convertedId = JdbcWriteBehindSupport.convertValue(operation.id(), idType);
                Long currentVersion = convertedId == null ? null : versionsById.get(canonicalIdKey(convertedId));
                if (!isDurablySatisfied(operation, currentVersion)) {
                    throw outcomeMismatch(operation, currentVersion);
                }
            }
        }
    }

    private static boolean sameLookupShape(List<QueuedWriteOperation> operations) {
        QueuedWriteOperation first = operations.get(0);
        for (int i = 1; i < operations.size(); i++) {
            QueuedWriteOperation other = operations.get(i);
            if (!java.util.Objects.equals(first.tableName(), other.tableName())
                    || !java.util.Objects.equals(first.idColumn(), other.idColumn())
                    || !java.util.Objects.equals(first.versionColumn(), other.versionColumn())
                    || !java.util.Objects.equals(first.entityName(), other.entityName())) {
                return false;
            }
        }
        return true;
    }

    private static String canonicalIdKey(Object id) {
        if (id instanceof java.math.BigDecimal decimal) {
            return decimal.stripTrailingZeros().toPlainString();
        }
        return String.valueOf(id);
    }

    private static boolean isDurablySatisfied(QueuedWriteOperation operation, Long currentVersion) {
        if (operation.type() == OperationType.DELETE) {
            return currentVersion == null || currentVersion > operation.version();
        }
        return currentVersion != null && currentVersion >= operation.version();
    }

    private static SQLException outcomeMismatch(QueuedWriteOperation operation, Long currentVersion) {
        return new SQLException(
                "Version-guarded write did not reach durable state for entity=" + operation.entityName()
                        + ", id=" + operation.id()
                        + ", operation=" + operation.type()
                        + ", incomingVersion=" + operation.version()
                        + ", currentVersion=" + (currentVersion == null ? "missing" : currentVersion),
                "CDB02"
        );
    }

    public static Long currentVersion(
            Connection connection,
            EntityRegistry entityRegistry,
            QueuedWriteOperation operation
    ) throws SQLException {
        return currentVersion(connection, entityRegistry, operation, 30);
    }

    public static Long currentVersion(
            Connection connection,
            EntityRegistry entityRegistry,
            QueuedWriteOperation operation,
            int queryTimeoutSeconds
    ) throws SQLException {
        String sql = "SELECT " + operation.versionColumn() + " FROM " + operation.tableName()
                + " WHERE " + operation.idColumn() + " = ?";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setQueryTimeout(Math.max(1, queryTimeoutSeconds));
            statement.setObject(1, JdbcWriteBehindSupport.convertValue(
                    operation.id(),
                    JdbcWriteBehindSupport.columnType(entityRegistry, operation, operation.idColumn())
            ));
            try (ResultSet resultSet = statement.executeQuery()) {
                if (!resultSet.next()) {
                    return null;
                }
                long version = resultSet.getLong(1);
                return resultSet.wasNull() ? null : version;
            }
        }
    }
}
