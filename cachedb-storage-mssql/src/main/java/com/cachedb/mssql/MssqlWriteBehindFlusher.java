package com.reactor.cachedb.mssql;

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
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.sql.DataSource;

public final class MssqlWriteBehindFlusher extends AbstractJdbcWriteBehindFlusher implements FailureClassifyingFlusher {

    private final MssqlDatabaseDialect dialect;

    @Override
    protected com.reactor.cachedb.jdbc.JdbcDatabaseDialect dialectForValidation() { return dialect; }
    private final MssqlFailureClassifier failureClassifier;
    private final StoragePerformanceCollector performanceCollector;
    private final MssqlWriteBehindOptions options;
    private final int transactionBatchSize;

    public MssqlWriteBehindFlusher(DataSource dataSource, EntityRegistry entityRegistry) {
        this(
                dataSource,
                entityRegistry,
                WriteBehindConfig.defaults(),
                (StoragePerformanceCollector) null);
    }

    public MssqlWriteBehindFlusher(
            DataSource dataSource, EntityRegistry entityRegistry, WriteBehindConfig config) {
        this(dataSource, entityRegistry, config, (StoragePerformanceCollector) null);
    }

    public MssqlWriteBehindFlusher(
            DataSource dataSource,
            EntityRegistry entityRegistry,
            WriteBehindConfig config,
            StoragePerformanceCollector performanceCollector) {
        this(
                dataSource,
                entityRegistry,
                config,
                performanceCollector,
                MssqlWriteBehindOptions.defaults());
    }

    public MssqlWriteBehindFlusher(
            DataSource dataSource,
            EntityRegistry entityRegistry,
            WriteBehindConfig config,
            MssqlWriteBehindOptions options) {
        this(dataSource, entityRegistry, config, null, options);
    }

    public MssqlWriteBehindFlusher(
            DataSource dataSource,
            EntityRegistry entityRegistry,
            WriteBehindConfig config,
            StoragePerformanceCollector performanceCollector,
            MssqlWriteBehindOptions options) {
        super(dataSource, entityRegistry, JdbcWriteFence.Provider.MSSQL,
                (options == null ? MssqlWriteBehindOptions.defaults() : options).queryTimeoutSeconds(), config);
        this.dialect = new MssqlDatabaseDialect();
        this.failureClassifier = new MssqlFailureClassifier();
        this.performanceCollector = performanceCollector;
        this.options = options == null ? MssqlWriteBehindOptions.defaults() : options;
        this.transactionBatchSize =
                Math.max(
                        1,
                        config == null
                                ? WriteBehindConfig.defaults().maxFlushBatchSize()
                                : config.maxFlushBatchSize());
    }

