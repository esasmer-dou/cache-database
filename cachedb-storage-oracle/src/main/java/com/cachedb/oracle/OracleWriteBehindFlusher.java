package com.reactor.cachedb.oracle;

import com.reactor.cachedb.core.config.WriteBehindConfig;
import com.reactor.cachedb.core.model.OperationType;
import com.reactor.cachedb.core.queue.FailureClassifyingFlusher;
import com.reactor.cachedb.core.queue.QueuedWriteOperation;
import com.reactor.cachedb.core.queue.StoragePerformanceCollector;
import com.reactor.cachedb.core.queue.WriteBehindFlusherFactory;
import com.reactor.cachedb.core.queue.WriteFailureDetails;
import com.reactor.cachedb.core.registry.EntityRegistry;
import com.reactor.cachedb.jdbc.AbstractJdbcWriteBehindFlusher;
import com.reactor.cachedb.jdbc.JdbcWriteBehindSupport;
import com.reactor.cachedb.jdbc.JdbcWriteFence;
import com.reactor.cachedb.jdbc.VersionGuardedWriteSupport;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.sql.DataSource;

public final class OracleWriteBehindFlusher extends AbstractJdbcWriteBehindFlusher implements FailureClassifyingFlusher {
    private static final int ORA_UNIQUE_CONSTRAINT = 1;

    private final OracleDatabaseDialect dialect = new OracleDatabaseDialect();

    @Override
    protected com.reactor.cachedb.jdbc.JdbcDatabaseDialect dialectForValidation() { return dialect; }
    private final OracleFailureClassifier failureClassifier = new OracleFailureClassifier();
    private final StoragePerformanceCollector performanceCollector;
    private final OracleWriteBehindOptions options;
    private final int transactionBatchSize;
    private final int adaptiveBatchCeiling;
    private final java.util.concurrent.ConcurrentHashMap<SqlShapeKey, StatementKey> statementKeyCache =
            new java.util.concurrent.ConcurrentHashMap<>(16);

    public OracleWriteBehindFlusher(DataSource dataSource, EntityRegistry entityRegistry) {
        this(
                dataSource,
                entityRegistry,
                WriteBehindConfig.defaults(),
                null,
                OracleWriteBehindOptions.defaults());
    }

    public OracleWriteBehindFlusher(
            DataSource dataSource, EntityRegistry entityRegistry, WriteBehindConfig config) {
        this(dataSource, entityRegistry, config, null, OracleWriteBehindOptions.defaults());
    }

    public OracleWriteBehindFlusher(
            DataSource dataSource,
            EntityRegistry entityRegistry,
            WriteBehindConfig config,
            OracleWriteBehindOptions options) {
        this(dataSource, entityRegistry, config, null, options);
    }

    public OracleWriteBehindFlusher(
            DataSource dataSource,
            EntityRegistry entityRegistry,
            WriteBehindConfig config,
            StoragePerformanceCollector performanceCollector,
            OracleWriteBehindOptions options) {
        super(dataSource, java.util.Objects.requireNonNull(entityRegistry, "entityRegistry"), JdbcWriteFence.Provider.ORACLE,
                (options == null ? OracleWriteBehindOptions.defaults() : options).queryTimeoutSeconds(), config);
        this.performanceCollector = performanceCollector;
        this.options = options == null ? OracleWriteBehindOptions.defaults() : options;
        WriteBehindConfig resolvedConfig = config == null ? WriteBehindConfig.defaults() : config;
        this.transactionBatchSize = Math.max(1, resolvedConfig.maxFlushBatchSize());
        this.adaptiveBatchCeiling = Math.max(
                this.transactionBatchSize,
                Math.max(resolvedConfig.adaptiveHighFlushBatchSize(), resolvedConfig.adaptiveCriticalFlushBatchSize()));
    }

    public static WriteBehindFlusherFactory factory(OracleWriteBehindOptions options) {
        OracleWriteBehindOptions resolved =
                options == null ? OracleWriteBehindOptions.defaults() : options;
        return (dataSource, entityRegistry, config, collector) ->
                new OracleWriteBehindFlusher(
                        dataSource, entityRegistry, config, collector, resolved);
    }

