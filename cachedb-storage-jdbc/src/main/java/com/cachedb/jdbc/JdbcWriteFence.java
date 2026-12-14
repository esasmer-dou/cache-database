package com.reactor.cachedb.jdbc;

import com.reactor.cachedb.core.model.OperationType;
import com.reactor.cachedb.core.queue.QueuedWriteOperation;
import com.reactor.cachedb.core.registry.EntityRegistry;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import javax.sql.DataSource;

/** Durable SQL high-water marks, including physical deletes. Never expire this table by TTL. */
public final class JdbcWriteFence {
    public static final String TABLE = "cachedb_write_fence";
    private static final int KEY_BATCH_SIZE = 500;
    private static final HexFormat HEX_FORMAT = HexFormat.of();
    private static final MessageDigest SHA_256_PROTOTYPE = sha256();

    private static MessageDigest cloneSha256() {
        try {
            return (MessageDigest) SHA_256_PROTOTYPE.clone();
        } catch (CloneNotSupportedException fallback) {
            return sha256();
        }
    }

    public enum Provider {
        POSTGRES,
        MSSQL,
        ORACLE
    }

    private final DataSource source;
    private final EntityRegistry registry;
    private final Provider provider;
    private final int timeout;
    private final Map<String, String> tableScopes = new ConcurrentHashMap<>();
    private final ReentrantLock contextCacheLock = new ReentrantLock();
    private final java.util.WeakHashMap<Connection, VerifiedConnectionContext> verifiedPhysicalContexts =
            new java.util.WeakHashMap<>();
    private final ReentrantLock initializationLock = new ReentrantLock();
    private volatile boolean initialized;
    private String initializedContext;

    private record VerifiedConnectionContext(String catalog, String context) {}

    public JdbcWriteFence(
            DataSource source, EntityRegistry registry, Provider provider, int timeout) {
        this.source = Objects.requireNonNull(source, "source");
        this.registry = registry;
        this.provider = Objects.requireNonNull(provider, "provider");
        this.timeout = Math.max(1, timeout);
    }

    /** Run before borrowing the business connection; Oracle DDL must never commit business DML. */
    public void initialize() throws SQLException {
        if (initialized) return;
        initializationLock.lock();
        try {
            if (initialized) return;
            try (Connection connection = source.getConnection()) {
                try {
                    validate(connection);
                } catch (SQLException missing) {
                    if (!missingTable(missing)) throw missing;
                    if (!connection.getAutoCommit()) {
                        throw new SQLException(
                                "Provision "
                                        + TABLE
                                        + " using the CacheDB migration before writing; DDL"
                                        + " requires an autocommit connection",
                                "CDB03",
                                missing);
                    }
                    try (Statement statement = connection.createStatement()) {
                        statement.setQueryTimeout(timeout);
                        statement.executeUpdate(createTableSql(provider));
                    } catch (SQLException createFailure) {
                        if (transientFailure(createFailure)) throw createFailure;
                        // A different pod may have created it. Validation, not the DDL error code,
                        // determines whether it is safe to proceed.
                        try {
                            validate(connection);
                        } catch (SQLException invalid) {
                            if (transientFailure(invalid)) throw invalid;
                            SQLException failure =
                                    new SQLException(
                                            "Cannot initialize "
                                                    + TABLE
                                                    + "; apply the CacheDB write-fence migration"
                                                    + " and grant SELECT/INSERT/UPDATE. No write"
                                                    + " was acknowledged.",
                                            "CDB03",
                                            createFailure);
                            failure.addSuppressed(missing);
                            failure.addSuppressed(invalid);
                            throw failure;
                        }
                    }
                    validate(connection);
                }
                initializedContext = context(connection);
                initialized = true;
            }
        } finally {
            initializationLock.unlock();
        }
    }

    private Long patchBaseline(Connection connection, QueuedWriteOperation operation) throws SQLException {
        try (var statement = prepare(connection, "SELECT " + operation.versionColumn() + " FROM "
                + operation.tableName() + " WHERE " + operation.idColumn() + "=?")) {
            statement.setObject(1, JdbcWriteBehindSupport.convertValue(operation.id(),
                    JdbcWriteBehindSupport.columnType(registry, operation, operation.idColumn())));
            try (var rows = statement.executeQuery()) {
                return rows.next() ? Math.max(1, rows.getLong(1)) : null;
            }
        }
    }

    public static String createTableSql(Provider provider) {
        String text =
                switch (provider) {
                    case POSTGRES -> "TEXT";
                    case MSSQL -> "NVARCHAR(MAX)";
                    case ORACLE -> "CLOB";
                };
        String number = provider == Provider.ORACLE ? "NUMBER(19)" : "BIGINT";
        return "CREATE TABLE "
                + TABLE
                + " (fence_key CHAR(64) NOT NULL PRIMARY KEY, identity_value "
                + text
                + " NOT NULL, entity_version "
                + number
                + ", deleted SMALLINT NOT NULL)";
    }

