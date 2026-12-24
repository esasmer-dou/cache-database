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
    private final int adaptiveBatchCeiling;
    private static final int TEMP_RING_SIZE = 64;
    private static final int TEMP_RING_MASK = TEMP_RING_SIZE - 1;
    private static final int UNNEST_PREFERRED_MAX_ROWS = 2_048;
    private record SessionTempEntry(
            java.lang.ref.WeakReference<Connection> ref, java.util.Set<String> tables) {}
    private final java.util.concurrent.atomic.AtomicReferenceArray<SessionTempEntry> confirmedTempTables =
            new java.util.concurrent.atomic.AtomicReferenceArray<>(TEMP_RING_SIZE);
    private final ThreadLocal<ArrayList<String>> pendingTxTempTables = new ThreadLocal<>();
    private final java.util.concurrent.ConcurrentHashMap<PgShapeKey, PgShapePlan> pgShapeCache =
            new java.util.concurrent.ConcurrentHashMap<>(16);
    private final java.util.concurrent.ConcurrentHashMap<PatchShapePlan, PgPatchPlan> pgPatchPlanCache =
            new java.util.concurrent.ConcurrentHashMap<>(16);

    private record PgPatchPlan(String sql, String idArrayType, String[] changeArrayTypes) {}

    private record PgShapeKey(
            OperationType type,
            String tableName,
            String idColumn,
            String versionColumn,
            List<String> columnNames) {
        private static PgShapeKey of(QueuedWriteOperation op) {
            List<String> cols = op.type() == OperationType.DELETE
                    ? List.of()
                    : columnNamesList(op.columns());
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
            String upsertCopySql,
            String upsertCopyMergeSql,
            String upsertCopyStagingTable,
            String deleteSingleSql,
            String deleteUnnestSql,
            String deleteCopySql,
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
        this.adaptiveBatchCeiling = Math.max(
                config.maxFlushBatchSize(),
                Math.max(config.adaptiveHighFlushBatchSize(), config.adaptiveCriticalFlushBatchSize()));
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
        flushBatch(operations, config.maxFlushBatchSize());
    }

    @Override
    public void flushBatch(List<QueuedWriteOperation> operations, int targetBatchSize) throws SQLException {
        try {
            long startedAt = System.nanoTime();
            try {
                int effectiveMax = Math.max(1, Math.min(Math.max(targetBatchSize, config.maxFlushBatchSize()), adaptiveBatchCeiling));
                flushBatchInternal(operations, effectiveMax);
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
                inPostgresTransaction(connection, prepared, accepted -> {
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

    private void flushBatchInternal(List<QueuedWriteOperation> operations, int effectiveMaxBatchSize) throws SQLException {
        if (operations.isEmpty()) return;
        boolean foundPatch = false;
        for (int i = 0, n = operations.size(); i < n; i++) {
            if (operations.get(i).type() == OperationType.PATCH) {
                foundPatch = true;
                break;
            }
        }
        final boolean hasPatch = foundPatch;
        List<QueuedWriteOperation> batchOperations = hasPatch || config.entityFlushPolicies().isEmpty()
                ? operations : normalizeOperations(operations);
        if (batchOperations.size() == 1) {
            flush(batchOperations.get(0));
            return;
        }
        FlushExecutionPolicy batchDefaultPolicy = effectiveMaxBatchSize == defaultFlushPolicy.maxBatchSize()
                ? defaultFlushPolicy
                : new FlushExecutionPolicy(
                        defaultFlushPolicy.stateCompactionEnabled(),
                        defaultFlushPolicy.persistenceSemantics(),
                        defaultFlushPolicy.preferCopy(),
                        defaultFlushPolicy.preferMultiRow(),
                        effectiveMaxBatchSize,
                        defaultFlushPolicy.statementRowLimit(),
                        defaultFlushPolicy.copyThreshold());
        var prepared = prepareWrites(batchOperations);
        initializeWriteFence(prepared);
        try (Connection connection = dataSource.getConnection()) {
            inPostgresTransaction(connection, prepared, accepted -> {
                if (hasPatch) {
                    int index = 0;
                    while (index < accepted.size()) {
                        var operation = accepted.get(index);
                        if (operation.type() == OperationType.PATCH) {
                            index = patchConsecutiveBatch(connection, accepted, index);
                            continue;
                        }
                        int end = index + 1;
                        var policy = resolveFlushExecutionPolicy(operation, batchDefaultPolicy);
                        while (end < accepted.size() && sameWriteShape(operation, accepted.get(end))
                                && policy.equals(resolveFlushExecutionPolicy(accepted.get(end), batchDefaultPolicy))) end++;
                        var group = accepted.subList(index, end);
                        if (operation.type() == OperationType.DELETE) flushDeleteBatch(connection, group, policy);
                        else flushUpsertBatch(connection, group, policy);
                        index = end;
                    }
                    return;
                }
                if (config.entityFlushPolicies().isEmpty()) {
                    var groups = groupOperations(accepted, StatementKey::of);
                    for (var group : groups.entrySet()) {
                        if (group.getKey().delete()) flushDeleteBatch(connection, group.getValue(), batchDefaultPolicy);
                        else flushUpsertBatch(connection, group.getValue(), batchDefaultPolicy);
                    }
                } else {
                    var groups = groupOperations(accepted,
                            operation -> ExecutionKey.of(operation, resolveFlushExecutionPolicy(operation, batchDefaultPolicy)));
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
        if (!config.entityFlushPolicies().isEmpty()) {
            boolean allCompact = true;
            for (int i = 0, n = operations.size(); i < n; i++) {
                if (!resolveFlushExecutionPolicy(operations.get(i)).stateCompactionEnabled()) {
                    allCompact = false;
                    break;
                }
            }
            if (allCompact) {
                return true;
            }
        } else if (defaultFlushPolicy.stateCompactionEnabled()) {
            return true;
        }
        if (operations.size() <= 1) {
            return true;
        }
        java.util.HashSet<EntityOperationKey> seen = java.util.HashSet.newHashSet(operations.size());
        for (int i = 0, n = operations.size(); i < n; i++) {
            QueuedWriteOperation operation = operations.get(i);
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

    private void inPostgresTransaction(
            Connection connection,
            PreparedWrites prepared,
            BatchWriter work)
            throws SQLException {
        ArrayList<String> pending = new ArrayList<>(2);
        ArrayList<String> previous = pendingTxTempTables.get();
        pendingTxTempTables.set(pending);
        try {
            inTransaction(connection, prepared, null, null, work);
            if (!pending.isEmpty()) {
                Connection physical = physicalConnection(connection);
                for (int i = 0; i < pending.size(); i++) {
                    markSessionTempTable(physical, pending.get(i));
                }
            }
        } finally {
            if (previous == null) pendingTxTempTables.remove();
            else pendingTxTempTables.set(previous);
        }
    }

    private void delete(Connection connection, QueuedWriteOperation operation) throws SQLException {
        PgShapePlan plan = cachedPgShapePlan(operation);
        try (PreparedStatement statement = prepareStatement(connection, plan.deleteSingleSql())) {
            JdbcWriteBehindSupport.bindTypedValue(statement, 1, operation.id(), plan.idKind());
            statement.setLong(2, operation.version());
            VersionGuardedWriteSupport.verifySingleOutcome(
                    connection,
                    entityRegistry,
                    operation,
                    statement.executeUpdate(),
                    config.statementTimeoutSeconds());
        }
    }

    private int effectiveCopyThreshold(FlushExecutionPolicy flushPolicy, boolean pg, boolean multiRowEligible) {
        int configured = flushPolicy.copyThreshold();
        if (pg && multiRowEligible && configured >= 512) {
            return Math.max(configured, UNNEST_PREFERRED_MAX_ROWS);
        }
        return configured;
    }

    private void flushDeleteBatch(
            Connection connection,
            List<QueuedWriteOperation> operations,
            FlushExecutionPolicy flushPolicy)
            throws SQLException {
        int maxBatchSize = effectiveMaxBatchSize(flushPolicy, operations.size());
        boolean pg = isRealPostgres(connection);
        boolean multiRowEligible = flushPolicy.preferMultiRow() && config.postgresMultiRowFlushEnabled();
        int copyThreshold = effectiveCopyThreshold(flushPolicy, pg, multiRowEligible);
        for (int start = 0; start < operations.size(); start += maxBatchSize) {
            int end = Math.min(operations.size(), start + maxBatchSize);
            List<QueuedWriteOperation> chunk = operations.subList(start, end);
            if (flushPolicy.preferCopy()
                    && config.postgresCopyBulkLoadEnabled()
                    && chunk.size() >= copyThreshold) {
                flushDeleteCopy(connection, chunk);
                continue;
            }
            if (multiRowEligible) {
                flushDeleteMultiRow(connection, chunk, flushPolicy.statementRowLimit());
                continue;
            }
            QueuedWriteOperation template = chunk.get(0);
            PgShapePlan plan = cachedPgShapePlan(template);
            JdbcWriteBehindSupport.ColumnKind idKind = plan.idKind();
            try (PreparedStatement statement = prepareStatement(connection, plan.deleteSingleSql())) {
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
        PgShapePlan plan = cachedPgShapePlan(operation);
        List<String> colNames = plan.colNames();
        JdbcWriteBehindSupport.ColumnKind[] kinds = plan.kinds();
        int colCount = colNames.size();
        Map<String, String> cols = operation.columns();
        try (PreparedStatement statement = prepareStatement(connection, plan.upsertSingleSql())) {
            if (cols instanceof com.reactor.cachedb.core.model.IndexedColumnMap idx
                    && !idx.hasExtraColumns() && idx.columnNames().equals(colNames)) {
                for (int i = 0; i < colCount; i++) {
                    JdbcWriteBehindSupport.bindTypedValue(statement, i + 1, idx.valueAt(i), kinds[i]);
                }
            } else {
                for (int i = 0; i < colCount; i++) {
                    JdbcWriteBehindSupport.bindTypedValue(statement, i + 1, cols.get(colNames.get(i)), kinds[i]);
                }
            }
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
        int copyThreshold = effectiveCopyThreshold(flushPolicy, pg, multiRowEligible);
        for (int start = 0; start < operations.size(); start += maxBatchSize) {
            int end = Math.min(operations.size(), start + maxBatchSize);
            List<QueuedWriteOperation> chunk = operations.subList(start, end);
            int distinctLimit = (copyEligible || (pg && multiRowEligible))
                    ? maxBatchSize
                    : flushPolicy.statementRowLimit();
            for (List<QueuedWriteOperation> distinctChunk :
                    partitionDistinctIdentityBatches(chunk, distinctLimit)) {
                if (copyEligible && distinctChunk.size() >= copyThreshold) {
                    flushUpsertCopy(connection, distinctChunk);
                    continue;
                }
                if (multiRowEligible) {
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
            int colCount = colNames.size();
            for (QueuedWriteOperation operation : operations) {
                Map<String, String> cols = operation.columns();
                if (cols instanceof com.reactor.cachedb.core.model.IndexedColumnMap idx
                        && !idx.hasExtraColumns() && idx.columnNames().equals(colNames)) {
                    for (int i = 0; i < colCount; i++) {
                        JdbcWriteBehindSupport.bindTypedValue(statement, i + 1, idx.valueAt(i), kinds[i]);
                    }
                } else {
                    for (int i = 0; i < colCount; i++) {
                        JdbcWriteBehindSupport.bindTypedValue(statement, i + 1, cols.get(colNames.get(i)), kinds[i]);
                    }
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
        int effectiveLimit = pg ? Math.max(rowLimit, UNNEST_PREFERRED_MAX_ROWS) : rowLimit;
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
        JdbcWriteBehindSupport.ColumnKind idKind = plan.idKind();
        org.postgresql.PGConnection pgConn = unwrapPgConnection(connection);
        java.sql.Array idArr = createPgTypedArray(connection, pgConn, plan.pgIdArrayType(), idKind, n, i -> chunk.get(i).id());
        long[] primitiveVersions = new long[n];
        for (int i = 0; i < n; i++) {
            primitiveVersions[i] = chunk.get(i).version();
        }
        java.sql.Array verArr = createPgPrimitiveLongArray(connection, pgConn, primitiveVersions);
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
        int effectiveLimit = pg ? Math.max(rowLimit, UNNEST_PREFERRED_MAX_ROWS) : rowLimit;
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
                    int colCount = colNames.size();
                    for (QueuedWriteOperation operation : subChunk) {
                        Map<String, String> cols = operation.columns();
                        if (cols instanceof com.reactor.cachedb.core.model.IndexedColumnMap idx
                                && !idx.hasExtraColumns() && idx.columnNames().equals(colNames)) {
                            for (int valueIndex = 0; valueIndex < colCount; valueIndex++) {
                                JdbcWriteBehindSupport.bindTypedValue(
                                        statement, parameterIndex++, idx.valueAt(valueIndex), kinds[valueIndex]);
                            }
                        } else {
                            for (int valueIndex = 0; valueIndex < colCount; valueIndex++) {
                                JdbcWriteBehindSupport.bindTypedValue(
                                        statement, parameterIndex++, cols.get(colNames.get(valueIndex)), kinds[valueIndex]);
                            }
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
        org.postgresql.PGConnection pgConn = unwrapPgConnection(connection);
        java.sql.Array[] arrays = new java.sql.Array[colCount];
        boolean allIndexed = true;
        for (int r = 0; r < rowCount; r++) {
            Map<String, String> m = chunk.get(r).columns();
            if (!(m instanceof com.reactor.cachedb.core.model.IndexedColumnMap idx)
                    || idx.hasExtraColumns() || !idx.columnNames().equals(colNames)) {
                allIndexed = false;
                break;
            }
        }
        try {
            for (int c = 0; c < colCount; c++) {
                final int colIdx = c;
                if (allIndexed) {
                    arrays[c] = createPgTypedArray(
                            connection, pgConn, pgTypes[c], kinds[c], rowCount,
                            r -> ((com.reactor.cachedb.core.model.IndexedColumnMap) chunk.get(r).columns()).valueAt(colIdx));
                } else {
                    String col = colNames.get(c);
                    arrays[c] = createPgTypedArray(
                            connection, pgConn, pgTypes[c], kinds[c], rowCount,
                            r -> chunk.get(r).columns().get(col));
                }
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

    private static org.postgresql.PGConnection unwrapPgConnection(Connection connection) {
        try {
            if (connection instanceof org.postgresql.PGConnection pg) return pg;
            if (connection.isWrapperFor(org.postgresql.PGConnection.class)) {
                return connection.unwrap(org.postgresql.PGConnection.class);
            }
        } catch (SQLException | RuntimeException ignored) { }
        return null;
    }

    private static java.sql.Array createPgPrimitiveLongArray(
            Connection connection, org.postgresql.PGConnection pgConn, long[] primitive) throws SQLException {
        if (pgConn != null) {
            return pgConn.createArrayOf("int8", primitive);
        }
        Long[] boxed = new Long[primitive.length];
        for (int i = 0; i < primitive.length; i++) boxed[i] = primitive[i];
        return connection.createArrayOf("int8", boxed);
    }

    /**
     * Builds concrete typed primitive/reference arrays so pgjdbc's {@code ArrayEncoding} uses
     * binary wire encoding instead of falling back to text-mode serialization on {@code Object[]}.
     */
    private static java.sql.Array createPgTypedArray(
            Connection connection,
            org.postgresql.PGConnection pgConn,
            String pgType,
            JdbcWriteBehindSupport.ColumnKind kind,
            int n,
            java.util.function.IntFunction<String> rawAt) throws SQLException {
        return switch (kind) {
            case STRING -> {
                String[] arr = new String[n];
                for (int i = 0; i < n; i++) arr[i] = rawAt.apply(i);
                yield connection.createArrayOf(pgType, arr);
            }
            case LONG -> {
                if (pgConn != null) {
                    long[] prim = new long[n];
                    Long[] boxed = null;
                    for (int i = 0; i < n; i++) {
                        String raw = rawAt.apply(i);
                        if (raw == null) {
                            if (boxed == null) {
                                boxed = new Long[n];
                                for (int j = 0; j < i; j++) boxed[j] = prim[j];
                            }
                        } else {
                            long v = Long.parseLong(raw);
                            if (boxed != null) boxed[i] = v;
                            else prim[i] = v;
                        }
                    }
                    yield boxed != null ? pgConn.createArrayOf(pgType, boxed) : pgConn.createArrayOf(pgType, prim);
                }
                Long[] arr = new Long[n];
                for (int i = 0; i < n; i++) {
                    String raw = rawAt.apply(i);
                    arr[i] = raw == null ? null : Long.valueOf(raw);
                }
                yield connection.createArrayOf(pgType, arr);
            }
            case INT -> {
                if (pgConn != null) {
                    int[] prim = new int[n];
                    Integer[] boxed = null;
                    for (int i = 0; i < n; i++) {
                        String raw = rawAt.apply(i);
                        if (raw == null) {
                            if (boxed == null) {
                                boxed = new Integer[n];
                                for (int j = 0; j < i; j++) boxed[j] = prim[j];
                            }
                        } else {
                            int v = Integer.parseInt(raw);
                            if (boxed != null) boxed[i] = v;
                            else prim[i] = v;
                        }
                    }
                    yield boxed != null ? pgConn.createArrayOf(pgType, boxed) : pgConn.createArrayOf(pgType, prim);
                }
                Integer[] arr = new Integer[n];
                for (int i = 0; i < n; i++) {
                    String raw = rawAt.apply(i);
                    arr[i] = raw == null ? null : Integer.valueOf(raw);
                }
                yield connection.createArrayOf(pgType, arr);
            }
            case SHORT, BYTE -> {
                if (pgConn != null) {
                    short[] prim = new short[n];
                    Short[] boxed = null;
                    for (int i = 0; i < n; i++) {
                        String raw = rawAt.apply(i);
                        if (raw == null) {
                            if (boxed == null) {
                                boxed = new Short[n];
                                for (int j = 0; j < i; j++) boxed[j] = prim[j];
                            }
                        } else {
                            short v = kind == JdbcWriteBehindSupport.ColumnKind.BYTE
                                    ? (short) Byte.parseByte(raw) : Short.parseShort(raw);
                            if (boxed != null) boxed[i] = v;
                            else prim[i] = v;
                        }
                    }
                    yield boxed != null ? pgConn.createArrayOf(pgType, boxed) : pgConn.createArrayOf(pgType, prim);
                }
                Short[] arr = new Short[n];
                for (int i = 0; i < n; i++) {
                    String raw = rawAt.apply(i);
                    arr[i] = raw == null ? null : (kind == JdbcWriteBehindSupport.ColumnKind.BYTE
                            ? Short.valueOf(Byte.parseByte(raw)) : Short.valueOf(raw));
                }
                yield connection.createArrayOf(pgType, arr);
            }
            case DOUBLE -> {
                if (pgConn != null) {
                    double[] prim = new double[n];
                    Double[] boxed = null;
                    for (int i = 0; i < n; i++) {
                        String raw = rawAt.apply(i);
                        if (raw == null) {
                            if (boxed == null) {
                                boxed = new Double[n];
                                for (int j = 0; j < i; j++) boxed[j] = prim[j];
                            }
                        } else {
                            double v = Double.parseDouble(raw);
                            if (boxed != null) boxed[i] = v;
                            else prim[i] = v;
                        }
                    }
                    yield boxed != null ? pgConn.createArrayOf(pgType, boxed) : pgConn.createArrayOf(pgType, prim);
                }
                Double[] arr = new Double[n];
                for (int i = 0; i < n; i++) {
                    String raw = rawAt.apply(i);
                    arr[i] = raw == null ? null : Double.valueOf(raw);
                }
                yield connection.createArrayOf(pgType, arr);
            }
            case FLOAT -> {
                if (pgConn != null) {
                    float[] prim = new float[n];
                    Float[] boxed = null;
                    for (int i = 0; i < n; i++) {
                        String raw = rawAt.apply(i);
                        if (raw == null) {
                            if (boxed == null) {
                                boxed = new Float[n];
                                for (int j = 0; j < i; j++) boxed[j] = prim[j];
                            }
                        } else {
                            float v = Float.parseFloat(raw);
                            if (boxed != null) boxed[i] = v;
                            else prim[i] = v;
                        }
                    }
                    yield boxed != null ? pgConn.createArrayOf(pgType, boxed) : pgConn.createArrayOf(pgType, prim);
                }
                Float[] arr = new Float[n];
                for (int i = 0; i < n; i++) {
                    String raw = rawAt.apply(i);
                    arr[i] = raw == null ? null : Float.valueOf(raw);
                }
                yield connection.createArrayOf(pgType, arr);
            }
            case BOOLEAN -> {
                if (pgConn != null) {
                    boolean[] prim = new boolean[n];
                    Boolean[] boxed = null;
                    for (int i = 0; i < n; i++) {
                        String raw = rawAt.apply(i);
                        if (raw == null) {
                            if (boxed == null) {
                                boxed = new Boolean[n];
                                for (int j = 0; j < i; j++) boxed[j] = prim[j];
                            }
                        } else {
                            boolean v = Boolean.parseBoolean(raw);
                            if (boxed != null) boxed[i] = v;
                            else prim[i] = v;
                        }
                    }
                    yield boxed != null ? pgConn.createArrayOf(pgType, boxed) : pgConn.createArrayOf(pgType, prim);
                }
                Boolean[] arr = new Boolean[n];
                for (int i = 0; i < n; i++) {
                    String raw = rawAt.apply(i);
                    arr[i] = raw == null ? null : Boolean.valueOf(raw);
                }
                yield connection.createArrayOf(pgType, arr);
            }
            case BIG_DECIMAL -> {
                java.math.BigDecimal[] arr = new java.math.BigDecimal[n];
                for (int i = 0; i < n; i++) {
                    String raw = rawAt.apply(i);
                    arr[i] = raw == null ? null : new java.math.BigDecimal(raw);
                }
                yield connection.createArrayOf(pgType, arr);
            }
            case LOCAL_DATE -> {
                java.sql.Date[] arr = new java.sql.Date[n];
                for (int i = 0; i < n; i++) {
                    String raw = rawAt.apply(i);
                    arr[i] = raw == null ? null : java.sql.Date.valueOf(java.time.LocalDate.parse(raw));
                }
                yield connection.createArrayOf(pgType, arr);
            }
            case LOCAL_DATE_TIME, INSTANT, OFFSET_DATE_TIME -> {
                java.sql.Timestamp[] arr = new java.sql.Timestamp[n];
                for (int i = 0; i < n; i++) {
                    arr[i] = (java.sql.Timestamp) convertForPgArray(rawAt.apply(i), kind);
                }
                yield connection.createArrayOf(pgType, arr);
            }
        };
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
            String deleteCopySql = "COPY " + stagingTable + " (" + String.join(", ", cols)
                    + ") FROM STDIN WITH (FORMAT csv, NULL '\\N')";
            String deleteCopyMergeSql = "DELETE FROM " + template.tableName() + " target USING " + stagingTable
                    + " staged WHERE target." + template.idColumn() + " = CAST(staged." + template.idColumn()
                    + " AS " + dialect.sqlCastType(idType) + ") AND (target." + template.versionColumn()
                    + " IS NULL OR target." + template.versionColumn() + " <= staged." + template.versionColumn() + ")";
            computed = new PgShapePlan(
                    cols, null, null, false,
                    null, null, null, null, null,
                    dialect.deleteSql(template), deleteUnnestSql, deleteCopySql, deleteCopyMergeSql, stagingTable,
                    idKind, pgIdArrayType);
        } else {
            List<Map.Entry<String, String>> entries = new ArrayList<>(template.columns().entrySet());
            List<String> colNames = columnNamesList(template.columns());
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
            String upsertCopySql = "COPY " + stagingTable + " (" + colList
                    + ") FROM STDIN WITH (FORMAT csv, NULL '\\N')";
            String upsertCopyMergeSql = "INSERT INTO " + template.tableName() + " (" + colList + ") SELECT "
                    + colList + " FROM " + stagingTable + " ON CONFLICT (" + template.idColumn()
                    + ") DO UPDATE SET " + updateSet + " WHERE " + template.tableName() + "."
                    + template.versionColumn() + " IS NULL OR EXCLUDED." + template.versionColumn()
                    + " > " + template.tableName() + "." + template.versionColumn();
            computed = new PgShapePlan(
                    colNames, kinds, pgTypes, supportsUnnest,
                    upsertSql(template, entries), upsertUnnestSql, upsertCopySql, upsertCopyMergeSql, stagingTable,
                    null, null, null, null, null,
                    idKind, pgIdArrayType);
        }
        if (pgShapeCache.size() < 256) {
            pgShapeCache.putIfAbsent(key, computed);
        }
        return computed;
    }

    private Connection physicalConnection(Connection connection) {
        return JdbcWriteBehindSupport.physicalConnection(connection);
    }

    private boolean isRealPostgres(Connection connection) {
        return JdbcWriteBehindSupport.isRealPostgres(connection);
    }

    @Override
    protected void executePatchRun(
            Connection connection, PatchShapePlan plan, List<QueuedWriteOperation> operations) throws SQLException {
        if (operations.size() > 1 && isRealPostgres(connection)) {
            PgPatchPlan pgPlan = cachedPgPatchPlan(plan);
            if (pgPlan != null) {
                var runs = JdbcWriteBehindSupport.partitionDistinctIdentityBatches(operations, 512);
                for (var run : runs) {
                    if (run.size() > 1) {
                        flushPatchUnnest(connection, plan, pgPlan, run);
                    } else {
                        executePatchJdbcBatch(connection, plan, run);
                    }
                }
                return;
            }
        }
        executePatchJdbcBatch(connection, plan, operations);
    }

    private static final PgPatchPlan PG_PATCH_UNSUPPORTED = new PgPatchPlan(null, null, null);

    private PgPatchPlan cachedPgPatchPlan(PatchShapePlan plan) {
        PgPatchPlan cached = pgPatchPlanCache.get(plan);
        if (cached != null) {
            return cached.sql() == null ? null : cached;
        }
        String idArrayType = pgArrayTypeName(plan.idKind());
        JdbcWriteBehindSupport.ColumnKind[] changeKinds = plan.changeKinds();
        List<String> changeCols = plan.changeColumns();
        String[] changeArrayTypes = new String[changeKinds.length];
        boolean eligible = idArrayType != null && plan.versionColumn() != null && !changeCols.isEmpty();
        if (eligible) {
            for (int i = 0; i < changeKinds.length; i++) {
                String t = pgArrayTypeName(changeKinds[i]);
                if (t == null) {
                    eligible = false;
                    break;
                }
                changeArrayTypes[i] = t;
            }
        }
        PgPatchPlan computed = PG_PATCH_UNSUPPORTED;
        if (eligible) {
            StringJoiner unnestParams = new StringJoiner(", ");
            StringJoiner aliases = new StringJoiner(", ");
            StringJoiner setClause = new StringJoiner(", ");
            unnestParams.add("?::" + idArrayType + "[]");
            aliases.add("_id");
            unnestParams.add("?::int8[]");
            aliases.add("_ver");
            for (int i = 0; i < changeCols.size(); i++) {
                String alias = "c" + i;
                unnestParams.add("?::" + changeArrayTypes[i] + "[]");
                aliases.add(alias);
                setClause.add(changeCols.get(i) + " = v." + alias);
            }
            setClause.add(plan.versionColumn() + " = v._ver");
            String sql = "UPDATE " + plan.tableName() + " AS t SET " + setClause
                    + " FROM UNNEST(" + unnestParams + ") AS v(" + aliases + ")"
                    + " WHERE t." + plan.idColumn() + " = v._id"
                    + " AND (t." + plan.versionColumn() + " IS NULL OR t." + plan.versionColumn() + " <= v._ver)";
            computed = new PgPatchPlan(sql, idArrayType, changeArrayTypes);
        }
        if (pgPatchPlanCache.size() < 256) {
            pgPatchPlanCache.putIfAbsent(plan, computed);
        }
        return computed.sql() == null ? null : computed;
    }

    private void flushPatchUnnest(
            Connection connection, PatchShapePlan plan, PgPatchPlan pgPlan, List<QueuedWriteOperation> run)
            throws SQLException {
        int n = run.size();
        List<String> changeCols = plan.changeColumns();
        JdbcWriteBehindSupport.ColumnKind[] changeKinds = plan.changeKinds();
        int changeCount = changeCols.size();
        org.postgresql.PGConnection pgConn = unwrapPgConnection(connection);
        java.sql.Array[] arrays = new java.sql.Array[2 + changeCount];
        try {
            arrays[0] = createPgTypedArray(
                    connection, pgConn, pgPlan.idArrayType(), plan.idKind(), n,
                    r -> run.get(r).id());
            long[] versions = new long[n];
            for (int r = 0; r < n; r++) versions[r] = run.get(r).version();
            arrays[1] = createPgPrimitiveLongArray(connection, pgConn, versions);
            for (int c = 0; c < changeCount; c++) {
                String col = changeCols.get(c);
                arrays[2 + c] = createPgTypedArray(
                        connection, pgConn, pgPlan.changeArrayTypes()[c], changeKinds[c], n,
                        r -> run.get(r).columns().get(col));
            }
            try (PreparedStatement statement = prepareStatement(connection, pgPlan.sql())) {
                for (int i = 0; i < arrays.length; i++) {
                    statement.setArray(i + 1, arrays[i]);
                }
                VersionGuardedWriteSupport.verifyAggregateOutcome(
                        connection, entityRegistry, run, statement.executeUpdate(), config.statementTimeoutSeconds());
            }
        } finally {
            for (java.sql.Array arr : arrays) {
                freeArrayQuietly(arr);
            }
        }
    }

    private static int tempRingSlot(Connection physical) {
        int h = System.identityHashCode(physical);
        return (h ^ (h >>> 16)) & TEMP_RING_MASK;
    }

    private boolean hasSessionTempTable(Connection physical, String tableName) {
        ArrayList<String> pending = pendingTxTempTables.get();
        if (pending != null && pending.contains(tableName)) {
            return true;
        }
        SessionTempEntry entry = confirmedTempTables.get(tempRingSlot(physical));
        return entry != null && entry.ref().get() == physical && entry.tables().contains(tableName);
    }

    private void recordTxTempTable(Connection physical, String tableName) {
        ArrayList<String> pending = pendingTxTempTables.get();
        if (pending != null) {
            if (!pending.contains(tableName)) {
                pending.add(tableName);
            }
            return;
        }
        markSessionTempTable(physical, tableName);
    }

    private void markSessionTempTable(Connection physical, String tableName) {
        int slot = tempRingSlot(physical);
        for (int attempt = 0; attempt < 4; attempt++) {
            SessionTempEntry current = confirmedTempTables.get(slot);
            java.util.Set<String> nextTables;
            if (current != null && current.ref().get() == physical) {
                if (current.tables().contains(tableName)) {
                    return;
                }
                java.util.HashSet<String> merged = new java.util.HashSet<>(current.tables());
                merged.add(tableName);
                nextTables = java.util.Set.copyOf(merged);
            } else {
                nextTables = java.util.Set.of(tableName);
            }
            SessionTempEntry updated = new SessionTempEntry(new java.lang.ref.WeakReference<>(physical), nextTables);
            if (confirmedTempTables.compareAndSet(slot, current, updated)) {
                return;
            }
        }
    }

    private void evictSessionTempTable(Connection physical, String tableName) {
        int slot = tempRingSlot(physical);
        SessionTempEntry current = confirmedTempTables.get(slot);
        if (current != null && current.ref().get() == physical && current.tables().contains(tableName)) {
            if (current.tables().size() == 1) {
                confirmedTempTables.compareAndSet(slot, current, null);
            } else {
                java.util.HashSet<String> reduced = new java.util.HashSet<>(current.tables());
                reduced.remove(tableName);
                confirmedTempTables.compareAndSet(
                        slot,
                        current,
                        new SessionTempEntry(current.ref(), java.util.Set.copyOf(reduced)));
            }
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
            recordTxTempTable(physical, stagingTable);
        }
        try {
            streamDeleteCsv(connection, plan.deleteCopySql(), stagingTable, operations);
            try (PreparedStatement statement = prepareStatement(connection, plan.deleteCopyMergeSql())) {
                VersionGuardedWriteSupport.verifyAggregateOutcome(
                        connection,
                        entityRegistry,
                        operations,
                        statement.executeUpdate(),
                        config.statementTimeoutSeconds());
            }
        } catch (SQLException failure) {
            if ("42P01".equals(failure.getSQLState())) {
                evictSessionTempTable(physical, stagingTable);
            }
            throw failure;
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
            recordTxTempTable(physical, stagingTable);
        }
        try {
            streamUpsertCsv(connection, plan.upsertCopySql(), stagingTable, columns, operations);
            try (PreparedStatement statement = prepareStatement(connection, plan.upsertCopyMergeSql())) {
                VersionGuardedWriteSupport.verifyAggregateOutcome(
                        connection,
                        entityRegistry,
                        operations,
                        statement.executeUpdate(),
                        config.statementTimeoutSeconds());
            }
        } catch (SQLException failure) {
            if ("42P01".equals(failure.getSQLState())) {
                evictSessionTempTable(physical, stagingTable);
            }
            throw failure;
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
            String copySql,
            String stagingTable,
            List<QueuedWriteOperation> operations) throws SQLException {
        if (operations.isEmpty()) return;
        CopyManager copyManager = new CopyManager(connection.unwrap(BaseConnection.class));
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
            String copySql,
            String stagingTable,
            List<String> columns,
            List<QueuedWriteOperation> operations) throws SQLException {
        if (operations.isEmpty()) return;
        CopyManager copyManager = new CopyManager(connection.unwrap(BaseConnection.class));
        int colCount = columns.size();
        CopyIn copyIn = null;
        try {
            copyIn = copyManager.copyIn(copySql);
            CsvChunkWriter writer = new CsvChunkWriter(copyIn);
            for (QueuedWriteOperation op : operations) {
                Map<String, String> values = op.columns();
                if (values instanceof com.reactor.cachedb.core.model.IndexedColumnMap idx
                        && !idx.hasExtraColumns() && idx.columnNames().equals(columns)) {
                    for (int c = 0; c < colCount; c++) {
                        if (c > 0) writer.writeByte((byte) ',');
                        writer.writeValue(idx.valueAt(c));
                    }
                } else {
                    for (int c = 0; c < colCount; c++) {
                        if (c > 0) writer.writeByte((byte) ',');
                        writer.writeValue(values.get(columns.get(c)));
                    }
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
        return resolveFlushExecutionPolicy(operation, defaultFlushPolicy);
    }

    private FlushExecutionPolicy resolveFlushExecutionPolicy(
            QueuedWriteOperation operation, FlushExecutionPolicy fallbackDefault) {
        List<EntityFlushPolicy> policies = config.entityFlushPolicies();
        if (policies.isEmpty()) {
            return fallbackDefault;
        }
        EntityFlushPolicy matchedPolicy = null;
        for (int i = 0, n = policies.size(); i < n; i++) {
            EntityFlushPolicy policy = policies.get(i);
            if (policy.matches(operation)
                    && (matchedPolicy == null || policy.specificity() > matchedPolicy.specificity())) {
                matchedPolicy = policy;
            }
        }
        if (matchedPolicy == null) {
            return fallbackDefault;
        }
        return new FlushExecutionPolicy(
                matchedPolicy.effectivePersistenceSemantics().stateCompactionEnabled(),
                matchedPolicy.effectivePersistenceSemantics(),
                matchedPolicy.preferCopy(),
                matchedPolicy.preferMultiRow(),
                matchedPolicy.maxBatchSize() > 0
                        ? matchedPolicy.maxBatchSize()
                        : fallbackDefault.maxBatchSize(),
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
                    columnNamesList(operation.columns()),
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