    @Override
    public void flush(QueuedWriteOperation operation) throws SQLException {
        try {
            if (operation.atomicBatch()) {
                flushAtomicBatch(operation.batchOperations());
                return;
            }
            long startedAt = System.nanoTime();
            try {
                executeWithDuplicateRecovery(List.of(operation), options.duplicateRaceRetries());
            } finally {
                recordWrite(startedAt, operation.observationTag());
            }
        } catch (SQLException unsafe) {
            throw safeSqlFailure(List.of(operation), unsafe);
        }
    }

    @Override
    public void flushBatch(List<QueuedWriteOperation> operations) throws SQLException {
        flushBatch(operations, transactionBatchSize);
    }

    @Override
    public void flushBatch(List<QueuedWriteOperation> operations, int targetBatchSize) throws SQLException {
        try {
            long startedAt = System.nanoTime();
            try {
                if (operations.isEmpty()) return;
                int chunkSize = Math.max(1, Math.min(Math.max(targetBatchSize, transactionBatchSize), adaptiveBatchCeiling));
                var prepared = prepareWrites(operations);
                initializeWriteFence(prepared);
                for (int start = 0; start < operations.size(); start += chunkSize) {
                    int end = Math.min(operations.size(), start + chunkSize);
                    executeWithDuplicateRecovery(
                            operations.subList(start, end), options.duplicateRaceRetries(), prepared.slice(start, end));
                }
            } finally {
                if (!operations.isEmpty()) {
                    recordWrite(startedAt, dominantObservationTag(operations));
                }
            }
        } catch (SQLException unsafe) {
            throw safeSqlFailure(operations, unsafe);
        }
    }

    private void executeWithDuplicateRecovery(
            List<QueuedWriteOperation> operations, int retriesRemaining) throws SQLException {
        if (operations.isEmpty()) {
            return;
        }
        executeWithDuplicateRecovery(operations, retriesRemaining, prepareWrites(operations));
    }

    private void executeWithDuplicateRecovery(List<QueuedWriteOperation> operations, int retriesRemaining,
            PreparedWrites prepared) throws SQLException {
        initializeWriteFence(prepared);
        try (Connection connection = dataSource.getConnection()) {
            executeInTransaction(connection, prepared);
        } catch (SQLException failure) {
            if (!isUniqueConstraintViolation(failure) || retriesRemaining <= 0) {
                throw failure;
            }
            if (operations.size() == 1) {
                QueuedWriteOperation operation = operations.get(0);
                if (operation.type() == OperationType.DELETE) {
                    throw failure;
                }
                Long currentVersion = currentVersion(operation);
                if (currentVersion != null && currentVersion >= operation.version()) {
                    return;
                }
                if (currentVersion == null) {
                    throw failure;
                }
                executeWithDuplicateRecovery(operations, retriesRemaining - 1);
                return;
            }

            // Oracle stops a JDBC batch at the first failure. Bisect batches instead of
            // falling back to 1-by-1 transactions so a single insert race costs O(log N) RTTs.
            if (operations.size() > 4) {
                int mid = operations.size() >>> 1;
                executeWithDuplicateRecovery(operations.subList(0, mid), retriesRemaining);
                executeWithDuplicateRecovery(operations.subList(mid, operations.size()), retriesRemaining);
                return;
            }
            for (QueuedWriteOperation operation : operations) {
                executeWithDuplicateRecovery(List.of(operation), retriesRemaining - 1);
            }
        }
    }

    @Override
    public void flushAtomicBatch(List<QueuedWriteOperation> operations) throws SQLException {
        try {
            if (operations.isEmpty()) return;
            var prepared = prepareWrites(operations);
            initializeWriteFence(prepared);
            // No per-row duplicate recovery: an atomic group must be retried as one unit.
            try (Connection connection = dataSource.getConnection()) {
                executeInTransaction(connection, prepared, true);
            }
        } catch (SQLException unsafe) {
            throw safeSqlFailure(operations, unsafe);
        }
    }

    private void executeInTransaction(Connection connection, PreparedWrites operations)
            throws SQLException {
        executeInTransaction(connection, operations, false);
    }