    private void validate(Connection connection) throws SQLException {
        try (PreparedStatement statement =
                prepare(
                        connection,
                        "SELECT fence_key, identity_value, entity_version, deleted FROM "
                                + TABLE
                                + " WHERE 1=0")) {
            try (ResultSet ignored = statement.executeQuery()) {
                /* Validate before any business DML. */
            }
        }
        var metadata = connection.getMetaData();
        String table =
                metadata.storesUpperCaseIdentifiers()
                        ? TABLE.toUpperCase(java.util.Locale.ROOT)
                        : TABLE;
        int columns = 0;
        boolean key = false;
        try (ResultSet keys =
                metadata.getPrimaryKeys(connection.getCatalog(), connection.getSchema(), table)) {
            while (keys.next()) {
                columns++;
                key = "fence_key".equalsIgnoreCase(keys.getString("COLUMN_NAME"));
            }
        }
        if (columns != 1 || !key)
            throw new SQLException("Write-fence table must have PRIMARY KEY (fence_key)", "CDB03");
    }

    /**
     * Claims and locks all identities, coalescing each identity to its winning version/delete.
     * Winners retain first identity appearance order. The caller's DML must use this SAME
     * connection. Seed/lock/update work is bounded and batched, not one network query per entity.
     */
    public List<QueuedWriteOperation> filter(
            Connection connection, List<QueuedWriteOperation> operations) throws SQLException {
        return filter(connection, operations, false);
    }

    /** Coalescing is opt-in: audit/EXACT_SEQUENCE callers must retain intermediate writes. */
    public List<QueuedWriteOperation> filter(Connection connection, List<QueuedWriteOperation> operations,
            boolean coalesce) throws SQLException {
        if (connection.getAutoCommit())
            throw new SQLException("Write fence requires the business transaction", "CDB03");
        if (!initialized || !Objects.equals(initializedContext, resolvedContext(connection)))
            throw new SQLException(
                    "Initialize the write fence for this datasource's fixed catalog/schema before"
                            + " writing",
                    "CDB03");
        if (operations.isEmpty()) return operations;
        boolean hasPatch = operations.stream().anyMatch(operation -> operation.type() == OperationType.PATCH);
        if (hasPatch) coalesce = false;
        TreeMap<String, Entry> entries = new TreeMap<>();
        Map<String, Entry> identities = new java.util.LinkedHashMap<>();
        Map<QueuedWriteOperation, Entry> operationEntries = new java.util.IdentityHashMap<>();
        MessageDigest digest = cloneSha256();
        for (QueuedWriteOperation operation : operations) {
            if (operation.atomicBatch()) throw new SQLException("Flatten the atomic envelope before fencing", "CDB03");
            String identity = identity(connection, operation);
            Entry entry = identities.get(identity);
            if (entry == null) {
                String key = HEX_FORMAT.formatHex(digest.digest(identity.getBytes(StandardCharsets.UTF_8)));
                entry = new Entry(key, identity);
                Entry collision = entries.putIfAbsent(key, entry);
                if (collision != null && !collision.identity.equals(identity)) throw collision();
                identities.put(identity, entry);
            }
            operationEntries.put(operation, entry);
            QueuedWriteOperation prior = entry.candidate;
            if (prior == null || operation.version() > prior.version()
                    || operation.version() == prior.version() && operation.type() == OperationType.DELETE && prior.type() != OperationType.DELETE)
                entry.candidate = operation;
        }
        ArrayList<Entry> sorted = new ArrayList<>(entries.values());
        boolean allDistinctIdentities = identities.size() == operations.size();
        if (!hasPatch) {
            if (provider == Provider.POSTGRES && (coalesce || (allDistinctIdentities && isRealPostgres(connection)))) {
                for (int start = 0; start < sorted.size(); start += KEY_BATCH_SIZE)
                    claimPostgres(connection, sorted.subList(start, Math.min(start + KEY_BATCH_SIZE, sorted.size())));
                return identities.values().stream().filter(entry -> entry.changed).map(entry -> entry.candidate).toList();
            }
            if (provider == Provider.MSSQL && (coalesce || allDistinctIdentities) && isRealSqlServer(connection)) {
                for (int start = 0; start < sorted.size(); start += KEY_BATCH_SIZE)
                    claimMssqlOpenJson(connection, sorted.subList(start, Math.min(start + KEY_BATCH_SIZE, sorted.size())));
                return identities.values().stream().filter(entry -> entry.changed).map(entry -> entry.candidate).toList();
            }
            if (provider == Provider.ORACLE && (coalesce || allDistinctIdentities) && isRealOracle(connection)) {
                for (int start = 0; start < sorted.size(); start += KEY_BATCH_SIZE)
                    claimOracleJsonTable(connection, sorted.subList(start, Math.min(start + KEY_BATCH_SIZE, sorted.size())));
                return identities.values().stream().filter(entry -> entry.changed).map(entry -> entry.candidate).toList();
            }
        }
        for (int start = 0; start < sorted.size(); start += KEY_BATCH_SIZE) {
            List<Entry> chunk = sorted.subList(start, Math.min(start + KEY_BATCH_SIZE, sorted.size()));
            seed(connection, chunk);
            lock(connection, chunk);
        }
        ArrayList<QueuedWriteOperation> accepted = new ArrayList<>(identities.size());
        List<QueuedWriteOperation> candidates = coalesce
                ? identities.values().stream().map(entry -> entry.candidate).toList() : operations;
        for (QueuedWriteOperation operation : candidates) {
            Entry entry = operationEntries.get(operation);
            boolean delete = operation.type() == OperationType.DELETE;
            if (entry.version == null || operation.version() > entry.version
                    || operation.version() == entry.version && delete && !entry.deleted) {
                if (operation.type() == OperationType.PATCH) {
                    if (entry.deleted) throw new SQLException("PATCH cannot recreate a deleted entity", "CDB04");
                    Long predecessor = entry.version == null
                            ? patchBaseline(connection, operation)
                            : entry.version;
                    if (predecessor == null)
                        throw new SQLException("PATCH target does not exist", "CDB04");
                    if (Math.max(operation.dependencyVersion(), operation.version() - 1) > predecessor)
                        throw new java.sql.SQLTransientException("PATCH predecessor has not committed", "CDB02");
                }
                accepted.add(operation);
                entry.version = operation.version();
                entry.deleted = delete;
                entry.changed = true;
            }
        }
        try (PreparedStatement update =
                prepare(
                        connection,
                        "UPDATE " + TABLE + " SET entity_version=?, deleted=? WHERE fence_key="
                                + (provider == Provider.MSSQL ? "CAST(? AS CHAR(64))" : "?"))) {
            int count = 0;
            for (Entry entry : sorted) {
                if (!entry.changed) continue;
                update.setLong(1, entry.version);
                update.setInt(2, entry.deleted ? 1 : 0);
                update.setString(3, entry.key);
                update.addBatch();
                if (++count % KEY_BATCH_SIZE == 0) {
                    verifyUpdates(update.executeBatch(), KEY_BATCH_SIZE);
                    update.clearBatch();
                }
            }
            if (count % KEY_BATCH_SIZE != 0)
                verifyUpdates(update.executeBatch(), count % KEY_BATCH_SIZE);
        }
        return accepted;
    }

