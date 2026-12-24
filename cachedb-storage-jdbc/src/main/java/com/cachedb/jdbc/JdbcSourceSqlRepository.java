package com.reactor.cachedb.jdbc;

import com.reactor.cachedb.core.model.EntityCodec;
import com.reactor.cachedb.core.repository.SourceSqlQuery;
import com.reactor.cachedb.core.repository.SourceSqlRepository;
import com.reactor.cachedb.core.repository.SourceSqlValidator;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;

public final class JdbcSourceSqlRepository<T> implements SourceSqlRepository<T> {
    private final DataSource dataSource;
    private final EntityCodec<T> codec;
    private final JdbcQueryDialect dialect;
    private final boolean postgresDialect;
    private final boolean oracleDialect;
    private final java.util.concurrent.ConcurrentHashMap<String, CachedSqlMapping> mappingCache =
            new java.util.concurrent.ConcurrentHashMap<>(16);

    private record CachedSqlMapping(
            int columnCount,
            int[] ordinals,
            JdbcEntitySourceLoader.RowSchema rowSchema) {}

    public JdbcSourceSqlRepository(DataSource dataSource, EntityCodec<T> codec) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        this.codec = Objects.requireNonNull(codec, "codec");
        requireOpaqueSourceSupport(codec);
        this.dialect = JdbcQueryDialects.resolve(dataSource);
        String dialectLower = this.dialect.name() == null ? "" : this.dialect.name().toLowerCase(java.util.Locale.ROOT);
        this.postgresDialect = dialectLower.contains("postgres");
        this.oracleDialect = dialectLower.contains("oracle");
    }

    @Override
    public List<T> query(SourceSqlQuery query) {
        requireOpaqueSourceSupport(codec);
        Objects.requireNonNull(query, "query");
        String sql = validateReadOnlySql(query.sql());
        int probeLimit = Math.min(10_001, query.maxRows() + 1);
        try (Connection connection = dataSource.getConnection()) {
            boolean isPg = postgresDialect || JdbcWriteBehindSupport.isRealPostgres(connection);
            boolean pgStream = query.maxRows() > 2_048 && isPg && connection.getAutoCommit();
            if (pgStream) {
                connection.setAutoCommit(false);
            }
            // On PostgreSQL, setReadOnly(true/false) issues 2 extra SET SESSION CHARACTERISTICS RTTs per query;
            // SourceSqlValidator already enforces read-only SQL, so avoid the 2 extra PG round trips.
            boolean readOnlyChanged = false;
            if (!isPg) {
                boolean previousReadOnly = connection.isReadOnly();
                readOnlyChanged = !previousReadOnly;
                if (readOnlyChanged) {
                    connection.setReadOnly(true);
                }
            }
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setQueryTimeout(query.queryTimeoutSeconds());
                boolean capOracleFetch = oracleDialect || JdbcWriteBehindSupport.isRealOracle(connection);
                statement.setFetchSize(pgStream
                        ? Math.min(1_024, query.maxRows())
                        : (capOracleFetch ? Math.min(256, query.maxRows()) : Math.min(query.maxRows(), 1_000)));
                statement.setMaxRows(probeLimit);
                for (int index = 0; index < query.parameters().size(); index++) {
                    dialect.bindParameter(statement, index + 1, query.parameters().get(index));
                }
                try (ResultSet resultSet = statement.executeQuery()) {
                    ArrayList<T> rows = new ArrayList<>(Math.min(query.maxRows(), 128));
                    boolean directRs = codec.directResultSetAccess();
                    int[] ordinals = null;
                    JdbcEntitySourceLoader.RowSchema rowSchema = null;
                    boolean mappingResolved = false;
                    boolean wildcardSql = sql.indexOf('*') >= 0;
                    while (resultSet.next()) {
                        if (rows.size() >= query.maxRows()) {
                            throw new IllegalStateException("Source SQL exceeded maxRows=" + query.maxRows());
                        }
                        if (!mappingResolved) {
                            CachedSqlMapping cached = mappingCache.get(sql);
                            if (cached != null && !wildcardSql) {
                                ordinals = cached.ordinals();
                                rowSchema = cached.rowSchema();
                            } else {
                                ResultSetMetaData meta = resultSet.getMetaData();
                                int colCount = meta.getColumnCount();
                                if (cached != null && cached.columnCount() == colCount) {
                                    ordinals = cached.ordinals();
                                    rowSchema = cached.rowSchema();
                                } else {
                                    String[] labels = extractLabels(meta);
                                    if (directRs) {
                                        ordinals = codec.resolveResultSetOrdinals(labels);
                                    } else {
                                        rowSchema = JdbcEntitySourceLoader.RowSchema.of(labels);
                                    }
                                    if (mappingCache.size() < 128) {
                                        mappingCache.put(sql, new CachedSqlMapping(colCount, ordinals, rowSchema));
                                    }
                                }
                            }
                            mappingResolved = true;
                        }
                        rows.add(directRs
                                ? codec.fromResultSet(resultSet, ordinals)
                                : codec.fromColumns(rowSchema.readRow(resultSet)));
                    }
                    return List.copyOf(rows);
                }
            } finally {
                if (pgStream) {
                    try { connection.rollback(); } catch (SQLException ignored) { }
                }
                if (readOnlyChanged) {
                    try { connection.setReadOnly(false); } catch (SQLException ignored) { }
                }
                if (pgStream) {
                    try { connection.setAutoCommit(true); } catch (SQLException ignored) { }
                }
            }
        } catch (SQLException exception) {
            if (codec.encryptionBound()) throw com.reactor.cachedb.core.crypto.EncryptedCodecSupport.invalidValue();
            throw new IllegalStateException("CacheDB source SQL failed: " + exception.getMessage(), exception);
        }
    }

    private static void requireOpaqueSourceSupport(EntityCodec<?> codec) {
        if (codec.encryptedMapping()) throw new com.reactor.cachedb.core.crypto.CacheEncryptionException(
                com.reactor.cachedb.core.crypto.CacheEncryptionException.Code.UNSUPPORTED_SOURCE_OPERATION);
    }

    static String validateReadOnlySql(String sql) {
        return SourceSqlValidator.requireReadOnly(sql);
    }

    private static String[] extractLabels(ResultSetMetaData metadata) throws SQLException {
        int count = metadata.getColumnCount();
        String[] labels = new String[count];
        for (int index = 1; index <= count; index++) {
            String label = metadata.getColumnLabel(index);
            labels[index - 1] = label == null || label.isBlank() ? metadata.getColumnName(index) : label;
        }
        return labels;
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

    private LinkedHashMap<String, Object> readColumns(ResultSet resultSet, String[] labels) throws SQLException {
        LinkedHashMap<String, Object> columns = LinkedHashMap.newLinkedHashMap(labels.length);
        for (int index = 0; index < labels.length; index++) {
            columns.put(labels[index], resultSet.getObject(index + 1));
        }
        return columns;
    }
}