    private void executeInTransaction(
            Connection connection, PreparedWrites operations, boolean preserveOrder)
            throws SQLException {
        inTransaction(connection, operations, options.transactionIsolation(), null, accepted -> {
            if (preserveOrder || accepted.stream().anyMatch(op -> op.type() == OperationType.PATCH)) {
                int index = 0;
                while (index < accepted.size()) {
                    var operation = accepted.get(index);
                    if (operation.type() == OperationType.PATCH) {
                        index = patchConsecutiveBatch(connection, accepted, index);
                        continue;
                    }
                    int end = index + 1;
                    var key = cachedStatementKey(operation);
                    while (end < accepted.size() && sameWriteShape(operation, accepted.get(end))) end++;
                    executeGroup(connection, key, accepted.subList(index, end));
                    index = end;
                }
                return;
            }
            var groups = groupOperations(accepted, this::cachedStatementKey);
            for (var group : groups.entrySet()) {
                executeGroup(connection, group.getKey(), group.getValue());
            }
        });
    }

    private void executeGroup(
            Connection connection, StatementKey key, List<QueuedWriteOperation> operations)
            throws SQLException {
        boolean isDelete = key.type() == OperationType.DELETE;
        String idType = key.idType();
        JdbcWriteBehindSupport.ColumnKind idKind = key.idKind();
        List<String> colNames = key.colNames();
        String[] colTypes = key.colTypes();
        JdbcWriteBehindSupport.ColumnKind[] colKinds = key.colKinds();
        OracleWriteBehindOptions.EmptyStringPolicy emptyPolicy = options.emptyStringPolicy();
        try (PreparedStatement statement = connection.prepareStatement(key.sql())) {
            statement.setQueryTimeout(options.queryTimeoutSeconds());
            for (QueuedWriteOperation operation : operations) {
                if (isDelete) {
                    OracleValueBinder.bind(statement, 1, operation.id(), idKind, idType, emptyPolicy);
                    statement.setLong(2, operation.version());
                } else {
                    Map<String, String> cols = operation.columns();
                    for (int i = 0; i < colNames.size(); i++) {
                        OracleValueBinder.bind(
                                statement, i + 1, cols.get(colNames.get(i)), colKinds[i], colTypes[i], emptyPolicy);
                    }
                }
                statement.addBatch();
            }
            int[] outcomes = statement.executeBatch();
            statement.clearBatch();
            VersionGuardedWriteSupport.verifyBatchOutcome(
                    connection,
                    entityRegistry,
                    operations,
                    outcomes,
                    options.queryTimeoutSeconds());
        }
    }

    private void bindDelete(PreparedStatement statement, QueuedWriteOperation operation)
            throws SQLException {
        OracleValueBinder.bind(
                statement,
                1,
                operation.id(),
                columnType(operation, operation.idColumn()),
                options.emptyStringPolicy());
        statement.setLong(2, operation.version());
    }

    @Override
    protected void bindPatchValue(PreparedStatement statement, int index, String value, String type) throws SQLException {
        OracleValueBinder.bind(statement, index, value, type, options.emptyStringPolicy());
    }

    private void bindUpsert(
            PreparedStatement statement,
            QueuedWriteOperation operation,
            List<Map.Entry<String, String>> entries)
            throws SQLException {
        int parameterIndex = 1;
        for (Map.Entry<String, String> entry : entries) {
            OracleValueBinder.bind(
                    statement,
                    parameterIndex++,
                    entry.getValue(),
                    columnType(operation, entry.getKey()),
                    options.emptyStringPolicy());
        }
    }

    private List<Map.Entry<String, String>> entries(QueuedWriteOperation operation) {
        return new ArrayList<>(operation.columns().entrySet());
    }

    private String columnType(QueuedWriteOperation operation, String columnName) {
        return JdbcWriteBehindSupport.columnType(entityRegistry, operation, columnName);
    }

    private Long currentVersion(QueuedWriteOperation operation) throws SQLException {
        try (Connection connection = dataSource.getConnection()) {
            return VersionGuardedWriteSupport.currentVersion(
                    connection, entityRegistry, operation, options.queryTimeoutSeconds());
        }
    }



    private boolean isUniqueConstraintViolation(SQLException exception) {
        SQLException current = exception;
        while (current != null) {
            if (Math.abs(current.getErrorCode()) == ORA_UNIQUE_CONSTRAINT) {
                return true;
            }
            current = current.getNextException();
        }
        Throwable cause = exception.getCause();
        return cause instanceof SQLException sqlCause && isUniqueConstraintViolation(sqlCause);
    }