    private void seed(Connection connection, List<Entry> entries) throws SQLException {
        if (provider == Provider.ORACLE) {
            if (entries.size() > 1 && isRealOracle(connection)) {
                seedOracleJsonTable(connection, entries);
                return;
            }
            // Catch only a duplicate seed, not a business-table constraint violation.
            String item =
                    "BEGIN INSERT INTO "
                            + TABLE
                            + " (fence_key,identity_value,entity_version,deleted) VALUES"
                            + " (?,?,NULL,0); EXCEPTION WHEN DUP_VAL_ON_INDEX THEN NULL; END;";
            String sql = "BEGIN " + item.repeat(entries.size()) + " END;";
            try (PreparedStatement statement = prepare(connection, sql)) {
                int index = 1;
                for (Entry entry : entries) {
                    statement.setString(index++, entry.key);
                    statement.setString(index++, entry.identity);
                }
                statement.executeUpdate();
            }
            return;
        }
        String values = String.join(",", java.util.Collections.nCopies(entries.size(),
                provider == Provider.MSSQL ? "(CAST(? AS CHAR(64)),?)" : "(?,?)"));
        String sql =
                provider == Provider.POSTGRES
                        ? "INSERT INTO "
                                + TABLE
                                + " (fence_key,identity_value,entity_version,deleted) SELECT"
                                + " v.k,v.i,NULL,0 FROM (VALUES "
                                + values
                                + ") v(k,i) ORDER BY v.k ON CONFLICT (fence_key) DO NOTHING"
                        : "MERGE "
                                + TABLE
                                + " WITH (HOLDLOCK) AS t USING (VALUES "
                                + values
                                + ") AS v(k,i) ON t.fence_key=v.k WHEN NOT MATCHED THEN INSERT"
                                + " (fence_key,identity_value,entity_version,deleted) VALUES"
                                + " (v.k,v.i,NULL,0);";
        try (PreparedStatement statement = prepare(connection, sql)) {
            int index = 1;
            for (Entry entry : entries) {
                statement.setString(index++, entry.key);
                statement.setString(index++, entry.identity);
            }
            statement.executeUpdate();
        }
    }

    private static final String CLAIM_POSTGRES_UNNEST_SQL =
            "INSERT INTO " + TABLE + " (fence_key,identity_value,entity_version,deleted) "
                    + "SELECT CAST(v.k AS CHAR(64)), v.i, v.v, v.d FROM UNNEST(?::text[], ?::text[], ?::bigint[], ?::smallint[]) AS v(k,i,v,d) "
                    + "ON CONFLICT (fence_key) DO UPDATE SET "
                    + "entity_version=CASE WHEN " + TABLE + ".identity_value=EXCLUDED.identity_value "
                    + "THEN EXCLUDED.entity_version ELSE " + TABLE + ".entity_version END, "
                    + "deleted=CASE WHEN " + TABLE + ".identity_value=EXCLUDED.identity_value "
                    + "THEN EXCLUDED.deleted ELSE " + TABLE + ".deleted END "
                    + "WHERE NOT (" + TABLE + ".identity_value=EXCLUDED.identity_value) OR "
                    + TABLE + ".entity_version IS NULL OR EXCLUDED.entity_version>" + TABLE + ".entity_version OR "
                    + "(EXCLUDED.entity_version=" + TABLE + ".entity_version AND EXCLUDED.deleted>" + TABLE + ".deleted) "
                    + "RETURNING fence_key,identity_value";