    public static WriteBehindFlusherFactory factory(MssqlWriteBehindOptions options) {
        MssqlWriteBehindOptions resolvedOptions =
                options == null ? MssqlWriteBehindOptions.defaults() : options;
        return (dataSource, entityRegistry, writeBehindConfig, performanceCollector) ->
                new MssqlWriteBehindFlusher(
                        dataSource,
                        entityRegistry,
                        writeBehindConfig,
                        performanceCollector,
                        resolvedOptions);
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
                var prepared = prepareWrites(List.of(operation));
                initializeWriteFence(prepared);
                try (Connection connection = dataSource.getConnection()) {
                    executeInTransaction(connection, prepared);
                }
            } finally {
                recordWrite(startedAt, operation.observationTag());
            }
        } catch (SQLException unsafe) {
            throw safeSqlFailure(List.of(operation), unsafe);
        }
    }

    @Override
    public void flushBatch(List<QueuedWriteOperation> operations) throws SQLException {
        try {
            long startedAt = System.nanoTime();
            try {
                if (operations.isEmpty()) {
                    return;
                }
                var prepared = prepareWrites(operations);
                initializeWriteFence(prepared);
                try (Connection connection = dataSource.getConnection()) {
                    for (int start = 0; start < operations.size(); start += transactionBatchSize) {
                        int end = Math.min(operations.size(), start + transactionBatchSize);
                        executeInTransaction(connection, prepared.slice(start, end));
                    }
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

    private void executeInTransaction(Connection connection, PreparedWrites operations)
            throws SQLException {
        SessionSettings settings = options.lockTimeoutEnabled() ? new SessionSettings() {
            private int previousTimeout;
            private boolean restore;
            @Override
            public void apply(Connection connection) throws SQLException {
                if (options.restoreLockTimeoutAfterTransaction()) {
                    if (isRealSqlServer(connection)) {
                        previousTimeout = swapLockTimeout(connection, options.lockTimeoutMillis());
                        restore = true;
                        return;
                    }
                    previousTimeout = currentLockTimeout(connection);
                    restore = true;
                }
                setLockTimeout(connection, options.lockTimeoutMillis());
            }
            @Override
            public void restore(Connection connection) throws SQLException {
                if (restore) setLockTimeout(connection, previousTimeout);
            }
        } : null;
        inTransaction(connection, operations, options.transactionIsolation(), settings, accepted -> {
            try (StatementCache statements = new StatementCache(connection)) {
                int index = 0;
                while (index < accepted.size()) {
                    QueuedWriteOperation operation = accepted.get(index);
                    if (operation.type() == OperationType.PATCH) {
                        index = patchConsecutiveBatch(connection, accepted, index);
                        continue;
                    }
                    index = operation.type() == OperationType.DELETE
                            ? deleteConsecutiveBatch(statements, accepted, index)
                            : upsertConsecutiveBatch(statements, accepted, index);
                }
            }
        });
    }

    @Override
    public void flushAtomicBatch(List<QueuedWriteOperation> operations) throws SQLException {
        try {
            if (operations.isEmpty()) return;
            var prepared = prepareWrites(operations);
            initializeWriteFence(prepared);
            try (Connection connection = dataSource.getConnection()) {
                executeInTransaction(connection, prepared);
            }
        } catch (SQLException unsafe) {
            throw safeSqlFailure(operations, unsafe);
        }
    }

    private int deleteConsecutiveBatch(
            StatementCache statements, List<QueuedWriteOperation> operations, int startIndex)
            throws SQLException {
        QueuedWriteOperation template = operations.get(startIndex);
        String sql = dialect.deleteSql(template);
        PreparedStatement statement = statements.get(sql);
        String idType = JdbcWriteBehindSupport.columnType(entityRegistry, template, template.idColumn());
        JdbcWriteBehindSupport.ColumnKind idKind = JdbcWriteBehindSupport.ColumnKind.fromTypeName(idType);
        int index = startIndex;
        while (index < operations.size()) {
            QueuedWriteOperation operation = operations.get(index);
            if (operation.type() != OperationType.DELETE
                    || !dialect.deleteSql(operation).equals(sql)) {
                break;
            }
            statement.clearParameters();
            JdbcWriteBehindSupport.bindTypedValue(statement, 1, operation.id(), idKind);
            statement.setLong(2, operation.version());
            statement.addBatch();
            index++;
        }
        int[] affectedRows = statement.executeBatch();
        statement.clearBatch();
        VersionGuardedWriteSupport.verifyBatchOutcome(
                statements.connection(),
                entityRegistry,
                operations.subList(startIndex, index),
                affectedRows,
                options.queryTimeoutSeconds());
        return index;
    }

    private void bindDelete(PreparedStatement statement, QueuedWriteOperation operation)
            throws SQLException {
        statement.setObject(
                1,
                JdbcWriteBehindSupport.convertValue(
                        operation.id(),
                        JdbcWriteBehindSupport.columnType(
                                entityRegistry, operation, operation.idColumn())));
        statement.setLong(2, operation.version());
    }

    private int upsertConsecutiveBatch(
            StatementCache statements, List<QueuedWriteOperation> operations, int startIndex)
            throws SQLException {
        QueuedWriteOperation template = operations.get(startIndex);
        List<Map.Entry<String, String>> templateEntries = entries(template);
        String updateSql = dialect.updateSql(template, templateEntries);
        String insertSql = dialect.insertSql(template, templateEntries);
        // currentVersionsSql binds only 2 parameters per unresolved row (ordinal, id).
        int maxProbeRows =
                Math.max(1, (MssqlDatabaseDialect.MSSQL_PARAMETER_LIMIT - 10) / 2);
        ArrayList<QueuedWriteOperation> batch = new ArrayList<>();
        Set<String> identities = new HashSet<>();

        int index = startIndex;
        while (index < operations.size() && batch.size() < maxProbeRows) {
            QueuedWriteOperation candidate = operations.get(index);
            if (candidate.type() != OperationType.UPSERT) {
                break;
            }
            if (!sameWriteShape(template, candidate)) {
                break;
            }
            String identity = candidate.entityName() + '\u001F' + candidate.id();
            if (!identities.add(identity)) {
                break;
            }
            batch.add(candidate);
            index++;
        }

        ArrayList<String> updateColNames = new ArrayList<>(templateEntries.size());
        for (Map.Entry<String, String> entry : templateEntries) {
            if (!entry.getKey().equals(template.idColumn())) {
                updateColNames.add(entry.getKey());
            }
        }
        JdbcWriteBehindSupport.ColumnKind[] updateKinds =
                JdbcWriteBehindSupport.resolveColumnKinds(entityRegistry, template, updateColNames);
        JdbcWriteBehindSupport.ColumnKind idKind = JdbcWriteBehindSupport.ColumnKind.fromTypeName(
                JdbcWriteBehindSupport.columnType(entityRegistry, template, template.idColumn()));

        PreparedStatement updateStatement = statements.get(updateSql);
        for (QueuedWriteOperation operation : batch) {
            updateStatement.clearParameters();
            int parameterIndex = 1;
            Map<String, String> cols = operation.columns();
            for (int c = 0; c < updateColNames.size(); c++) {
                JdbcWriteBehindSupport.bindTypedValue(
                        updateStatement, parameterIndex++, cols.get(updateColNames.get(c)), updateKinds[c]);
            }
            JdbcWriteBehindSupport.bindTypedValue(updateStatement, parameterIndex++, operation.id(), idKind);
            updateStatement.setLong(parameterIndex, operation.version());
            updateStatement.addBatch();
        }
        int[] updateOutcomes = updateStatement.executeBatch();
        updateStatement.clearBatch();
        if (updateOutcomes == null || updateOutcomes.length != batch.size()) {
            throw new SQLException(
                    "MSSQL update batch returned an unexpected result count: expected="
                            + batch.size()
                            + ", actual="
                            + (updateOutcomes == null ? "null" : updateOutcomes.length));
        }

        ArrayList<QueuedWriteOperation> unresolved = new ArrayList<>();
        for (int operationIndex = 0; operationIndex < batch.size(); operationIndex++) {
            int outcome = updateOutcomes[operationIndex];
            if (outcome > 0 || outcome == Statement.SUCCESS_NO_INFO) {
                continue;
            }
            if (outcome == Statement.EXECUTE_FAILED) {
                throw new SQLException(
                        "MSSQL update batch failed for entity="
                                + batch.get(operationIndex).entityName()
                                + ", id="
                                + batch.get(operationIndex).id());
            }
            if (outcome != 0) {
                throw new SQLException(
                        "MSSQL update batch returned unsupported outcome=" + outcome);
            }
            unresolved.add(batch.get(operationIndex));
        }

        if (!unresolved.isEmpty()) {
            Map<Integer, Long> currentVersions = currentVersions(statements, unresolved);
            ArrayList<QueuedWriteOperation> missing = new ArrayList<>();
            for (int unresolvedIndex = 0; unresolvedIndex < unresolved.size(); unresolvedIndex++) {
                QueuedWriteOperation operation = unresolved.get(unresolvedIndex);
                Long currentVersion = currentVersions.get(unresolvedIndex);
                if (currentVersion == null) {
                    missing.add(operation);
                    continue;
                }
                if (currentVersion >= operation.version()) {
                    continue;
                }
                throw new SQLException(
                        "Version-guarded MSSQL upsert did not reach durable state for entity="
                                + operation.entityName()
                                + ", id="
                                + operation.id()
                                + ", incomingVersion="
                                + operation.version()
                                + ", currentVersion="
                                + currentVersion,
                        "CDB02");
            }
            insertBatch(statements, insertSql, missing);
        }
        return index;
    }

    private void bindUpdate(
            PreparedStatement statement,
            QueuedWriteOperation operation,
            List<Map.Entry<String, String>> entries)
            throws SQLException {
        int parameterIndex = 1;
        for (Map.Entry<String, String> entry : entries) {
            if (entry.getKey().equals(operation.idColumn())) {
                continue;
            }
            statement.setObject(
                    parameterIndex++,
                    JdbcWriteBehindSupport.convertValue(
                            entry.getValue(),
                            JdbcWriteBehindSupport.columnType(
                                    entityRegistry, operation, entry.getKey())));
        }
        statement.setObject(
                parameterIndex++,
                JdbcWriteBehindSupport.convertValue(
                        operation.id(),
                        JdbcWriteBehindSupport.columnType(
                                entityRegistry, operation, operation.idColumn())));
        statement.setLong(parameterIndex, operation.version());
    }

    private Map<Integer, Long> currentVersions(
            StatementCache statements, List<QueuedWriteOperation> operations) throws SQLException {
        QueuedWriteOperation template = operations.get(0);
        PreparedStatement statement =
                statements.get(dialect.currentVersionsSql(template, operations.size()));
        statement.clearParameters();
        int parameterIndex = 1;
        JdbcWriteBehindSupport.ColumnKind idKind = JdbcWriteBehindSupport.ColumnKind.fromTypeName(
                JdbcWriteBehindSupport.columnType(entityRegistry, template, template.idColumn()));
        for (int index = 0; index < operations.size(); index++) {
            QueuedWriteOperation operation = operations.get(index);
            statement.setInt(parameterIndex++, index);
            JdbcWriteBehindSupport.bindTypedValue(statement, parameterIndex++, operation.id(), idKind);
        }
        LinkedHashMap<Integer, Long> versions = new LinkedHashMap<>();
        try (ResultSet resultSet = statement.executeQuery()) {
            while (resultSet.next()) {
                int operationOrdinal = resultSet.getInt(1);
                long version = resultSet.getLong(2);
                versions.put(operationOrdinal, resultSet.wasNull() ? null : version);
            }
        }
        return versions;
    }

    private void insertBatch(
            StatementCache statements, String insertSql, List<QueuedWriteOperation> operations)
            throws SQLException {
        if (operations.isEmpty()) {
            return;
        }
        QueuedWriteOperation template = operations.get(0);
        ArrayList<String> colNames = new ArrayList<>(template.columns().keySet());
        JdbcWriteBehindSupport.ColumnKind[] kinds =
                JdbcWriteBehindSupport.resolveColumnKinds(entityRegistry, template, colNames);
        PreparedStatement statement = statements.get(insertSql);
        for (QueuedWriteOperation operation : operations) {
            statement.clearParameters();
            Map<String, String> cols = operation.columns();
            for (int i = 0; i < colNames.size(); i++) {
                JdbcWriteBehindSupport.bindTypedValue(statement, i + 1, cols.get(colNames.get(i)), kinds[i]);
            }
            statement.addBatch();
        }
        int[] outcomes = statement.executeBatch();
        statement.clearBatch();
        VersionGuardedWriteSupport.verifyBatchOutcome(
                statements.connection(),
                entityRegistry,
                operations,
                outcomes,
                options.queryTimeoutSeconds());
    }

    private List<Map.Entry<String, String>> entries(QueuedWriteOperation operation) {
        return new ArrayList<>(operation.columns().entrySet());
    }

    private PreparedStatement prepareStatement(Connection connection, String sql)
            throws SQLException {
        PreparedStatement statement = connection.prepareStatement(sql);
        applyQueryTimeout(statement);
        return statement;
    }

    private final class StatementCache implements AutoCloseable {
        private final Connection connection;
        private final LinkedHashMap<String, PreparedStatement> statements = new LinkedHashMap<>();

        private StatementCache(Connection connection) {
            this.connection = connection;
        }

        private PreparedStatement get(String sql) throws SQLException {
            PreparedStatement cached = statements.get(sql);
            if (cached != null) {
                return cached;
            }
            PreparedStatement prepared = prepareStatement(connection, sql);
            statements.put(sql, prepared);
            return prepared;
        }

        private Connection connection() {
            return connection;
        }

        @Override
        public void close() throws SQLException {
            SQLException closeFailure = null;
            for (PreparedStatement statement : statements.values()) {
                try {
                    statement.close();
                } catch (SQLException exception) {
                    if (closeFailure == null) {
                        closeFailure = exception;
                    } else {
                        closeFailure.addSuppressed(exception);
                    }
                }
            }
            if (closeFailure != null) {
                throw closeFailure;
            }
        }
    }

    private boolean isRealSqlServer(Connection connection) {
        try {
            var md = connection.getMetaData();
            String product = md == null ? null : md.getDatabaseProductName();
            if (product == null || !product.toLowerCase(java.util.Locale.ROOT).contains("sql server")) {
                return false;
            }
            Connection physical = md.getConnection();
            if (physical != null && physical.getClass().getName().contains("sqlserver")) {
                return true;
            }
            return connection.getClass().getName().contains("sqlserver");
        } catch (SQLException ignored) {
            return false;
        }
    }

    private int swapLockTimeout(Connection connection, int lockTimeoutMillis) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            applyQueryTimeout(statement);
            try (ResultSet resultSet = statement.executeQuery(
                    "DECLARE @prev INT = @@LOCK_TIMEOUT; SET LOCK_TIMEOUT " + lockTimeoutMillis + "; SELECT @prev")) {
                if (resultSet.next()) {
                    return resultSet.getInt(1);
                }
            }
        }
        return MssqlWriteBehindOptions.LOCK_TIMEOUT_WAIT_FOREVER;
    }

    private int currentLockTimeout(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            applyQueryTimeout(statement);
            try (ResultSet resultSet = statement.executeQuery("SELECT @@LOCK_TIMEOUT")) {
                if (resultSet.next()) {
                    return resultSet.getInt(1);
                }
            }
        }
        return MssqlWriteBehindOptions.LOCK_TIMEOUT_WAIT_FOREVER;
    }

    private void setLockTimeout(Connection connection, int lockTimeoutMillis) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            applyQueryTimeout(statement);
            statement.execute("SET LOCK_TIMEOUT " + lockTimeoutMillis);
        }
    }

    private void applyQueryTimeout(Statement statement) throws SQLException {
        if (options.queryTimeoutSeconds() > 0) {
            statement.setQueryTimeout(options.queryTimeoutSeconds());
        }
    }

    private void recordWrite(long startedAtNanos, String observationTag) {
        if (performanceCollector == null) {
            return;
        }
        long elapsedMicros = (System.nanoTime() - startedAtNanos) / 1_000L;
        String normalizedTag = observationTag == null ? "" : observationTag.trim();
        if (normalizedTag.isBlank()) {
            performanceCollector.recordPostgresWrite("mssql:write-behind", elapsedMicros);
            return;
        }
        performanceCollector.recordPostgresWrite(providerTag(normalizedTag), elapsedMicros);
    }

    private String providerTag(String normalizedTag) {
        if (normalizedTag.regionMatches(true, 0, "mssql:", 0, "mssql:".length())) {
            return normalizedTag;
        }
        return "mssql:" + normalizedTag;
    }

    private String dominantObservationTag(List<QueuedWriteOperation> operations) {
        java.util.LinkedHashMap<String, Integer> counts = new java.util.LinkedHashMap<>();
        for (QueuedWriteOperation operation : operations) {
            String tag = operation.observationTag();
            if (tag == null || tag.isBlank()) {
                continue;
            }
            counts.merge(tag.trim(), 1, Integer::sum);
        }
        String bestTag = "";
        int bestCount = 0;
        for (Map.Entry<String, Integer> entry : counts.entrySet()) {
            if (entry.getValue() > bestCount) {
                bestTag = entry.getKey();
                bestCount = entry.getValue();
            }
        }
        return bestTag;
    }

    @Override
    public WriteFailureDetails classify(Exception exception) {
        return failureClassifier.classify(exception);
    }
}