    private void recordWrite(long startedAtNanos, String observationTag) {
        if (performanceCollector == null) {
            return;
        }
        long elapsedMicros = (System.nanoTime() - startedAtNanos) / 1_000L;
        String normalized = observationTag == null ? "" : observationTag.trim();
        performanceCollector.recordSqlWrite(
                normalized.isBlank() ? "oracle:write-behind" : providerTag(normalized),
                elapsedMicros);
    }

    private String providerTag(String tag) {
        return tag.regionMatches(true, 0, "oracle:", 0, "oracle:".length()) ? tag : "oracle:" + tag;
    }

    private String dominantObservationTag(List<QueuedWriteOperation> operations) {
        LinkedHashMap<String, Integer> counts = new LinkedHashMap<>();
        for (QueuedWriteOperation operation : operations) {
            String tag =
                    operation.observationTag() == null ? "" : operation.observationTag().trim();
            counts.merge(tag, 1, Integer::sum);
        }
        String dominant = "";
        int maximum = -1;
        for (Map.Entry<String, Integer> entry : counts.entrySet()) {
            if (entry.getValue() > maximum) {
                dominant = entry.getKey();
                maximum = entry.getValue();
            }
        }
        return dominant;
    }

    @Override
    public WriteFailureDetails classify(Exception exception) {
        return failureClassifier.classify(exception);
    }

    private StatementKey cachedStatementKey(QueuedWriteOperation operation) {
        SqlShapeKey shape = SqlShapeKey.of(operation);
        StatementKey cached = statementKeyCache.get(shape);
        if (cached != null) {
            return cached;
        }
        StatementKey computed = StatementKey.of(operation, dialect, entityRegistry);
        if (statementKeyCache.size() < 256) {
            statementKeyCache.putIfAbsent(shape, computed);
        }
        return computed;
    }

    private record SqlShapeKey(
            OperationType type,
            String entityName,
            String tableName,
            String idColumn,
            String versionColumn,
            List<String> columnNames) {
        private static SqlShapeKey of(QueuedWriteOperation operation) {
            List<String> cols = operation.type() == OperationType.DELETE
                    ? List.of()
                    : List.copyOf(operation.columns().keySet());
            return new SqlShapeKey(
                    operation.type(),
                    operation.entityName(),
                    operation.tableName(),
                    operation.idColumn(),
                    operation.versionColumn(),
                    cols);
        }
    }

    private record StatementKey(
            OperationType type,
            String sql,
            String idType,
            JdbcWriteBehindSupport.ColumnKind idKind,
            List<String> colNames,
            String[] colTypes,
            JdbcWriteBehindSupport.ColumnKind[] colKinds) {
        private static StatementKey of(
                QueuedWriteOperation operation, OracleDatabaseDialect dialect, EntityRegistry registry) {
            if (operation.type() == OperationType.DELETE) {
                String idType = JdbcWriteBehindSupport.columnType(registry, operation, operation.idColumn());
                JdbcWriteBehindSupport.ColumnKind idKind = idType == null
                        ? null
                        : JdbcWriteBehindSupport.ColumnKind.fromTypeName(idType);
                return new StatementKey(
                        operation.type(), dialect.deleteSql(operation), idType, idKind, List.of(), null, null);
            }
            List<Map.Entry<String, String>> entries =
                    new ArrayList<>(operation.columns().entrySet());
            List<String> colNames = List.copyOf(operation.columns().keySet());
            String[] colTypes = new String[colNames.size()];
            JdbcWriteBehindSupport.ColumnKind[] colKinds = new JdbcWriteBehindSupport.ColumnKind[colNames.size()];
            for (int i = 0; i < colNames.size(); i++) {
                String t = JdbcWriteBehindSupport.columnType(registry, operation, colNames.get(i));
                colTypes[i] = t;
                colKinds[i] = t == null ? null : JdbcWriteBehindSupport.ColumnKind.fromTypeName(t);
            }
            return new StatementKey(
                    operation.type(),
                    dialect.upsertSql(operation, entries),
                    null,
                    null,
                    colNames,
                    colTypes,
                    colKinds);
        }
    }
}