    private static final String CLAIM_MSSQL_OPENJSON_SQL =
            "MERGE " + TABLE + " WITH (HOLDLOCK) AS t "
                    + "USING (SELECT k, i, v, d FROM OPENJSON(?) WITH ("
                    + "k CHAR(64) '$.k', i NVARCHAR(MAX) '$.i', v BIGINT '$.v', d SMALLINT '$.d')) AS s "
                    + "ON t.fence_key = s.k "
                    + "WHEN NOT MATCHED THEN INSERT (fence_key,identity_value,entity_version,deleted) VALUES (s.k,s.i,s.v,s.d) "
                    + "WHEN MATCHED AND (t.identity_value <> s.i OR t.entity_version IS NULL OR s.v > t.entity_version "
                    + "OR (s.v = t.entity_version AND s.d > t.deleted)) THEN UPDATE SET "
                    + "entity_version = CASE WHEN t.identity_value = s.i THEN s.v ELSE t.entity_version END, "
                    + "deleted = CASE WHEN t.identity_value = s.i THEN s.d ELSE t.deleted END "
                    + "OUTPUT inserted.fence_key, inserted.identity_value;";

    private static final String CLAIM_ORACLE_JSON_TABLE_PLSQL =
            "DECLARE "
                    + "l_cur_i CLOB; "
                    + "l_cur_v NUMBER(19); "
                    + "l_cur_d NUMBER(5); "
                    + "l_buf VARCHAR2(32000) := ''; "
                    + "l_out CLOB; "
                    + "BEGIN "
                    + "DBMS_LOB.CREATETEMPORARY(l_out, TRUE); "
                    + "FOR r IN (SELECT k, i, v, d FROM JSON_TABLE(?, '$[*]' COLUMNS ("
                    + "k VARCHAR2(64) PATH '$.k', i CLOB PATH '$.i', v NUMBER(19) PATH '$.v', d NUMBER(5) PATH '$.d')) ORDER BY k) LOOP "
                    + "BEGIN "
                    + "INSERT INTO " + TABLE + " (fence_key,identity_value,entity_version,deleted) VALUES (r.k,r.i,r.v,r.d); "
                    + "l_buf := l_buf || r.k || CHR(10); "
                    + "EXCEPTION WHEN DUP_VAL_ON_INDEX THEN "
                    + "SELECT identity_value,entity_version,deleted INTO l_cur_i,l_cur_v,l_cur_d "
                    + "FROM " + TABLE + " WHERE fence_key=r.k FOR UPDATE; "
                    + "IF DBMS_LOB.COMPARE(l_cur_i, r.i) <> 0 THEN "
                    + "RAISE_APPLICATION_ERROR(-20999, 'CACHEDB_FENCE_COLLISION'); "
                    + "END IF; "
                    + "IF l_cur_v IS NULL OR r.v > l_cur_v OR (r.v = l_cur_v AND r.d > l_cur_d) THEN "
                    + "UPDATE " + TABLE + " SET entity_version=r.v,deleted=r.d WHERE fence_key=r.k; "
                    + "l_buf := l_buf || r.k || CHR(10); "
                    + "END IF; "
                    + "END; "
                    + "IF LENGTH(l_buf) >= 16000 THEN "
                    + "DBMS_LOB.WRITEAPPEND(l_out, LENGTH(l_buf), l_buf); "
                    + "l_buf := ''; "
                    + "END IF; "
                    + "END LOOP; "
                    + "IF LENGTH(l_buf) > 0 THEN "
                    + "DBMS_LOB.WRITEAPPEND(l_out, LENGTH(l_buf), l_buf); "
                    + "END IF; "
                    + "? := l_out; "
                    + "END;";

    private static final String SEED_ORACLE_JSON_TABLE_SQL =
            "MERGE INTO " + TABLE + " t "
                    + "USING (SELECT k, i FROM JSON_TABLE(?, '$[*]' COLUMNS ("
                    + "k VARCHAR2(64) PATH '$.k', i CLOB PATH '$.i'))) s "
                    + "ON (t.fence_key = s.k) "
                    + "WHEN NOT MATCHED THEN INSERT (fence_key,identity_value,entity_version,deleted) VALUES (s.k,s.i,NULL,0)";

