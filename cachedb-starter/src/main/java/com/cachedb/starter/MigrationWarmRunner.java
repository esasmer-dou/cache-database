package com.reactor.cachedb.starter;

import com.reactor.cachedb.core.api.CacheSession;
import com.reactor.cachedb.core.api.EntityRepository;
import com.reactor.cachedb.core.registry.EntityBinding;
import com.reactor.cachedb.core.registry.EntityRegistry;
import com.reactor.cachedb.redis.RedisEntityRepository;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

final class MigrationWarmRunner {

    private final DataSource dataSource;
    private final WarmEntityHydratorFactory hydratorFactory;
    private final MigrationWarmCheckpointStore checkpointStore;
    private final MigrationPlanner planner = new MigrationPlanner();

    MigrationWarmRunner(DataSource dataSource, WarmEntityHydratorFactory hydratorFactory) {
        this(dataSource, hydratorFactory, MigrationWarmCheckpointStore.noop());
    }

    MigrationWarmRunner(
            DataSource dataSource,
            WarmEntityHydratorFactory hydratorFactory,
            MigrationWarmCheckpointStore checkpointStore
    ) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        this.hydratorFactory = Objects.requireNonNull(hydratorFactory, "hydratorFactory");
        this.checkpointStore = checkpointStore == null ? MigrationWarmCheckpointStore.noop() : checkpointStore;
    }

    Result execute(Request request) {
        Request normalized = Objects.requireNonNull(request, "request").normalize();
        MigrationPlanner.Result plan = planner.plan(normalized.plannerRequest());
        Optional<Checkpoint> loadedCheckpoint = normalized.resume()
                ? loadCheckpoint(normalized.jobId())
                : Optional.empty();
        long childSkipRows = loadedCheckpoint.map(Checkpoint::childRowsRead).orElse(0L);
        WarmEntityHydrator childHydrator = hydratorFactory.resolve(plan.request().childTableOrEntity())
                .orElseThrow(() -> missingRegisteredEntity("child", plan.request().childTableOrEntity()));
        WarmEntityHydrator rootHydrator = normalized.warmRootRows()
                ? hydratorFactory.resolve(plan.request().rootTableOrEntity())
                .orElseThrow(() -> missingRegisteredEntity("root", plan.request().rootTableOrEntity()))
                : null;

        String childWarmSql = "";
        String rootWarmSql = "";

        Instant startedAt = Instant.now();
        long startedAtNanos = System.nanoTime();
        LinkedHashSet<Object> referencedRootIds = new LinkedHashSet<>();
        WarmCounters childCounters;
        WarmCounters rootCounters = WarmCounters.empty();
        try (Connection connection = dataSource.getConnection()) {
            boolean priorReadOnly = false;
            boolean readOnlyChanged = false;
            try {
                priorReadOnly = connection.isReadOnly();
                if (!priorReadOnly) {
                    connection.setReadOnly(true);
                    readOnlyChanged = true;
                }
            } catch (SQLException ignored) {
                // Some JDBC drivers do not support toggling readOnly.
            }
            MigrationSqlDialect dialect = MigrationSqlDialect.from(connection);
            boolean priorAutoCommit = true;
            boolean managedStreamingTx = false;
            if (dialect == MigrationSqlDialect.POSTGRES) {
                try {
                    priorAutoCommit = connection.getAutoCommit();
                    if (priorAutoCommit) {
                        // PostgreSQL pgjdbc ignores setFetchSize() unless autoCommit is false;
                        // streaming prevents multi-million row ResultSet heap OOMs.
                        connection.setAutoCommit(false);
                        managedStreamingTx = true;
                    }
                } catch (SQLException ignored) {
                    managedStreamingTx = false;
                }
            }
            try {
                childWarmSql = MigrationPlanner.buildChildWarmSql(
                        plan.request(),
                        plan.recommendedHotWindowPerRoot(),
                        plan.rankedProjectionRequired(),
                        childHydrator.tableName(),
                        dialect
                );
                rootWarmSql = rootHydrator == null
                        ? ""
                        : MigrationPlanner.buildRootWarmSqlTemplate(plan.request(), rootHydrator.tableName());
                boolean forceImmediateProjectionRefresh = !normalized.dryRun() && plan.projectionRequired();
                boolean reindexQueryIndexes = !normalized.dryRun() && !plan.projectionRequired();
                boolean projectionOnlyChildWarm = !normalized.dryRun()
                        && plan.projectionRequired()
                        && childHydrator.supportsProjectionOnlyWarm();
                childCounters = warmChildRows(
                        connection,
                        childWarmSql,
                        normalized.childFetchSize(),
                        childHydrator,
                        plan.request().relationColumn(),
                        normalized.dryRun(),
                        projectionOnlyChildWarm,
                        forceImmediateProjectionRefresh,
                        reindexQueryIndexes,
                        referencedRootIds,
                        normalized,
                        childSkipRows,
                        startedAtNanos
                );
                if (rootHydrator != null && !referencedRootIds.isEmpty()) {
                    rootCounters = warmRootRows(
                            connection,
                            rootHydrator,
                            referencedRootIds,
                            normalized.rootFetchSize(),
                            normalized.rootBatchSize(),
                            normalized.dryRun(),
                            forceImmediateProjectionRefresh,
                            reindexQueryIndexes
                    );
                }
                if (managedStreamingTx) {
                    connection.commit();
                }
            } catch (SQLException failure) {
                if (managedStreamingTx) {
                    try { connection.rollback(); } catch (SQLException suppressed) { failure.addSuppressed(suppressed); }
                }
                throw failure;
            } finally {
                if (managedStreamingTx) {
                    try { connection.setAutoCommit(priorAutoCommit); } catch (SQLException ignored) {}
                }
                if (readOnlyChanged) {
                    try { connection.setReadOnly(priorReadOnly); } catch (SQLException ignored) {}
                }
            }
        } catch (SQLException exception) {
            throw new IllegalStateException("Migration warm execution failed: " + exception.getMessage(), exception);
        }

        long durationMillis = Math.max(0L, (System.nanoTime() - startedAtNanos) / 1_000_000L);
        Instant completedAt = Instant.now();
        ArrayList<String> notes = new ArrayList<>();
        if (normalized.dryRun()) {
            notes.add("Dry run completed. Redis was not mutated.");
        } else {
            notes.add("Redis hot entities were hydrated directly without enqueueing durable SQL write-behind.");
            notes.add("Warm hydration skips eager query-index rebuilds and page-cache touches so the hot set can be loaded faster.");
            if (plan.projectionRequired()) {
                if (childHydrator.supportsProjectionOnlyWarm()) {
                    notes.add("Projection-required child rows were warmed directly into the projection surface; wide child entity payload hydration was skipped.");
                }
                notes.add("The warmed route requires a projection, so projection payloads and projection query indexes were rebuilt inline before returning.");
                notes.add("Entity query indexes were deferred because this warm path is optimizing the projection route, not the wide entity route.");
            } else {
                notes.add("The warmed route does not require a projection, so entity query indexes were rebuilt inline before returning.");
            }
        }
        if (normalized.warmRootRows()) {
            notes.add("Root hydration used referenced root ids from the warmed child window.");
        } else {
            notes.add("Root hydration was skipped. Warm the root surface separately if the route also needs a hot root list.");
        }
        if (plan.rankedProjectionRequired()) {
            notes.add("Ranked / global-sorted routes used a single top-window warm query instead of a per-parent partitioned warm query.");
        }
        if (loadedCheckpoint.isPresent()) {
            notes.add("Warm execution resumed from checkpoint " + normalized.jobId()
                    + " at childRowsRead=" + loadedCheckpoint.get().childRowsRead() + ".");
        }
        if (!normalized.dryRun() && normalized.rateLimitRowsPerSecond() > 0) {
            notes.add("Warm execution applied a row-rate limit of " + normalized.rateLimitRowsPerSecond() + " rows/sec.");
        }
        long missingReferencedRoots = Math.max(0L, referencedRootIds.size() - rootCounters.hydratedRows());
        if (missingReferencedRoots > 0L) {
            notes.add("Some referenced root ids were not found in the durable SQL source during warm execution: "
                    + missingReferencedRoots);
        }
        if (!normalized.dryRun()) {
            clearCheckpoint(normalized.jobId());
        }

        return new Result(
                normalized,
                plan,
                normalized.dryRun(),
                rootHydrator == null ? "" : rootHydrator.entityName(),
                childHydrator.entityName(),
                childCounters.readRows(),
                childCounters.hydratedRows(),
                rootCounters.readRows(),
                rootCounters.hydratedRows(),
                childCounters.skippedDeletedRows() + rootCounters.skippedDeletedRows(),
                referencedRootIds.size(),
                missingReferencedRoots,
                childWarmSql,
                rootWarmSql,
                List.copyOf(notes),
                startedAt,
                completedAt,
                durationMillis,
                loadedCheckpoint.orElse(null)
        );
    }

    private IllegalArgumentException missingRegisteredEntity(String role, String surface) {
        return new IllegalArgumentException(
                "No registered CacheDB entity found for " + role + " surface: " + surface
                        + ". Warm execution can plan from discovered tables, but it can only hydrate Redis for registered CacheDB entities. "
                        + "Choose the entity-mapped surface from schema discovery, or generate/register the CacheDB entity binding before running warm."
        );
    }

    private WarmCounters warmChildRows(
            Connection connection,
            String childWarmSql,
            int fetchSize,
            WarmEntityHydrator hydrator,
            String relationColumn,
            boolean dryRun,
            boolean projectionOnlyWarm,
            boolean forceImmediateProjectionRefresh,
            boolean reindexQueryIndexes,
            LinkedHashSet<Object> referencedRootIds,
            Request request,
            long skipRows,
            long startedAtNanos
    ) throws SQLException {
        long scannedRows = 0L;
        long readRows = Math.max(0L, skipRows);
        long hydratedRows = 0L;
        long skippedDeletedRows = 0L;
        long lastCheckpointAtRows = readRows;
        int hydrateBatchSize = Math.max(32, Math.min(fetchSize, 512));
        boolean directMode = hydrator.supportsDirectResultSet();
        ArrayList<Map<String, Object>> pendingRows = (dryRun || directMode) ? null : new ArrayList<>(hydrateBatchSize);
        ArrayList<Object> pendingEntities = (dryRun || !directMode) ? null : new ArrayList<>(hydrateBatchSize);
        ArrayList<Long> pendingVersions = dryRun ? null : new ArrayList<>(hydrateBatchSize);
        try (PreparedStatement statement = connection.prepareStatement(childWarmSql)) {
            statement.setFetchSize(Math.max(1, fetchSize));
            try (ResultSet resultSet = statement.executeQuery()) {
                String[] columnLabels = null;
                int[] directOrdinals = null;
                int deletedIdx = -1;
                int versionIdx = -1;
                int relationIdx = -1;
                while (resultSet.next()) {
                    scannedRows++;
                    if (scannedRows <= skipRows) {
                        continue;
                    }
                    if (columnLabels == null) {
                        columnLabels = extractColumnLabels(resultSet.getMetaData());
                        deletedIdx = resolveColumnIndex(columnLabels, hydrator.deletedColumn());
                        versionIdx = resolveColumnIndex(columnLabels, hydrator.versionColumn());
                        relationIdx = resolveColumnIndex(columnLabels, relationColumn);
                        if (directMode) {
                            directOrdinals = hydrator.resolveResultSetOrdinals(columnLabels);
                        }
                    }
                    readRows++;
                    if (directMode && directOrdinals != null) {
                        if (deletedIdx >= 0 && isDeletedRaw(resultSet.getObject(deletedIdx + 1), hydrator)) {
                            skippedDeletedRows++;
                            continue;
                        }
                        Object entity = hydrator.readEntityFromResultSet(resultSet, directOrdinals);
                        Object relationValue = relationIdx >= 0
                                ? resultSet.getObject(relationIdx + 1)
                                : hydrator.entityColumnValue(entity, relationColumn);
                        if (relationValue != null) {
                            referencedRootIds.add(relationValue);
                        }
                        if (!dryRun) {
                            long ver = versionIdx >= 0
                                    ? parseVersionRaw(resultSet.getObject(versionIdx + 1))
                                    : parseVersionRaw(hydrator.entityColumnValue(entity, hydrator.versionColumn()));
                            pendingEntities.add(entity);
                            pendingVersions.add(ver);
                            if (pendingEntities.size() >= hydrateBatchSize) {
                                hydrator.hydrateEntitiesBatch(
                                        pendingEntities,
                                        pendingVersions,
                                        projectionOnlyWarm,
                                        forceImmediateProjectionRefresh,
                                        reindexQueryIndexes);
                                maybeRateLimit(request, startedAtNanos, hydratedRows);
                                lastCheckpointAtRows = maybeSaveCheckpoint(
                                        request, "CHILD", readRows, hydratedRows, 0L, 0L, lastCheckpointAtRows);
                                pendingEntities.clear();
                                pendingVersions.clear();
                            }
                        }
                        hydratedRows++;
                        continue;
                    }
                    Map<String, Object> row = readRow(resultSet, columnLabels);
                    if (deletedIdx >= 0
                            ? isDeletedRaw(row.get(columnLabels[deletedIdx]), hydrator)
                            : isDeleted(row, hydrator)) {
                        skippedDeletedRows++;
                        continue;
                    }
                    Object relationValue = relationIdx >= 0
                            ? row.get(columnLabels[relationIdx])
                            : columnValue(row, relationColumn);
                    if (relationValue != null) {
                        referencedRootIds.add(relationValue);
                    }
                    if (!dryRun) {
                        pendingRows.add(row);
                        pendingVersions.add(versionIdx >= 0
                                ? parseVersionRaw(row.get(columnLabels[versionIdx]))
                                : versionValue(row, hydrator));
                        if (pendingRows.size() >= hydrateBatchSize) {
                            hydrateBatch(
                                    hydrator,
                                    pendingRows,
                                    pendingVersions,
                                    projectionOnlyWarm,
                                    forceImmediateProjectionRefresh,
                                    reindexQueryIndexes
                            );
                            maybeRateLimit(request, startedAtNanos, hydratedRows);
                            lastCheckpointAtRows = maybeSaveCheckpoint(
                                    request,
                                    "CHILD",
                                    readRows,
                                    hydratedRows,
                                    0L,
                                    0L,
                                    lastCheckpointAtRows
                            );
                            pendingRows.clear();
                            pendingVersions.clear();
                        }
                    }
                    hydratedRows++;
                }
            }
        }
        if (!dryRun && pendingEntities != null && !pendingEntities.isEmpty()) {
            hydrator.hydrateEntitiesBatch(
                    pendingEntities,
                    pendingVersions,
                    projectionOnlyWarm,
                    forceImmediateProjectionRefresh,
                    reindexQueryIndexes);
            maybeSaveCheckpoint(request, "CHILD", readRows, hydratedRows, 0L, 0L, lastCheckpointAtRows);
        } else if (!dryRun && pendingRows != null && !pendingRows.isEmpty()) {
            hydrateBatch(
                    hydrator,
                    pendingRows,
                    pendingVersions,
                    projectionOnlyWarm,
                    forceImmediateProjectionRefresh,
                    reindexQueryIndexes
            );
            maybeSaveCheckpoint(request, "CHILD", readRows, hydratedRows, 0L, 0L, lastCheckpointAtRows);
        }
        return new WarmCounters(readRows, hydratedRows, skippedDeletedRows);
    }

    private void hydrateBatch(
            WarmEntityHydrator hydrator,
            List<Map<String, Object>> rows,
            List<Long> versions,
            boolean projectionOnlyWarm,
            boolean forceImmediateProjectionRefresh,
            boolean reindexQueryIndexes
    ) {
        if (projectionOnlyWarm) {
            hydrator.hydrateProjectionBatch(rows, versions);
            return;
        }
        hydrator.hydrateBatch(rows, versions, forceImmediateProjectionRefresh, reindexQueryIndexes);
    }

    private WarmCounters warmRootRows(
            Connection connection,
            WarmEntityHydrator hydrator,
            Collection<Object> rootIds,
            int fetchSize,
            int batchSize,
            boolean dryRun,
            boolean forceImmediateProjectionRefresh,
            boolean reindexQueryIndexes
    ) throws SQLException {
        if (rootIds.isEmpty()) {
            return WarmCounters.empty();
        }
        long readRows = 0L;
        long hydratedRows = 0L;
        long skippedDeletedRows = 0L;
        List<Object> ids = new ArrayList<>(rootIds);
        int effectiveBatchSize = Math.max(1, batchSize);
        boolean directMode = hydrator.supportsDirectResultSet();
        for (int start = 0; start < ids.size(); start += effectiveBatchSize) {
            List<Object> chunk = ids.subList(start, Math.min(ids.size(), start + effectiveBatchSize));
            String sql = buildRootChunkSql(hydrator.tableName(), hydrator.idColumn(), chunk.size());
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setFetchSize(Math.max(1, fetchSize));
                ArrayList<Map<String, Object>> pendingRows = (dryRun || directMode) ? null : new ArrayList<>(chunk.size());
                ArrayList<Object> pendingEntities = (dryRun || !directMode) ? null : new ArrayList<>(chunk.size());
                ArrayList<Long> pendingVersions = dryRun ? null : new ArrayList<>(chunk.size());
                for (int index = 0; index < chunk.size(); index++) {
                    statement.setObject(index + 1, chunk.get(index));
                }
                try (ResultSet resultSet = statement.executeQuery()) {
                    String[] columnLabels = null;
                    int[] directOrdinals = null;
                    int deletedIdx = -1;
                    int versionIdx = -1;
                    while (resultSet.next()) {
                        if (columnLabels == null) {
                            columnLabels = extractColumnLabels(resultSet.getMetaData());
                            deletedIdx = resolveColumnIndex(columnLabels, hydrator.deletedColumn());
                            versionIdx = resolveColumnIndex(columnLabels, hydrator.versionColumn());
                            if (directMode) {
                                directOrdinals = hydrator.resolveResultSetOrdinals(columnLabels);
                            }
                        }
                        readRows++;
                        if (directMode && directOrdinals != null) {
                            if (deletedIdx >= 0 && isDeletedRaw(resultSet.getObject(deletedIdx + 1), hydrator)) {
                                skippedDeletedRows++;
                                continue;
                            }
                            Object entity = hydrator.readEntityFromResultSet(resultSet, directOrdinals);
                            if (!dryRun) {
                                long ver = versionIdx >= 0
                                        ? parseVersionRaw(resultSet.getObject(versionIdx + 1))
                                        : parseVersionRaw(hydrator.entityColumnValue(entity, hydrator.versionColumn()));
                                pendingEntities.add(entity);
                                pendingVersions.add(ver);
                            }
                            hydratedRows++;
                            continue;
                        }
                        Map<String, Object> row = readRow(resultSet, columnLabels);
                        if (deletedIdx >= 0
                                ? isDeletedRaw(row.get(columnLabels[deletedIdx]), hydrator)
                                : isDeleted(row, hydrator)) {
                            skippedDeletedRows++;
                            continue;
                        }
                        if (!dryRun) {
                            pendingRows.add(row);
                            pendingVersions.add(versionIdx >= 0
                                    ? parseVersionRaw(row.get(columnLabels[versionIdx]))
                                    : versionValue(row, hydrator));
                        }
                        hydratedRows++;
                    }
                }
                if (!dryRun && pendingEntities != null && !pendingEntities.isEmpty()) {
                    hydrator.hydrateEntitiesBatch(
                            pendingEntities,
                            pendingVersions,
                            false,
                            forceImmediateProjectionRefresh,
                            reindexQueryIndexes);
                } else if (!dryRun && pendingRows != null && !pendingRows.isEmpty()) {
                    hydrator.hydrateBatch(
                            pendingRows,
                            pendingVersions,
                            forceImmediateProjectionRefresh,
                            reindexQueryIndexes
                    );
                }
            }
        }
        return new WarmCounters(readRows, hydratedRows, skippedDeletedRows);
    }

    private Optional<Checkpoint> loadCheckpoint(String jobId) {
        try {
            return checkpointStore.load(jobId);
        } catch (RuntimeException ignored) {
            return Optional.empty();
        }
    }

    private long maybeSaveCheckpoint(
            Request request,
            String phase,
            long childRowsRead,
            long childRowsHydrated,
            long rootRowsRead,
            long rootRowsHydrated,
            long lastCheckpointAtRows
    ) {
        if (request.dryRun() || request.checkpointEveryRows() <= 0) {
            return lastCheckpointAtRows;
        }
        if (childRowsRead - lastCheckpointAtRows < request.checkpointEveryRows()) {
            return lastCheckpointAtRows;
        }
        try {
            checkpointStore.save(MigrationWarmCheckpointStore.checkpoint(
                    request.jobId(),
                    phase,
                    childRowsRead,
                    childRowsHydrated,
                    rootRowsRead,
                    rootRowsHydrated
            ));
            return childRowsRead;
        } catch (RuntimeException ignored) {
            return lastCheckpointAtRows;
        }
    }

    private void clearCheckpoint(String jobId) {
        try {
            checkpointStore.clear(jobId);
        } catch (RuntimeException ignored) {
        }
    }

    private void maybeRateLimit(Request request, long startedAtNanos, long hydratedRows) {
        if (request.dryRun() || request.rateLimitRowsPerSecond() <= 0 || hydratedRows <= 0L) {
            return;
        }
        long expectedNanos = (hydratedRows * 1_000_000_000L) / Math.max(1, request.rateLimitRowsPerSecond());
        long elapsedNanos = System.nanoTime() - startedAtNanos;
        long sleepNanos = expectedNanos - elapsedNanos;
        if (sleepNanos <= 0L) {
            return;
        }
        try {
            Thread.sleep(sleepNanos / 1_000_000L, (int) (sleepNanos % 1_000_000L));
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
        }
    }

    private String buildRootChunkSql(String tableName, String rootPrimaryKeyColumn, int parameterCount) {
        String safeTableName = MigrationPlanner.requireSqlIdentifier(tableName, "root table", true);
        String safeRootPrimaryKeyColumn = MigrationPlanner.requireSqlIdentifier(rootPrimaryKeyColumn, "root primary key column", false);
        StringBuilder builder = new StringBuilder("SELECT * FROM ")
                .append(safeTableName)
                .append(" WHERE ")
                .append(safeRootPrimaryKeyColumn)
                .append(" IN (");
        for (int index = 0; index < parameterCount; index++) {
            if (index > 0) {
                builder.append(", ");
            }
            builder.append('?');
        }
        builder.append(") ORDER BY ").append(safeRootPrimaryKeyColumn).append(" ASC");
        return builder.toString();
    }

    private static String[] extractColumnLabels(ResultSetMetaData metadata) throws SQLException {
        int count = metadata.getColumnCount();
        String[] labels = new String[count];
        for (int index = 1; index <= count; index++) {
            String label = metadata.getColumnLabel(index);
            if (label == null || label.isBlank()) {
                label = metadata.getColumnName(index);
            }
            labels[index - 1] = label;
        }
        return labels;
    }

    private static int resolveColumnIndex(String[] labels, String columnName) {
        if (columnName == null || columnName.isBlank()) {
            return -1;
        }
        for (int i = 0; i < labels.length; i++) {
            if (columnName.equals(labels[i])) {
                return i;
            }
        }
        for (int i = 0; i < labels.length; i++) {
            if (labels[i] != null && labels[i].equalsIgnoreCase(columnName)) {
                return i;
            }
        }
        return -1;
    }

    private static boolean isDeletedRaw(Object raw, WarmEntityHydrator hydrator) {
        if (raw == null || hydrator.deletedColumn() == null || hydrator.deletedColumn().isBlank()) {
            return false;
        }
        return String.valueOf(raw).equalsIgnoreCase(hydrator.deletedMarkerValue());
    }

    private static long parseVersionRaw(Object raw) {
        if (raw == null) {
            return 1L;
        }
        if (raw instanceof Number number) {
            return Math.max(1L, number.longValue());
        }
        try {
            return Math.max(1L, Long.parseLong(String.valueOf(raw)));
        } catch (NumberFormatException ignored) {
            return 1L;
        }
    }

    private Map<String, Object> readRow(ResultSet resultSet, String[] labels) throws SQLException {
        LinkedHashMap<String, Object> row = LinkedHashMap.newLinkedHashMap(labels.length);
        for (int index = 0; index < labels.length; index++) {
            row.put(labels[index], resultSet.getObject(index + 1));
        }
        return row;
    }

    private boolean isDeleted(Map<String, Object> row, WarmEntityHydrator hydrator) {
        if (hydrator.deletedColumn() == null || hydrator.deletedColumn().isBlank()) {
            return false;
        }
        Object raw = columnValue(row, hydrator.deletedColumn());
        if (raw == null) {
            return false;
        }
        return String.valueOf(raw).equalsIgnoreCase(hydrator.deletedMarkerValue());
    }

    private long versionValue(Map<String, Object> row, WarmEntityHydrator hydrator) {
        String versionColumn = hydrator.versionColumn();
        if (versionColumn == null || versionColumn.isBlank()) {
            return 1L;
        }
        Object raw = columnValue(row, versionColumn);
        if (raw == null) {
            return 1L;
        }
        if (raw instanceof Number number) {
            return Math.max(1L, number.longValue());
        }
        try {
            return Math.max(1L, Long.parseLong(String.valueOf(raw)));
        } catch (NumberFormatException ignored) {
            return 1L;
        }
    }

    private Object columnValue(Map<String, Object> row, String columnName) {
        if (row.containsKey(columnName)) {
            return row.get(columnName);
        }
        for (Map.Entry<String, Object> entry : row.entrySet()) {
            if (entry.getKey() != null && entry.getKey().equalsIgnoreCase(columnName)) {
                return entry.getValue();
            }
        }
        return null;
    }

    static WarmEntityHydratorFactory using(EntityRegistry entityRegistry, CacheSession cacheSession) {
        return new RegistryWarmEntityHydratorFactory(entityRegistry, cacheSession);
    }

    interface WarmEntityHydratorFactory {
        Optional<WarmEntityHydrator> resolve(String entityOrTableName);
    }

    interface WarmEntityHydrator {
        String entityName();
        String tableName();
        String idColumn();
        String versionColumn();
        String deletedColumn();
        String deletedMarkerValue();
        void hydrate(Map<String, Object> row, long version);
        default boolean supportsDirectResultSet() {
            return false;
        }
        default int[] resolveResultSetOrdinals(String[] columnLabels) {
            return null;
        }
        default Object readEntityFromResultSet(ResultSet resultSet, int[] ordinals) throws SQLException {
            throw new UnsupportedOperationException("Direct ResultSet decoding not supported");
        }
        default Object entityColumnValue(Object entity, String columnName) {
            return null;
        }
        default void hydrateEntitiesBatch(
                List<Object> entities,
                List<Long> versions,
                boolean projectionOnlyWarm,
                boolean forceImmediateProjectionRefresh,
                boolean reindexQueryIndexes
        ) {
            throw new UnsupportedOperationException("Direct entity hydration not supported");
        }
        default void hydrateBatch(List<Map<String, Object>> rows, List<Long> versions) {
            hydrateBatch(rows, versions, false);
        }
        default void hydrateBatch(List<Map<String, Object>> rows, List<Long> versions, boolean forceImmediateProjectionRefresh) {
            hydrateBatch(rows, versions, forceImmediateProjectionRefresh, false);
        }
        default boolean supportsProjectionOnlyWarm() {
            return false;
        }
        default void hydrateProjectionBatch(List<Map<String, Object>> rows, List<Long> versions) {
            hydrateBatch(rows, versions, true, false);
        }
        default void hydrateBatch(
                List<Map<String, Object>> rows,
                List<Long> versions,
                boolean forceImmediateProjectionRefresh,
                boolean reindexQueryIndexes
        ) {
            for (int index = 0; index < rows.size(); index++) {
                hydrate(rows.get(index), versions.get(index));
            }
        }
    }

    record Request(
            MigrationPlanner.Request plannerRequest,
            boolean warmRootRows,
            boolean dryRun,
            int childFetchSize,
            int rootFetchSize,
            int rootBatchSize,
            String jobId,
            boolean resume,
            int checkpointEveryRows,
            int rateLimitRowsPerSecond
    ) {
        Request(
                MigrationPlanner.Request plannerRequest,
                boolean warmRootRows,
                boolean dryRun,
                int childFetchSize,
                int rootFetchSize,
                int rootBatchSize
        ) {
            this(plannerRequest, warmRootRows, dryRun, childFetchSize, rootFetchSize, rootBatchSize, "", false, 1_000, 0);
        }

        Request normalize() {
            MigrationPlanner.Request normalizedPlannerRequest = plannerRequest == null
                    ? MigrationPlanner.Request.defaults()
                    : plannerRequest.normalize();
            return new Request(
                    normalizedPlannerRequest,
                    warmRootRows,
                    dryRun,
                    Math.max(1, childFetchSize),
                    Math.max(1, rootFetchSize),
                    Math.max(1, rootBatchSize),
                    normalizeJobId(jobId, normalizedPlannerRequest.workloadName()),
                    resume,
                    Math.max(0, checkpointEveryRows),
                    Math.max(0, rateLimitRowsPerSecond)
            );
        }

        private static String normalizeJobId(String value, String fallback) {
            String candidate = value == null || value.isBlank() ? fallback : value.trim();
            if (candidate == null || candidate.isBlank()) {
                return "migration-warm";
            }
            return candidate.replaceAll("[^A-Za-z0-9_.:-]", "_");
        }
    }

    record Result(
            Request request,
            MigrationPlanner.Result plan,
            boolean dryRun,
            String rootEntityName,
            String childEntityName,
            long childRowsRead,
            long childRowsHydrated,
            long rootRowsRead,
            long rootRowsHydrated,
            long skippedDeletedRows,
            long distinctReferencedRootIds,
            long missingReferencedRootIds,
            String childWarmSql,
            String rootWarmSql,
            List<String> notes,
            Instant startedAt,
            Instant completedAt,
            long durationMillis,
            Checkpoint resumedFromCheckpoint
    ) {
    }

    record Checkpoint(
            String jobId,
            String phase,
            long childRowsRead,
            long childRowsHydrated,
            long rootRowsRead,
            long rootRowsHydrated,
            Instant updatedAt
    ) {
    }

    private record WarmCounters(
            long readRows,
            long hydratedRows,
            long skippedDeletedRows
    ) {
        private static WarmCounters empty() {
            return new WarmCounters(0L, 0L, 0L);
        }
    }

    private static final class RegistryWarmEntityHydratorFactory implements WarmEntityHydratorFactory {
        private final EntityRegistry entityRegistry;
        private final CacheSession cacheSession;

        private RegistryWarmEntityHydratorFactory(EntityRegistry entityRegistry, CacheSession cacheSession) {
            this.entityRegistry = Objects.requireNonNull(entityRegistry, "entityRegistry");
            this.cacheSession = Objects.requireNonNull(cacheSession, "cacheSession");
        }

        @Override
        public Optional<WarmEntityHydrator> resolve(String entityOrTableName) {
            if (entityOrTableName == null || entityOrTableName.isBlank()) {
                return Optional.empty();
            }
            String normalized = entityOrTableName.trim();
            return entityRegistry.all().stream()
                    .filter(binding -> matches(binding, normalized))
                    .findFirst()
                    .map(binding -> createHydrator(binding, cacheSession));
        }

        private boolean matches(EntityBinding<?, ?> binding, String value) {
            return binding.metadata().entityName().equalsIgnoreCase(value)
                    || binding.metadata().tableName().equalsIgnoreCase(value);
        }

        @SuppressWarnings("unchecked")
        private <T, ID> WarmEntityHydrator createHydrator(EntityBinding<?, ?> rawBinding, CacheSession cacheSession) {
            EntityBinding<T, ID> binding = (EntityBinding<T, ID>) rawBinding;
            EntityRepository<T, ID> repository = cacheSession.repository(binding);
            if (!(repository instanceof RedisEntityRepository<?, ?> rawRedisRepository)) {
                throw new IllegalStateException("Warm execution requires a RedisEntityRepository for " + binding.metadata().entityName());
            }
            RedisEntityRepository<T, ID> redisRepository = (RedisEntityRepository<T, ID>) rawRedisRepository;
            return new WarmEntityHydrator() {
                @Override
                public String entityName() {
                    return binding.metadata().entityName();
                }

                @Override
                public String tableName() {
                    return binding.metadata().tableName();
                }

                @Override
                public String idColumn() {
                    return binding.metadata().idColumn();
                }

                @Override
                public String versionColumn() {
                    return binding.metadata().versionColumn();
                }

                @Override
                public String deletedColumn() {
                    return binding.metadata().deletedColumn();
                }

                @Override
                public String deletedMarkerValue() {
                    return binding.metadata().deletedMarkerValue();
                }

                @Override
                public void hydrate(Map<String, Object> row, long version) {
                    T entity = binding.codec().fromColumns(row);
                    redisRepository.hydrateWarm(entity, version);
                }

                @Override
                public void hydrateBatch(List<Map<String, Object>> rows, List<Long> versions) {
                    hydrateBatch(rows, versions, false);
                }

                @Override
                public void hydrateBatch(List<Map<String, Object>> rows, List<Long> versions, boolean forceImmediateProjectionRefresh) {
                    hydrateBatch(rows, versions, forceImmediateProjectionRefresh, false);
                }

                @Override
                public void hydrateBatch(
                        List<Map<String, Object>> rows,
                        List<Long> versions,
                        boolean forceImmediateProjectionRefresh,
                        boolean reindexQueryIndexes
                ) {
                    ArrayList<T> entities = new ArrayList<>(rows.size());
                    for (Map<String, Object> row : rows) {
                        entities.add(binding.codec().fromColumns(row));
                    }
                    redisRepository.hydrateWarmBatch(entities, versions, forceImmediateProjectionRefresh, reindexQueryIndexes);
                }

                @Override
                public boolean supportsDirectResultSet() {
                    return binding.codec().directResultSetAccess();
                }

                @Override
                public int[] resolveResultSetOrdinals(String[] columnLabels) {
                    return binding.codec().resolveResultSetOrdinals(columnLabels);
                }

                @Override
                public Object readEntityFromResultSet(ResultSet resultSet, int[] ordinals) throws SQLException {
                    return binding.codec().fromResultSet(resultSet, ordinals);
                }

                @Override
                public Object entityColumnValue(Object entity, String columnName) {
                    return binding.codec().directColumnAccess()
                            ? binding.codec().entityColumnValue((T) entity, columnName)
                            : binding.codec().columnValue(binding.codec().toColumns((T) entity), columnName);
                }

                @Override
                public void hydrateEntitiesBatch(
                        List<Object> rawEntities,
                        List<Long> versions,
                        boolean projectionOnlyWarm,
                        boolean forceImmediateProjectionRefresh,
                        boolean reindexQueryIndexes
                ) {
                    ArrayList<T> entities = new ArrayList<>(rawEntities.size());
                    for (Object raw : rawEntities) {
                        entities.add((T) raw);
                    }
                    if (projectionOnlyWarm) {
                        redisRepository.hydrateProjectionWarmBatch(entities);
                    } else {
                        redisRepository.hydrateWarmBatch(
                                entities, versions, forceImmediateProjectionRefresh, reindexQueryIndexes);
                    }
                }

                @Override
                public boolean supportsProjectionOnlyWarm() {
                    return true;
                }

                @Override
                public void hydrateProjectionBatch(List<Map<String, Object>> rows, List<Long> versions) {
                    ArrayList<T> entities = new ArrayList<>(rows.size());
                    for (Map<String, Object> row : rows) {
                        entities.add(binding.codec().fromColumns(row));
                    }
                    redisRepository.hydrateProjectionWarmBatch(entities);
                }
            };
        }
    }
}
