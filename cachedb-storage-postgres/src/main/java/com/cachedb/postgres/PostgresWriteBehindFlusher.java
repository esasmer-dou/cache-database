package com.reactor.cachedb.postgres;

import com.reactor.cachedb.core.config.EntityFlushPolicy;
import com.reactor.cachedb.core.config.PersistenceSemantics;
import com.reactor.cachedb.core.config.WriteBehindConfig;
import com.reactor.cachedb.core.model.OperationType;
import com.reactor.cachedb.core.queue.FailureClassifyingFlusher;
import com.reactor.cachedb.core.queue.QueuedWriteOperation;
import com.reactor.cachedb.core.queue.StoragePerformanceCollector;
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
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.StringJoiner;
import javax.sql.DataSource;
import org.postgresql.copy.CopyIn;
import org.postgresql.copy.CopyManager;
import org.postgresql.core.BaseConnection;

public final class PostgresWriteBehindFlusher extends AbstractJdbcWriteBehindFlusher implements FailureClassifyingFlusher {

    private final PostgresFailureClassifier failureClassifier;
    private final PostgresDatabaseDialect dialect;

    @Override
    protected com.reactor.cachedb.jdbc.JdbcDatabaseDialect dialectForValidation() { return dialect; }
    private final WriteBehindConfig config;
    private final StoragePerformanceCollector performanceCollector;
    private final FlushExecutionPolicy defaultFlushPolicy;
    private final java.util.concurrent.locks.ReentrantLock connectionCacheLock =
            new java.util.concurrent.locks.ReentrantLock();
    private final java.util.WeakHashMap<Connection, Boolean> realPostgresCache = new java.util.WeakHashMap<>();
    private final java.util.WeakHashMap<Connection, java.util.Set<String>> createdTempTables = new java.util.WeakHashMap<>();
    private final java.util.concurrent.ConcurrentHashMap<PgShapeKey, PgShapePlan> pgShapeCache =
            new java.util.concurrent.ConcurrentHashMap<>(16);

    private record PgShapeKey(
            OperationType type,
            String tableName,
            String idColumn,
            String versionColumn,
            List<String> columnNames) {
        private static PgShapeKey of(QueuedWriteOperation op) {
            List<String> cols = op.type() == OperationType.DELETE
                    ? List.of()
                    : List.copyOf(op.columns().keySet());
            return new PgShapeKey(op.type(), op.tableName(), op.idColumn(), op.versionColumn(), cols);
        }
    }

    private record PgShapePlan(
            List<String> colNames,
            JdbcWriteBehindSupport.ColumnKind[] kinds,
            String[] pgArrayTypes,
            boolean supportsUnnest,
            String upsertSingleSql,
            String upsertUnnestSql,
            String upsertCopyMergeSql,
            String upsertCopyStagingTable,
            String deleteSingleSql,
            String deleteUnnestSql,
            String deleteCopyMergeSql,
            String deleteCopyStagingTable,
            JdbcWriteBehindSupport.ColumnKind idKind,
            String pgIdArrayType) {}

    public PostgresWriteBehindFlusher(DataSource dataSource, EntityRegistry entityRegistry) {
        this(dataSource, entityRegistry, WriteBehindConfig.defaults(), null);
    }

    public PostgresWriteBehindFlusher(
            DataSource dataSource, EntityRegistry entityRegistry, WriteBehindConfig config) {
        this(dataSource, entityRegistry, config, null);
    }