    private void claimPostgres(Connection connection, List<Entry> entries) throws SQLException {
        if (entries.size() > 1 && isRealPostgres(connection)) {
            int n = entries.size();
            String[] keys = new String[n];
            String[] idents = new String[n];
            Long[] versions = new Long[n];
            Short[] deleted = new Short[n];
            Map<String, Entry> byKey = HashMap.newHashMap(n);
            for (int i = 0; i < n; i++) {
                Entry entry = entries.get(i);
                byKey.put(entry.key, entry);
                keys[i] = entry.key;
                idents[i] = entry.identity;
                versions[i] = entry.candidate.version();
                deleted[i] = (short) (entry.candidate.type() == OperationType.DELETE ? 1 : 0);
            }
            java.sql.Array kArr = connection.createArrayOf("text", keys);
            java.sql.Array iArr = connection.createArrayOf("text", idents);
            java.sql.Array vArr = connection.createArrayOf("int8", versions);
            java.sql.Array dArr = connection.createArrayOf("int2", deleted);
            try (PreparedStatement statement = prepare(connection, CLAIM_POSTGRES_UNNEST_SQL)) {
                statement.setArray(1, kArr);
                statement.setArray(2, iArr);
                statement.setArray(3, vArr);
                statement.setArray(4, dArr);
                try (ResultSet result = statement.executeQuery()) {
                    while (result.next()) {
                        Entry entry = byKey.get(result.getString(1));
                        if (entry == null || !entry.identity.equals(result.getString(2))) throw collision();
                        entry.changed = true;
                    }
                }
            } finally {
                freeQuietly(kArr);
                freeQuietly(iArr);
                freeQuietly(vArr);
                freeQuietly(dArr);
            }
            return;
        }
        String rows = String.join(",", java.util.Collections.nCopies(entries.size(), "(?,?,?,?)"));
        String equal = TABLE + ".identity_value=EXCLUDED.identity_value";
        String sql = "INSERT INTO " + TABLE + " (fence_key,identity_value,entity_version,deleted) VALUES " + rows
                + " ON CONFLICT (fence_key) DO UPDATE SET entity_version=CASE WHEN " + equal
                + " THEN EXCLUDED.entity_version ELSE " + TABLE + ".entity_version END, deleted=CASE WHEN "
                + equal + " THEN EXCLUDED.deleted ELSE " + TABLE + ".deleted END WHERE NOT (" + equal + ") OR "
                + TABLE + ".entity_version IS NULL OR EXCLUDED.entity_version>" + TABLE + ".entity_version OR "
                + "(EXCLUDED.entity_version=" + TABLE + ".entity_version AND EXCLUDED.deleted>" + TABLE + ".deleted)"
                + " RETURNING fence_key,identity_value";
        Map<String, Entry> byKey = HashMap.newHashMap(entries.size());
        try (PreparedStatement statement = prepare(connection, sql)) {
            int parameter = 1;
            for (Entry entry : entries) {
                byKey.put(entry.key, entry);
                statement.setString(parameter++, entry.key);
                statement.setString(parameter++, entry.identity);
                statement.setLong(parameter++, entry.candidate.version());
                statement.setInt(parameter++, entry.candidate.type() == OperationType.DELETE ? 1 : 0);
            }
            try (ResultSet result = statement.executeQuery()) {
                while (result.next()) {
                    Entry entry = byKey.get(result.getString(1));
                    if (entry == null || !entry.identity.equals(result.getString(2))) throw collision();
                    entry.changed = true;
                }
            }
        }
    }

    private void claimMssqlOpenJson(Connection connection, List<Entry> entries) throws SQLException {
        StringBuilder json = new StringBuilder(entries.size() * 128 + 2);
        json.append('[');
        Map<String, Entry> byKey = HashMap.newHashMap(entries.size());
        for (int i = 0; i < entries.size(); i++) {
            Entry entry = entries.get(i);
            byKey.put(entry.key, entry);
            if (i > 0) json.append(',');
            json.append("{\"k\":");
            appendJsonString(json, entry.key);
            json.append(",\"i\":");
            appendJsonString(json, entry.identity);
            json.append(",\"v\":").append(entry.candidate.version())
                    .append(",\"d\":").append(entry.candidate.type() == OperationType.DELETE ? 1 : 0).append('}');
        }
        json.append(']');
        try (PreparedStatement statement = prepare(connection, CLAIM_MSSQL_OPENJSON_SQL)) {
            statement.setString(1, json.toString());
            try (ResultSet result = statement.executeQuery()) {
                while (result.next()) {
                    Entry entry = byKey.get(result.getString(1));
                    if (entry == null || !entry.identity.equals(result.getString(2))) throw collision();
                    entry.changed = true;
                }
            }
        }
    }

    private void claimOracleJsonTable(Connection connection, List<Entry> entries) throws SQLException {
        StringBuilder json = new StringBuilder(entries.size() * 128 + 2);
        json.append('[');
        Map<String, Entry> byKey = HashMap.newHashMap(entries.size());
        for (int i = 0; i < entries.size(); i++) {
            Entry entry = entries.get(i);
            byKey.put(entry.key, entry);
            if (i > 0) json.append(',');
            json.append("{\"k\":");
            appendJsonString(json, entry.key);
            json.append(",\"i\":");
            appendJsonString(json, entry.identity);
            json.append(",\"v\":").append(entry.candidate.version())
                    .append(",\"d\":").append(entry.candidate.type() == OperationType.DELETE ? 1 : 0).append('}');
        }
        json.append(']');
        String payload = json.toString();
        java.sql.Clob acceptedClob = null;
        try (java.sql.CallableStatement statement = connection.prepareCall(CLAIM_ORACLE_JSON_TABLE_PLSQL)) {
            statement.setQueryTimeout(timeout);
            if (payload.length() <= 4000) {
                statement.setString(1, payload);
            } else {
                statement.setCharacterStream(1, new java.io.StringReader(payload), payload.length());
            }
            statement.registerOutParameter(2, java.sql.Types.CLOB);
            statement.execute();
            acceptedClob = statement.getClob(2);
            if (acceptedClob != null) {
                long clobLen = acceptedClob.length();
                if (clobLen > 0) {
                    String raw = acceptedClob.getSubString(1L, (int) clobLen);
                    int start = 0;
                    int len = raw.length();
                    while (start < len) {
                        int nl = raw.indexOf('\n', start);
                        int end = nl < 0 ? len : nl;
                        if (end > start) {
                            String key = raw.substring(start, end).trim();
                            if (!key.isEmpty()) {
                                Entry entry = byKey.get(key);
                                if (entry == null) throw collision();
                                entry.changed = true;
                            }
                        }
                        start = nl < 0 ? len : nl + 1;
                    }
                }
            }
        } catch (SQLException failure) {
            if (Math.abs(failure.getErrorCode()) == 20999
                    || (failure.getMessage() != null && failure.getMessage().contains("CACHEDB_FENCE_COLLISION"))) {
                throw collision();
            }
            throw failure;
        } finally {
            if (acceptedClob != null) {
                try { acceptedClob.free(); } catch (SQLException | UnsupportedOperationException ignored) { }
            }
        }
    }

