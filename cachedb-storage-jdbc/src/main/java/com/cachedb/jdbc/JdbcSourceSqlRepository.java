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

    public JdbcSourceSqlRepository(DataSource dataSource, EntityCodec<T> codec) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        this.codec = Objects.requireNonNull(codec, "codec");
        requireOpaqueSourceSupport(codec);
        this.dialect = JdbcQueryDialects.resolve(dataSource);
    }

    @Override
    public List<T> query(SourceSqlQuery query) {
        requireOpaqueSourceSupport(codec);
        Objects.requireNonNull(query, "query");
        String sql = validateReadOnlySql(query.sql());
        int probeLimit = Math.min(10_001, query.maxRows() + 1);
        try (Connection connection = dataSource.getConnection()) {
            connection.setReadOnly(true);
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setQueryTimeout(query.queryTimeoutSeconds());
                statement.setFetchSize(Math.min(query.maxRows(), 1_000));
                statement.setMaxRows(probeLimit);
                for (int index = 0; index < query.parameters().size(); index++) {
                    dialect.bindParameter(statement, index + 1, query.parameters().get(index));
                }
                try (ResultSet resultSet = statement.executeQuery()) {
                    ArrayList<T> rows = new ArrayList<>(Math.min(query.maxRows(), 128));
                    String[] labels = null;
                    while (resultSet.next()) {
                        if (rows.size() >= query.maxRows()) {
                            throw new IllegalStateException("Source SQL exceeded maxRows=" + query.maxRows());
                        }
                        if (labels == null) {
                            labels = extractLabels(resultSet.getMetaData());
                        }
                        rows.add(codec.fromColumns(readColumns(resultSet, labels)));
                    }
                    return List.copyOf(rows);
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

    private LinkedHashMap<String, Object> readColumns(ResultSet resultSet, String[] labels) throws SQLException {
        LinkedHashMap<String, Object> columns = LinkedHashMap.newLinkedHashMap(labels.length);
        for (int index = 0; index < labels.length; index++) {
            columns.put(labels[index], resultSet.getObject(index + 1));
        }
        return columns;
    }
}