    public PostgresWriteBehindFlusher(
            DataSource dataSource,
            EntityRegistry entityRegistry,
            WriteBehindConfig config,
            StoragePerformanceCollector performanceCollector) {
        super(dataSource, entityRegistry, JdbcWriteFence.Provider.POSTGRES, config.statementTimeoutSeconds());
        this.failureClassifier = new PostgresFailureClassifier();
        this.dialect = new PostgresDatabaseDialect();
        this.config = config;
        this.performanceCollector = performanceCollector;
        this.defaultFlushPolicy = new FlushExecutionPolicy(
                false,
                PersistenceSemantics.EXACT_SEQUENCE,
                config.postgresCopyBulkLoadEnabled(),
                config.postgresMultiRowFlushEnabled(),
                config.maxFlushBatchSize(),
                config.postgresMultiRowStatementRowLimit(),
                config.postgresCopyThreshold());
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
                flushAtomicBatch(List.of(operation));
            } finally {
                recordPostgresWrite(startedAt, operation.observationTag());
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
                flushBatchInternal(operations);
            } finally {
                if (!operations.isEmpty()) {
                    recordPostgresWrite(startedAt, dominantObservationTag(operations));
                }
            }
        } catch (SQLException unsafe) {
            throw safeSqlFailure(operations, unsafe);
        }
    }

    @Override
    public void flushAtomicBatch(List<QueuedWriteOperation> operations) throws SQLException {
        try {
            if (operations.isEmpty()) return;
            var prepared = prepareWrites(operations);
            initializeWriteFence(prepared);
            try (Connection connection = dataSource.getConnection()) {
                inTransaction(connection, prepared, null, null, accepted -> {
                    int index = 0;
                    while (index < accepted.size()) {
                        var operation = accepted.get(index);
                        if (operation.type() == OperationType.PATCH) {
                            index = patchConsecutiveBatch(connection, accepted, index);
                            continue;
                        }
                        int end = index + 1;
                        var policy = resolveFlushExecutionPolicy(operation);
                        while (end < accepted.size() && sameWriteShape(operation, accepted.get(end))
                                && policy.equals(resolveFlushExecutionPolicy(accepted.get(end)))) {
                            end++;
                        }
                        if (end - index == 1) {
                            if (operation.type() == OperationType.DELETE) delete(connection, operation);
                            else upsert(connection, operation);
                        } else {
                            var group = accepted.subList(index, end);
                            if (operation.type() == OperationType.DELETE) flushDeleteBatch(connection, group, policy);
                            else flushUpsertBatch(connection, group, policy);
                        }
                        index = end;
                    }
                });
            }
        } catch (SQLException unsafe) {
            throw safeSqlFailure(operations, unsafe);
        }
    }

    private void flushBatchInternal(List<QueuedWriteOperation> operations) throws SQLException {
        if (operations.isEmpty()) return;
        boolean hasPatch = operations.stream().anyMatch(op -> op.type() == OperationType.PATCH);
        List<QueuedWriteOperation> batchOperations = hasPatch || config.entityFlushPolicies().isEmpty()
                ? operations : normalizeOperations(operations);
        if (batchOperations.size() == 1) {
            flush(batchOperations.get(0));
            return;
        }
        var prepared = prepareWrites(batchOperations);
        initializeWriteFence(prepared);
        try (Connection connection = dataSource.getConnection()) {
            inTransaction(connection, prepared, null, null, accepted -> {
                if (hasPatch) {
                    int index = 0;
                    while (index < accepted.size()) {
                        var operation = accepted.get(index);
                        if (operation.type() == OperationType.PATCH) {
                            index = patchConsecutiveBatch(connection, accepted, index);
                            continue;
                        }
                        int end = index + 1;
                        var policy = resolveFlushExecutionPolicy(operation);
                        while (end < accepted.size() && sameWriteShape(operation, accepted.get(end))
                                && policy.equals(resolveFlushExecutionPolicy(accepted.get(end)))) end++;
                        var group = accepted.subList(index, end);
                        if (operation.type() == OperationType.DELETE) flushDeleteBatch(connection, group, policy);
                        else flushUpsertBatch(connection, group, policy);
                        index = end;
                    }
                    return;
                }
                if (config.entityFlushPolicies().isEmpty()) {
                    var groups = groupOperations(accepted, StatementKey::of);
                    FlushExecutionPolicy policy = defaultFlushExecutionPolicy();
                    for (var group : groups.entrySet()) {
                        if (group.getKey().delete()) flushDeleteBatch(connection, group.getValue(), policy);
                        else flushUpsertBatch(connection, group.getValue(), policy);
                    }
                } else {
                    var groups = groupOperations(accepted,
                            operation -> ExecutionKey.of(operation, resolveFlushExecutionPolicy(operation)));
                    for (var group : groups.entrySet()) {
                        if (group.getKey().statementKey().delete()) {
                            flushDeleteBatch(connection, group.getValue(), group.getKey().flushPolicy());
                        } else {
                            flushUpsertBatch(connection, group.getValue(), group.getKey().flushPolicy());
                        }
                    }
                }
            });
        }
    }

    @Override
    protected boolean coalesceWrites(List<QueuedWriteOperation> operations) {
        if (operations.stream().allMatch(operation -> resolveFlushExecutionPolicy(operation).stateCompactionEnabled())) {
            return true;
        }
        if (operations.size() <= 1) {
            return true;
        }
        java.util.HashSet<EntityOperationKey> seen = java.util.HashSet.newHashSet(operations.size());
        for (QueuedWriteOperation operation : operations) {
            if (operation.type() == OperationType.PATCH || !seen.add(EntityOperationKey.of(operation))) {
                return false;
            }
        }
        return true;
    }

    private void recordPostgresWrite(long startedAtNanos, String observationTag) {
        if (performanceCollector == null) {
            return;
        }
        long elapsedMicros = (System.nanoTime() - startedAtNanos) / 1_000L;
        String normalizedTag = observationTag == null ? "" : observationTag.trim();
        if (normalizedTag.isBlank()) {
            performanceCollector.recordPostgresWrite("postgres:write-behind", elapsedMicros);
            return;
        }
        performanceCollector.recordPostgresWrite(providerTag(normalizedTag), elapsedMicros);
    }

    private String providerTag(String normalizedTag) {
        if (normalizedTag.regionMatches(true, 0, "postgres:", 0, "postgres:".length())) {
            return normalizedTag;
        }
        return "postgres:" + normalizedTag;
    }

    private void delete(Connection connection, QueuedWriteOperation operation) throws SQLException {
        String sql = dialect.deleteSql(operation);
        try (PreparedStatement statement = prepareStatement(connection, sql)) {
            statement.setObject(
                    1,
                    JdbcWriteBehindSupport.convertValue(
                            operation.id(), columnType(operation, operation.idColumn())));
            statement.setLong(2, operation.version());
            VersionGuardedWriteSupport.verifySingleOutcome(
                    connection,
                    entityRegistry,
                    operation,
                    statement.executeUpdate(),
                    config.statementTimeoutSeconds());
        }
    }

    private void flushDeleteBatch(
            Connection connection,
            List<QueuedWriteOperation> operations,
            FlushExecutionPolicy flushPolicy)
            throws SQLException {
        int maxBatchSize = effectiveMaxBatchSize(flushPolicy, operations.size());
        for (int start = 0; start < operations.size(); start += maxBatchSize) {
            int end = Math.min(operations.size(), start + maxBatchSize);
            List<QueuedWriteOperation> chunk = operations.subList(start, end);
            if (flushPolicy.preferCopy()
                    && config.postgresCopyBulkLoadEnabled()
                    && chunk.size() >= flushPolicy.copyThreshold()) {
                flushDeleteCopy(connection, chunk);
                continue;
            }
            if (flushPolicy.preferMultiRow() && config.postgresMultiRowFlushEnabled()) {
                flushDeleteMultiRow(connection, chunk, flushPolicy.statementRowLimit());
                continue;
            }
            QueuedWriteOperation template = chunk.get(0);
            String sql = dialect.deleteSql(template);
            JdbcWriteBehindSupport.ColumnKind idKind =
                    JdbcWriteBehindSupport.ColumnKind.fromTypeName(columnType(template, template.idColumn()));
            try (PreparedStatement statement = prepareStatement(connection, sql)) {
                for (QueuedWriteOperation operation : chunk) {
                    JdbcWriteBehindSupport.bindTypedValue(statement, 1, operation.id(), idKind);
                    statement.setLong(2, operation.version());
                    statement.addBatch();
                }
                VersionGuardedWriteSupport.verifyBatchOutcome(
                        connection,
                        entityRegistry,
                        chunk,
                        statement.executeBatch(),
                        config.statementTimeoutSeconds());
            }
        }
    }

    private void upsert(Connection connection, QueuedWriteOperation operation) throws SQLException {
        List<Map.Entry<String, String>> entries = new ArrayList<>(operation.columns().entrySet());
        String sql = upsertSql(operation, entries);

        try (PreparedStatement statement = prepareStatement(connection, sql)) {
            bindUpsert(statement, operation, entries);
            VersionGuardedWriteSupport.verifySingleOutcome(
                    connection,
                    entityRegistry,
                    operation,
                    statement.executeUpdate(),
                    config.statementTimeoutSeconds());
        }
    }

    private void flushUpsertBatch(
            Connection connection,
            List<QueuedWriteOperation> operations,
            FlushExecutionPolicy flushPolicy)
            throws SQLException {
        int maxBatchSize = effectiveMaxBatchSize(flushPolicy, operations.size());
        boolean copyEligible = flushPolicy.preferCopy() && config.postgresCopyBulkLoadEnabled();
        boolean pg = isRealPostgres(connection);
        boolean multiRowEligible = flushPolicy.preferMultiRow() && config.postgresMultiRowFlushEnabled();
        for (int start = 0; start < operations.size(); start += maxBatchSize) {
            int end = Math.min(operations.size(), start + maxBatchSize);
            List<QueuedWriteOperation> chunk = operations.subList(start, end);
            int distinctLimit = (copyEligible || (pg && multiRowEligible))
                    ? maxBatchSize
                    : flushPolicy.statementRowLimit();
            for (List<QueuedWriteOperation> distinctChunk :
                    partitionDistinctIdentityBatches(chunk, distinctLimit)) {
                if (copyEligible && distinctChunk.size() >= flushPolicy.copyThreshold()) {
                    flushUpsertCopy(connection, distinctChunk);
                    continue;
                }
                if (flushPolicy.preferMultiRow() && config.postgresMultiRowFlushEnabled()) {
                    flushUpsertMultiRow(connection, distinctChunk, flushPolicy.statementRowLimit());
                    continue;
                }
                flushUpsertPreparedBatch(connection, distinctChunk);
            }
        }
    }

    private void flushUpsertPreparedBatch(
            Connection connection, List<QueuedWriteOperation> operations) throws SQLException {
        QueuedWriteOperation template = operations.get(0);
        PgShapePlan plan = cachedPgShapePlan(template);
        List<String> colNames = plan.colNames();
        JdbcWriteBehindSupport.ColumnKind[] kinds = plan.kinds();
        try (PreparedStatement statement = prepareStatement(connection, plan.upsertSingleSql())) {
            for (QueuedWriteOperation operation : operations) {
                Map<String, String> cols = operation.columns();
                for (int i = 0; i < colNames.size(); i++) {
                    JdbcWriteBehindSupport.bindTypedValue(statement, i + 1, cols.get(colNames.get(i)), kinds[i]);
                }
                statement.addBatch();
            }
            VersionGuardedWriteSupport.verifyBatchOutcome(
                    connection,
                    entityRegistry,
                    operations,
                    statement.executeBatch(),
                    config.statementTimeoutSeconds());
        }
    }

    private void flushDeleteMultiRow(
            Connection connection, List<QueuedWriteOperation> operations, int rowLimitOverride)
            throws SQLException {
        int rowLimit = Math.max(1, rowLimitOverride);
        boolean pg = isRealPostgres(connection);
        int effectiveLimit = pg ? Math.max(rowLimit, 512) : rowLimit;
        for (int start = 0; start < operations.size(); start += effectiveLimit) {
            int end = Math.min(operations.size(), start + effectiveLimit);
            List<QueuedWriteOperation> chunk = operations.subList(start, end);
            QueuedWriteOperation template = chunk.get(0);
            PgShapePlan plan = cachedPgShapePlan(template);
            JdbcWriteBehindSupport.ColumnKind idKind = plan.idKind();
            String pgIdArrayType = pg ? plan.pgIdArrayType() : null;
            if (pgIdArrayType != null && chunk.size() > 1) {
                flushDeleteUnnest(connection, plan, chunk);
                continue;
            }
            for (int subStart = 0; subStart < chunk.size(); subStart += rowLimit) {
                List<QueuedWriteOperation> subChunk = chunk.subList(subStart, Math.min(chunk.size(), subStart + rowLimit));
                String sql = dialect.deleteMultiRowSql(template, subChunk.size());
                try (PreparedStatement statement = prepareStatement(connection, sql)) {
                    int parameterIndex = 1;
                    for (QueuedWriteOperation operation : subChunk) {
                        JdbcWriteBehindSupport.bindTypedValue(statement, parameterIndex++, operation.id(), idKind);
                        statement.setLong(parameterIndex++, operation.version());
                    }
                    VersionGuardedWriteSupport.verifyAggregateOutcome(
                            connection,
                            entityRegistry,
                            subChunk,
                            statement.executeUpdate(),
                            config.statementTimeoutSeconds());
                }
            }
        }
    }

    private void flushDeleteUnnest(
            Connection connection,
            PgShapePlan plan,
            List<QueuedWriteOperation> chunk) throws SQLException {
        int n = chunk.size();
        Object[] ids = new Object[n];
        Long[] versions = new Long[n];
        JdbcWriteBehindSupport.ColumnKind idKind = plan.idKind();
        for (int i = 0; i < n; i++) {
            QueuedWriteOperation op = chunk.get(i);
            ids[i] = convertForPgArray(op.id(), idKind);
            versions[i] = op.version();
        }
        java.sql.Array idArr = connection.createArrayOf(plan.pgIdArrayType(), ids);
        java.sql.Array verArr = connection.createArrayOf("int8", versions);
        try (PreparedStatement statement = prepareStatement(connection, plan.deleteUnnestSql())) {
            statement.setArray(1, idArr);
            statement.setArray(2, verArr);
            VersionGuardedWriteSupport.verifyAggregateOutcome(
                    connection, entityRegistry, chunk, statement.executeUpdate(), config.statementTimeoutSeconds());
        } finally {
            freeArrayQuietly(idArr);
            freeArrayQuietly(verArr);
        }
    }

    private void flushUpsertMultiRow(
            Connection connection, List<QueuedWriteOperation> operations, int rowLimitOverride)
            throws SQLException {
        int rowLimit = Math.max(1, rowLimitOverride);
        boolean pg = isRealPostgres(connection);
        int effectiveLimit = pg ? Math.max(rowLimit, 512) : rowLimit;
        for (int start = 0; start < operations.size(); start += effectiveLimit) {
            int end = Math.min(operations.size(), start + effectiveLimit);
            List<QueuedWriteOperation> chunk = operations.subList(start, end);
            QueuedWriteOperation template = chunk.get(0);
            PgShapePlan plan = cachedPgShapePlan(template);
            if (pg && chunk.size() > 1 && plan.supportsUnnest()) {
                flushUpsertUnnest(connection, plan, chunk);
                continue;
            }
            List<String> colNames = plan.colNames();
            JdbcWriteBehindSupport.ColumnKind[] kinds = plan.kinds();
            List<Map.Entry<String, String>> entries = new ArrayList<>(template.columns().entrySet());
            for (int subStart = 0; subStart < chunk.size(); subStart += rowLimit) {
                List<QueuedWriteOperation> subChunk = chunk.subList(subStart, Math.min(chunk.size(), subStart + rowLimit));
                String sql = upsertMultiRowSql(template, entries, subChunk.size());
                try (PreparedStatement statement = prepareStatement(connection, sql)) {
                    int parameterIndex = 1;
                    for (QueuedWriteOperation operation : subChunk) {
                        Map<String, String> cols = operation.columns();
                        for (int valueIndex = 0; valueIndex < colNames.size(); valueIndex++) {
                            JdbcWriteBehindSupport.bindTypedValue(
                                    statement, parameterIndex++, cols.get(colNames.get(valueIndex)), kinds[valueIndex]);
                        }
                    }
                    VersionGuardedWriteSupport.verifyAggregateOutcome(
                            connection,
                            entityRegistry,
                            subChunk,
                            statement.executeUpdate(),
                            config.statementTimeoutSeconds());
                }
            }
        }
    }

    private void flushUpsertUnnest(
            Connection connection,
            PgShapePlan plan,
            List<QueuedWriteOperation> chunk) throws SQLException {
        List<String> colNames = plan.colNames();
        JdbcWriteBehindSupport.ColumnKind[] kinds = plan.kinds();
        String[] pgTypes = plan.pgArrayTypes();
        int colCount = colNames.size();
        int rowCount = chunk.size();
        java.sql.Array[] arrays = new java.sql.Array[colCount];
        try {
            for (int c = 0; c < colCount; c++) {
                String col = colNames.get(c);
                JdbcWriteBehindSupport.ColumnKind kind = kinds[c];
                Object[] colValues = new Object[rowCount];
                for (int r = 0; r < rowCount; r++) {
                    colValues[r] = convertForPgArray(chunk.get(r).columns().get(col), kind);
                }
                arrays[c] = connection.createArrayOf(pgTypes[c], colValues);
            }
            try (PreparedStatement statement = prepareStatement(connection, plan.upsertUnnestSql())) {
                for (int c = 0; c < colCount; c++) {
                    statement.setArray(c + 1, arrays[c]);
                }
                VersionGuardedWriteSupport.verifyAggregateOutcome(
                        connection, entityRegistry, chunk, statement.executeUpdate(), config.statementTimeoutSeconds());
            }
        } finally {
            for (java.sql.Array arr : arrays) {
                freeArrayQuietly(arr);
            }
        }
    }

    private PgShapePlan cachedPgShapePlan(QueuedWriteOperation template) {
        PgShapeKey key = PgShapeKey.of(template);
        PgShapePlan cached = pgShapeCache.get(key);
        if (cached != null) {
            return cached;
        }
        String idType = columnType(template, template.idColumn());
        JdbcWriteBehindSupport.ColumnKind idKind = JdbcWriteBehindSupport.ColumnKind.fromTypeName(idType);
        String pgIdArrayType = pgArrayTypeName(idKind);
        PgShapePlan computed;
        if (template.type() == OperationType.DELETE) {
            List<String> cols = List.of(template.idColumn(), template.versionColumn());
            String stagingTable = sessionTempTableName("cachedb_ds", template.tableName(), cols);
            String deleteUnnestSql = pgIdArrayType == null ? null :
                    "DELETE FROM " + template.tableName() + " target USING "
                            + "UNNEST(?::" + pgIdArrayType + "[], ?::int8[]) AS staged(id_val, ver_val) "
                            + "WHERE target." + template.idColumn() + " = staged.id_val "
                            + "AND (target." + template.versionColumn() + " IS NULL OR target."
                            + template.versionColumn() + " <= staged.ver_val)";
            String deleteCopyMergeSql = "DELETE FROM " + template.tableName() + " target USING " + stagingTable
                    + " staged WHERE target." + template.idColumn() + " = CAST(staged." + template.idColumn()
                    + " AS " + dialect.sqlCastType(idType) + ") AND (target." + template.versionColumn()
                    + " IS NULL OR target." + template.versionColumn() + " <= staged." + template.versionColumn() + ")";
            computed = new PgShapePlan(
                    cols, null, null, false,
                    null, null, null, null,
                    dialect.deleteSql(template), deleteUnnestSql, deleteCopyMergeSql, stagingTable,
                    idKind, pgIdArrayType);
        } else {
            List<Map.Entry<String, String>> entries = new ArrayList<>(template.columns().entrySet());
            List<String> colNames = List.copyOf(template.columns().keySet());
            JdbcWriteBehindSupport.ColumnKind[] kinds =
                    JdbcWriteBehindSupport.resolveColumnKinds(entityRegistry, template, colNames);
            int colCount = colNames.size();
            String[] pgTypes = new String[colCount];
            boolean supportsUnnest = true;
            StringJoiner colList = new StringJoiner(", ");
            StringJoiner unnestParams = new StringJoiner(", ");
            StringJoiner updateSet = new StringJoiner(", ");
            for (int c = 0; c < colCount; c++) {
                String col = colNames.get(c);
                String t = pgArrayTypeName(kinds[c]);
                pgTypes[c] = t;
                if (t == null) supportsUnnest = false;
                colList.add(col);
                if (t != null) unnestParams.add("?::" + t + "[]");
                if (!col.equals(template.idColumn())) {
                    updateSet.add(col + " = EXCLUDED." + col);
                }
            }
            String upsertUnnestSql = !supportsUnnest ? null :
                    "INSERT INTO " + template.tableName() + " (" + colList + ") "
                            + "SELECT * FROM UNNEST(" + unnestParams + ") AS v(" + colList + ") "
                            + "ON CONFLICT (" + template.idColumn() + ") DO UPDATE SET " + updateSet
                            + " WHERE " + template.tableName() + "." + template.versionColumn()
                            + " IS NULL OR EXCLUDED." + template.versionColumn() + " > "
                            + template.tableName() + "." + template.versionColumn();
            String stagingTable = sessionTempTableName("cachedb_us", template.tableName(), colNames);
            String upsertCopyMergeSql = "INSERT INTO " + template.tableName() + " (" + colList + ") SELECT "
                    + colList + " FROM " + stagingTable + " ON CONFLICT (" + template.idColumn()
                    + ") DO UPDATE SET " + updateSet + " WHERE " + template.tableName() + "."
                    + template.versionColumn() + " IS NULL OR EXCLUDED." + template.versionColumn()
                    + " > " + template.tableName() + "." + template.versionColumn();
            computed = new PgShapePlan(
                    colNames, kinds, pgTypes, supportsUnnest,
                    upsertSql(template, entries), upsertUnnestSql, upsertCopyMergeSql, stagingTable,
                    null, null, null, null,
                    idKind, pgIdArrayType);
        }
        if (pgShapeCache.size() < 256) {
            pgShapeCache.putIfAbsent(key, computed);
        }
        return computed;
    }

    private Connection physicalConnection(Connection connection) {
        try {
            var md = connection.getMetaData();
            return md == null ? connection : (md.getConnection() != null ? md.getConnection() : connection);
        } catch (SQLException | RuntimeException ignored) {
            return connection;
        }
    }

    private boolean isRealPostgres(Connection connection) {
        connectionCacheLock.lock();
        try {
            Boolean cached = realPostgresCache.get(connection);
            if (cached != null) return cached;
        } finally {
            connectionCacheLock.unlock();
        }
        boolean result = false;
        try {
            var md = connection.getMetaData();
            var physical = md == null ? null : md.getConnection();
            result = physical != null && physical.getClass().getName().startsWith("org.postgresql.");
        } catch (SQLException ignored) {
            result = false;
        }
        connectionCacheLock.lock();
        try {
            realPostgresCache.put(connection, result);
        } finally {
            connectionCacheLock.unlock();
        }
        return result;
    }

    private boolean hasSessionTempTable(Connection physical, String tableName) {
        connectionCacheLock.lock();
        try {
            var set = createdTempTables.get(physical);
            return set != null && set.contains(tableName);
        } finally {
            connectionCacheLock.unlock();
        }
    }

    private void markSessionTempTable(Connection physical, String tableName) {
        connectionCacheLock.lock();
        try {
            createdTempTables.computeIfAbsent(physical, ignored -> new java.util.HashSet<>()).add(tableName);
        } finally {
            connectionCacheLock.unlock();
        }
    }

    private static boolean supportsUnnestUpsert(JdbcWriteBehindSupport.ColumnKind[] kinds) {
        for (JdbcWriteBehindSupport.ColumnKind kind : kinds) {
            if (pgArrayTypeName(kind) == null) {
                return false;
            }
        }
        return true;
    }

    private static String pgArrayTypeName(JdbcWriteBehindSupport.ColumnKind kind) {
        return switch (kind) {
            case STRING -> "text";
            case INT -> "int4";
            case LONG -> "int8";
            case SHORT, BYTE -> "int2";
            case BOOLEAN -> "bool";
            case DOUBLE -> "float8";
            case FLOAT -> "float4";
            case BIG_DECIMAL -> "numeric";
            case LOCAL_DATE -> "date";
            case LOCAL_DATE_TIME -> "timestamp";
            case INSTANT, OFFSET_DATE_TIME -> "timestamptz";
        };
    }

    private static Object convertForPgArray(String value, JdbcWriteBehindSupport.ColumnKind kind) {
        if (value == null) return null;
        return switch (kind) {
            case STRING -> value;
            case INT -> Integer.valueOf(value);
            case LONG -> Long.valueOf(value);
            case SHORT -> Short.valueOf(value);
            case BYTE -> Short.valueOf(Byte.parseByte(value));
            case BOOLEAN -> Boolean.valueOf(value);
            case DOUBLE -> Double.valueOf(value);
            case FLOAT -> Float.valueOf(value);
            case BIG_DECIMAL -> new java.math.BigDecimal(value);
            case LOCAL_DATE -> java.sql.Date.valueOf(java.time.LocalDate.parse(value));
            case LOCAL_DATE_TIME -> java.sql.Timestamp.valueOf(java.time.LocalDateTime.parse(value));
            case INSTANT -> java.sql.Timestamp.from(java.time.Instant.parse(value));
            case OFFSET_DATE_TIME -> java.sql.Timestamp.from(java.time.OffsetDateTime.parse(value).toInstant());
        };
    }

    private static void freeArrayQuietly(java.sql.Array array) {
        if (array != null) {
            try { array.free(); } catch (SQLException | UnsupportedOperationException ignored) { }
        }
    }

    static List<List<QueuedWriteOperation>> partitionDistinctIdentityBatches(
            List<QueuedWriteOperation> operations, int rowLimitOverride) {
        return JdbcWriteBehindSupport.partitionDistinctIdentityBatches(
                operations, rowLimitOverride);
    }

    private void flushDeleteCopy(Connection connection, List<QueuedWriteOperation> operations)
            throws SQLException {
        QueuedWriteOperation template = operations.get(0);
        PgShapePlan plan = cachedPgShapePlan(template);
        List<String> columns = plan.colNames();
        String stagingTable = plan.deleteCopyStagingTable();
        Connection physical = physicalConnection(connection);
        if (!hasSessionTempTable(physical, stagingTable)) {
            try (PreparedStatement createStatement =
                    prepareStatement(
                            connection,
                            "CREATE TEMP TABLE IF NOT EXISTS "
                                    + stagingTable
                                    + " ("
                                    + template.idColumn()
                                    + " TEXT, "
                                    + template.versionColumn()
                                    + " BIGINT) ON COMMIT DELETE ROWS")) {
                createStatement.executeUpdate();
            }
            markSessionTempTable(physical, stagingTable);
        }
        streamDeleteCsv(connection, stagingTable, columns, operations);
        try (PreparedStatement statement = prepareStatement(connection, plan.deleteCopyMergeSql())) {
            VersionGuardedWriteSupport.verifyAggregateOutcome(
                    connection,
                    entityRegistry,
                    operations,
                    statement.executeUpdate(),
                    config.statementTimeoutSeconds());
        }
    }

    private void flushUpsertCopy(Connection connection, List<QueuedWriteOperation> operations)
            throws SQLException {
        QueuedWriteOperation template = operations.get(0);
        PgShapePlan plan = cachedPgShapePlan(template);
        List<String> columns = plan.colNames();
        String stagingTable = plan.upsertCopyStagingTable();
        Connection physical = physicalConnection(connection);
        if (!hasSessionTempTable(physical, stagingTable)) {
            try (PreparedStatement createStatement =
                    prepareStatement(
                            connection,
                            "CREATE TEMP TABLE IF NOT EXISTS "
                                    + stagingTable
                                    + " (LIKE "
                                    + template.tableName()
                                    + " INCLUDING DEFAULTS) ON COMMIT DELETE ROWS")) {
                createStatement.executeUpdate();
            }
            markSessionTempTable(physical, stagingTable);
        }
        streamUpsertCsv(connection, stagingTable, columns, operations);
        try (PreparedStatement statement = prepareStatement(connection, plan.upsertCopyMergeSql())) {
            VersionGuardedWriteSupport.verifyAggregateOutcome(
                    connection,
                    entityRegistry,
                    operations,
                    statement.executeUpdate(),
                    config.statementTimeoutSeconds());
        }
    }

    private String upsertSql(
            QueuedWriteOperation operation, List<Map.Entry<String, String>> entries) {
        return dialect.upsertSql(operation, entries);
    }

    private PreparedStatement prepareStatement(Connection connection, String sql)
            throws SQLException {
        PreparedStatement statement = connection.prepareStatement(sql);
        statement.setQueryTimeout(config.statementTimeoutSeconds());
        return statement;
    }

    private String upsertMultiRowSql(
            QueuedWriteOperation operation, List<Map.Entry<String, String>> entries, int rowCount) {
        return dialect.upsertMultiRowSql(operation, entries, rowCount);
    }

    private void bindUpsert(
            PreparedStatement statement,
            QueuedWriteOperation operation,
            List<Map.Entry<String, String>> entries)
            throws SQLException {
        JdbcWriteBehindSupport.bindUpsert(statement, operation, entityRegistry, entries);
    }

    static String columnValue(QueuedWriteOperation operation, String columnName) {
        return JdbcWriteBehindSupport.columnValue(operation, columnName);
    }

    static List<String> orderedColumnValues(
            QueuedWriteOperation operation, List<Map.Entry<String, String>> entries) {
        return JdbcWriteBehindSupport.orderedColumnValues(operation, entries);
    }

    private String columnType(QueuedWriteOperation operation, String columnName) {
        return JdbcWriteBehindSupport.columnType(entityRegistry, operation, columnName);
    }

    private String sqlCastType(QueuedWriteOperation operation, String columnName) {
        return dialect.sqlCastType(columnType(operation, columnName));
    }

    private void streamDeleteCsv(
            Connection connection,
            String stagingTable,
            List<String> columns,
            List<QueuedWriteOperation> operations) throws SQLException {
        if (operations.isEmpty()) return;
        CopyManager copyManager = new CopyManager(connection.unwrap(BaseConnection.class));
        String copySql = "COPY " + stagingTable + " (" + String.join(", ", columns)
                + ") FROM STDIN WITH (FORMAT csv, NULL '\\N')";
        CopyIn copyIn = null;
        try {
            copyIn = copyManager.copyIn(copySql);
            CsvChunkWriter writer = new CsvChunkWriter(copyIn);
            for (QueuedWriteOperation op : operations) {
                writer.writeValue(op.id());
                writer.writeByte((byte) ',');
                writer.writeValue(Long.toString(op.version()));
                writer.writeByte((byte) '\n');
            }
            writer.flush();
            copyIn.endCopy();
        } catch (Exception exception) {
            if (copyIn != null && copyIn.isActive()) {
                try { copyIn.cancelCopy(); } catch (SQLException ignored) {}
            }
            if (exception instanceof SQLException sqlException) throw sqlException;
            throw new SQLException("COPY failed for staging table " + stagingTable, exception);
        }
    }

    private void streamUpsertCsv(
            Connection connection,
            String stagingTable,
            List<String> columns,
            List<QueuedWriteOperation> operations) throws SQLException {
        if (operations.isEmpty()) return;
        CopyManager copyManager = new CopyManager(connection.unwrap(BaseConnection.class));
        String copySql = "COPY " + stagingTable + " (" + String.join(", ", columns)
                + ") FROM STDIN WITH (FORMAT csv, NULL '\\N')";
        int colCount = columns.size();
        CopyIn copyIn = null;
        try {
            copyIn = copyManager.copyIn(copySql);
            CsvChunkWriter writer = new CsvChunkWriter(copyIn);
            for (QueuedWriteOperation op : operations) {
                Map<String, String> values = op.columns();
                for (int c = 0; c < colCount; c++) {
                    if (c > 0) writer.writeByte((byte) ',');
                    writer.writeValue(values.get(columns.get(c)));
                }
                writer.writeByte((byte) '\n');
            }
            writer.flush();
            copyIn.endCopy();
        } catch (Exception exception) {
            if (copyIn != null && copyIn.isActive()) {
                try { copyIn.cancelCopy(); } catch (SQLException ignored) {}
            }
            if (exception instanceof SQLException sqlException) throw sqlException;
            throw new SQLException("COPY failed for staging table " + stagingTable, exception);
        }
    }

    private static final class CsvChunkWriter {
        private final CopyIn copyIn;
        private final byte[] buffer = new byte[8192];
        private int pos;

        CsvChunkWriter(CopyIn copyIn) {
            this.copyIn = copyIn;
        }

        void writeByte(byte b) throws SQLException {
            if (pos >= buffer.length) flush();
            buffer[pos++] = b;
        }

        void writeValue(String value) throws SQLException {
            if (value == null) {
                writeByte((byte) '\\');
                writeByte((byte) 'N');
                return;
            }
            int len = value.length();
            boolean quote = len == 2 && value.charAt(0) == '\\' && value.charAt(1) == 'N';
            if (!quote) {
                for (int i = 0; i < len; i++) {
                    char c = value.charAt(i);
                    if (c == ',' || c == '"' || c == '\n' || c == '\r') {
                        quote = true;
                        break;
                    }
                }
            }
            if (quote) writeByte((byte) '"');
            for (int i = 0; i < len; i++) {
                char c = value.charAt(i);
                if (c < 0x80) {
                    if (quote && c == '"') {
                        writeByte((byte) '"');
                        writeByte((byte) '"');
                    } else {
                        writeByte((byte) c);
                    }
                } else if (c < 0x800) {
                    writeByte((byte) (0xC0 | (c >> 6)));
                    writeByte((byte) (0x80 | (c & 0x3F)));
                } else if (Character.isHighSurrogate(c) && i + 1 < len && Character.isLowSurrogate(value.charAt(i + 1))) {
                    int cp = Character.toCodePoint(c, value.charAt(++i));
                    writeByte((byte) (0xF0 | (cp >> 18)));
                    writeByte((byte) (0x80 | ((cp >> 12) & 0x3F)));
                    writeByte((byte) (0x80 | ((cp >> 6) & 0x3F)));
                    writeByte((byte) (0x80 | (cp & 0x3F)));
                } else {
                    writeByte((byte) (0xE0 | (c >> 12)));
                    writeByte((byte) (0x80 | ((c >> 6) & 0x3F)));
                    writeByte((byte) (0x80 | (c & 0x3F)));
                }
            }
            if (quote) writeByte((byte) '"');
        }

        void flush() throws SQLException {
            if (pos > 0) {
                copyIn.writeToCopy(buffer, 0, pos);
                pos = 0;
            }
        }
    }

    private static String sessionTempTableName(String prefix, String tableName, List<String> columns) {
        long hash = 0xcbf29ce484222325L;
        hash = fnv1a(hash, tableName);
        for (String col : columns) {
            hash = fnv1a(hash, "\0");
            hash = fnv1a(hash, col);
        }
        return prefix + "_" + Long.toUnsignedString(hash, 36);
    }

    private static long fnv1a(long hash, String text) {
        for (int i = 0; i < text.length(); i++) {
            hash ^= text.charAt(i);
            hash *= 0x100000001b3L;
        }
        return hash;
    }

    private List<QueuedWriteOperation> normalizeOperations(List<QueuedWriteOperation> operations) {
        if (operations.size() < 4) {
            return operations;
        }
        ArrayList<QueuedWriteOperation> passthrough = new ArrayList<>(operations.size());
        LinkedHashMap<EntityOperationKey, QueuedWriteOperation> compacted = new LinkedHashMap<>();
        for (QueuedWriteOperation operation : operations) {
            FlushExecutionPolicy flushPolicy = resolveFlushExecutionPolicy(operation);
            if (!flushPolicy.stateCompactionEnabled()) {
                passthrough.add(operation);
                continue;
            }
            EntityOperationKey key = EntityOperationKey.of(operation);
            QueuedWriteOperation current = compacted.get(key);
            if (current == null || operation.version() >= current.version()) {
                compacted.put(key, operation);
            }
        }
        if (compacted.isEmpty()) {
            return operations;
        }
        ArrayList<QueuedWriteOperation> normalized =
                new ArrayList<>(passthrough.size() + compacted.size());
        normalized.addAll(passthrough);
        normalized.addAll(compacted.values());
        return normalized;
    }

    private int effectiveMaxBatchSize(FlushExecutionPolicy flushPolicy, int availableSize) {
        int configured =
                flushPolicy.maxBatchSize() > 0 ? flushPolicy.maxBatchSize() : availableSize;
        return Math.max(1, configured);
    }

    private FlushExecutionPolicy defaultFlushExecutionPolicy() {
        return defaultFlushPolicy;
    }

    private FlushExecutionPolicy resolveFlushExecutionPolicy(QueuedWriteOperation operation) {
        EntityFlushPolicy matchedPolicy =
                config.entityFlushPolicies().stream()
                        .filter(policy -> policy.matches(operation))
                        .max(Comparator.comparingInt(EntityFlushPolicy::specificity))
                        .orElse(null);
        if (matchedPolicy == null) {
            return defaultFlushExecutionPolicy();
        }
        return new FlushExecutionPolicy(
                matchedPolicy.effectivePersistenceSemantics().stateCompactionEnabled(),
                matchedPolicy.effectivePersistenceSemantics(),
                matchedPolicy.preferCopy(),
                matchedPolicy.preferMultiRow(),
                matchedPolicy.maxBatchSize() > 0
                        ? matchedPolicy.maxBatchSize()
                        : config.maxFlushBatchSize(),
                matchedPolicy.statementRowLimit() > 0
                        ? matchedPolicy.statementRowLimit()
                        : config.postgresMultiRowStatementRowLimit(),
                matchedPolicy.copyThreshold() > 0
                        ? matchedPolicy.copyThreshold()
                        : config.postgresCopyThreshold());
    }

    @Override
    public WriteFailureDetails classify(Exception exception) {
        return failureClassifier.classify(exception);
    }

    private String dominantObservationTag(List<QueuedWriteOperation> operations) {
        LinkedHashMap<String, Integer> counts = new LinkedHashMap<>();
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

    private record StatementKey(
            OperationType type,
            String tableName,
            String idColumn,
            String versionColumn,
            List<String> columns,
            boolean delete) {
        private static StatementKey of(QueuedWriteOperation operation) {
            return new StatementKey(
                    operation.type(),
                    operation.tableName(),
                    operation.idColumn(),
                    operation.versionColumn(),
                    List.copyOf(operation.columns().keySet()),
                    operation.type() == OperationType.DELETE);
        }
    }

    private record ExecutionKey(StatementKey statementKey, FlushExecutionPolicy flushPolicy) {
        private static ExecutionKey of(
                QueuedWriteOperation operation, FlushExecutionPolicy flushPolicy) {
            return new ExecutionKey(StatementKey.of(operation), flushPolicy);
        }
    }

    private record FlushExecutionPolicy(
            boolean stateCompactionEnabled,
            PersistenceSemantics persistenceSemantics,
            boolean preferCopy,
            boolean preferMultiRow,
            int maxBatchSize,
            int statementRowLimit,
            int copyThreshold) {}

    private record EntityOperationKey(String tableName, String id) {
        private static EntityOperationKey of(QueuedWriteOperation operation) {
            return new EntityOperationKey(operation.tableName(), operation.id());
        }
    }
}