    private void seedOracleJsonTable(Connection connection, List<Entry> entries) throws SQLException {
        StringBuilder json = new StringBuilder(entries.size() * 112 + 2);
        json.append('[');
        for (int i = 0; i < entries.size(); i++) {
            Entry entry = entries.get(i);
            if (i > 0) json.append(',');
            json.append("{\"k\":");
            appendJsonString(json, entry.key);
            json.append(",\"i\":");
            appendJsonString(json, entry.identity);
            json.append('}');
        }
        json.append(']');
        try (PreparedStatement statement = prepare(connection, SEED_ORACLE_JSON_TABLE_SQL)) {
            statement.setString(1, json.toString());
            statement.executeUpdate();
        }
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
                    if (c < 0x20) {
                        out.append(String.format("\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        out.append('"');
    }

    private static void freeQuietly(java.sql.Array array) {
        if (array != null) {
            try { array.free(); } catch (SQLException | UnsupportedOperationException ignored) { }
        }
    }

    private static final String LOCK_ORACLE_JSON_TABLE_SQL =
            "SELECT fence_key,identity_value,entity_version,deleted FROM "
                    + TABLE
                    + " WHERE fence_key IN (SELECT k FROM JSON_TABLE(?, '$[*]' COLUMNS (k VARCHAR2(64) PATH '$')))"
                    + " ORDER BY fence_key FOR UPDATE";

    private void lock(Connection connection, List<Entry> entries) throws SQLException {
        if (provider == Provider.ORACLE && entries.size() > 1 && isRealOracle(connection)) {
            lockOracleJsonTable(connection, entries);
            return;
        }
        String markers = String.join(",", java.util.Collections.nCopies(entries.size(),
                provider == Provider.MSSQL ? "CAST(? AS CHAR(64))" : "?"));
        String sql =
                "SELECT fence_key,identity_value,entity_version,deleted FROM "
                        + TABLE
                        + (provider == Provider.MSSQL ? " WITH (UPDLOCK,HOLDLOCK)" : "")
                        + " WHERE fence_key IN ("
                        + markers
                        + ") ORDER BY fence_key"
                        + (provider == Provider.MSSQL ? "" : " FOR UPDATE");
        Map<String, Entry> byKey = HashMap.newHashMap(entries.size());
        for (Entry entry : entries) byKey.put(entry.key, entry);
        try (PreparedStatement statement = prepare(connection, sql)) {
            try { statement.setFetchSize(Math.max(1, entries.size())); }
            catch (UnsupportedOperationException ignored) { }
            for (int i = 0; i < entries.size(); i++) statement.setString(i + 1, entries.get(i).key);
            int found = 0;
            try (ResultSet result = statement.executeQuery()) {
                while (result.next()) {
                    Entry entry = byKey.get(result.getString(1));
                    if (entry == null || !entry.identity.equals(result.getString(2)))
                        throw collision();
                    long version = result.getLong(3);
                    entry.version = result.wasNull() ? null : version;
                    entry.deleted = result.getInt(4) != 0;
                    found++;
                }
            }
            if (found != entries.size())
                throw new SQLException("Incomplete write-fence lock set", "CDB03");
        }
    }

    private void lockOracleJsonTable(Connection connection, List<Entry> entries) throws SQLException {
        StringBuilder json = new StringBuilder(entries.size() * 68 + 2);
        json.append('[');
        Map<String, Entry> byKey = HashMap.newHashMap(entries.size());
        for (int i = 0; i < entries.size(); i++) {
            Entry entry = entries.get(i);
            byKey.put(entry.key, entry);
            if (i > 0) json.append(',');
            appendJsonString(json, entry.key);
        }
        json.append(']');
        try (PreparedStatement statement = prepare(connection, LOCK_ORACLE_JSON_TABLE_SQL)) {
            try { statement.setFetchSize(Math.max(1, entries.size())); }
            catch (UnsupportedOperationException ignored) { }
            statement.setString(1, json.toString());
            int found = 0;
            try (ResultSet result = statement.executeQuery()) {
                while (result.next()) {
                    Entry entry = byKey.get(result.getString(1));
                    if (entry == null || !entry.identity.equals(result.getString(2)))
                        throw collision();
                    long version = result.getLong(3);
                    entry.version = result.wasNull() ? null : version;
                    entry.deleted = result.getInt(4) != 0;
                    found++;
                }
            }
            if (found != entries.size())
                throw new SQLException("Incomplete write-fence lock set", "CDB03");
        }
    }

    private String identity(Connection connection, QueuedWriteOperation operation)
            throws SQLException {
        String input = operation.tableName();
        String scope = tableScopes.get(input);
        if (scope == null) {
            scope = resolveTable(connection, operation.tableName());
            tableScopes.putIfAbsent(input, scope);
        }
        String type = JdbcWriteBehindSupport.columnType(registry, operation, operation.idColumn());
        Object value;
        if (type == null || "java.lang.String".equals(type)) {
            value = operation.id();
        } else {
            value = JdbcWriteBehindSupport.convertValue(operation.id(), type);
        }
        if (value == null) throw new SQLException("Null write identity", "CDB03");
        return canonicalIdentity(scope, value);
    }

    private String resolveTable(Connection connection, String table) throws SQLException {
        return resolveTable(connection, provider, table, timeout);
    }

    private static String resolveTable(Connection connection, Provider provider, String table, int timeout) throws SQLException {
        String sql =
                switch (provider) {
                    case POSTGRES ->
                            "SELECT n.nspname,c.relname FROM pg_catalog.pg_class c JOIN"
                                    + " pg_catalog.pg_namespace n ON n.oid=c.relnamespace WHERE"
                                    + " c.oid=pg_catalog.to_regclass(?)";
                    case MSSQL ->
                            "SELECT"
                                + " OBJECT_SCHEMA_NAME(OBJECT_ID(?,'U')),OBJECT_NAME(OBJECT_ID(?,'U'))";
                    case ORACLE ->
                            "SELECT owner,table_name FROM all_tables WHERE owner=? AND"
                                    + " table_name=?";
                };
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setQueryTimeout(timeout);
            if (provider == Provider.ORACLE) {
                String[] parts = table.split("\\.", -1);
                if (parts.length > 2)
                    throw new SQLException(
                            "Use owner.table for Oracle write-fence identity", "CDB03");
                statement.setString(
                        1, parts.length == 2 ? oracleIdentifier(parts[0]) : connection.getSchema());
                statement.setString(2, oracleIdentifier(parts[parts.length - 1]));
            } else {
                statement.setString(1, table);
                if (provider == Provider.MSSQL) statement.setString(2, table);
            }
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next() || result.getString(1) == null || result.getString(2) == null)
                    throw new SQLException("Cannot resolve physical write table " + table, "CDB03");
                String schema = result.getString(1);
                return schema.length() + ":" + schema + result.getString(2);
            }
        }
    }

