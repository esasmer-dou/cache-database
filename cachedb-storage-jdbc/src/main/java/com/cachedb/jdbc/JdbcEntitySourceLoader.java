package com.reactor.cachedb.jdbc;

import com.reactor.cachedb.core.cache.PageWindow;
import com.reactor.cachedb.core.model.EntityCodec;
import com.reactor.cachedb.core.model.EntityMetadata;
import com.reactor.cachedb.core.page.EntityByIdLoader;
import com.reactor.cachedb.core.page.EntityPageLoader;
import com.reactor.cachedb.core.page.EntityQueryLoader;
import com.reactor.cachedb.core.page.VersionedEntity;
import com.reactor.cachedb.core.page.VersionedEntitySourceLoader;
import com.reactor.cachedb.core.query.QueryFilter;
import com.reactor.cachedb.core.query.QueryGroup;
import com.reactor.cachedb.core.query.QueryNode;
import com.reactor.cachedb.core.query.QuerySort;
import com.reactor.cachedb.core.query.QuerySortDirection;
import com.reactor.cachedb.core.query.QuerySpec;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.StringJoiner;

public final class JdbcEntitySourceLoader<T, ID>
        implements VersionedEntitySourceLoader<T, ID>, com.reactor.cachedb.core.page.EntityOwnershipLoader<ID> {

    private static final String IDENTIFIER_SEGMENT = "[A-Za-z_][A-Za-z0-9_]*";
    private static final String IDENTIFIER = IDENTIFIER_SEGMENT;
    private static final String QUALIFIED_IDENTIFIER = IDENTIFIER_SEGMENT + "(\\." + IDENTIFIER_SEGMENT + ")*";

    private final DataSource dataSource;
    private final EntityMetadata<T, ID> metadata;
    private final EntityCodec<T> codec;
    private final int maxRows;
    private final int queryTimeoutSeconds;
    private final String tableName;
    private final List<String> selectColumns;
    private final String selectListSql;
    private final String idColumnSql;
    private final String versionColumnSql;
    private final String loadByIdSqlPrefix;
    private final String loadVersionByIdSqlPrefix;
    private final String deletedColumnSql;
    private final String tenantColumnSql;
    private final String deletedPredicateSql;
    private final String loadByIdNoTenantSql;
    private final String loadVersionByIdNoTenantSql;
    private final String loadPageNoTenantSql;
    private final String loadPageFirstNoTenantSql;
    private final Set<String> allowedColumns;
    private final JdbcQueryDialect dialect;
    private final boolean postgresDialect;
    private final boolean mssqlDialect;
    private final boolean oracleDialect;
    private volatile CachedLoaderMapping cachedMapping;

    private record CachedLoaderMapping(
            int columnCount,
            int[] ordinals,
            int versionOrdinal,
            RowSchema rowSchema) {}

    private record PgAnyArrayParam(String pgTypeName, Object[] elements) {}

    public JdbcEntitySourceLoader(
            DataSource dataSource,
            EntityMetadata<T, ID> metadata,
            EntityCodec<T> codec,
            int maxRows
    ) {
        this(dataSource, metadata, codec, maxRows, 30);
    }

    public JdbcEntitySourceLoader(
            DataSource dataSource,
            EntityMetadata<T, ID> metadata,
            EntityCodec<T> codec,
            int maxRows,
            int queryTimeoutSeconds
    ) {
        this(dataSource, metadata, codec, maxRows, queryTimeoutSeconds, sourceDialect(dataSource, metadata, codec));
    }

    private static JdbcQueryDialect sourceDialect(DataSource source, EntityMetadata<?, ?> metadata, EntityCodec<?> codec) {
        com.reactor.cachedb.core.crypto.EncryptedStorageChecks.requireBound(metadata, codec);
        try { return JdbcQueryDialects.resolve(source); }
        catch (RuntimeException failure) {
            if (com.reactor.cachedb.core.crypto.EncryptedStorageChecks.protectedEntity(metadata))
                throw com.reactor.cachedb.core.crypto.EncryptedCodecSupport.invalidValue();
            throw failure;
        }
    }

    public JdbcEntitySourceLoader(
            DataSource dataSource,
            EntityMetadata<T, ID> metadata,
            EntityCodec<T> codec,
            int maxRows,
            int queryTimeoutSeconds,
            JdbcQueryDialect dialect
    ) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        this.metadata = Objects.requireNonNull(metadata, "metadata");
        this.codec = Objects.requireNonNull(codec, "codec");
        com.reactor.cachedb.core.crypto.EncryptedStorageChecks.requireBound(metadata, codec);
        this.maxRows = Math.max(1, maxRows);
        if (queryTimeoutSeconds <= 0) {
            throw new IllegalArgumentException("queryTimeoutSeconds must be greater than zero");
        }
        this.queryTimeoutSeconds = queryTimeoutSeconds;
        this.dialect = Objects.requireNonNull(dialect, "dialect");
        this.tableName = requireQualifiedIdentifier(metadata.tableName(), "tableName");
        this.selectColumns = validateColumns(metadata.columns());
        this.selectListSql = String.join(", ", selectColumns);
        this.allowedColumns = new HashSet<>(selectColumns);
        this.idColumnSql = requireIdentifier(metadata.idColumn(), "idColumn");
        this.allowedColumns.add(this.idColumnSql);
        if (metadata.versionColumn() != null && !metadata.versionColumn().isBlank()) {
            this.versionColumnSql = requireIdentifier(metadata.versionColumn(), "versionColumn");
            this.allowedColumns.add(this.versionColumnSql);
        } else {
            this.versionColumnSql = null;
        }
        if (metadata.deletedColumn() != null && !metadata.deletedColumn().isBlank()) {
            this.deletedColumnSql = requireIdentifier(metadata.deletedColumn(), "deletedColumn");
            this.allowedColumns.add(this.deletedColumnSql);
            this.deletedPredicateSql = " AND (" + this.deletedColumnSql + " IS NULL OR " + this.deletedColumnSql + " <> ?)";
        } else {
            this.deletedColumnSql = null;
            this.deletedPredicateSql = "";
        }
        if (metadata.tenantFieldName() != null && !metadata.tenantFieldName().isBlank()
                && this.allowedColumns.contains(metadata.tenantFieldName().trim())) {
            this.tenantColumnSql = metadata.tenantFieldName().trim();
        } else {
            this.tenantColumnSql = null;
        }
        String dialectLower = this.dialect.name() == null ? "" : this.dialect.name().toLowerCase(Locale.ROOT);
        this.postgresDialect = dialectLower.contains("postgres");
        this.mssqlDialect = dialectLower.contains("mssql") || dialectLower.contains("sqlserver") || dialectLower.contains("sql server");
        this.oracleDialect = dialectLower.contains("oracle");
        this.loadByIdSqlPrefix = "SELECT " + this.selectListSql + " FROM " + this.tableName + " WHERE " + this.idColumnSql + " = ?";
        this.loadVersionByIdSqlPrefix = this.versionColumnSql == null
                ? null
                : "SELECT " + this.versionColumnSql + " FROM " + this.tableName + " WHERE " + this.idColumnSql + "=?";
        this.loadByIdNoTenantSql = this.deletedPredicateSql.isEmpty()
                ? this.loadByIdSqlPrefix
                : this.loadByIdSqlPrefix + this.deletedPredicateSql;
        this.loadVersionByIdNoTenantSql = this.loadVersionByIdSqlPrefix == null
                ? null
                : (this.deletedPredicateSql.isEmpty()
                        ? this.loadVersionByIdSqlPrefix
                        : this.loadVersionByIdSqlPrefix + this.deletedPredicateSql);
        String pagePrefix = "SELECT " + this.selectListSql
                + " FROM " + this.tableName
                + " WHERE 1 = 1"
                + this.deletedPredicateSql
                + " ORDER BY " + this.idColumnSql + " ASC";
        this.loadPageNoTenantSql = pagePrefix + this.dialect.offsetFetchClause();
        this.loadPageFirstNoTenantSql = pagePrefix + this.dialect.fetchFirstClause();
    }

    @Override
    public Optional<VersionedEntity<T>> loadVersionedById(ID id) {
        Objects.requireNonNull(id, "id");
        String tenant = com.reactor.cachedb.core.tenant.TenantAccess.active(metadata);
        if (tenant == null) {
            if (deletedColumnSql == null) {
                return executeSingleVersionedDirect(loadByIdNoTenantSql, id, null, null, 1, null);
            }
            return executeSingleVersionedDirect(
                    loadByIdNoTenantSql, id, metadata.deletedMarkerValue(), null, 2, null);
        }
        String col = tenantColumnSql != null ? tenantColumnSql : requireAllowedColumn(metadata.tenantFieldName());
        if (deletedColumnSql == null) {
            return executeSingleVersionedDirect(
                    loadByIdSqlPrefix + " AND " + col + " = ?", id, tenant, null, 2, tenant);
        }
        return executeSingleVersionedDirect(
                loadByIdSqlPrefix + " AND " + col + " = ?" + deletedPredicateSql,
                id, tenant, metadata.deletedMarkerValue(), 3, tenant);
    }

    @Override public Map<ID, String> loadTenantOwners(java.util.Collection<ID> ids) {
        if (!com.reactor.cachedb.core.tenant.CacheTenantContext.isAdministrative())
            throw new com.reactor.cachedb.core.exception.CacheTenantAccessDeniedException(metadata.entityName());
        if (metadata.tenantFieldName() == null || ids == null || ids.isEmpty() || ids.size() > 500)
            throw new IllegalArgumentException("Ownership lookup needs 1..500 identities and a tenant column");
        var requested = new LinkedHashMap<String, ID>();
        ArrayList<Object> idList = new ArrayList<>(ids.size());
        for (ID id : ids) {
            if (requested.put(Objects.requireNonNull(id).toString(), id) != null)
                throw new IllegalArgumentException("Ownership identities must be unique");
            idList.add(id);
        }
        String idCol = requireAllowedColumn(metadata.idColumn());
        String tenantCol = requireAllowedColumn(metadata.tenantFieldName());
        String sql = null;
        PgAnyArrayParam pgAny = null;
        String jsonParam = null;
        if (ids.size() >= 16) {
            if (postgresDialect) {
                pgAny = tryBuildPgAnyArray(idList);
                if (pgAny != null) {
                    sql = "SELECT " + idCol + ", " + tenantCol + " FROM " + tableName + " WHERE " + idCol + " = ANY(?)";
                }
            } else if (mssqlDialect) {
                JsonInParam jsonIn = tryBuildJsonInParam(idList, false);
                if (jsonIn != null) {
                    jsonParam = jsonIn.json();
                    sql = "SELECT " + idCol + ", " + tenantCol + " FROM " + tableName + " WHERE " + idCol
                            + " IN (SELECT CAST([value] AS " + jsonIn.sqlType() + ") FROM OPENJSON(?))";
                }
            } else if (oracleDialect) {
                JsonInParam jsonIn = tryBuildJsonInParam(idList, true);
                if (jsonIn != null && com.reactor.cachedb.core.codec.Utf8Length.of(jsonIn.json()) <= 4_000) {
                    jsonParam = jsonIn.json();
                    sql = "SELECT " + idCol + ", " + tenantCol + " FROM " + tableName + " WHERE " + idCol
                            + " IN (SELECT v FROM JSON_TABLE(?, '$[*]' COLUMNS (v " + jsonIn.sqlType() + " PATH '$')))";
                }
            }
        }
        if (sql == null) {
            sql = "SELECT " + idCol + ", " + tenantCol + " FROM " + tableName + " WHERE " + idCol
                    + " IN (" + String.join(",", java.util.Collections.nCopies(ids.size(), "?")) + ")";
        }
        try (var connection = dataSource.getConnection()) {
            java.sql.Array sqlArray = null;
            try (var statement = connection.prepareStatement(sql)) {
                statement.setQueryTimeout(queryTimeoutSeconds); statement.setMaxRows(ids.size() + 1);
                statement.setFetchSize(Math.min(128, ids.size()));
                if (pgAny != null) {
                    sqlArray = connection.createArrayOf(pgAny.pgTypeName(), pgAny.elements());
                    statement.setArray(1, sqlArray);
                } else if (jsonParam != null) {
                    statement.setString(1, jsonParam);
                } else {
                    int index = 1; for (ID id : ids) dialect.bindParameter(statement, index++, id);
                }
                var result = new LinkedHashMap<ID, String>();
                try (var rows = statement.executeQuery()) {
                    while (rows.next()) {
                        ID id = requested.get(rows.getString(1));
                        String tenant = rows.getString(2);
                        if (id == null || result.containsKey(id) || tenant == null || tenant.isBlank() || tenant.length() > 256)
                            throw new IllegalStateException("Invalid or duplicate source ownership row");
                        result.put(id, tenant);
                    }
                }
                return java.util.Collections.unmodifiableMap(result);
            } finally {
                if (sqlArray != null) {
                    try { sqlArray.free(); } catch (SQLException | UnsupportedOperationException ignored) { }
                }
            }
        } catch (SQLException failure) {
            if (com.reactor.cachedb.core.crypto.EncryptedStorageChecks.protectedEntity(metadata)) throw com.reactor.cachedb.core.crypto.EncryptedCodecSupport.invalidValue();
            throw new IllegalStateException("Tenant ownership source lookup failed", failure);
        }
    }

    @Override
    public java.util.OptionalLong loadVersionById(ID id) {
        Objects.requireNonNull(id, "id");
        var parameters = new ArrayList<Object>(3);
        parameters.add(id);
        String sql;
        String tenant = com.reactor.cachedb.core.tenant.TenantAccess.active(metadata);
        if (tenant == null && loadVersionByIdNoTenantSql != null) {
            if (deletedColumnSql != null) {
                parameters.add(metadata.deletedMarkerValue());
            }
            sql = loadVersionByIdNoTenantSql;
        } else {
            String prefix = loadVersionByIdSqlPrefix != null
                    ? loadVersionByIdSqlPrefix
                    : "SELECT " + requireAllowedColumn(metadata.versionColumn()) + " FROM " + tableName
                            + " WHERE " + idColumnSql + "=?";
            String active = activePredicate(parameters);
            sql = active.isEmpty() ? prefix : prefix + active;
        }
        try (var connection = dataSource.getConnection(); var statement = connection.prepareStatement(sql)) {
            statement.setQueryTimeout(queryTimeoutSeconds);
            statement.setMaxRows(1);
            for (int i = 0; i < parameters.size(); i++) dialect.bindParameter(statement, i + 1, parameters.get(i));
            try (var rows = statement.executeQuery()) {
                if (!rows.next()) return java.util.OptionalLong.empty();
                long version = rows.getLong(1);
                if (version < 0) throw new IllegalStateException("Negative source entity version");
                return java.util.OptionalLong.of(Math.max(1, version));
            }
        } catch (SQLException failure) {
            if (com.reactor.cachedb.core.crypto.EncryptedStorageChecks.protectedEntity(metadata)) throw com.reactor.cachedb.core.crypto.EncryptedCodecSupport.invalidValue();
            throw new IllegalStateException("Source version probe failed for " + metadata.entityName(), failure);
        }
    }

    @Override
    public List<VersionedEntity<T>> loadVersionedPage(PageWindow pageWindow) {
        PageWindow normalized = pageWindow == null ? new PageWindow(0, Math.min(maxRows, 100)) : pageWindow;
        if (com.reactor.cachedb.core.tenant.TenantAccess.active(metadata) != null)
            return loadVersionedQuery(QuerySpec.allOf().offsetBy(normalized.offset()).limitTo(boundedLimit(normalized.pageSize()))
                    .orderBy(QuerySort.asc(metadata.idColumn())));
        int pageSize = boundedLimit(normalized.pageSize());
        int offset = Math.max(0, normalized.offset());
        ArrayList<Object> parameters = new ArrayList<>(3);
        if (deletedColumnSql != null) {
            parameters.add(metadata.deletedMarkerValue());
        }
        if (offset == 0) {
            parameters.add(pageSize);
            return executeVersioned(loadPageFirstNoTenantSql, parameters, pageSize);
        }
        parameters.add(offset);
        parameters.add(pageSize);
        return executeVersioned(loadPageNoTenantSql, parameters, pageSize);
    }

    @Override
    public List<VersionedEntity<T>> loadVersionedQuery(QuerySpec querySpec) {
        com.reactor.cachedb.core.crypto.EncryptedStorageChecks.validateSourceQuery(metadata, querySpec);
        if (querySpec != null) for (var filter : querySpec.filters()) {
            var descriptor = com.reactor.cachedb.core.crypto.EncryptedStorageChecks.descriptor(metadata, filter.column());
            // Validate type/budget via the codec without replacing the logical JDBC parameter.
            if (descriptor != null) codec.indexQueryValue(filter.column(), filter.value());
        }
        QuerySpec normalized = querySpec == null ? QuerySpec.builder().limit(Math.min(maxRows, 100)).build() : querySpec;
        // TenantAccess.scoped already enforces and appends the tenant_id = ? predicate when active.
        normalized = com.reactor.cachedb.core.tenant.TenantAccess.scoped(metadata, normalized);
        int limit = boundedLimit(normalized.limit());
        int offset = Math.max(0, normalized.offset());
        ArrayList<Object> parameters = new ArrayList<>();
        QuerySpec.KeysetSeek keysetSeek = normalized.keysetSeek();
        String sql = "SELECT " + selectList()
                + " FROM " + tableName
                + " WHERE " + renderNode(normalized.rootGroup(), parameters, keysetSeek)
                + deletedOnlyPredicate(parameters)
                + renderOrderBy(normalized.sorts())
                + (offset == 0 ? dialect.fetchFirstClause() : dialect.offsetFetchClause());
        if (offset > 0) {
            parameters.add(offset);
        }
        parameters.add(limit);
        return executeVersioned(sql, parameters, limit, normalized.queryTimeoutSeconds());
    }

    private Optional<VersionedEntity<T>> executeSingleVersionedDirect(
            String sql, Object p1, Object p2, Object p3, int paramCount, String expectedTenant) {
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setQueryTimeout(queryTimeoutSeconds);
            statement.setFetchSize(1);
            statement.setMaxRows(1);
            dialect.bindParameter(statement, 1, p1);
            if (paramCount >= 2) dialect.bindParameter(statement, 2, p2);
            if (paramCount >= 3) dialect.bindParameter(statement, 3, p3);
            try (ResultSet resultSet = statement.executeQuery()) {
                if (!resultSet.next()) {
                    return Optional.empty();
                }
                boolean directRs = codec.directResultSetAccess();
                CachedLoaderMapping mapping = resolveMapping(resultSet, directRs);
                if (directRs) {
                    T entity = codec.fromResultSet(resultSet, mapping.ordinals());
                    verifyExpectedTenant(expectedTenant, entity);
                    return Optional.of(new VersionedEntity<>(entity, versionFromResultSet(resultSet, mapping.versionOrdinal())));
                }
                RowSchema rowSchema = mapping.rowSchema();
                Map<String, Object> columns = rowSchema.readRow(resultSet);
                T entity = codec.fromColumns(columns);
                verifyExpectedTenant(expectedTenant, entity);
                return Optional.of(new VersionedEntity<>(entity, versionFromRow(rowSchema, columns)));
            }
        } catch (SQLException exception) {
            if (com.reactor.cachedb.core.crypto.EncryptedStorageChecks.protectedEntity(metadata))
                throw com.reactor.cachedb.core.crypto.EncryptedCodecSupport.invalidValue();
            throw new IllegalStateException("JDBC source load failed for " + metadata.entityName() + ": "
                    + exception.getMessage(), exception);
        } catch (com.reactor.cachedb.core.crypto.CacheEncryptionException safe) {
            throw new com.reactor.cachedb.core.crypto.CacheEncryptionException(safe.code());
        } catch (com.reactor.cachedb.core.exception.CacheTenantAccessDeniedException safe) {
            throw safe;
        } catch (RuntimeException failure) {
            if (com.reactor.cachedb.core.crypto.EncryptedStorageChecks.protectedEntity(metadata))
                throw com.reactor.cachedb.core.crypto.EncryptedCodecSupport.invalidValue();
            throw failure;
        }
    }

    private CachedLoaderMapping resolveMapping(ResultSet resultSet, boolean directRs) throws SQLException {
        CachedLoaderMapping cached = cachedMapping;
        if (cached != null) {
            return cached;
        }
        ResultSetMetaData md = resultSet.getMetaData();
        int colCount = md.getColumnCount();
        String[] columnLabels = extractColumnLabels(md);
        int[] ordinals = null;
        int versionOrdinal = -1;
        RowSchema rowSchema = null;
        if (directRs) {
            ordinals = codec.resolveResultSetOrdinals(columnLabels);
            versionOrdinal = findVersionOrdinal(columnLabels);
        } else {
            rowSchema = RowSchema.of(columnLabels, metadata.versionColumn());
        }
        CachedLoaderMapping created = new CachedLoaderMapping(colCount, ordinals, versionOrdinal, rowSchema);
        cachedMapping = created;
        return created;
    }

    private void verifyExpectedTenant(String expectedTenant, T entity) {
        if (expectedTenant != null && !expectedTenant.equals(metadata.extractTenantId(entity))) {
            throw new com.reactor.cachedb.core.exception.CacheTenantAccessDeniedException(metadata.entityName());
        }
    }

    private List<VersionedEntity<T>> executeVersioned(String sql, List<Object> parameters, int expectedLimit) {
        return executeVersioned(sql, parameters, expectedLimit, 0);
    }

    private List<VersionedEntity<T>> executeVersioned(
            String sql,
            List<Object> parameters,
            int expectedLimit,
            int queryTimeoutOverrideSeconds
    ) {
        int boundedExpectedLimit = boundedLimit(expectedLimit);
        String expectedTenant = com.reactor.cachedb.core.tenant.TenantAccess.active(metadata);
        try (Connection connection = dataSource.getConnection()) {
            boolean streamPg = boundedExpectedLimit > 2_048
                    && (postgresDialect || JdbcWriteBehindSupport.isRealPostgres(connection))
                    && connection.getAutoCommit();
            if (streamPg) {
                connection.setAutoCommit(false);
            }
            ArrayList<java.sql.Array> createdArrays = null;
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setQueryTimeout(queryTimeoutOverrideSeconds > 0
                        ? queryTimeoutOverrideSeconds
                        : queryTimeoutSeconds);
                boolean capOracleFetch = oracleDialect || JdbcWriteBehindSupport.isRealOracle(connection);
                statement.setFetchSize(streamPg
                        ? Math.min(1_024, boundedExpectedLimit)
                        : (capOracleFetch
                                ? Math.min(256, Math.min(boundedExpectedLimit, maxRows))
                                : Math.min(boundedExpectedLimit, maxRows)));
                statement.setMaxRows(boundedExpectedLimit);
                for (int index = 0; index < parameters.size(); index++) {
                    Object param = parameters.get(index);
                    if (param instanceof PgAnyArrayParam anyArr) {
                        java.sql.Array sqlArray = connection.createArrayOf(anyArr.pgTypeName(), anyArr.elements());
                        if (createdArrays == null) createdArrays = new ArrayList<>(2);
                        createdArrays.add(sqlArray);
                        statement.setArray(index + 1, sqlArray);
                    } else {
                        dialect.bindParameter(statement, index + 1, param);
                    }
                }
                try (ResultSet resultSet = statement.executeQuery()) {
                    ArrayList<VersionedEntity<T>> rows = new ArrayList<>(Math.min(boundedExpectedLimit, 128));
                    boolean directRs = codec.directResultSetAccess();
                    int[] ordinals = null;
                    int versionOrdinal = -1;
                    RowSchema rowSchema = null;
                    boolean mappingResolved = false;
                    while (resultSet.next()) {
                        if (rows.size() >= boundedExpectedLimit) {
                            throw new IllegalStateException("JDBC source loader exceeded maxRows=" + boundedExpectedLimit
                                    + " for " + metadata.entityName());
                        }
                        if (!mappingResolved) {
                            CachedLoaderMapping mapping = resolveMapping(resultSet, directRs);
                            ordinals = mapping.ordinals();
                            versionOrdinal = mapping.versionOrdinal();
                            rowSchema = mapping.rowSchema();
                            mappingResolved = true;
                        }
                        if (directRs) {
                            T entity = codec.fromResultSet(resultSet, ordinals);
                            verifyExpectedTenant(expectedTenant, entity);
                            rows.add(new VersionedEntity<>(entity, versionFromResultSet(resultSet, versionOrdinal)));
                        } else {
                            Map<String, Object> columns = rowSchema.readRow(resultSet);
                            T entity = codec.fromColumns(columns);
                            verifyExpectedTenant(expectedTenant, entity);
                            rows.add(new VersionedEntity<>(entity, versionFromRow(rowSchema, columns)));
                        }
                    }
                    return List.copyOf(rows);
                }
            } finally {
                if (createdArrays != null) {
                    for (int i = 0; i < createdArrays.size(); i++) {
                        try { createdArrays.get(i).free(); } catch (SQLException | UnsupportedOperationException ignored) { }
                    }
                }
                if (streamPg) {
                    try { connection.rollback(); } catch (SQLException ignored) { }
                    try { connection.setAutoCommit(true); } catch (SQLException ignored) { }
                }
            }
        } catch (SQLException exception) {
            if (com.reactor.cachedb.core.crypto.EncryptedStorageChecks.protectedEntity(metadata))
                throw com.reactor.cachedb.core.crypto.EncryptedCodecSupport.invalidValue();
            throw new IllegalStateException("JDBC source load failed for " + metadata.entityName() + ": "
                    + exception.getMessage(), exception);
        } catch (com.reactor.cachedb.core.crypto.CacheEncryptionException safe) {
            throw new com.reactor.cachedb.core.crypto.CacheEncryptionException(safe.code());
        } catch (com.reactor.cachedb.core.exception.CacheTenantAccessDeniedException safe) {
            throw safe;
        } catch (RuntimeException failure) {
            if (com.reactor.cachedb.core.crypto.EncryptedStorageChecks.protectedEntity(metadata))
                throw com.reactor.cachedb.core.crypto.EncryptedCodecSupport.invalidValue();
            throw failure;
        }
    }

    private long versionFromRow(RowSchema rowSchema, Map<String, Object> columns) {
        if (rowSchema != null && rowSchema.versionIndex >= 0 && columns instanceof RowSchema.IndexedRowMap irm) {
            return parseVersionObject(irm.valueAt(rowSchema.versionIndex));
        }
        return versionFrom(columns);
    }

    private long parseVersionObject(Object value) {
        if (value == null) {
            return 1L;
        }
        long version;
        if (value instanceof Number number) {
            version = number.longValue();
        } else {
            try {
                version = Long.parseLong(String.valueOf(value));
            } catch (NumberFormatException ignored) {
                throw invalidVersion(metadata.versionColumn(), value);
            }
        }
        if (version < 0L) {
            throw invalidVersion(metadata.versionColumn(), value);
        }
        return Math.max(1L, version);
    }

    private long versionFrom(Map<String, Object> columns) {
        String versionColumn = metadata.versionColumn();
        if (versionColumn == null || versionColumn.isBlank()) {
            throw new IllegalStateException("JDBC source loader requires a version column for " + metadata.entityName());
        }
        boolean columnPresent = false;
        Object value = null;
        for (Map.Entry<String, Object> entry : columns.entrySet()) {
            if (entry.getKey().equalsIgnoreCase(versionColumn)) {
                columnPresent = true;
                value = entry.getValue();
                break;
            }
        }
        if (!columnPresent) {
            throw new IllegalStateException(
                    "JDBC source row does not contain version column " + versionColumn
                            + " for " + metadata.entityName()
            );
        }
        if (value == null) {
            return 1L;
        }
        long version;
        if (value instanceof Number number) {
            version = number.longValue();
        } else {
            try {
                version = Long.parseLong(String.valueOf(value));
            } catch (NumberFormatException ignored) {
                throw invalidVersion(versionColumn, value);
            }
        }
        if (version < 0L) {
            throw invalidVersion(versionColumn, value);
        }
        // Existing SQL rows commonly have NULL/0 before CacheDB owns versioning.
        return Math.max(1L, version);
    }

    private IllegalStateException invalidVersion(String versionColumn, Object value) {
        if (com.reactor.cachedb.core.crypto.EncryptedStorageChecks.protectedEntity(metadata))
            return new IllegalStateException("Invalid protected source version");
        return new IllegalStateException(
                "JDBC source row has invalid version '" + value + "' in column " + versionColumn
                        + " for " + metadata.entityName()
                        + "; expected NULL, zero, or a positive integer"
        );
    }

    private static String[] extractColumnLabels(ResultSetMetaData metaData) throws SQLException {
        int count = metaData.getColumnCount();
        String[] labels = new String[count];
        for (int index = 1; index <= count; index++) {
            String label = metaData.getColumnLabel(index);
            if (label == null || label.isBlank()) {
                label = metaData.getColumnName(index);
            }
            labels[index - 1] = label;
        }
        return labels;
    }

    private int findVersionOrdinal(String[] columnLabels) {
        String versionColumn = metadata.versionColumn();
        if (versionColumn == null || versionColumn.isBlank()) {
            throw new IllegalStateException("JDBC source loader requires a version column for " + metadata.entityName());
        }
        for (int i = 0; i < columnLabels.length; i++) {
            if (columnLabels[i] != null && columnLabels[i].equalsIgnoreCase(versionColumn)) {
                return i + 1;
            }
        }
        throw new IllegalStateException(
                "JDBC source row does not contain version column " + versionColumn
                        + " for " + metadata.entityName());
    }

    private long versionFromResultSet(ResultSet resultSet, int versionOrdinal) throws SQLException {
        long version;
        try {
            version = resultSet.getLong(versionOrdinal);
            if (resultSet.wasNull()) {
                return 1L;
            }
        } catch (SQLException nonNumericFallback) {
            Object value = resultSet.getObject(versionOrdinal);
            if (value == null) {
                return 1L;
            }
            if (value instanceof Number number) {
                version = number.longValue();
            } else {
                try {
                    version = Long.parseLong(String.valueOf(value));
                } catch (NumberFormatException ignored) {
                    throw invalidVersion(metadata.versionColumn(), value);
                }
            }
        }
        if (version < 0L) {
            throw invalidVersion(metadata.versionColumn(), version);
        }
        return Math.max(1L, version);
    }

    private static boolean isRealPostgres(Connection connection) {
        try {
            var md = connection.getMetaData();
            String product = md == null ? null : md.getDatabaseProductName();
            return product != null && product.toLowerCase(java.util.Locale.ROOT).contains("postgresql");
        } catch (SQLException ignored) {
            return false;
        }
    }

    /** O(1) case-insensitive row view sharing one column index per ResultSet (avoids Oracle O(R*C^2)). */
    static final class RowSchema {
        private final String[] labels;
        private final Map<String, Integer> exactIndex;
        private final Map<String, Integer> lowerIndex;
        final int versionIndex;

        private RowSchema(String[] labels, Map<String, Integer> exactIndex, Map<String, Integer> lowerIndex, int versionIndex) {
            this.labels = labels;
            this.exactIndex = exactIndex;
            this.lowerIndex = lowerIndex;
            this.versionIndex = versionIndex;
        }

        static RowSchema of(String[] labels) {
            return of(labels, null);
        }

        static RowSchema of(String[] labels, String versionColumn) {
            var exact = java.util.HashMap.<String, Integer>newHashMap(labels.length);
            var lower = java.util.HashMap.<String, Integer>newHashMap(labels.length);
            int verIdx = -1;
            for (int i = 0; i < labels.length; i++) {
                String label = labels[i];
                if (label != null) {
                    exact.put(label, i);
                    lower.putIfAbsent(label.toLowerCase(java.util.Locale.ROOT), i);
                    if (verIdx < 0 && versionColumn != null && label.equalsIgnoreCase(versionColumn)) {
                        verIdx = i;
                    }
                }
            }
            return new RowSchema(labels, exact, lower, verIdx);
        }

        Map<String, Object> readRow(ResultSet rs) throws SQLException {
            Object[] values = new Object[labels.length];
            for (int i = 0; i < labels.length; i++) {
                values[i] = rs.getObject(i + 1);
            }
            return new IndexedRowMap(this, values);
        }

        private static final class IndexedRowMap extends java.util.AbstractMap<String, Object> {
            private final RowSchema schema;
            private final Object[] values;

            private IndexedRowMap(RowSchema schema, Object[] values) {
                this.schema = schema;
                this.values = values;
            }

            Object valueAt(int idx) {
                return values[idx];
            }

            @Override
            public int size() {
                return values.length;
            }

            @Override
            public boolean containsKey(Object key) {
                if (!(key instanceof String name)) return false;
                return schema.exactIndex.containsKey(name)
                        || schema.lowerIndex.containsKey(name.toLowerCase(java.util.Locale.ROOT));
            }

            @Override
            public Object get(Object key) {
                if (!(key instanceof String name)) return null;
                Integer idx = schema.exactIndex.get(name);
                if (idx == null) {
                    idx = schema.lowerIndex.get(name.toLowerCase(java.util.Locale.ROOT));
                }
                return idx == null ? null : values[idx];
            }

            @Override
            public java.util.Set<Entry<String, Object>> entrySet() {
                return new java.util.AbstractSet<>() {
                    @Override
                    public int size() {
                        return values.length;
                    }

                    @Override
                    public java.util.Iterator<Entry<String, Object>> iterator() {
                        return new java.util.Iterator<>() {
                            private int cursor;

                            @Override
                            public boolean hasNext() {
                                return cursor < values.length;
                            }

                            @Override
                            public Entry<String, Object> next() {
                                int i = cursor++;
                                return new SimpleImmutableEntry<>(schema.labels[i], values[i]);
                            }
                        };
                    }
                };
            }
        }
    }

    private LinkedHashMap<String, Object> rowColumns(ResultSet resultSet, String[] labels) throws SQLException {
        LinkedHashMap<String, Object> row = LinkedHashMap.newLinkedHashMap(labels.length);
        for (int index = 0; index < labels.length; index++) {
            row.put(labels[index], resultSet.getObject(index + 1));
        }
        return row;
    }

    private String renderNode(QueryNode node, List<Object> parameters) {
        return renderNode(node, parameters, null);
    }

    private String renderNode(QueryNode node, List<Object> parameters, QuerySpec.KeysetSeek keysetSeek) {
        if (node instanceof QueryFilter filter) {
            return renderFilter(filter, parameters);
        }
        QueryGroup group = (QueryGroup) node;
        if (keysetSeek != null && group.equals(keysetSeek.syntheticGroup())) {
            String optimized = tryRenderKeysetSeek(keysetSeek, parameters);
            if (optimized != null) {
                return optimized;
            }
        }
        if (group.nodes().isEmpty()) {
            return "1 = 1";
        }
        StringJoiner joiner = new StringJoiner(
                group.operator().name().equals("OR") ? " OR " : " AND ",
                "(",
                ")"
        );
        for (QueryNode child : group.nodes()) {
            joiner.add(renderNode(child, parameters, keysetSeek));
        }
        return joiner.toString();
    }

    private String tryRenderKeysetSeek(QuerySpec.KeysetSeek seek, List<Object> parameters) {
        List<QuerySort> sorts = seek.sorts();
        List<Object> values = seek.cursorValues();
        int count = sorts.size();
        if (count == 0) return null;
        String[] cols = new String[count];
        boolean allAsc = true;
        boolean allDesc = true;
        for (int i = 0; i < count; i++) {
            if (values.get(i) == null) return null;
            cols[i] = requireAllowedColumn(sorts.get(i).column());
            if (sorts.get(i).direction() == QuerySortDirection.DESC) allAsc = false;
            else allDesc = false;
        }
        if (count == 1) {
            parameters.add(values.get(0));
            return "(" + cols[0] + (allDesc ? " < ?)" : " > ?)");
        }
        if (postgresDialect && (allAsc || allDesc)) {
            StringJoiner colTuple = new StringJoiner(", ", "(", ")");
            StringJoiner paramTuple = new StringJoiner(", ", "(", ")");
            for (int i = 0; i < count; i++) {
                colTuple.add(cols[i]);
                paramTuple.add("?");
                parameters.add(values.get(i));
            }
            return "(" + colTuple + (allDesc ? " < " : " > ") + paramTuple + ")";
        }
        // Leading-column range envelope + OR expansion enables B-Tree index seek on MSSQL/Oracle/mixed sorts.
        boolean firstDesc = sorts.get(0).direction() == QuerySortDirection.DESC;
        parameters.add(values.get(0));
        StringBuilder sb = new StringBuilder(64 * count);
        sb.append('(').append(cols[0]).append(firstDesc ? " <= ?" : " >= ?").append(" AND (");
        for (int branch = 0; branch < count; branch++) {
            if (branch > 0) sb.append(" OR ");
            sb.append('(');
            for (int eq = 0; eq < branch; eq++) {
                sb.append(cols[eq]).append(" = ? AND ");
                parameters.add(values.get(eq));
            }
            boolean branchDesc = sorts.get(branch).direction() == QuerySortDirection.DESC;
            sb.append(cols[branch]).append(branchDesc ? " < ?" : " > ?").append(')');
            parameters.add(values.get(branch));
        }
        sb.append("))");
        return sb.toString();
    }

    private String renderFilter(QueryFilter filter, List<Object> parameters) {
        String column = requireAllowedColumn(filter.column());
        return switch (filter.operator()) {
            case EQ -> bind(parameters, filter.value(), column + " = ?");
            case NE -> bind(parameters, filter.value(), column + " <> ?");
            case GT -> bind(parameters, filter.value(), column + " > ?");
            case GTE -> bind(parameters, filter.value(), column + " >= ?");
            case LT -> bind(parameters, filter.value(), column + " < ?");
            case LTE -> bind(parameters, filter.value(), column + " <= ?");
            case CONTAINS -> bind(parameters, "%" + String.valueOf(filter.value()) + "%", column + " LIKE ?");
            case STARTS_WITH -> bind(parameters, String.valueOf(filter.value()) + "%", column + " LIKE ?");
            case IN -> renderInFilter(column, filter.values(), parameters);
        };
    }

    private String renderInFilter(String column, List<Object> values, List<Object> parameters) {
        if (values == null || values.isEmpty()) {
            return "1 = 0";
        }
        if (values.size() > maxRows) {
            throw new IllegalArgumentException("IN filter for " + metadata.entityName()
                    + " has " + values.size() + " values but maxRows=" + maxRows);
        }
        if (values.size() >= 16) {
            if (postgresDialect) {
                PgAnyArrayParam pgAny = tryBuildPgAnyArray(values);
                if (pgAny != null) {
                    parameters.add(pgAny);
                    return column + " = ANY(?)";
                }
            } else if (mssqlDialect) {
                JsonInParam jsonIn = tryBuildJsonInParam(values, false);
                if (jsonIn != null) {
                    parameters.add(jsonIn.json());
                    return column + " IN (SELECT CAST([value] AS " + jsonIn.sqlType() + ") FROM OPENJSON(?))";
                }
            } else if (oracleDialect) {
                JsonInParam jsonIn = tryBuildJsonInParam(values, true);
                if (jsonIn != null && com.reactor.cachedb.core.codec.Utf8Length.of(jsonIn.json()) <= 4_000) {
                    parameters.add(jsonIn.json());
                    return column + " IN (SELECT v FROM JSON_TABLE(?, '$[*]' COLUMNS (v " + jsonIn.sqlType() + " PATH '$')))";
                }
            }
        }
        int chunkSize = Math.max(1, dialect.maxInListExpressions());
        StringJoiner chunks = new StringJoiner(" OR ", "(", ")");
        for (int start = 0; start < values.size(); start += chunkSize) {
            int end = Math.min(values.size(), start + chunkSize);
            int actualCount = end - start;
            // Pad IN placeholder count to next power-of-2 bucket (capped at chunkSize) to keep SQL Plan Cache bounded.
            int paddedCount = actualCount <= 1 ? 1 : Math.min(chunkSize, Integer.highestOneBit(actualCount - 1) << 1);
            StringJoiner placeholders = new StringJoiner(", ", "(", ")");
            Object lastValue = null;
            for (int index = start; index < end; index++) {
                lastValue = values.get(index);
                parameters.add(lastValue);
                placeholders.add("?");
            }
            for (int pad = actualCount; pad < paddedCount; pad++) {
                parameters.add(lastValue);
                placeholders.add("?");
            }
            chunks.add(column + " IN " + placeholders);
        }
        return chunks.toString();
    }

    private String bind(List<Object> parameters, Object value, String sql) {
        parameters.add(value);
        return sql;
    }

    String renderOrderBy(List<QuerySort> sorts) {
        String idColumn = requireAllowedColumn(metadata.idColumn());
        if (sorts == null || sorts.isEmpty()) {
            return " ORDER BY " + idColumn + " ASC";
        }
        StringJoiner joiner = new StringJoiner(", ", " ORDER BY ", "");
        HashSet<String> explicitSortColumns = new HashSet<>(sorts.size());
        for (QuerySort sort : sorts) {
            String column = requireAllowedColumn(sort.column());
            String direction = sort.direction() == QuerySortDirection.DESC ? "DESC" : "ASC";
            joiner.add(column + " " + direction);
            explicitSortColumns.add(column.toLowerCase(Locale.ROOT));
        }
        if (!explicitSortColumns.contains(idColumn.toLowerCase(Locale.ROOT))) {
            joiner.add(idColumn + " ASC");
        }
        return joiner.toString();
    }

    private record JsonInParam(String sqlType, String json) {}

    private static JsonInParam tryBuildJsonInParam(List<Object> values, boolean oracle) {
        Object first = values.get(0);
        if (first == null) return null;
        String sqlType;
        boolean numeric;
        Class<?> expectedClass;
        if (first instanceof Long) {
            sqlType = oracle ? "NUMBER(19)" : "BIGINT";
            numeric = true;
            expectedClass = Long.class;
        } else if (first instanceof Integer) {
            sqlType = oracle ? "NUMBER(10)" : "INT";
            numeric = true;
            expectedClass = Integer.class;
        } else if (first instanceof String) {
            sqlType = oracle ? "VARCHAR2(4000)" : "NVARCHAR(450)";
            numeric = false;
            expectedClass = String.class;
        } else {
            return null;
        }
        StringBuilder sb = new StringBuilder(values.size() * 16 + 2);
        sb.append('[');
        for (int i = 0; i < values.size(); i++) {
            Object v = values.get(i);
            if (v == null || v.getClass() != expectedClass) {
                return null;
            }
            if (i > 0) sb.append(',');
            if (numeric) {
                sb.append(v);
            } else {
                String s = (String) v;
                if (!oracle && s.length() > 450) return null;
                if (oracle && (s.isEmpty() || com.reactor.cachedb.core.codec.Utf8Length.of(s) > 4_000)) return null;
                appendJsonLiteral(sb, s);
            }
        }
        sb.append(']');
        return new JsonInParam(sqlType, sb.toString());
    }

    private static void appendJsonLiteral(StringBuilder out, String value) {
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

    private static PgAnyArrayParam tryBuildPgAnyArray(List<Object> values) {
        Object first = values.get(0);
        if (first == null) return null;
        int n = values.size();
        if (first instanceof Long) {
            Long[] elements = new Long[n];
            for (int i = 0; i < n; i++) {
                Object v = values.get(i);
                if (!(v instanceof Long l)) return null;
                elements[i] = l;
            }
            return new PgAnyArrayParam("int8", elements);
        }
        if (first instanceof Integer) {
            Integer[] elements = new Integer[n];
            for (int i = 0; i < n; i++) {
                Object v = values.get(i);
                if (!(v instanceof Integer iv)) return null;
                elements[i] = iv;
            }
            return new PgAnyArrayParam("int4", elements);
        }
        if (first instanceof String) {
            String[] elements = new String[n];
            for (int i = 0; i < n; i++) {
                Object v = values.get(i);
                if (!(v instanceof String s)) return null;
                elements[i] = s;
            }
            return new PgAnyArrayParam("text", elements);
        }
        if (first instanceof java.util.UUID) {
            java.util.UUID[] elements = new java.util.UUID[n];
            for (int i = 0; i < n; i++) {
                Object v = values.get(i);
                if (!(v instanceof java.util.UUID u)) return null;
                elements[i] = u;
            }
            return new PgAnyArrayParam("uuid", elements);
        }
        return null;
    }

    private String deletedOnlyPredicate(List<Object> parameters) {
        if (deletedColumnSql == null) {
            return "";
        }
        parameters.add(metadata.deletedMarkerValue());
        return deletedPredicateSql;
    }

    private String activePredicate(List<Object> parameters) {
        String tenant = com.reactor.cachedb.core.tenant.TenantAccess.active(metadata);
        String tenantPredicate = "";
        if (tenant != null) {
            parameters.add(tenant);
            String col = tenantColumnSql != null ? tenantColumnSql : requireAllowedColumn(metadata.tenantFieldName());
            tenantPredicate = " AND " + col + " = ?";
        }
        if (deletedColumnSql == null) {
            return tenantPredicate;
        }
        parameters.add(metadata.deletedMarkerValue());
        return tenantPredicate.isEmpty() ? deletedPredicateSql : tenantPredicate + deletedPredicateSql;
    }

    private int boundedLimit(int requestedLimit) {
        int normalized = requestedLimit <= 0 ? maxRows : requestedLimit;
        if (normalized > maxRows) {
            throw new IllegalArgumentException("JDBC source load for " + metadata.entityName()
                    + " requested " + normalized + " rows but maxRows=" + maxRows);
        }
        return Math.max(1, normalized);
    }

    private String selectList() {
        return selectListSql;
    }

    private List<String> validateColumns(List<String> columns) {
        if (columns == null || columns.isEmpty()) {
            throw new IllegalArgumentException("Entity " + metadata.entityName() + " must expose at least one JDBC source column");
        }
        ArrayList<String> validated = new ArrayList<>(columns.size() + 1);
        for (String column : columns) {
            validated.add(requireIdentifier(column, "column"));
        }
        String versionColumn = requireIdentifier(metadata.versionColumn(), "versionColumn");
        if (validated.stream().noneMatch(column -> column.equalsIgnoreCase(versionColumn))) {
            validated.add(versionColumn);
        }
        return List.copyOf(validated);
    }

    private String requireAllowedColumn(String column) {
        String normalized = requireIdentifier(column, "queryColumn");
        if (!allowedColumns.contains(normalized)) {
            throw new IllegalArgumentException("Column " + normalized + " is not part of "
                    + metadata.entityName() + " metadata");
        }
        return normalized;
    }

    private static String requireIdentifier(String value, String label) {
        String normalized = value == null ? "" : value.trim();
        if (isSimpleIdentifier(normalized, 0, normalized.length())) {
            return normalized;
        }
        throw new IllegalArgumentException(label + " must be a safe SQL identifier: " + value);
    }

    private static String requireQualifiedIdentifier(String value, String label) {
        String normalized = value == null ? "" : value.trim();
        if (isQualifiedIdentifier(normalized)) {
            return normalized;
        }
        throw new IllegalArgumentException(label + " must be a safe SQL identifier: " + value);
    }

    private static boolean isSimpleIdentifier(String value, int start, int end) {
        if (start >= end) return false;
        char first = value.charAt(start);
        if (!((first >= 'A' && first <= 'Z') || (first >= 'a' && first <= 'z') || first == '_')) return false;
        for (int i = start + 1; i < end; i++) {
            char c = value.charAt(i);
            if (!((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_')) return false;
        }
        return true;
    }

    private static boolean isQualifiedIdentifier(String value) {
        int len = value.length();
        if (len == 0) return false;
        int start = 0;
        while (start < len) {
            int dot = value.indexOf('.', start);
            int end = dot < 0 ? len : dot;
            if (!isSimpleIdentifier(value, start, end)) return false;
            if (dot < 0) return true;
            if (dot == len - 1) return false;
            start = dot + 1;
        }
        return false;
    }
}
