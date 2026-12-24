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
    private final int adaptiveBatchCeiling;
    private final java.util.concurrent.ConcurrentHashMap<SqlShapeKey, MssqlShapePlan> shapePlanCache =
            new java.util.concurrent.ConcurrentHashMap<>(16);
    private final java.util.concurrent.ConcurrentHashMap<PatchShapePlan, String> patchOpenJsonSqlCache =
            new java.util.concurrent.ConcurrentHashMap<>(16);
    private static final int DEDICATED_RING_SIZE = 64;
    private static final int DEDICATED_RING_MASK = DEDICATED_RING_SIZE - 1;
    private record DedicatedSessionEntry(
            java.lang.ref.WeakReference<Connection> ref, int lockTimeoutMillis, int sqlIsoCode) {}
    private final java.util.concurrent.atomic.AtomicReferenceArray<DedicatedSessionEntry>
            configuredDedicatedSession = new java.util.concurrent.atomic.AtomicReferenceArray<>(DEDICATED_RING_SIZE);
    private final ThreadLocal<StatementCache> activeStatementCache = new ThreadLocal<>();

    private record SqlShapeKey(
            OperationType type,
            String tableName,
            String idColumn,
            String versionColumn,
            List<String> columnNames) {
        private static SqlShapeKey of(QueuedWriteOperation op) {
            List<String> cols = op.type() == OperationType.DELETE
                    ? List.of()
                    : columnNamesList(op.columns());
            return new SqlShapeKey(op.type(), op.tableName(), op.idColumn(), op.versionColumn(), cols);
        }
    }

    private record MssqlShapePlan(
            String deleteSql,
            String deleteOpenJsonSql,
            String updateSql,
            String insertSql,
            String singleRowCompoundUpsertSql,
            String upsertOpenJsonSql,
            String currentVersionsOpenJsonSql,
            List<String> updateColNames,
            JdbcWriteBehindSupport.ColumnKind[] updateKinds,
            List<String> insertColNames,
            JdbcWriteBehindSupport.ColumnKind[] insertKinds,
            JdbcWriteBehindSupport.ColumnKind idKind,
            boolean openJsonIdEligible,
            boolean openJsonUpsertEligible) {}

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
        WriteBehindConfig resolved = config == null ? WriteBehindConfig.defaults() : config;
        this.transactionBatchSize = Math.max(1, resolved.maxFlushBatchSize());
        this.adaptiveBatchCeiling = Math.max(
                this.transactionBatchSize,
                Math.max(resolved.adaptiveHighFlushBatchSize(), resolved.adaptiveCriticalFlushBatchSize()));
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
                    executeInTransaction(connection, prepared, true);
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
        flushBatch(operations, transactionBatchSize);
    }

    @Override
    public void flushBatch(List<QueuedWriteOperation> operations, int targetBatchSize) throws SQLException {
        try {
            long startedAt = System.nanoTime();
            try {
                if (operations.isEmpty()) {
                    return;
                }
                int chunkSize = Math.max(1, Math.min(Math.max(targetBatchSize, transactionBatchSize), adaptiveBatchCeiling));
                var prepared = prepareWrites(operations);
                initializeWriteFence(prepared);
                try (Connection connection = dataSource.getConnection()) {
                    if (operations.size() <= chunkSize) {
                        executeInTransaction(connection, prepared, false);
                    } else {
                        // Hoist BOTH session settings (LOCK_TIMEOUT + isolation) AND StatementCache across all chunks.
                        boolean realMssql = isRealSqlServer(connection);
                        int targetSqlIso = toSqlServerIsolationCode(options.transactionIsolation());
                        boolean dedicatedMssql = realMssql && !options.restoreLockTimeoutAfterTransaction();
                        boolean compoundHandled = realMssql
                                && ((options.lockTimeoutEnabled()
                                                && options.restoreLockTimeoutAfterTransaction()
                                                && targetSqlIso > 0)
                                        || (dedicatedMssql && (options.lockTimeoutEnabled() || targetSqlIso > 0)));
                        SessionSettings batchSettings = createSessionSettings(connection, compoundHandled);
                        Integer targetIsolation = compoundHandled ? null : options.transactionIsolation();
                        int previousIsolation = -1;
                        boolean hoistedIsolationChanged = false;
                        if (targetIsolation != null) {
                            previousIsolation = connection.getTransactionIsolation();
                            if (previousIsolation != targetIsolation) {
                                connection.setTransactionIsolation(targetIsolation);
                                hoistedIsolationChanged = true;
                            }
                        }
                        boolean applied = false;
                        try (StatementCache sharedStatements = new StatementCache(connection)) {
                            if (batchSettings != null) {
                                batchSettings.apply(connection);
                                applied = true;
                            }
                            for (int start = 0; start < operations.size(); start += chunkSize) {
                                int end = Math.min(operations.size(), start + chunkSize);
                                executeInTransaction(connection, prepared.slice(start, end), null, null, sharedStatements, false);
                            }
                        } finally {
                            if (applied) {
                                batchSettings.restore(connection);
                            }
                            if (hoistedIsolationChanged) {
                                connection.setTransactionIsolation(previousIsolation);
                            }
                        }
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

    private SessionSettings createSessionSettings(Connection conn, boolean includeIsolation) {
        final boolean timeoutEnabled = options.lockTimeoutEnabled();
        final int targetTimeout = options.lockTimeoutMillis();
        final Integer targetJdbcIso = includeIsolation ? options.transactionIsolation() : null;
        final int targetSqlIso = targetJdbcIso == null ? -1 : toSqlServerIsolationCode(targetJdbcIso);
        if (!timeoutEnabled && !(includeIsolation && targetSqlIso > 0 && !options.restoreLockTimeoutAfterTransaction())) {
            return null;
        }
        return new SessionSettings() {
            private int previousTimeout = targetTimeout;
            private int previousSqlIso = targetSqlIso;
            private boolean restoreTimeout;
            private boolean restoreIso;

            @Override
            public void apply(Connection connection) throws SQLException {
                boolean realMssql = isRealSqlServer(connection);
                if (options.restoreLockTimeoutAfterTransaction()) {
                    if (realMssql) {
                        if (targetSqlIso > 0) {
                            int[] prev = swapLockTimeoutAndIsolation(connection, targetTimeout, targetSqlIso);
                            previousTimeout = prev[0];
                            previousSqlIso = prev[1];
                            restoreTimeout = previousTimeout != targetTimeout;
                            restoreIso = previousSqlIso > 0 && previousSqlIso != targetSqlIso;
                            return;
                        }
                        previousTimeout = swapLockTimeout(connection, targetTimeout);
                        restoreTimeout = previousTimeout != targetTimeout;
                        return;
                    }
                    previousTimeout = currentLockTimeout(connection);
                    restoreTimeout = true;
                    setLockTimeout(connection, targetTimeout);
                    return;
                }
                // Dedicated pool: apply SET LOCK_TIMEOUT + SET TRANSACTION ISOLATION LEVEL once per physical connection.
                if (realMssql) {
                    Connection physical = JdbcWriteBehindSupport.physicalConnection(connection);
                    int effectiveTimeout = timeoutEnabled ? targetTimeout : Integer.MIN_VALUE;
                    int effectiveIso = includeIsolation ? targetSqlIso : -1;
                    int h = System.identityHashCode(physical);
                    int slot = (h ^ (h >>> 16)) & DEDICATED_RING_MASK;
                    DedicatedSessionEntry entry = configuredDedicatedSession.get(slot);
                    if (entry != null
                            && entry.ref().get() == physical
                            && entry.lockTimeoutMillis() == effectiveTimeout
                            && entry.sqlIsoCode() == effectiveIso) {
                        return;
                    }
                    if (timeoutEnabled && effectiveIso > 0) {
                        restoreLockTimeoutAndIsolation(connection, targetTimeout, effectiveIso);
                    } else if (timeoutEnabled) {
                        setLockTimeout(connection, targetTimeout);
                    } else if (effectiveIso > 0) {
                        setSqlServerIsolation(connection, effectiveIso);
                    }
                    configuredDedicatedSession.set(
                            slot,
                            new DedicatedSessionEntry(
                                    new java.lang.ref.WeakReference<>(physical), effectiveTimeout, effectiveIso));
                    return;
                }
                if (timeoutEnabled) {
                    setLockTimeout(connection, targetTimeout);
                }
            }

            @Override
            public void restore(Connection connection) throws SQLException {
                if (!restoreTimeout && !restoreIso) {
                    return;
                }
                if (restoreTimeout && restoreIso) {
                    restoreLockTimeoutAndIsolation(connection, previousTimeout, previousSqlIso);
                } else if (restoreTimeout) {
                    setLockTimeout(connection, previousTimeout);
                } else {
                    setSqlServerIsolation(connection, previousSqlIso);
                }
            }
        };
    }

    private void executeInTransaction(Connection connection, PreparedWrites operations, boolean preserveOrder)
            throws SQLException {
        boolean realMssql = isRealSqlServer(connection);
        int targetSqlIso = toSqlServerIsolationCode(options.transactionIsolation());
        boolean dedicatedMssql = realMssql && !options.restoreLockTimeoutAfterTransaction();
        boolean compoundHandled = realMssql
                && ((options.lockTimeoutEnabled()
                                && options.restoreLockTimeoutAfterTransaction()
                                && targetSqlIso > 0)
                        || (dedicatedMssql && (options.lockTimeoutEnabled() || targetSqlIso > 0)));
        SessionSettings settings = createSessionSettings(connection, compoundHandled);
        Integer isolation = compoundHandled ? null : options.transactionIsolation();
        executeInTransaction(connection, operations, isolation, settings, null, preserveOrder);
    }

    private void executeInTransaction(
            Connection connection,
            PreparedWrites operations,
            Integer isolation,
            SessionSettings settings,
            StatementCache sharedStatements,
            boolean preserveOrder)
            throws SQLException {
        inTransaction(connection, operations, isolation, settings, accepted -> {
            StatementCache owned = sharedStatements == null ? new StatementCache(connection) : null;
            StatementCache statements = sharedStatements != null ? sharedStatements : owned;
            StatementCache previousCache = activeStatementCache.get();
            activeStatementCache.set(statements);
            try {
                if (!preserveOrder && accepted.size() > 1 && !containsPatch(accepted)) {
                    executeGroupedWaves(statements, accepted);
                    return;
                }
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
            } finally {
                if (previousCache == null) activeStatementCache.remove();
                else activeStatementCache.set(previousCache);
                if (owned != null) owned.close();
            }
        });
    }

    private static boolean containsPatch(List<QueuedWriteOperation> operations) {
        for (int i = 0, n = operations.size(); i < n; i++) {
            if (operations.get(i).type() == OperationType.PATCH) {
                return true;
            }
        }
        return false;
    }

    /**
     * Groups non-consecutive same-shape operations with disjoint {@code (entityName, id)} identities
     * into ordered causal waves so interleaved {@code [UPSERT, DELETE, UPSERT, DELETE]} flushes
     * collapse into 1 bulk {@code OPENJSON} statement per shape instead of N individual statements.
     */
    private void executeGroupedWaves(StatementCache statements, List<QueuedWriteOperation> accepted)
            throws SQLException {
        int n = accepted.size();
        int start = 0;
        HashSet<String> seenIdentities = HashSet.newHashSet(Math.min(n, 256));
        LinkedHashMap<SqlShapeKey, ArrayList<QueuedWriteOperation>> byShape = LinkedHashMap.newLinkedHashMap(4);
        while (start < n) {
            seenIdentities.clear();
            byShape.clear();
            int end = start;
            while (end < n) {
                QueuedWriteOperation op = accepted.get(end);
                String identity = op.entityName() + '\u001F' + op.id();
                if (!seenIdentities.add(identity)) {
                    break;
                }
                byShape.computeIfAbsent(SqlShapeKey.of(op), ignored -> new ArrayList<>()).add(op);
                end++;
            }
            for (var entry : byShape.entrySet()) {
                ArrayList<QueuedWriteOperation> group = entry.getValue();
                if (entry.getKey().type() == OperationType.DELETE) {
                    executeDeleteGroup(statements, group);
                } else {
                    executeUpsertGroup(statements, group);
                }
            }
            start = end;
        }
    }

    @Override
    protected void executePatchRun(
            Connection connection, PatchShapePlan plan, List<QueuedWriteOperation> operations) throws SQLException {
        if (operations.size() > 1
                && isRealSqlServer(connection)
                && allIdsWithin450(operations, plan.idKind())) {
            String patchSql = cachedPatchOpenJsonSql(plan);
            if (patchSql != null) {
                var runs = JdbcWriteBehindSupport.partitionDistinctIdentityBatches(operations, operations.size());
                for (var run : runs) {
                    if (run.size() > 1) {
                        patchOpenJson(connection, plan, patchSql, run);
                    } else {
                        executePatchJdbcBatch(connection, plan, run);
                    }
                }
                return;
            }
        }
        executePatchJdbcBatch(connection, plan, operations);
    }

    private static final String PATCH_OPENJSON_UNSUPPORTED = "";

    private String cachedPatchOpenJsonSql(PatchShapePlan plan) {
        String cached = patchOpenJsonSqlCache.get(plan);
        if (cached != null) {
            return cached.isEmpty() ? null : cached;
        }
        String idSqlType = mssqlOpenJsonType(plan.idKind());
        JdbcWriteBehindSupport.ColumnKind[] changeKinds = plan.changeKinds();
        String[] changeSqlTypes = new String[changeKinds.length];
        boolean eligible = idSqlType != null && plan.versionColumn() != null;
        if (eligible) {
            for (int i = 0; i < changeKinds.length; i++) {
                String t = mssqlOpenJsonType(changeKinds[i]);
                if (t == null) {
                    eligible = false;
                    break;
                }
                changeSqlTypes[i] = t;
            }
        }
        String sql = eligible
                ? dialect.patchOpenJsonSql(
                        plan.tableName(), plan.idColumn(), plan.versionColumn(),
                        plan.changeColumns(), changeSqlTypes, idSqlType)
                : null;
        if (patchOpenJsonSqlCache.size() < 256) {
            patchOpenJsonSqlCache.putIfAbsent(plan, sql == null ? PATCH_OPENJSON_UNSUPPORTED : sql);
        }
        return sql;
    }

    private void patchOpenJson(
            Connection connection, PatchShapePlan plan, String patchSql, List<QueuedWriteOperation> run)
            throws SQLException {
        List<String> changeCols = plan.changeColumns();
        JdbcWriteBehindSupport.ColumnKind[] changeKinds = plan.changeKinds();
        int changeCount = changeCols.size();
        boolean numericId = plan.idKind() != JdbcWriteBehindSupport.ColumnKind.STRING;
        StringBuilder json = new StringBuilder(run.size() * (changeCount * 16 + 32) + 2);
        json.append('[');
        for (int r = 0, n = run.size(); r < n; r++) {
            if (r > 0) json.append(',');
            QueuedWriteOperation op = run.get(r);
            json.append("{\"id\":");
            if (numericId) json.append(op.id());
            else appendJsonString(json, op.id());
            json.append(",\"v\":").append(op.version());
            Map<String, String> cols = op.columns();
            for (int c = 0; c < changeCount; c++) {
                json.append(",\"c").append(c).append("\":");
                String val = cols.get(changeCols.get(c));
                if (val == null) {
                    json.append("null");
                } else {
                    switch (changeKinds[c]) {
                        case INT, LONG, SHORT, BYTE, DOUBLE, FLOAT -> json.append(val);
                        case BOOLEAN -> json.append(Boolean.parseBoolean(val) ? "true" : "false");
                        default -> appendJsonString(json, val);
                    }
                }
            }
            json.append('}');
        }
        json.append(']');
        StatementCache cached = activeStatementCache.get();
        int affected;
        if (cached != null) {
            PreparedStatement statement = cached.get(patchSql);
            statement.setString(1, json.toString());
            affected = statement.executeUpdate();
        } else {
            try (PreparedStatement statement = prepareStatement(connection, patchSql)) {
                statement.setString(1, json.toString());
                affected = statement.executeUpdate();
            }
        }
        VersionGuardedWriteSupport.verifyAggregateOutcome(
                connection, entityRegistry, run, affected, options.queryTimeoutSeconds());
    }

    @Override
    public void flushAtomicBatch(List<QueuedWriteOperation> operations) throws SQLException {
        try {
            if (operations.isEmpty()) return;
            var prepared = prepareWrites(operations);
            initializeWriteFence(prepared);
            try (Connection connection = dataSource.getConnection()) {
                executeInTransaction(connection, prepared, true);
            }
        } catch (SQLException unsafe) {
            throw safeSqlFailure(operations, unsafe);
        }
    }

    private int deleteConsecutiveBatch(
            StatementCache statements, List<QueuedWriteOperation> operations, int startIndex)
            throws SQLException {
        QueuedWriteOperation template = operations.get(startIndex);
        MssqlShapePlan plan = cachedShapePlan(template);
        JdbcWriteBehindSupport.ColumnKind idKind = plan.idKind();
        String table = template.tableName();
        String idCol = template.idColumn();
        String verCol = template.versionColumn();
        int index = startIndex;
        while (index < operations.size()) {
            QueuedWriteOperation operation = operations.get(index);
            if (operation.type() != OperationType.DELETE
                    || !table.equals(operation.tableName())
                    || !idCol.equals(operation.idColumn())
                    || !java.util.Objects.equals(verCol, operation.versionColumn())) {
                break;
            }
            index++;
        }
        List<QueuedWriteOperation> chunk = operations.subList(startIndex, index);
        executeDeleteGroup(statements, chunk);
        return index;
    }

    private void executeDeleteGroup(StatementCache statements, List<QueuedWriteOperation> chunk)
            throws SQLException {
        MssqlShapePlan plan = cachedShapePlan(chunk.get(0));
        JdbcWriteBehindSupport.ColumnKind idKind = plan.idKind();
        if (chunk.size() > 1
                && plan.openJsonIdEligible()
                && plan.deleteOpenJsonSql() != null
                && allIdsWithin450(chunk, plan.idKind())
                && isRealSqlServer(statements.connection())) {
            deleteOpenJson(statements, plan, chunk);
            return;
        }
        PreparedStatement statement = statements.get(plan.deleteSql());
        for (QueuedWriteOperation operation : chunk) {
            JdbcWriteBehindSupport.bindTypedValue(statement, 1, operation.id(), idKind);
            statement.setLong(2, operation.version());
            statement.addBatch();
        }
        int[] affectedRows = statement.executeBatch();
        statement.clearBatch();
        VersionGuardedWriteSupport.verifyBatchOutcome(
                statements.connection(),
                entityRegistry,
                chunk,
                affectedRows,
                options.queryTimeoutSeconds());
    }

    private void deleteOpenJson(
            StatementCache statements, MssqlShapePlan plan, List<QueuedWriteOperation> chunk) throws SQLException {
        boolean numericId = plan.idKind() != JdbcWriteBehindSupport.ColumnKind.STRING;
        StringBuilder json = new StringBuilder(chunk.size() * 40 + 2);
        json.append('[');
        for (int i = 0; i < chunk.size(); i++) {
            if (i > 0) json.append(',');
            QueuedWriteOperation op = chunk.get(i);
            json.append("{\"id\":");
            if (numericId) json.append(op.id());
            else appendJsonString(json, op.id());
            json.append(",\"v\":").append(op.version()).append('}');
        }
        json.append(']');
        PreparedStatement statement = statements.get(plan.deleteOpenJsonSql());
        statement.setString(1, json.toString());
        int affected = statement.executeUpdate();
        VersionGuardedWriteSupport.verifyAggregateOutcome(
                statements.connection(),
                entityRegistry,
                chunk,
                affected,
                options.queryTimeoutSeconds());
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
        MssqlShapePlan plan = cachedShapePlan(template);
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

        executeUpsertBatchChunk(statements, plan, batch);
        return index;
    }

    private void executeUpsertGroup(StatementCache statements, List<QueuedWriteOperation> operations)
            throws SQLException {
        MssqlShapePlan plan = cachedShapePlan(operations.get(0));
        int maxProbeRows = Math.max(1, (MssqlDatabaseDialect.MSSQL_PARAMETER_LIMIT - 10) / 2);
        if (operations.size() <= maxProbeRows) {
            executeUpsertBatchChunk(statements, plan, operations);
            return;
        }
        for (int start = 0, n = operations.size(); start < n; start += maxProbeRows) {
            int end = Math.min(n, start + maxProbeRows);
            executeUpsertBatchChunk(statements, plan, operations.subList(start, end));
        }
    }

    private void executeUpsertBatchChunk(
            StatementCache statements, MssqlShapePlan plan, List<QueuedWriteOperation> batch)
            throws SQLException {
        if (batch.size() > 1
                && plan.openJsonUpsertEligible()
                && plan.upsertOpenJsonSql() != null
                && allIdsWithin450(batch, plan.idKind())
                && isRealSqlServer(statements.connection())) {
            upsertOpenJson(statements, plan, batch);
            return;
        }

        if (batch.size() == 1
                && plan.singleRowCompoundUpsertSql() != null
                && isRealSqlServer(statements.connection())) {
            upsertSingleCompound(statements, plan, batch.get(0));
            return;
        }

        List<String> updateColNames = plan.updateColNames();
        JdbcWriteBehindSupport.ColumnKind[] updateKinds = plan.updateKinds();
        JdbcWriteBehindSupport.ColumnKind idKind = plan.idKind();

        PreparedStatement updateStatement = statements.get(plan.updateSql());
        for (QueuedWriteOperation operation : batch) {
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
            Map<Integer, Long> currentVersions = currentVersions(statements, plan, unresolved);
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
            insertBatch(statements, plan, missing);
        }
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

    private MssqlShapePlan cachedShapePlan(QueuedWriteOperation template) {
        SqlShapeKey key = SqlShapeKey.of(template);
        MssqlShapePlan cached = shapePlanCache.get(key);
        if (cached != null) {
            return cached;
        }
        String idType = JdbcWriteBehindSupport.columnType(entityRegistry, template, template.idColumn());
        JdbcWriteBehindSupport.ColumnKind idKind = JdbcWriteBehindSupport.ColumnKind.fromTypeName(idType);
        boolean openJsonIdEligible = switch (idKind) {
            case STRING, INT, LONG, SHORT, BYTE -> true;
            default -> false;
        };
        MssqlShapePlan computed;
        if (template.type() == OperationType.DELETE) {
            String deleteOpenJsonSql = openJsonIdEligible
                    ? dialect.deleteOpenJsonSql(template, dialect.sqlCastType(idType))
                    : null;
            computed = new MssqlShapePlan(
                    dialect.deleteSql(template), deleteOpenJsonSql, null, null, null, null, null,
                    List.of(), null, List.of(), null, idKind, openJsonIdEligible, false);
        } else {
            List<Map.Entry<String, String>> templateEntries = entries(template);
            String updateSql = dialect.updateSql(template, templateEntries);
            String insertSql = dialect.insertSql(template, templateEntries);
            String singleCompoundSql = dialect.singleRowCompoundUpsertSql(template, templateEntries);
            String openJsonSql = openJsonIdEligible
                    ? dialect.currentVersionsOpenJsonSql(template, dialect.sqlCastType(idType))
                    : null;
            ArrayList<String> updateColNames = new ArrayList<>(templateEntries.size());
            ArrayList<String> insertColNames = new ArrayList<>(templateEntries.size());
            for (Map.Entry<String, String> entry : templateEntries) {
                insertColNames.add(entry.getKey());
                if (!entry.getKey().equals(template.idColumn())) {
                    updateColNames.add(entry.getKey());
                }
            }
            JdbcWriteBehindSupport.ColumnKind[] insertKinds =
                    JdbcWriteBehindSupport.resolveColumnKinds(entityRegistry, template, insertColNames);
            boolean openJsonUpsertEligible = openJsonIdEligible && template.versionColumn() != null;
            String[] openJsonSqlTypes = openJsonUpsertEligible ? new String[insertColNames.size()] : null;
            if (openJsonUpsertEligible) {
                for (int i = 0; i < insertColNames.size(); i++) {
                    String t = mssqlOpenJsonType(insertKinds[i]);
                    if (t == null) {
                        openJsonUpsertEligible = false;
                        break;
                    }
                    openJsonSqlTypes[i] = t;
                }
            }
            String upsertOpenJsonSql = openJsonUpsertEligible
                    ? dialect.upsertOpenJsonSql(template, insertColNames, openJsonSqlTypes)
                    : null;
            if (upsertOpenJsonSql == null) {
                openJsonUpsertEligible = false;
            }
            computed = new MssqlShapePlan(
                    null,
                    null,
                    updateSql,
                    insertSql,
                    singleCompoundSql,
                    upsertOpenJsonSql,
                    openJsonSql,
                    List.copyOf(updateColNames),
                    JdbcWriteBehindSupport.resolveColumnKinds(entityRegistry, template, updateColNames),
                    List.copyOf(insertColNames),
                    insertKinds,
                    idKind,
                    openJsonIdEligible,
                    openJsonUpsertEligible);
        }
        if (shapePlanCache.size() < 256) {
            shapePlanCache.putIfAbsent(key, computed);
        }
        return computed;
    }

    private Map<Integer, Long> currentVersions(
            StatementCache statements, MssqlShapePlan plan, List<QueuedWriteOperation> operations) throws SQLException {
        if (operations.size() > 1
                && plan.openJsonIdEligible()
                && plan.currentVersionsOpenJsonSql() != null
                && allIdsWithin450(operations, plan.idKind())
                && isRealSqlServer(statements.connection())) {
            return currentVersionsOpenJson(statements, plan, operations);
        }
        QueuedWriteOperation template = operations.get(0);
        PreparedStatement statement =
                statements.get(dialect.currentVersionsSql(template, operations.size()));
        statement.clearParameters();
        int parameterIndex = 1;
        JdbcWriteBehindSupport.ColumnKind idKind = plan.idKind();
        for (int index = 0; index < operations.size(); index++) {
            QueuedWriteOperation operation = operations.get(index);
            statement.setInt(parameterIndex++, index);
            JdbcWriteBehindSupport.bindTypedValue(statement, parameterIndex++, operation.id(), idKind);
        }
        LinkedHashMap<Integer, Long> versions = LinkedHashMap.newLinkedHashMap(operations.size());
        try (ResultSet resultSet = statement.executeQuery()) {
            while (resultSet.next()) {
                int operationOrdinal = resultSet.getInt(1);
                long version = resultSet.getLong(2);
                versions.put(operationOrdinal, resultSet.wasNull() ? null : version);
            }
        }
        return versions;
    }

    private Map<Integer, Long> currentVersionsOpenJson(
            StatementCache statements, MssqlShapePlan plan, List<QueuedWriteOperation> operations) throws SQLException {
        boolean numericId = plan.idKind() != JdbcWriteBehindSupport.ColumnKind.STRING;
        StringBuilder json = new StringBuilder(operations.size() * 32 + 2);
        json.append('[');
        for (int i = 0; i < operations.size(); i++) {
            if (i > 0) json.append(',');
            json.append("{\"o\":").append(i).append(",\"id\":");
            String id = operations.get(i).id();
            if (numericId) {
                json.append(id);
            } else {
                appendJsonString(json, id);
            }
            json.append('}');
        }
        json.append(']');
        PreparedStatement statement = statements.get(plan.currentVersionsOpenJsonSql());
        statement.clearParameters();
        statement.setString(1, json.toString());
        LinkedHashMap<Integer, Long> versions = LinkedHashMap.newLinkedHashMap(operations.size());
        try (ResultSet resultSet = statement.executeQuery()) {
            while (resultSet.next()) {
                int operationOrdinal = resultSet.getInt(1);
                long version = resultSet.getLong(2);
                versions.put(operationOrdinal, resultSet.wasNull() ? null : version);
            }
        }
        return versions;
    }

    private static void appendJsonString(StringBuilder out, String value) {
        out.append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\b' -> out.append("\\b");
                case '\f' -> out.append("\\f");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (c < 0x20) out.append(String.format("\\u%04x", (int) c));
                    else out.append(c);
                }
            }
        }
        out.append('"');
    }

    private static boolean allIdsWithin450(
            List<QueuedWriteOperation> ops, JdbcWriteBehindSupport.ColumnKind idKind) {
        if (idKind != JdbcWriteBehindSupport.ColumnKind.STRING) {
            return true;
        }
        for (int i = 0, n = ops.size(); i < n; i++) {
            String id = ops.get(i).id();
            if (id != null && id.length() > 450) {
                return false;
            }
        }
        return true;
    }

    private static String mssqlOpenJsonType(JdbcWriteBehindSupport.ColumnKind kind) {
        return switch (kind) {
            case STRING -> "NVARCHAR(MAX)";
            case INT -> "INT";
            case LONG -> "BIGINT";
            case SHORT, BYTE -> "SMALLINT";
            case BOOLEAN -> "BIT";
            case DOUBLE -> "FLOAT";
            case FLOAT -> "REAL";
            case BIG_DECIMAL -> "NVARCHAR(128)";
            case LOCAL_DATE -> "DATE";
            case LOCAL_DATE_TIME -> "DATETIME2(7)";
            case INSTANT, OFFSET_DATE_TIME -> "DATETIMEOFFSET(7)";
            default -> null;
        };
    }

    private void upsertSingleCompound(
            StatementCache statements, MssqlShapePlan plan, QueuedWriteOperation operation) throws SQLException {
        PreparedStatement statement = statements.get(plan.singleRowCompoundUpsertSql());
        Map<String, String> cols = operation.columns();
        List<String> updateCols = plan.updateColNames();
        JdbcWriteBehindSupport.ColumnKind[] updateKinds = plan.updateKinds();
        List<String> insertCols = plan.insertColNames();
        JdbcWriteBehindSupport.ColumnKind[] insertKinds = plan.insertKinds();
        JdbcWriteBehindSupport.ColumnKind idKind = plan.idKind();
        int p = 1;
        for (int c = 0; c < updateCols.size(); c++) {
            JdbcWriteBehindSupport.bindTypedValue(statement, p++, cols.get(updateCols.get(c)), updateKinds[c]);
        }
        JdbcWriteBehindSupport.bindTypedValue(statement, p++, operation.id(), idKind);
        statement.setLong(p++, operation.version());
        for (int c = 0; c < insertCols.size(); c++) {
            JdbcWriteBehindSupport.bindTypedValue(statement, p++, cols.get(insertCols.get(c)), insertKinds[c]);
        }
        JdbcWriteBehindSupport.bindTypedValue(statement, p, operation.id(), idKind);
        statement.execute();
    }

    private void upsertOpenJson(
            StatementCache statements, MssqlShapePlan plan, List<QueuedWriteOperation> batch) throws SQLException {
        List<String> colNames = plan.insertColNames();
        JdbcWriteBehindSupport.ColumnKind[] kinds = plan.insertKinds();
        int colCount = colNames.size();
        StringBuilder json = new StringBuilder(batch.size() * (colCount * 16 + 8) + 2);
        json.append('[');
        for (int r = 0; r < batch.size(); r++) {
            if (r > 0) json.append(',');
            json.append('{');
            Map<String, String> cols = batch.get(r).columns();
            com.reactor.cachedb.core.model.IndexedColumnMap idx =
                    cols instanceof com.reactor.cachedb.core.model.IndexedColumnMap icm
                            && !icm.hasExtraColumns() && icm.columnNames().equals(colNames) ? icm : null;
            for (int c = 0; c < colCount; c++) {
                if (c > 0) json.append(',');
                json.append("\"c").append(c).append("\":");
                String val = idx != null ? idx.valueAt(c) : cols.get(colNames.get(c));
                if (val == null) {
                    json.append("null");
                } else {
                    switch (kinds[c]) {
                        case INT, LONG, SHORT, BYTE, DOUBLE, FLOAT -> json.append(val);
                        case BOOLEAN -> json.append(Boolean.parseBoolean(val) ? "true" : "false");
                        default -> appendJsonString(json, val);
                    }
                }
            }
            json.append('}');
        }
        json.append(']');
        PreparedStatement statement = statements.get(plan.upsertOpenJsonSql());
        statement.setString(1, json.toString());
        statement.execute();
    }

    private void insertBatch(
            StatementCache statements, MssqlShapePlan plan, List<QueuedWriteOperation> operations)
            throws SQLException {
        if (operations.isEmpty()) {
            return;
        }
        List<String> colNames = plan.insertColNames();
        JdbcWriteBehindSupport.ColumnKind[] kinds = plan.insertKinds();
        PreparedStatement statement = statements.get(plan.insertSql());
        for (QueuedWriteOperation operation : operations) {
            Map<String, String> cols = operation.columns();
            if (cols instanceof com.reactor.cachedb.core.model.IndexedColumnMap idx
                    && !idx.hasExtraColumns() && idx.columnNames().equals(colNames)) {
                for (int i = 0; i < colNames.size(); i++) {
                    JdbcWriteBehindSupport.bindTypedValue(statement, i + 1, idx.valueAt(i), kinds[i]);
                }
            } else {
                for (int i = 0; i < colNames.size(); i++) {
                    JdbcWriteBehindSupport.bindTypedValue(statement, i + 1, cols.get(colNames.get(i)), kinds[i]);
                }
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
        return JdbcWriteBehindSupport.isRealSqlServer(connection);
    }

    private static int toSqlServerIsolationCode(int jdbcIsolation) {
        return switch (jdbcIsolation) {
            case Connection.TRANSACTION_READ_UNCOMMITTED -> 1;
            case Connection.TRANSACTION_READ_COMMITTED -> 2;
            case Connection.TRANSACTION_REPEATABLE_READ -> 3;
            case Connection.TRANSACTION_SERIALIZABLE -> 4;
            default -> -1;
        };
    }

    private static String sqlServerIsolationClause(int sqlIsoCode) {
        return switch (sqlIsoCode) {
            case 1 -> "READ UNCOMMITTED";
            case 2 -> "READ COMMITTED";
            case 3 -> "REPEATABLE READ";
            case 4 -> "SERIALIZABLE";
            case 5 -> "SNAPSHOT";
            default -> "READ COMMITTED";
        };
    }

    private int[] swapLockTimeoutAndIsolation(
            Connection connection, int lockTimeoutMillis, int targetSqlIso) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            applyQueryTimeout(statement);
            String sql = "DECLARE @p INT = @@LOCK_TIMEOUT, "
                    + "@i SMALLINT = (SELECT transaction_isolation_level FROM sys.dm_exec_sessions WHERE session_id = @@SPID); "
                    + "IF @p <> " + lockTimeoutMillis + " SET LOCK_TIMEOUT " + lockTimeoutMillis + "; "
                    + "IF @i <> " + targetSqlIso + " SET TRANSACTION ISOLATION LEVEL " + sqlServerIsolationClause(targetSqlIso) + "; "
                    + "SELECT @p, @i";
            try (ResultSet resultSet = statement.executeQuery(sql)) {
                if (resultSet.next()) {
                    return new int[] {resultSet.getInt(1), resultSet.getInt(2)};
                }
            }
        }
        return new int[] {MssqlWriteBehindOptions.LOCK_TIMEOUT_WAIT_FOREVER, -1};
    }

    private void restoreLockTimeoutAndIsolation(
            Connection connection, int lockTimeoutMillis, int sqlIsoCode) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            applyQueryTimeout(statement);
            statement.execute("SET LOCK_TIMEOUT " + lockTimeoutMillis
                    + "; SET TRANSACTION ISOLATION LEVEL " + sqlServerIsolationClause(sqlIsoCode));
        }
    }

    private void setSqlServerIsolation(Connection connection, int sqlIsoCode) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            applyQueryTimeout(statement);
            statement.execute("SET TRANSACTION ISOLATION LEVEL " + sqlServerIsolationClause(sqlIsoCode));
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