    private static String oracleIdentifier(String value) {
        return value.startsWith("\"") && value.endsWith("\"")
                ? value.substring(1, value.length() - 1).replace("\"\"", "\"")
                : value.toUpperCase(java.util.Locale.ROOT);
    }

    private String resolvedContext(Connection connection) throws SQLException {
        Connection physical = physicalConnection(connection);
        if (physical != null && isRealDriverConnection(physical)) {
            String catalog = Objects.toString(connection.getCatalog(), "");
            VerifiedConnectionContext cached;
            contextCacheLock.lock();
            try {
                cached = verifiedPhysicalContexts.get(physical);
            } finally {
                contextCacheLock.unlock();
            }
            if (cached != null && catalog.equals(cached.catalog())) {
                return cached.context();
            }
            String live = catalog + '\u001f' + Objects.toString(connection.getSchema(), "");
            contextCacheLock.lock();
            try {
                verifiedPhysicalContexts.put(physical, new VerifiedConnectionContext(catalog, live));
            } finally {
                contextCacheLock.unlock();
            }
            return live;
        }
        return context(connection);
    }

    private static Connection physicalConnection(Connection connection) {
        try {
            var md = connection.getMetaData();
            return md == null ? null : md.getConnection();
        } catch (SQLException | RuntimeException ignored) {
            return null;
        }
    }

    private static boolean isRealDriverConnection(Connection physical) {
        String name = physical.getClass().getName();
        return name.startsWith("org.postgresql.")
                || name.startsWith("com.microsoft.sqlserver.")
                || name.startsWith("oracle.jdbc.");
    }

    private static boolean isRealPostgres(Connection connection) {
        Connection physical = physicalConnection(connection);
        return physical != null && physical.getClass().getName().startsWith("org.postgresql.");
    }

    private static boolean isRealSqlServer(Connection connection) {
        Connection physical = physicalConnection(connection);
        return physical != null && physical.getClass().getName().startsWith("com.microsoft.sqlserver.");
    }

    private static boolean isRealOracle(Connection connection) {
        Connection physical = physicalConnection(connection);
        return physical != null && physical.getClass().getName().startsWith("oracle.jdbc.");
    }

    private static String context(Connection connection) throws SQLException {
        return Objects.toString(connection.getCatalog(), "")
                + '\u001f'
                + Objects.toString(connection.getSchema(), "");
    }

    private PreparedStatement prepare(Connection connection, String sql) throws SQLException {
        PreparedStatement statement = connection.prepareStatement(sql);
        statement.setQueryTimeout(timeout);
        return statement;
    }

