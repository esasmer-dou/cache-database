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
    private static final int ORACLE_PLSQL_DIRECT_VARCHAR_UTF8_LIMIT = 32_000;
    private final java.util.concurrent.ConcurrentHashMap<SqlShapeKey, StatementKey> statementKeyCache =
            new java.util.concurrent.ConcurrentHashMap<>(16);
    private final java.util.concurrent.ConcurrentHashMap<PatchShapePlan, String> patchJsonTablePlsqlCache =
            new java.util.concurrent.ConcurrentHashMap<>(16);
    private final ThreadLocal<CallableStatementCache> activeCallableCache = new ThreadLocal<>();

    private final class CallableStatementCache implements AutoCloseable {
        private final Connection connection;
        private final LinkedHashMap<String, java.sql.CallableStatement> statements = new LinkedHashMap<>();

        private CallableStatementCache(Connection connection) {
            this.connection = connection;
        }

        private java.sql.CallableStatement get(String plsql) throws SQLException {
            java.sql.CallableStatement cached = statements.get(plsql);
            if (cached != null) return cached;
            java.sql.CallableStatement call = connection.prepareCall(plsql);
            call.setQueryTimeout(options.queryTimeoutSeconds());
            statements.put(plsql, call);
            return call;
        }

        @Override
        public void close() throws SQLException {
            SQLException failure = null;
            for (var stmt : statements.values()) {
                try { stmt.close(); }
                catch (SQLException ex) {
                    if (failure == null) failure = ex;
                    else failure.addSuppressed(ex);
                }
            }
            if (failure != null) throw failure;
        }
    }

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
                try (Connection connection = dataSource.getConnection();
                        CallableStatementCache hoistedCalls = new CallableStatementCache(connection)) {
                    CallableStatementCache previous = activeCallableCache.get();
                    activeCallableCache.set(hoistedCalls);
                    try {
                        for (int start = 0; start < operations.size(); start += chunkSize) {
                            int end = Math.min(operations.size(), start + chunkSize);
                            executeChunkWithDuplicateRecovery(
                                    connection,
                                    operations.subList(start, end),
                                    options.duplicateRaceRetries(),
                                    prepared.slice(start, end));
                        }
                    } finally {
                        if (previous == null) activeCallableCache.remove();
                        else activeCallableCache.set(previous);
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

    private void executeWithDuplicateRecovery(
            List<QueuedWriteOperation> operations, int retriesRemaining) throws SQLException {
        if (operations.isEmpty()) {
            return;
        }
        executeWithDuplicateRecovery(operations, retriesRemaining, prepareWrites(operations));
    }

    private void executeChunkWithDuplicateRecovery(
            Connection connection,
            List<QueuedWriteOperation> operations,
            int retriesRemaining,
            PreparedWrites prepared) throws SQLException {
        try {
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
                Long currentVersion = VersionGuardedWriteSupport.currentVersion(
                        connection, entityRegistry, operation, options.queryTimeoutSeconds());
                if (currentVersion != null && currentVersion >= operation.version()) {
                    return;
                }
                if (currentVersion == null) {
                    throw failure;
                }
                executeChunkWithDuplicateRecovery(connection, operations, retriesRemaining - 1, prepared);
                return;
            }
            if (operations.size() > 4) {
                int mid = operations.size() >>> 1;
                executeChunkWithDuplicateRecovery(connection, operations.subList(0, mid), retriesRemaining, prepared.slice(0, mid));
                executeChunkWithDuplicateRecovery(connection, operations.subList(mid, operations.size()), retriesRemaining, prepared.slice(mid, operations.size()));
                return;
            }
            for (int i = 0; i < operations.size(); i++) {
                executeChunkWithDuplicateRecovery(connection, List.of(operations.get(i)), retriesRemaining - 1, prepared.slice(i, i + 1));
            }
        }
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
        if (operations.size() > 1 && isRealOracle(connection)) {
            if (isDelete && key.deleteJsonTablePlsql() != null && allShortOracleIds(operations, key.idKind())) {
                executeDeleteJsonTable(connection, key, operations);
                return;
            }
            if (!isDelete && key.upsertJsonTablePlsql() != null) {
                var runs = JdbcWriteBehindSupport.partitionDistinctIdentityBatches(operations, operations.size());
                if (runs.size() == 1) {
                    if (canUseUpsertJsonTable(operations, key)) {
                        executeUpsertJsonTable(connection, key, operations);
                        return;
                    }
                } else {
                    for (var run : runs) {
                        if (run.size() > 1 && canUseUpsertJsonTable(run, key)) {
                            executeUpsertJsonTable(connection, key, run);
                        } else {
                            executeGroupJdbcBatch(connection, key, run, false);
                        }
                    }
                    return;
                }
            }
        }
        executeGroupJdbcBatch(connection, key, operations, isDelete);
    }

    private void executeGroupJdbcBatch(
            Connection connection, StatementKey key, List<QueuedWriteOperation> operations, boolean isDelete)
            throws SQLException {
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
                    if (cols instanceof com.reactor.cachedb.core.model.IndexedColumnMap idx
                            && !idx.hasExtraColumns() && idx.columnNames().equals(colNames)) {
                        for (int i = 0; i < colNames.size(); i++) {
                            OracleValueBinder.bind(
                                    statement, i + 1, idx.valueAt(i), colKinds[i], colTypes[i], emptyPolicy);
                        }
                    } else {
                        for (int i = 0; i < colNames.size(); i++) {
                            OracleValueBinder.bind(
                                    statement, i + 1, cols.get(colNames.get(i)), colKinds[i], colTypes[i], emptyPolicy);
                        }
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
    protected void bindPatchValue(
            PreparedStatement statement,
            int index,
            String value,
            String type,
            JdbcWriteBehindSupport.ColumnKind kind) throws SQLException {
        OracleValueBinder.bind(statement, index, value, kind, type, options.emptyStringPolicy());
    }

    @Override
    protected void bindPatchValue(PreparedStatement statement, int index, String value, String type) throws SQLException {
        OracleValueBinder.bind(statement, index, value, type, options.emptyStringPolicy());
    }

    @Override
    protected void executePatchRun(
            Connection connection, PatchShapePlan plan, List<QueuedWriteOperation> operations) throws SQLException {
        if (operations.size() > 1 && isRealOracle(connection)) {
            String patchPlsql = cachedPatchJsonTablePlsql(plan);
            if (patchPlsql != null) {
                var runs = JdbcWriteBehindSupport.partitionDistinctIdentityBatches(operations, operations.size());
                for (var run : runs) {
                    if (run.size() > 1 && canUsePatchJsonTable(run, plan)) {
                        executePatchJsonTable(connection, plan, patchPlsql, run);
                    } else {
                        executePatchJdbcBatch(connection, plan, run);
                    }
                }
                return;
            }
        }
        executePatchJdbcBatch(connection, plan, operations);
    }

    private static final String PATCH_JSON_TABLE_UNSUPPORTED = "";

    private String cachedPatchJsonTablePlsql(PatchShapePlan plan) {
        String cached = patchJsonTablePlsqlCache.get(plan);
        if (cached != null) {
            return cached.isEmpty() ? null : cached;
        }
        String idJsonType = oracleJsonTableType(plan.idKind());
        JdbcWriteBehindSupport.ColumnKind[] changeKinds = plan.changeKinds();
        String[] changeJsonTypes = new String[changeKinds.length];
        boolean eligible = idJsonType != null && plan.versionColumn() != null && !plan.changeColumns().isEmpty();
        if (eligible) {
            for (int i = 0; i < changeKinds.length; i++) {
                String t = oracleJsonTableType(changeKinds[i]);
                if (t == null) {
                    eligible = false;
                    break;
                }
                changeJsonTypes[i] = t;
            }
        }
        String plsql = eligible
                ? dialect.patchJsonTablePlsql(
                        plan.tableName(), plan.idColumn(), plan.versionColumn(),
                        plan.changeColumns(), changeJsonTypes, changeKinds, idJsonType)
                : null;
        if (patchJsonTablePlsqlCache.size() < 256) {
            patchJsonTablePlsqlCache.putIfAbsent(plan, plsql == null ? PATCH_JSON_TABLE_UNSUPPORTED : plsql);
        }
        return plsql;
    }

    private boolean canUsePatchJsonTable(List<QueuedWriteOperation> run, PatchShapePlan plan) {
        if (!allShortOracleIds(run, plan.idKind())) {
            return false;
        }
        boolean rejectEmpty = options.emptyStringPolicy() == OracleWriteBehindOptions.EmptyStringPolicy.REJECT;
        List<String> changeCols = plan.changeColumns();
        JdbcWriteBehindSupport.ColumnKind[] changeKinds = plan.changeKinds();
        for (int r = 0, n = run.size(); r < n; r++) {
            Map<String, String> cols = run.get(r).columns();
            for (int c = 0; c < changeCols.size(); c++) {
                JdbcWriteBehindSupport.ColumnKind kind = changeKinds[c];
                if (kind == JdbcWriteBehindSupport.ColumnKind.STRING) {
                    String v = cols.get(changeCols.get(c));
                    if (v != null && ((rejectEmpty && v.isEmpty()) || com.reactor.cachedb.core.codec.Utf8Length.of(v) > 4_000)) {
                        return false;
                    }
                } else if (kind == JdbcWriteBehindSupport.ColumnKind.LOCAL_DATE
                        || kind == JdbcWriteBehindSupport.ColumnKind.LOCAL_DATE_TIME
                        || kind == JdbcWriteBehindSupport.ColumnKind.INSTANT
                        || kind == JdbcWriteBehindSupport.ColumnKind.OFFSET_DATE_TIME) {
                    String v = cols.get(changeCols.get(c));
                    if (v != null && (v.isEmpty() || v.length() > 64)) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    private void executePatchJsonTable(
            Connection connection, PatchShapePlan plan, String patchPlsql, List<QueuedWriteOperation> run)
            throws SQLException {
        List<String> changeCols = plan.changeColumns();
        JdbcWriteBehindSupport.ColumnKind[] changeKinds = plan.changeKinds();
        int changeCount = changeCols.size();
        boolean numericId = plan.idKind() != JdbcWriteBehindSupport.ColumnKind.STRING;
        StringBuilder rowBuf = new StringBuilder(changeCount * 24 + 40);
        StringBuilder json = new StringBuilder(Math.min(run.size() * (changeCount * 16 + 32) + 2, ORACLE_PLSQL_DIRECT_VARCHAR_UTF8_LIMIT + 64));
        json.append('[');
        int chunkUtf8 = 2; // '[' + ']'
        int chunkCount = 0;
        int totalAffected = 0;
        for (int r = 0, n = run.size(); r < n; r++) {
            QueuedWriteOperation op = run.get(r);
            rowBuf.setLength(0);
            rowBuf.append("{\"id\":");
            if (numericId) rowBuf.append(op.id());
            else appendJsonString(rowBuf, op.id());
            rowBuf.append(",\"v\":").append(op.version());
            Map<String, String> cols = op.columns();
            for (int c = 0; c < changeCount; c++) {
                rowBuf.append(",\"c").append(c).append("\":");
                String val = cols.get(changeCols.get(c));
                if (val == null || (changeKinds[c] == JdbcWriteBehindSupport.ColumnKind.STRING && val.isEmpty())) {
                    rowBuf.append("null");
                } else {
                    switch (changeKinds[c]) {
                        case INT, LONG, SHORT, BYTE, DOUBLE, FLOAT, BIG_DECIMAL -> rowBuf.append(val);
                        case BOOLEAN -> rowBuf.append(Boolean.parseBoolean(val) ? '1' : '0');
                        case LOCAL_DATE_TIME -> appendJsonString(rowBuf, normalizeOracleTimestamp(val, false));
                        case INSTANT, OFFSET_DATE_TIME -> appendJsonString(rowBuf, normalizeOracleTimestamp(val, true));
                        default -> appendJsonString(rowBuf, val);
                    }
                }
            }
            rowBuf.append('}');
            int rowUtf8 = (int) com.reactor.cachedb.core.codec.Utf8Length.of(rowBuf);
            if (chunkCount > 0 && chunkUtf8 + 1 + rowUtf8 > ORACLE_PLSQL_DIRECT_VARCHAR_UTF8_LIMIT) {
                json.append(']');
                totalAffected += executeOracleJsonChunkWithOutCount(connection, patchPlsql, json.toString(), chunkUtf8);
                json.setLength(0);
                json.append('[');
                chunkUtf8 = 2;
                chunkCount = 0;
            }
            if (chunkCount > 0) {
                json.append(',');
                chunkUtf8++;
            }
            json.append(rowBuf);
            chunkUtf8 += rowUtf8;
            chunkCount++;
        }
        if (chunkCount > 0) {
            json.append(']');
            totalAffected += executeOracleJsonChunkWithOutCount(connection, patchPlsql, json.toString(), chunkUtf8);
        }
        VersionGuardedWriteSupport.verifyAggregateOutcome(
                connection, entityRegistry, run, totalAffected, options.queryTimeoutSeconds());
    }

    private void executeOracleJsonChunk(Connection connection, String plsql, String payload, int payloadUtf8)
            throws SQLException {
        CallableStatementCache cache = activeCallableCache.get();
        if (cache != null) {
            java.sql.CallableStatement statement = cache.get(plsql);
            bindOracleJsonPayload(statement, 1, payload, payloadUtf8);
            statement.execute();
            return;
        }
        try (java.sql.CallableStatement statement = connection.prepareCall(plsql)) {
            statement.setQueryTimeout(options.queryTimeoutSeconds());
            bindOracleJsonPayload(statement, 1, payload, payloadUtf8);
            statement.execute();
        }
    }

    private int executeOracleJsonChunkWithOutCount(Connection connection, String plsql, String payload, int payloadUtf8)
            throws SQLException {
        CallableStatementCache cache = activeCallableCache.get();
        if (cache != null) {
            java.sql.CallableStatement statement = cache.get(plsql);
            bindOracleJsonPayload(statement, 1, payload, payloadUtf8);
            statement.registerOutParameter(2, java.sql.Types.INTEGER);
            statement.execute();
            return statement.getInt(2);
        }
        try (java.sql.CallableStatement statement = connection.prepareCall(plsql)) {
            statement.setQueryTimeout(options.queryTimeoutSeconds());
            bindOracleJsonPayload(statement, 1, payload, payloadUtf8);
            statement.registerOutParameter(2, java.sql.Types.INTEGER);
            statement.execute();
            return statement.getInt(2);
        }
    }

    private static void bindOracleJsonPayload(
            java.sql.CallableStatement statement, int index, String payload, int payloadUtf8) throws SQLException {
        if (payloadUtf8 <= ORACLE_PLSQL_DIRECT_VARCHAR_UTF8_LIMIT) {
            statement.setString(index, payload);
        } else {
            statement.setCharacterStream(index, new java.io.StringReader(payload), payload.length());
        }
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
                    : columnNamesList(operation.columns());
            return new SqlShapeKey(
                    operation.type(),
                    operation.entityName(),
                    operation.tableName(),
                    operation.idColumn(),
                    operation.versionColumn(),
                    cols);
        }
    }

    private boolean canUseUpsertJsonTable(List<QueuedWriteOperation> operations, StatementKey key) {
        boolean rejectEmpty = options.emptyStringPolicy() == OracleWriteBehindOptions.EmptyStringPolicy.REJECT;
        java.util.HashSet<String> seenIds = java.util.HashSet.newHashSet(operations.size());
        List<String> colNames = key.colNames();
        JdbcWriteBehindSupport.ColumnKind[] colKinds = key.colKinds();
        for (int r = 0, n = operations.size(); r < n; r++) {
            QueuedWriteOperation op = operations.get(r);
            if (!seenIds.add(op.id())) {
                return false;
            }
            Map<String, String> cols = op.columns();
            com.reactor.cachedb.core.model.IndexedColumnMap idx =
                    cols instanceof com.reactor.cachedb.core.model.IndexedColumnMap icm
                            && !icm.hasExtraColumns() && icm.columnNames().equals(colNames) ? icm : null;
            for (int c = 0; c < colNames.size(); c++) {
                JdbcWriteBehindSupport.ColumnKind kind = colKinds[c];
                if (kind == JdbcWriteBehindSupport.ColumnKind.STRING) {
                    String v = idx != null ? idx.valueAt(c) : cols.get(colNames.get(c));
                    if (v != null && ((rejectEmpty && v.isEmpty()) || com.reactor.cachedb.core.codec.Utf8Length.of(v) > 4_000)) {
                        return false;
                    }
                } else if (kind == JdbcWriteBehindSupport.ColumnKind.LOCAL_DATE
                        || kind == JdbcWriteBehindSupport.ColumnKind.LOCAL_DATE_TIME
                        || kind == JdbcWriteBehindSupport.ColumnKind.INSTANT
                        || kind == JdbcWriteBehindSupport.ColumnKind.OFFSET_DATE_TIME) {
                    String v = idx != null ? idx.valueAt(c) : cols.get(colNames.get(c));
                    if (v != null && (v.isEmpty() || v.length() > 64)) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    private static boolean allShortOracleIds(
            List<QueuedWriteOperation> operations, JdbcWriteBehindSupport.ColumnKind idKind) {
        if (idKind != JdbcWriteBehindSupport.ColumnKind.STRING) {
            return true;
        }
        for (int i = 0, n = operations.size(); i < n; i++) {
            String id = operations.get(i).id();
            if (id != null && (id.isEmpty() || com.reactor.cachedb.core.codec.Utf8Length.of(id) > 4_000)) {
                return false;
            }
        }
        return true;
    }

    private void executeUpsertJsonTable(
            Connection connection, StatementKey key, List<QueuedWriteOperation> operations) throws SQLException {
        List<String> colNames = key.colNames();
        JdbcWriteBehindSupport.ColumnKind[] kinds = key.colKinds();
        int colCount = colNames.size();
        String plsql = key.upsertJsonTablePlsql();
        StringBuilder rowBuf = new StringBuilder(colCount * 24 + 16);
        StringBuilder json = new StringBuilder(Math.min(operations.size() * (colCount * 16 + 8) + 2, ORACLE_PLSQL_DIRECT_VARCHAR_UTF8_LIMIT + 64));
        json.append('[');
        int chunkUtf8 = 2;
        int chunkCount = 0;
        for (int r = 0, n = operations.size(); r < n; r++) {
            rowBuf.setLength(0);
            rowBuf.append('{');
            Map<String, String> cols = operations.get(r).columns();
            com.reactor.cachedb.core.model.IndexedColumnMap idx =
                    cols instanceof com.reactor.cachedb.core.model.IndexedColumnMap icm
                            && !icm.hasExtraColumns() && icm.columnNames().equals(colNames) ? icm : null;
            for (int c = 0; c < colCount; c++) {
                if (c > 0) rowBuf.append(',');
                rowBuf.append("\"c").append(c).append("\":");
                String val = idx != null ? idx.valueAt(c) : cols.get(colNames.get(c));
                if (val == null || (kinds[c] == JdbcWriteBehindSupport.ColumnKind.STRING && val.isEmpty())) {
                    rowBuf.append("null");
                } else {
                    switch (kinds[c]) {
                        case INT, LONG, SHORT, BYTE, DOUBLE, FLOAT, BIG_DECIMAL -> rowBuf.append(val);
                        case BOOLEAN -> rowBuf.append(Boolean.parseBoolean(val) ? '1' : '0');
                        case LOCAL_DATE_TIME -> appendJsonString(rowBuf, normalizeOracleTimestamp(val, false));
                        case INSTANT, OFFSET_DATE_TIME -> appendJsonString(rowBuf, normalizeOracleTimestamp(val, true));
                        default -> appendJsonString(rowBuf, val);
                    }
                }
            }
            rowBuf.append('}');
            int rowUtf8 = (int) com.reactor.cachedb.core.codec.Utf8Length.of(rowBuf);
            if (chunkCount > 0 && chunkUtf8 + 1 + rowUtf8 > ORACLE_PLSQL_DIRECT_VARCHAR_UTF8_LIMIT) {
                json.append(']');
                executeOracleJsonChunk(connection, plsql, json.toString(), chunkUtf8);
                json.setLength(0);
                json.append('[');
                chunkUtf8 = 2;
                chunkCount = 0;
            }
            if (chunkCount > 0) {
                json.append(',');
                chunkUtf8++;
            }
            json.append(rowBuf);
            chunkUtf8 += rowUtf8;
            chunkCount++;
        }
        if (chunkCount > 0) {
            json.append(']');
            executeOracleJsonChunk(connection, plsql, json.toString(), chunkUtf8);
        }
    }

    private void executeDeleteJsonTable(
            Connection connection, StatementKey key, List<QueuedWriteOperation> operations) throws SQLException {
        boolean numericId = key.idKind() != JdbcWriteBehindSupport.ColumnKind.STRING;
        String plsql = key.deleteJsonTablePlsql();
        StringBuilder rowBuf = new StringBuilder(64);
        StringBuilder json = new StringBuilder(Math.min(operations.size() * 40 + 2, ORACLE_PLSQL_DIRECT_VARCHAR_UTF8_LIMIT + 64));
        json.append('[');
        int chunkUtf8 = 2;
        int chunkCount = 0;
        int totalAffected = 0;
        for (int i = 0, n = operations.size(); i < n; i++) {
            QueuedWriteOperation op = operations.get(i);
            rowBuf.setLength(0);
            rowBuf.append("{\"id\":");
            if (numericId) rowBuf.append(op.id());
            else appendJsonString(rowBuf, op.id());
            rowBuf.append(",\"v\":").append(op.version()).append('}');
            int rowUtf8 = (int) com.reactor.cachedb.core.codec.Utf8Length.of(rowBuf);
            if (chunkCount > 0 && chunkUtf8 + 1 + rowUtf8 > ORACLE_PLSQL_DIRECT_VARCHAR_UTF8_LIMIT) {
                json.append(']');
                totalAffected += executeOracleJsonChunkWithOutCount(connection, plsql, json.toString(), chunkUtf8);
                json.setLength(0);
                json.append('[');
                chunkUtf8 = 2;
                chunkCount = 0;
            }
            if (chunkCount > 0) {
                json.append(',');
                chunkUtf8++;
            }
            json.append(rowBuf);
            chunkUtf8 += rowUtf8;
            chunkCount++;
        }
        if (chunkCount > 0) {
            json.append(']');
            totalAffected += executeOracleJsonChunkWithOutCount(connection, plsql, json.toString(), chunkUtf8);
        }
        VersionGuardedWriteSupport.verifyAggregateOutcome(
                connection, entityRegistry, operations, totalAffected, options.queryTimeoutSeconds());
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

    private boolean isRealOracle(Connection connection) {
        return JdbcWriteBehindSupport.isRealOracle(connection);
    }

    static String normalizeOracleTimestamp(String value, boolean withOffset) {
        if (!withOffset) {
            return value.indexOf('.') >= 0 ? value : value + ".000";
        }
        int len = value.length();
        String base = value;
        String tz;
        char last = value.charAt(len - 1);
        if (last == 'Z' || last == 'z') {
            base = value.substring(0, len - 1);
            tz = "+00:00";
        } else {
            int tIdx = value.indexOf('T');
            int signIdx = -1;
            for (int i = len - 1; i > tIdx; i--) {
                char ch = value.charAt(i);
                if (ch == '+' || ch == '-') {
                    signIdx = i;
                    break;
                }
            }
            if (signIdx > 0) {
                base = value.substring(0, signIdx);
                tz = value.substring(signIdx);
            } else {
                tz = "+00:00";
            }
        }
        return (base.indexOf('.') >= 0 ? base : base + ".000") + tz;
    }

    private static String oracleJsonTableType(JdbcWriteBehindSupport.ColumnKind kind) {
        if (kind == null) return null;
        return switch (kind) {
            case STRING -> "VARCHAR2(4000)";
            case INT -> "NUMBER(10)";
            case LONG -> "NUMBER(19)";
            case SHORT -> "NUMBER(5)";
            case BYTE -> "NUMBER(3)";
            case BOOLEAN -> "NUMBER(1)";
            case DOUBLE -> "BINARY_DOUBLE";
            case FLOAT -> "BINARY_FLOAT";
            case BIG_DECIMAL -> "NUMBER";
            case LOCAL_DATE, LOCAL_DATE_TIME, INSTANT, OFFSET_DATE_TIME -> "VARCHAR2(64)";
            default -> null;
        };
    }

    private record StatementKey(
            OperationType type,
            String sql,
            String upsertJsonTablePlsql,
            String deleteJsonTablePlsql,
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
                String idJsonType = oracleJsonTableType(idKind);
                String deletePlsql = idJsonType != null ? dialect.deleteJsonTablePlsql(operation, idJsonType) : null;
                return new StatementKey(
                        operation.type(), dialect.deleteSql(operation), null, deletePlsql, idType, idKind, List.of(), null, null);
            }
            List<Map.Entry<String, String>> entries =
                    new ArrayList<>(operation.columns().entrySet());
            List<String> colNames = columnNamesList(operation.columns());
            String[] colTypes = new String[colNames.size()];
            JdbcWriteBehindSupport.ColumnKind[] colKinds = new JdbcWriteBehindSupport.ColumnKind[colNames.size()];
            String[] jsonTypes = new String[colNames.size()];
            boolean jsonEligible = operation.versionColumn() != null;
            for (int i = 0; i < colNames.size(); i++) {
                String t = JdbcWriteBehindSupport.columnType(registry, operation, colNames.get(i));
                colTypes[i] = t;
                colKinds[i] = t == null ? null : JdbcWriteBehindSupport.ColumnKind.fromTypeName(t);
                if (jsonEligible) {
                    String jt = oracleJsonTableType(colKinds[i]);
                    if (jt == null) jsonEligible = false;
                    else jsonTypes[i] = jt;
                }
            }
            String upsertPlsql = jsonEligible ? dialect.upsertJsonTablePlsql(operation, colNames, jsonTypes, colKinds) : null;
            return new StatementKey(
                    operation.type(),
                    dialect.upsertSql(operation, entries),
                    upsertPlsql,
                    null,
                    null,
                    null,
                    colNames,
                    colTypes,
                    colKinds);
        }
    }
}