    private static void verifyUpdates(int[] outcomes, int expected) throws SQLException {
        if (outcomes == null || outcomes.length != expected)
            throw new SQLException(
                    "Write-fence batch returned an incomplete result count", "CDB03");
        for (int outcome : outcomes)
            if (outcome != 1 && outcome != Statement.SUCCESS_NO_INFO)
                throw new SQLException("Write-fence update lost a locked identity", "CDB03");
    }

    private static SQLException collision() {
        return new SQLException(
                "Write-fence identity collision or corrupt metadata; refusing the write", "CDB03");
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static boolean missingTable(SQLException failure) {
        for (SQLException current = failure;
                current != null;
                current = current.getNextException()) {
            if ("42P01".equals(current.getSQLState())
                    || "42S02".equals(current.getSQLState())
                    || "42S04".equals(current.getSQLState())
                    || current.getErrorCode() == 208
                    || current.getErrorCode() == 942) return true;
        }
        return false;
    }

    private static boolean transientFailure(SQLException failure) {
        String state = failure.getSQLState();
        return failure instanceof java.sql.SQLTransientException
                || failure instanceof java.sql.SQLRecoverableException
                || state != null
                        && (state.startsWith("08")
                                || state.startsWith("40")
                                || state.equals("55P03")
                                || state.equals("57014"))
                || failure.getErrorCode() == 1205
                || failure.getErrorCode() == 1222;
    }

    private static final class Entry {
        final String key;
        final String identity;
        Long version;
        boolean deleted;
        boolean changed;
        QueuedWriteOperation candidate;

        Entry(String key, String identity) {
            this.key = key;
            this.identity = identity;
        }
    }
    private static String canonicalIdentity(String scope, Object value) {
        String id = value instanceof BigDecimal decimal ? decimal.stripTrailingZeros().toPlainString() : value.toString();
        return scope.length() + ":" + scope + id.length() + ":" + id;
    }

    /** Read-only initial hydration proof, sharing EXACT normal-flusher physical identity encoding. */
    public static void requireInitialRows(Connection connection, Provider provider, String table,
            Map<?, Long> sourceVersions, int timeoutSeconds) throws SQLException {
        if (connection.getAutoCommit() || sourceVersions.size() > 128 || timeoutSeconds < 1 || timeoutSeconds > 5)
            throw new com.reactor.cachedb.core.protection.ProtectionException(
                    com.reactor.cachedb.core.protection.ProtectionException.Code.INVALID_REQUEST);
        if (sourceVersions.isEmpty()) return;
        String scope = resolveTable(connection, provider, table, timeoutSeconds);
        var wanted = new java.util.LinkedHashMap<String, String>();
        var versions = new java.util.HashMap<String, Long>();
        var digest = cloneSha256();
        for (var row : sourceVersions.entrySet()) {
            String identity = canonicalIdentity(scope, java.util.Objects.requireNonNull(row.getKey()));
            digest.reset();
            String key = HEX_FORMAT.formatHex(digest.digest(identity.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
            if (wanted.putIfAbsent(key, identity) != null) initialMismatch();
            versions.put(key, row.getValue());
        }
        String sql = "SELECT fence_key,entity_version,deleted,identity_value FROM " + TABLE
                + " WHERE fence_key IN (" + String.join(",", java.util.Collections.nCopies(wanted.size(),
                        provider == Provider.MSSQL ? "CAST(? AS CHAR(64))" : "?")) + ")";
        try (var q = connection.prepareStatement(sql)) {
            q.setQueryTimeout(timeoutSeconds); q.setFetchSize(Math.max(1, wanted.size())); q.setMaxRows(129);
            int p = 1; for (String key : wanted.keySet()) q.setString(p++, key);
            try (var rows = q.executeQuery()) {
                int count = 0;
                while (rows.next()) {
                    if (++count > wanted.size()) initialMismatch();
                    String key = rows.getString(1);
                    String expected = wanted.get(key);
                    if (expected == null) initialMismatch();
                    BigDecimal raw = rows.getBigDecimal(2); long version;
                    try { if (raw == null) throw new ArithmeticException(); version = raw.longValueExact(); }
                    catch (ArithmeticException bad) { initialMismatch(); return; }
                    int deleted = rows.getInt(3);
                    if (rows.wasNull() || deleted != 0 && deleted != 1) initialMismatch();
                    String identity;
                    try (var reader = rows.getCharacterStream(4)) {
                        if (reader == null) { initialMismatch(); return; }
                        var text = new StringBuilder(Math.min(2048, expected.length()));
                        char[] buffer = new char[512];
                        for (int n; (n = reader.read(buffer)) >= 0;) {
                            if (n == 0 || text.length() > 2048 - n) initialMismatch();
                            text.append(buffer, 0, n);
                        }
                        identity = text.toString();
                    } catch (java.io.IOException bad) { initialMismatch(); return; }
                    long source = versions.get(key);
                    if (!expected.equals(identity) || version < 0
                            || version > com.reactor.cachedb.core.protection.TenantVersionRange.MAX_VERSION
                            || version > source || deleted == 1 && version >= source) initialMismatch();
                }
            }
        }
    }
    private static void initialMismatch() {
        throw new com.reactor.cachedb.core.protection.ProtectionException(
                com.reactor.cachedb.core.protection.ProtectionException.Code.MIGRATION_REQUIRED);
    }

}
