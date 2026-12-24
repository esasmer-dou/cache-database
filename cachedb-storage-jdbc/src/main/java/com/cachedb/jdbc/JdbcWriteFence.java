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
    private static final ThreadLocal<MessageDigest> SHA_256_LOCAL = ThreadLocal.withInitial(JdbcWriteFence::sha256);

    private static MessageDigest borrowSha256() {
        MessageDigest digest = SHA_256_LOCAL.get();
        digest.reset();
        return digest;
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
    private static final int VERIFIED_RING_SIZE = 64;
    private static final int VERIFIED_RING_MASK = VERIFIED_RING_SIZE - 1;
    private final Map<String, String> tableScopePrefixes = new ConcurrentHashMap<>();
    private final java.util.concurrent.atomic.AtomicReferenceArray<VerifiedConnectionContext> verifiedContextRing =
            new java.util.concurrent.atomic.AtomicReferenceArray<>(VERIFIED_RING_SIZE);
    private final ReentrantLock initializationLock = new ReentrantLock();
    private volatile boolean initialized;
    private String initializedContext;

    private record VerifiedConnectionContext(
            java.lang.ref.WeakReference<Connection> physicalRef,
            String catalog,
            String context) {}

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

    /**
     * Batches cold-fence PATCH baseline version lookups into 1 {@code SELECT id, ver FROM t WHERE id IN (...)}
     * query per table/chunk instead of 1 sequential query per PATCH row (128 -> 1 SQL RTT).
     */
    private Map<Entry, Long> preloadPatchBaselines(
            Connection connection,
            List<QueuedWriteOperation> candidates,
            Map<QueuedWriteOperation, Entry> operationEntries) throws SQLException {
        record PatchTableKey(String table, String idCol, String verCol, String idType) {}
        record ColdPatchTarget(Entry entry, Object convertedId, String canonicalId) {}
        java.util.LinkedHashMap<PatchTableKey, ArrayList<ColdPatchTarget>> groups = null;
        java.util.IdentityHashMap<Entry, Boolean> seenEntries = null;
        int totalCold = 0;
        for (int i = 0; i < candidates.size(); i++) {
            QueuedWriteOperation op = candidates.get(i);
            if (op.type() != OperationType.PATCH) continue;
            Entry entry = operationEntries.get(op);
            if (entry.version != null || entry.deleted) continue;
            if (seenEntries == null) seenEntries = new java.util.IdentityHashMap<>();
            if (seenEntries.put(entry, Boolean.TRUE) != null) continue;
            String idType = JdbcWriteBehindSupport.columnType(registry, op, op.idColumn());
            Object converted = JdbcWriteBehindSupport.convertValue(op.id(), idType);
            String canonical = canonicalPatchId(converted);
            PatchTableKey key = new PatchTableKey(op.tableName(), op.idColumn(), op.versionColumn(), idType);
            if (groups == null) groups = new java.util.LinkedHashMap<>();
            groups.computeIfAbsent(key, ignored -> new ArrayList<>())
                    .add(new ColdPatchTarget(entry, converted, canonical));
            totalCold++;
        }
        if (totalCold <= 1 || groups == null) {
            return null;
        }
        java.util.IdentityHashMap<Entry, Long> baselines = new java.util.IdentityHashMap<>(totalCold);
        for (Map.Entry<PatchTableKey, ArrayList<ColdPatchTarget>> group : groups.entrySet()) {
            PatchTableKey key = group.getKey();
            ArrayList<ColdPatchTarget> targets = group.getValue();
            for (int start = 0; start < targets.size(); start += KEY_BATCH_SIZE) {
                int end = Math.min(targets.size(), start + KEY_BATCH_SIZE);
                List<ColdPatchTarget> chunk = targets.subList(start, end);
                String markers = String.join(",", java.util.Collections.nCopies(chunk.size(), "?"));
                String sql = "SELECT " + key.idCol() + "," + key.verCol()
                        + " FROM " + key.table()
                        + " WHERE " + key.idCol() + " IN (" + markers + ")";
                Map<String, Entry> byCanonical = HashMap.newHashMap(chunk.size());
                try (PreparedStatement stmt = prepare(connection, sql)) {
                    for (int i = 0; i < chunk.size(); i++) {
                        ColdPatchTarget target = chunk.get(i);
                        byCanonical.put(target.canonicalId(), target.entry());
                        stmt.setObject(i + 1, target.convertedId());
                    }
                    try (ResultSet rows = stmt.executeQuery()) {
                        while (rows.next()) {
                            Object rawId = rows.getObject(1);
                            long ver = Math.max(1L, rows.getLong(2));
                            Entry matched = byCanonical.get(canonicalPatchId(rawId));
                            if (matched != null) {
                                baselines.put(matched, ver);
                            }
                        }
                    }
                }
            }
        }
        return baselines;
    }

    private static String canonicalPatchId(Object value) {
        if (value == null) return "";
        if (value instanceof BigDecimal bd) return bd.stripTrailingZeros().toPlainString();
        return value.toString();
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
        int opCount = operations.size();
        boolean hasPatch = false;
        for (int i = 0; i < opCount; i++) {
            if (operations.get(i).type() == OperationType.PATCH) {
                hasPatch = true;
                break;
            }
        }
        if (hasPatch) coalesce = false;
        Map<String, Entry> identities = java.util.LinkedHashMap.newLinkedHashMap(opCount);
        Map<String, Entry> byKey = HashMap.newHashMap(opCount);
        MessageDigest digest = borrowSha256();
        Entry[] opEntries = new Entry[opCount];
        for (int i = 0; i < opCount; i++) {
            QueuedWriteOperation operation = operations.get(i);
            if (operation.atomicBatch()) throw new SQLException("Flatten the atomic envelope before fencing", "CDB03");
            String identity = identity(connection, operation);
            Entry entry = identities.get(identity);
            if (entry == null) {
                String key = HEX_FORMAT.formatHex(digest.digest(identity.getBytes(StandardCharsets.UTF_8)));
                entry = new Entry(key, identity);
                Entry collision = byKey.putIfAbsent(key, entry);
                if (collision != null && !collision.identity.equals(identity)) throw collision();
                identities.put(identity, entry);
            }
            opEntries[i] = entry;
            QueuedWriteOperation prior = entry.candidate;
            if (prior == null || operation.version() > prior.version()
                    || operation.version() == prior.version() && operation.type() == OperationType.DELETE && prior.type() != OperationType.DELETE)
                entry.candidate = operation;
        }
        int uniqueCount = identities.size();
        Entry[] sortedArr = new Entry[uniqueCount];
        int idx = 0;
        for (Entry e : identities.values()) {
            sortedArr[idx++] = e;
        }
        java.util.Arrays.sort(sortedArr, (a, b) -> a.key.compareTo(b.key));
        List<Entry> sorted = java.util.Arrays.asList(sortedArr);
        boolean allDistinctIdentities = uniqueCount == opCount;
        if (!hasPatch) {
            if (provider == Provider.POSTGRES && (coalesce || (allDistinctIdentities && JdbcWriteBehindSupport.isRealPostgres(connection)))) {
                for (int start = 0; start < uniqueCount; start += KEY_BATCH_SIZE)
                    claimPostgres(connection, sorted.subList(start, Math.min(start + KEY_BATCH_SIZE, uniqueCount)));
                return collectChangedCandidates(identities);
            }
            if (provider == Provider.MSSQL && (coalesce || allDistinctIdentities) && JdbcWriteBehindSupport.isRealSqlServer(connection)) {
                for (int start = 0; start < uniqueCount; start += KEY_BATCH_SIZE)
                    claimMssqlOpenJson(connection, sorted.subList(start, Math.min(start + KEY_BATCH_SIZE, uniqueCount)));
                return collectChangedCandidates(identities);
            }
            if (provider == Provider.ORACLE && (coalesce || allDistinctIdentities) && JdbcWriteBehindSupport.isRealOracle(connection)) {
                for (int start = 0; start < uniqueCount; start += KEY_BATCH_SIZE)
                    claimOracleJsonTable(connection, sorted.subList(start, Math.min(start + KEY_BATCH_SIZE, uniqueCount)));
                return collectChangedCandidates(identities);
            }
        } else if (allDistinctIdentities && uniqueCount >= 1) {
            // 1-RTT warm-fence PATCH/mixed fast path across Postgres, MSSQL, and Oracle:
            // eliminates PG 2x MVCC UPDATEs and Oracle/MSSQL 3-4 RTT fallback on steady-state warm PATCHes.
            ArrayList<Entry> coldPatches = null;
            boolean usedMixedFast = false;
            if (provider == Provider.POSTGRES && JdbcWriteBehindSupport.isRealPostgres(connection)) {
                usedMixedFast = true;
                for (int start = 0; start < uniqueCount; start += KEY_BATCH_SIZE) {
                    coldPatches = claimPostgresMixed(connection, sorted.subList(start, Math.min(start + KEY_BATCH_SIZE, uniqueCount)), coldPatches);
                }
            } else if (provider == Provider.MSSQL && JdbcWriteBehindSupport.isRealSqlServer(connection)) {
                usedMixedFast = true;
                for (int start = 0; start < uniqueCount; start += KEY_BATCH_SIZE) {
                    coldPatches = claimMssqlMixedOpenJson(connection, sorted.subList(start, Math.min(start + KEY_BATCH_SIZE, uniqueCount)), coldPatches);
                }
            } else if (provider == Provider.ORACLE && JdbcWriteBehindSupport.isRealOracle(connection)) {
                usedMixedFast = true;
                for (int start = 0; start < uniqueCount; start += KEY_BATCH_SIZE) {
                    coldPatches = claimOracleMixedJsonTable(connection, sorted.subList(start, Math.min(start + KEY_BATCH_SIZE, uniqueCount)), coldPatches);
                }
            }
            if (usedMixedFast) {
                if (coldPatches != null && !coldPatches.isEmpty()) {
                    resolveColdPatchSubset(connection, coldPatches);
                }
                return collectChangedCandidates(identities);
            }
        }
        // Fallback path (multi-version or H2/non-native driver): reuse already-computed Entry references.
        Map<QueuedWriteOperation, Entry> operationEntries = new java.util.IdentityHashMap<>(opCount);
        for (int i = 0; i < opCount; i++) {
            operationEntries.put(operations.get(i), opEntries[i]);
        }
        boolean fusedMssqlSeedLock = provider == Provider.MSSQL && JdbcWriteBehindSupport.isRealSqlServer(connection);
        boolean fusedPostgresSeedLock = provider == Provider.POSTGRES && JdbcWriteBehindSupport.isRealPostgres(connection);
        boolean fusedOracleSeedLock = provider == Provider.ORACLE && JdbcWriteBehindSupport.isRealOracle(connection);
        for (int start = 0; start < uniqueCount; start += KEY_BATCH_SIZE) {
            List<Entry> chunk = sorted.subList(start, Math.min(start + KEY_BATCH_SIZE, uniqueCount));
            if (fusedMssqlSeedLock && chunk.size() > 1) {
                seedAndLockMssqlOpenJson(connection, chunk);
            } else if (fusedPostgresSeedLock && chunk.size() > 1) {
                seedAndLockPostgresUnnest(connection, chunk);
            } else if (fusedOracleSeedLock && chunk.size() > 1) {
                seedAndLockOracleJsonTable(connection, chunk);
            } else {
                seed(connection, chunk);
                lock(connection, chunk);
            }
        }
        ArrayList<QueuedWriteOperation> accepted = new ArrayList<>(uniqueCount);
        List<QueuedWriteOperation> candidates;
        if (coalesce) {
            ArrayList<QueuedWriteOperation> coalesced = new ArrayList<>(uniqueCount);
            for (Entry e : identities.values()) coalesced.add(e.candidate);
            candidates = coalesced;
        } else {
            candidates = operations;
        }
        Map<Entry, Long> preloadedPatchBaselines = hasPatch
                ? preloadPatchBaselines(connection, candidates, operationEntries)
                : null;
        for (int i = 0, cn = candidates.size(); i < cn; i++) {
            QueuedWriteOperation operation = candidates.get(i);
            Entry entry = operationEntries.get(operation);
            boolean delete = operation.type() == OperationType.DELETE;
            if (entry.version == null || operation.version() > entry.version
                    || operation.version() == entry.version && delete && !entry.deleted) {
                if (operation.type() == OperationType.PATCH) {
                    if (entry.deleted) throw new SQLException("PATCH cannot recreate a deleted entity", "CDB04");
                    Long predecessor = entry.version != null
                            ? entry.version
                            : (preloadedPatchBaselines != null
                                    ? preloadedPatchBaselines.get(entry)
                                    : patchBaseline(connection, operation));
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
        updateChangedFenceEntries(connection, sorted);
        return accepted;
    }

    private static List<QueuedWriteOperation> collectChangedCandidates(Map<String, Entry> identities) {
        ArrayList<QueuedWriteOperation> out = new ArrayList<>(identities.size());
        for (Entry e : identities.values()) {
            if (e.changed) out.add(e.candidate);
        }
        return out;
    }

    private static final String UPDATE_POSTGRES_UNNEST_SQL =
            "UPDATE " + TABLE + " AS t SET entity_version=v.v, deleted=v.d "
                    + "FROM UNNEST(?::text[], ?::int8[], ?::int2[]) AS v(k,v,d) "
                    + "WHERE t.fence_key=CAST(v.k AS CHAR(64))";

    private static final String UPDATE_MSSQL_OPENJSON_SQL =
            "UPDATE t SET entity_version=s.v, deleted=s.d FROM " + TABLE + " AS t "
                    + "INNER JOIN OPENJSON(?) WITH (k CHAR(64) '$.k', v BIGINT '$.v', d SMALLINT '$.d') AS s "
                    + "ON t.fence_key=s.k";

    private static final String UPDATE_ORACLE_JSON_TABLE_PLSQL =
            "BEGIN MERGE INTO " + TABLE + " t "
                    + "USING (SELECT k, v, d FROM JSON_TABLE(?, '$[*]' COLUMNS ("
                    + "k VARCHAR2(64) PATH '$.k', v NUMBER(19) PATH '$.v', d NUMBER(5) PATH '$.d'))) s "
                    + "ON (t.fence_key = s.k) "
                    + "WHEN MATCHED THEN UPDATE SET t.entity_version=s.v, t.deleted=s.d; "
                    + "? := SQL%ROWCOUNT; END;";

    private void updateChangedFenceEntries(Connection connection, List<Entry> sorted) throws SQLException {
        ArrayList<Entry> changed = null;
        for (int i = 0, n = sorted.size(); i < n; i++) {
            Entry e = sorted.get(i);
            if (e.changed) {
                if (changed == null) changed = new ArrayList<>(n - i);
                changed.add(e);
            }
        }
        if (changed == null || changed.isEmpty()) {
            return;
        }
        if (changed.size() > 1) {
            if (provider == Provider.POSTGRES && JdbcWriteBehindSupport.isRealPostgres(connection)) {
                for (int start = 0; start < changed.size(); start += KEY_BATCH_SIZE) {
                    List<Entry> chunk = changed.subList(start, Math.min(start + KEY_BATCH_SIZE, changed.size()));
                    int m = chunk.size();
                    String[] keys = new String[m];
                    Long[] versions = new Long[m];
                    Short[] deleted = new Short[m];
                    for (int i = 0; i < m; i++) {
                        Entry e = chunk.get(i);
                        keys[i] = e.key;
                        versions[i] = e.version;
                        deleted[i] = (short) (e.deleted ? 1 : 0);
                    }
                    java.sql.Array kArr = connection.createArrayOf("text", keys);
                    java.sql.Array vArr = connection.createArrayOf("int8", versions);
                    java.sql.Array dArr = connection.createArrayOf("int2", deleted);
                    try (PreparedStatement stmt = prepare(connection, UPDATE_POSTGRES_UNNEST_SQL)) {
                        stmt.setArray(1, kArr);
                        stmt.setArray(2, vArr);
                        stmt.setArray(3, dArr);
                        int affected = stmt.executeUpdate();
                        if (affected != m) {
                            throw new SQLException("Write-fence update lost a locked identity", "CDB03");
                        }
                    } finally {
                        freeQuietly(kArr);
                        freeQuietly(vArr);
                        freeQuietly(dArr);
                    }
                }
                return;
            }
            if (provider == Provider.MSSQL && JdbcWriteBehindSupport.isRealSqlServer(connection)) {
                for (int start = 0; start < changed.size(); start += KEY_BATCH_SIZE) {
                    List<Entry> chunk = changed.subList(start, Math.min(start + KEY_BATCH_SIZE, changed.size()));
                    String payload = buildUpdateJson(chunk);
                    try (PreparedStatement stmt = prepare(connection, UPDATE_MSSQL_OPENJSON_SQL)) {
                        stmt.setString(1, payload);
                        int affected = stmt.executeUpdate();
                        if (affected != chunk.size()) {
                            throw new SQLException("Write-fence update lost a locked identity", "CDB03");
                        }
                    }
                }
                return;
            }
            if (provider == Provider.ORACLE && JdbcWriteBehindSupport.isRealOracle(connection)) {
                int n = changed.size();
                int idx = 0;
                while (idx < n) {
                    int end = Math.min(idx + KEY_BATCH_SIZE, n);
                    StringBuilder sb = new StringBuilder(Math.min((end - idx) * 96 + 2, ORACLE_PLSQL_DIRECT_VARCHAR_UTF8_LIMIT + 64));
                    sb.append('[');
                    int utf8 = 2;
                    int count = 0;
                    while (idx < end) {
                        Entry e = changed.get(idx);
                        String row = "{\"k\":\"" + e.key + "\",\"v\":" + e.version + ",\"d\":" + (e.deleted ? 1 : 0) + "}";
                        int rowUtf8 = row.length();
                        if (count > 0 && utf8 + 1 + rowUtf8 > ORACLE_PLSQL_DIRECT_VARCHAR_UTF8_LIMIT) {
                            break;
                        }
                        if (count > 0) {
                            sb.append(',');
                            utf8++;
                        }
                        sb.append(row);
                        utf8 += rowUtf8;
                        count++;
                        idx++;
                    }
                    sb.append(']');
                    String payload = sb.toString();
                    try (java.sql.CallableStatement call = connection.prepareCall(UPDATE_ORACLE_JSON_TABLE_PLSQL)) {
                        call.setQueryTimeout(timeout);
                        if (utf8 <= ORACLE_PLSQL_DIRECT_VARCHAR_UTF8_LIMIT) {
                            call.setString(1, payload);
                        } else {
                            call.setCharacterStream(1, new java.io.StringReader(payload), payload.length());
                        }
                        call.registerOutParameter(2, java.sql.Types.INTEGER);
                        call.execute();
                        int affected = call.getInt(2);
                        if (affected != count) {
                            throw new SQLException("Write-fence update lost a locked identity", "CDB03");
                        }
                    }
                }
                return;
            }
        }
        try (PreparedStatement update =
                prepare(
                        connection,
                        "UPDATE " + TABLE + " SET entity_version=?, deleted=? WHERE fence_key="
                                + (provider == Provider.MSSQL ? "CAST(? AS CHAR(64))" : "?"))) {
            int count = 0;
            for (int i = 0; i < changed.size(); i++) {
                Entry entry = changed.get(i);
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
    }

    private static String buildUpdateJson(List<Entry> chunk) {
        StringBuilder sb = new StringBuilder(chunk.size() * 96 + 2);
        sb.append('[');
        for (int i = 0, n = chunk.size(); i < n; i++) {
            Entry e = chunk.get(i);
            if (i > 0) sb.append(',');
            sb.append("{\"k\":\"").append(e.key).append("\",\"v\":").append(e.version)
                    .append(",\"d\":").append(e.deleted ? 1 : 0).append('}');
        }
        sb.append(']');
        return sb.toString();
    }

    private static final String SEED_POSTGRES_UNNEST_SQL =
            "INSERT INTO " + TABLE + " (fence_key,identity_value,entity_version,deleted) "
                    + "SELECT CAST(v.k AS CHAR(64)),v.i,NULL,0 FROM UNNEST(?::text[], ?::text[]) AS v(k,i) "
                    + "ORDER BY v.k ON CONFLICT (fence_key) DO NOTHING";

    private static final String SEED_AND_LOCK_POSTGRES_UNNEST_SQL =
            "INSERT INTO " + TABLE + " (fence_key,identity_value,entity_version,deleted) "
                    + "SELECT CAST(v.k AS CHAR(64)),v.i,NULL,0 FROM UNNEST(?::text[], ?::text[]) AS v(k,i) "
                    + "ORDER BY v.k "
                    + "ON CONFLICT (fence_key) DO UPDATE SET deleted = " + TABLE + ".deleted "
                    + "RETURNING fence_key,identity_value,entity_version,deleted";

    private void seedAndLockPostgresUnnest(Connection connection, List<Entry> entries) throws SQLException {
        int n = entries.size();
        String[] keys = new String[n];
        String[] idents = new String[n];
        Map<String, Entry> byKey = HashMap.newHashMap(n);
        for (int i = 0; i < n; i++) {
            Entry e = entries.get(i);
            keys[i] = e.key;
            idents[i] = e.identity;
            byKey.put(e.key, e);
        }
        java.sql.Array kArr = connection.createArrayOf("text", keys);
        java.sql.Array iArr = connection.createArrayOf("text", idents);
        try (PreparedStatement statement = prepare(connection, SEED_AND_LOCK_POSTGRES_UNNEST_SQL)) {
            try { statement.setFetchSize(Math.max(1, n)); }
            catch (UnsupportedOperationException ignored) { }
            statement.setArray(1, kArr);
            statement.setArray(2, iArr);
            int found = 0;
            try (ResultSet result = statement.executeQuery()) {
                while (result.next()) {
                    Entry entry = byKey.get(result.getString(1));
                    if (entry == null || !entry.identity.equals(result.getString(2))) throw collision();
                    long version = result.getLong(3);
                    entry.version = result.wasNull() ? null : version;
                    entry.deleted = result.getInt(4) != 0;
                    found++;
                }
            }
            if (found != n) {
                throw new SQLException("Incomplete write-fence lock set", "CDB03");
            }
        } finally {
            freeQuietly(kArr);
            freeQuietly(iArr);
        }
    }

    private static final String LOCK_POSTGRES_ANY_SQL =
            "SELECT fence_key,identity_value,entity_version,deleted FROM " + TABLE
                    + " WHERE fence_key = ANY(?::char(64)[]) ORDER BY fence_key FOR UPDATE";

    private static final String SEED_AND_LOCK_MSSQL_OPENJSON_SQL =
            "SET NOCOUNT ON; "
                    + "DECLARE @keys TABLE (k CHAR(64) NOT NULL PRIMARY KEY, i NVARCHAR(MAX) NOT NULL); "
                    + "INSERT INTO @keys SELECT k, i FROM OPENJSON(?) WITH (k CHAR(64) '$.k', i NVARCHAR(MAX) '$.i'); "
                    + "MERGE " + TABLE + " WITH (HOLDLOCK) AS t USING @keys AS s ON t.fence_key = s.k "
                    + "WHEN NOT MATCHED THEN INSERT (fence_key,identity_value,entity_version,deleted) VALUES (s.k,s.i,NULL,0); "
                    + "SELECT t.fence_key, t.identity_value, t.entity_version, t.deleted "
                    + "FROM " + TABLE + " AS t WITH (UPDLOCK, HOLDLOCK) "
                    + "INNER JOIN @keys AS s ON t.fence_key = s.k ORDER BY t.fence_key;";

    private void seedAndLockMssqlOpenJson(Connection connection, List<Entry> entries) throws SQLException {
        StringBuilder json = new StringBuilder(entries.size() * 112 + 2);
        Map<String, Entry> byKey = HashMap.newHashMap(entries.size());
        json.append('[');
        for (int i = 0, n = entries.size(); i < n; i++) {
            Entry e = entries.get(i);
            byKey.put(e.key, e);
            if (i > 0) json.append(',');
            json.append("{\"k\":\"").append(e.key).append("\",\"i\":");
            appendJsonString(json, e.identity);
            json.append('}');
        }
        json.append(']');
        try (PreparedStatement statement = prepare(connection, SEED_AND_LOCK_MSSQL_OPENJSON_SQL)) {
            try { statement.setFetchSize(Math.max(1, entries.size())); }
            catch (UnsupportedOperationException ignored) { }
            statement.setString(1, json.toString());
            int found = 0;
            try (ResultSet result = statement.executeQuery()) {
                while (result.next()) {
                    Entry entry = byKey.get(result.getString(1));
                    if (entry == null || !entry.identity.equals(result.getString(2))) throw collision();
                    long version = result.getLong(3);
                    entry.version = result.wasNull() ? null : version;
                    entry.deleted = result.getInt(4) != 0;
                    found++;
                }
            }
            if (found != entries.size()) {
                throw new SQLException("Incomplete write-fence lock set", "CDB03");
            }
        }
    }

    private void seed(Connection connection, List<Entry> entries) throws SQLException {
        if (provider == Provider.ORACLE) {
            if (entries.size() > 1 && JdbcWriteBehindSupport.isRealOracle(connection)) {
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
        if (provider == Provider.POSTGRES && entries.size() > 1 && JdbcWriteBehindSupport.isRealPostgres(connection)) {
            int n = entries.size();
            String[] keys = new String[n];
            String[] idents = new String[n];
            for (int i = 0; i < n; i++) {
                Entry entry = entries.get(i);
                keys[i] = entry.key;
                idents[i] = entry.identity;
            }
            java.sql.Array kArr = connection.createArrayOf("text", keys);
            java.sql.Array iArr = connection.createArrayOf("text", idents);
            try (PreparedStatement statement = prepare(connection, SEED_POSTGRES_UNNEST_SQL)) {
                statement.setArray(1, kArr);
                statement.setArray(2, iArr);
                statement.executeUpdate();
            } finally {
                freeQuietly(kArr);
                freeQuietly(iArr);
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
            "WITH inp AS ("
                    + "SELECT v.o, CAST(v.k AS CHAR(64)) AS k, v.i, v.v, v.d "
                    + "FROM UNNEST(?::text[], ?::text[], ?::int8[], ?::int2[]) WITH ORDINALITY AS v(k,i,v,d,o)"
                    + "), upserted AS ("
                    + "INSERT INTO " + TABLE + " (fence_key,identity_value,entity_version,deleted) "
                    + "SELECT k, i, v, d FROM inp ORDER BY k "
                    + "ON CONFLICT (fence_key) DO UPDATE SET "
                    + "entity_version=CASE WHEN " + TABLE + ".identity_value=EXCLUDED.identity_value "
                    + "THEN EXCLUDED.entity_version ELSE " + TABLE + ".entity_version END, "
                    + "deleted=CASE WHEN " + TABLE + ".identity_value=EXCLUDED.identity_value "
                    + "THEN EXCLUDED.deleted ELSE " + TABLE + ".deleted END "
                    + "WHERE NOT (" + TABLE + ".identity_value=EXCLUDED.identity_value) OR "
                    + TABLE + ".entity_version IS NULL OR EXCLUDED.entity_version>" + TABLE + ".entity_version OR "
                    + "(EXCLUDED.entity_version=" + TABLE + ".entity_version AND EXCLUDED.deleted>" + TABLE + ".deleted) "
                    + "RETURNING fence_key,identity_value"
                    + ") SELECT string_agg("
                    + "CASE WHEN u.fence_key IS NULL THEN '0' "
                    + "WHEN u.identity_value = inp.i THEN '1' "
                    + "ELSE 'X' END, '' ORDER BY inp.o) "
                    + "FROM inp LEFT JOIN upserted u ON u.fence_key = inp.k";

    /**
     * 1-RTT PostgreSQL warm-fence PATCH/mixed claim (distinct identities):
     * - Non-PATCH rows (p=0): standard UPSERT/DELETE INSERT ON CONFLICT claim.
     * - Warm PATCH rows (p=1, existing row with entity_version IS NOT NULL): validates identity, !deleted,
     *   v > cur_v, and minPredecessor <= cur_v in-place with ONE single UPDATE (zero double-MVCC write!).
     * - Cold PATCH rows (not in fence or entity_version IS NULL): returned as 'C' without mutating so caller
     *   resolves only cold rows via preloadPatchBaselines.
     */
    static final String CLAIM_POSTGRES_MIXED_UNNEST_SQL =
            "WITH inp AS ("
                    + "SELECT ord AS o, CAST(k AS CHAR(64)) AS k, i, v, d, p, mp "
                    + "FROM UNNEST(?::text[], ?::text[], ?::int8[], ?::int2[], ?::int2[], ?::int8[]) "
                    + "WITH ORDINALITY AS u(k, i, v, d, p, mp, ord)"
                    + "), upserted AS ("
                    + "INSERT INTO " + TABLE + " (fence_key,identity_value,entity_version,deleted) "
                    + "SELECT k,i,v,d FROM inp WHERE p = 0 ORDER BY k "
                    + "ON CONFLICT (fence_key) DO UPDATE SET "
                    + "entity_version = CASE WHEN " + TABLE + ".identity_value=EXCLUDED.identity_value "
                    + "THEN EXCLUDED.entity_version ELSE " + TABLE + ".entity_version END, "
                    + "deleted = CASE WHEN " + TABLE + ".identity_value=EXCLUDED.identity_value "
                    + "THEN EXCLUDED.deleted ELSE " + TABLE + ".deleted END "
                    + "WHERE NOT (" + TABLE + ".identity_value=EXCLUDED.identity_value) OR "
                    + TABLE + ".entity_version IS NULL OR EXCLUDED.entity_version>" + TABLE + ".entity_version OR "
                    + "(EXCLUDED.entity_version=" + TABLE + ".entity_version AND EXCLUDED.deleted>" + TABLE + ".deleted) "
                    + "RETURNING fence_key,identity_value"
                    + "), locked_patch AS ("
                    + "SELECT t.fence_key, t.identity_value, t.entity_version, t.deleted "
                    + "FROM " + TABLE + " t JOIN inp ON t.fence_key = inp.k AND inp.p = 1 "
                    + "ORDER BY t.fence_key FOR UPDATE"
                    + "), updated_patch AS ("
                    + "UPDATE " + TABLE + " t SET entity_version = inp.v, deleted = 0 "
                    + "FROM inp JOIN locked_patch lp ON lp.fence_key = inp.k "
                    + "WHERE t.fence_key = inp.k AND inp.p = 1 AND lp.identity_value = inp.i "
                    + "AND lp.entity_version IS NOT NULL AND lp.deleted = 0 "
                    + "AND inp.v > lp.entity_version AND inp.mp <= lp.entity_version "
                    + "RETURNING t.fence_key"
                    + ") SELECT string_agg("
                    + "CASE WHEN inp.p = 0 THEN "
                    + "  CASE WHEN u.fence_key IS NULL THEN '0' WHEN u.identity_value = inp.i THEN '1' ELSE 'X' END "
                    + "ELSE "
                    + "  CASE WHEN lp.fence_key IS NULL THEN 'C' "
                    + "       WHEN lp.identity_value <> inp.i THEN 'X' "
                    + "       WHEN lp.entity_version IS NOT NULL AND inp.v <= lp.entity_version THEN '0' "
                    + "       WHEN lp.deleted <> 0 THEN 'D' "
                    + "       WHEN lp.entity_version IS NULL THEN 'C' "
                    + "       WHEN inp.mp > lp.entity_version THEN 'G' "
                    + "       WHEN up.fence_key IS NOT NULL THEN '1' "
                    + "       ELSE '0' END "
                    + "END, '' ORDER BY inp.o) "
                    + "FROM inp "
                    + "LEFT JOIN upserted u ON u.fence_key = inp.k "
                    + "LEFT JOIN locked_patch lp ON lp.fence_key = inp.k "
                    + "LEFT JOIN updated_patch up ON up.fence_key = inp.k";

    /**
     * Deterministic PK-ordered MSSQL 1-RTT claim: stages into a PK-ordered table variable before MERGE
     * so concurrent writers always acquire RangeS-U/RangeX-X locks in ascending fence_key order.
     */
    private static final String CLAIM_MSSQL_OPENJSON_SQL =
            "DECLARE @s TABLE (k CHAR(64) NOT NULL PRIMARY KEY, o INT NOT NULL, i NVARCHAR(MAX) NOT NULL, v BIGINT NOT NULL, d SMALLINT NOT NULL); "
                    + "INSERT INTO @s (k, o, i, v, d) "
                    + "SELECT k, o, i, v, d FROM OPENJSON(?) WITH ("
                    + "o INT '$.o', k CHAR(64) '$.k', i NVARCHAR(MAX) '$.i', v BIGINT '$.v', d SMALLINT '$.d'); "
                    + "MERGE " + TABLE + " WITH (HOLDLOCK) AS t "
                    + "USING @s AS s ON t.fence_key = s.k "
                    + "WHEN NOT MATCHED THEN INSERT (fence_key,identity_value,entity_version,deleted) VALUES (s.k,s.i,s.v,s.d) "
                    + "WHEN MATCHED AND (t.identity_value <> s.i OR t.entity_version IS NULL OR s.v > t.entity_version "
                    + "OR (s.v = t.entity_version AND s.d > t.deleted)) THEN UPDATE SET "
                    + "entity_version = CASE WHEN t.identity_value = s.i THEN s.v ELSE t.entity_version END, "
                    + "deleted = CASE WHEN t.identity_value = s.i THEN s.d ELSE t.deleted END "
                    + "OUTPUT s.o, CASE WHEN inserted.identity_value = s.i THEN CAST(1 AS BIT) ELSE CAST(0 AS BIT) END;";

    static final String CLAIM_MSSQL_MIXED_OPENJSON_SQL =
            "DECLARE @s TABLE (k CHAR(64) NOT NULL PRIMARY KEY, o INT NOT NULL, i NVARCHAR(MAX) NOT NULL, "
                    + "v BIGINT NOT NULL, d SMALLINT NOT NULL, p BIT NOT NULL, mp BIGINT NOT NULL); "
                    + "DECLARE @out TABLE (o INT NOT NULL PRIMARY KEY, st CHAR(1) NOT NULL); "
                    + "INSERT INTO @s (k, o, i, v, d, p, mp) "
                    + "SELECT k, o, i, v, d, p, mp FROM OPENJSON(?) WITH ("
                    + "o INT '$.o', k CHAR(64) '$.k', i NVARCHAR(MAX) '$.i', v BIGINT '$.v', "
                    + "d SMALLINT '$.d', p BIT '$.p', mp BIGINT '$.mp'); "
                    + "MERGE " + TABLE + " WITH (HOLDLOCK) AS t "
                    + "USING (SELECT k, o, i, v, d FROM @s WHERE p = 0) AS s ON t.fence_key = s.k "
                    + "WHEN NOT MATCHED THEN INSERT (fence_key,identity_value,entity_version,deleted) VALUES (s.k,s.i,s.v,s.d) "
                    + "WHEN MATCHED AND (t.identity_value <> s.i OR t.entity_version IS NULL OR s.v > t.entity_version "
                    + "OR (s.v = t.entity_version AND s.d > t.deleted)) THEN UPDATE SET "
                    + "entity_version = CASE WHEN t.identity_value = s.i THEN s.v ELSE t.entity_version END, "
                    + "deleted = CASE WHEN t.identity_value = s.i THEN s.d ELSE t.deleted END "
                    + "OUTPUT s.o, CASE WHEN inserted.identity_value = s.i THEN '1' ELSE 'X' END INTO @out (o, st); "
                    + "INSERT INTO @out (o, st) "
                    + "SELECT s.o, "
                    + "CASE WHEN t.fence_key IS NULL THEN 'C' "
                    + "     WHEN t.identity_value <> s.i THEN 'X' "
                    + "     WHEN t.entity_version IS NOT NULL AND s.v <= t.entity_version THEN '0' "
                    + "     WHEN t.deleted <> 0 THEN 'D' "
                    + "     WHEN t.entity_version IS NULL THEN 'C' "
                    + "     WHEN s.mp > t.entity_version THEN 'G' "
                    + "     ELSE '1' END "
                    + "FROM @s s LEFT JOIN " + TABLE + " t WITH (UPDLOCK, HOLDLOCK) ON t.fence_key = s.k WHERE s.p = 1; "
                    + "UPDATE t SET entity_version = s.v, deleted = 0 "
                    + "FROM " + TABLE + " t INNER JOIN @s s ON t.fence_key = s.k "
                    + "INNER JOIN @out r ON r.o = s.o WHERE s.p = 1 AND r.st = '1'; "
                    + "SELECT o, st FROM @out ORDER BY o;";

    /**
     * True 1-RTT Oracle write-fence claim:
     * - UPDATE-first (SELECT FOR UPDATE -> UPDATE) avoids ORA-00001 DUP_VAL_ON_INDEX exceptions on steady-state updates.
     * - Returns a compact VARCHAR2(4000) '1'/'0' bit-vector aligned to ORDER BY k (max KEY_BATCH_SIZE=500 chars),
     *   completely eliminating temporary CLOB creation and the 2-3 extra LOB SQL*Net RTTs (length + getSubString + free).
     */
    static final String CLAIM_ORACLE_JSON_TABLE_PLSQL =
            "DECLARE "
                    + "l_cur_i CLOB; "
                    + "l_cur_v NUMBER(19); "
                    + "l_cur_d NUMBER(5); "
                    + "l_bits VARCHAR2(4000) := ''; "
                    + "BEGIN "
                    + "FOR r IN (SELECT idx, k, i, v, d FROM JSON_TABLE(?, '$[*]' COLUMNS ("
                    + "idx FOR ORDINALITY, k VARCHAR2(64) PATH '$.k', i CLOB PATH '$.i', v NUMBER(19) PATH '$.v', d NUMBER(5) PATH '$.d')) ORDER BY idx) LOOP "
                    + "BEGIN "
                    + "SELECT identity_value,entity_version,deleted INTO l_cur_i,l_cur_v,l_cur_d "
                    + "FROM " + TABLE + " WHERE fence_key=r.k FOR UPDATE; "
                    + "IF DBMS_LOB.COMPARE(l_cur_i, r.i) <> 0 THEN "
                    + "RAISE_APPLICATION_ERROR(-20999, 'CACHEDB_FENCE_COLLISION'); "
                    + "END IF; "
                    + "IF l_cur_v IS NULL OR r.v > l_cur_v OR (r.v = l_cur_v AND r.d > l_cur_d) THEN "
                    + "UPDATE " + TABLE + " SET entity_version=r.v,deleted=r.d WHERE fence_key=r.k; "
                    + "l_bits := l_bits || '1'; "
                    + "ELSE "
                    + "l_bits := l_bits || '0'; "
                    + "END IF; "
                    + "EXCEPTION WHEN NO_DATA_FOUND THEN "
                    + "BEGIN "
                    + "INSERT INTO " + TABLE + " (fence_key,identity_value,entity_version,deleted) VALUES (r.k,r.i,r.v,r.d); "
                    + "l_bits := l_bits || '1'; "
                    + "EXCEPTION WHEN DUP_VAL_ON_INDEX THEN "
                    + "SELECT identity_value,entity_version,deleted INTO l_cur_i,l_cur_v,l_cur_d "
                    + "FROM " + TABLE + " WHERE fence_key=r.k FOR UPDATE; "
                    + "IF DBMS_LOB.COMPARE(l_cur_i, r.i) <> 0 THEN "
                    + "RAISE_APPLICATION_ERROR(-20999, 'CACHEDB_FENCE_COLLISION'); "
                    + "END IF; "
                    + "IF l_cur_v IS NULL OR r.v > l_cur_v OR (r.v = l_cur_v AND r.d > l_cur_d) THEN "
                    + "UPDATE " + TABLE + " SET entity_version=r.v,deleted=r.d WHERE fence_key=r.k; "
                    + "l_bits := l_bits || '1'; "
                    + "ELSE "
                    + "l_bits := l_bits || '0'; "
                    + "END IF; "
                    + "END; "
                    + "END; "
                    + "END LOOP; "
                    + "? := l_bits; "
                    + "END;";

    /**
     * Set-based 1-RTT Oracle write-fence claim for standard identities (<= 4000 UTF-8 bytes):
     * - Executes ONE bulk SELECT ROWID... BULK COLLECT FOR UPDATE across all input keys (replacing N per-row SELECTs).
     * - Matches identities & versions in PL/SQL memory using associative arrays indexed by fence_key.
     * - Executes ONE FORALL UPDATE by ROWID and ONE FORALL INSERT SAVE EXCEPTIONS (handling concurrent DUP_VAL_ON_INDEX).
     * Cuts PL/SQL<->SQL context switches from 2N (512 on 256 rows) down to 2-3 per chunk.
     */
    static final String CLAIM_ORACLE_JSON_TABLE_FAST_PLSQL =
            "DECLARE "
                    + "l_json VARCHAR2(32767) := ?; "
                    + "TYPE t_rowid_tab IS TABLE OF ROWID INDEX BY PLS_INTEGER; "
                    + "TYPE t_key_tab IS TABLE OF VARCHAR2(64) INDEX BY PLS_INTEGER; "
                    + "TYPE t_id_tab IS TABLE OF VARCHAR2(4000) INDEX BY PLS_INTEGER; "
                    + "TYPE t_num_tab IS TABLE OF NUMBER(19) INDEX BY PLS_INTEGER; "
                    + "TYPE t_del_tab IS TABLE OF NUMBER(5) INDEX BY PLS_INTEGER; "
                    + "TYPE t_idx_map IS TABLE OF PLS_INTEGER INDEX BY VARCHAR2(64); "
                    + "l_ex_rowids t_rowid_tab; l_ex_keys t_key_tab; l_ex_ids t_id_tab; l_ex_vers t_num_tab; l_ex_dels t_del_tab; "
                    + "l_ex_map t_idx_map; "
                    + "l_in_keys t_key_tab; l_in_ids t_id_tab; l_in_vers t_num_tab; l_in_dels t_del_tab; "
                    + "l_upd_rowids t_rowid_tab; l_upd_vers t_num_tab; l_upd_dels t_del_tab; l_upd_cnt PLS_INTEGER := 0; "
                    + "l_ins_keys t_key_tab; l_ins_ids t_id_tab; l_ins_vers t_num_tab; l_ins_dels t_del_tab; l_ins_pos t_del_tab; l_ins_cnt PLS_INTEGER := 0; "
                    + "TYPE t_char_tab IS TABLE OF CHAR(1) INDEX BY PLS_INTEGER; l_status t_char_tab; "
                    + "l_bits VARCHAR2(4000) := ''; "
                    + "l_rowid ROWID; l_cur_i VARCHAR2(4000); l_cur_v NUMBER(19); l_cur_d NUMBER(5); "
                    + "e_dml_errors EXCEPTION; PRAGMA EXCEPTION_INIT(e_dml_errors, -24381); "
                    + "BEGIN "
                    + "SELECT k, i, v, d BULK COLLECT INTO l_in_keys, l_in_ids, l_in_vers, l_in_dels "
                    + "FROM JSON_TABLE(l_json, '$[*]' COLUMNS ("
                    + "idx FOR ORDINALITY, k VARCHAR2(64) PATH '$.k', i VARCHAR2(4000) PATH '$.i', v NUMBER(19) PATH '$.v', d NUMBER(5) PATH '$.d')) ORDER BY idx; "
                    + "BEGIN "
                    + "SELECT ROWID, fence_key, identity_value, entity_version, deleted "
                    + "BULK COLLECT INTO l_ex_rowids, l_ex_keys, l_ex_ids, l_ex_vers, l_ex_dels "
                    + "FROM " + TABLE + " WHERE fence_key IN (SELECT k FROM JSON_TABLE(l_json, '$[*]' COLUMNS (k VARCHAR2(64) PATH '$.k'))) "
                    + "ORDER BY fence_key FOR UPDATE; "
                    + "EXCEPTION WHEN VALUE_ERROR THEN RAISE_APPLICATION_ERROR(-20999, 'CACHEDB_FENCE_COLLISION'); END; "
                    + "FOR j IN 1 .. l_ex_keys.COUNT LOOP l_ex_map(l_ex_keys(j)) := j; END LOOP; "
                    + "FOR idx IN 1 .. l_in_keys.COUNT LOOP "
                    + "IF l_ex_map.EXISTS(l_in_keys(idx)) THEN "
                    + "DECLARE p PLS_INTEGER := l_ex_map(l_in_keys(idx)); BEGIN "
                    + "IF l_ex_ids(p) <> l_in_ids(idx) THEN RAISE_APPLICATION_ERROR(-20999, 'CACHEDB_FENCE_COLLISION'); END IF; "
                    + "IF l_ex_vers(p) IS NULL OR l_in_vers(idx) > l_ex_vers(p) OR (l_in_vers(idx) = l_ex_vers(p) AND l_in_dels(idx) > l_ex_dels(p)) THEN "
                    + "l_upd_cnt := l_upd_cnt + 1; l_upd_rowids(l_upd_cnt) := l_ex_rowids(p); l_upd_vers(l_upd_cnt) := l_in_vers(idx); l_upd_dels(l_upd_cnt) := l_in_dels(idx); "
                    + "l_status(idx) := '1'; ELSE l_status(idx) := '0'; END IF; "
                    + "END; ELSE "
                    + "l_ins_cnt := l_ins_cnt + 1; l_ins_keys(l_ins_cnt) := l_in_keys(idx); l_ins_ids(l_ins_cnt) := l_in_ids(idx); "
                    + "l_ins_vers(l_ins_cnt) := l_in_vers(idx); l_ins_dels(l_ins_cnt) := l_in_dels(idx); l_ins_pos(l_ins_cnt) := idx; "
                    + "l_status(idx) := '1'; "
                    + "END IF; "
                    + "END LOOP; "
                    + "IF l_ins_cnt > 0 THEN "
                    + "BEGIN "
                    + "FORALL j IN 1 .. l_ins_cnt SAVE EXCEPTIONS "
                    + "INSERT INTO " + TABLE + " (fence_key,identity_value,entity_version,deleted) VALUES (l_ins_keys(j),l_ins_ids(j),l_ins_vers(j),l_ins_dels(j)); "
                    + "EXCEPTION WHEN e_dml_errors THEN "
                    + "FOR e IN 1 .. SQL%BULK_EXCEPTIONS.COUNT LOOP "
                    + "IF SQL%BULK_EXCEPTIONS(e).ERROR_CODE <> 1 THEN RAISE; END IF; "
                    + "DECLARE j PLS_INTEGER := SQL%BULK_EXCEPTIONS(e).ERROR_INDEX; pos PLS_INTEGER := l_ins_pos(j); BEGIN "
                    + "BEGIN SELECT ROWID, identity_value, entity_version, deleted INTO l_rowid, l_cur_i, l_cur_v, l_cur_d FROM " + TABLE + " WHERE fence_key=l_ins_keys(j) FOR UPDATE; "
                    + "EXCEPTION WHEN VALUE_ERROR THEN RAISE_APPLICATION_ERROR(-20999, 'CACHEDB_FENCE_COLLISION'); END; "
                    + "IF l_cur_i <> l_ins_ids(j) THEN RAISE_APPLICATION_ERROR(-20999, 'CACHEDB_FENCE_COLLISION'); END IF; "
                    + "IF l_cur_v IS NULL OR l_ins_vers(j) > l_cur_v OR (l_ins_vers(j) = l_cur_v AND l_ins_dels(j) > l_cur_d) THEN "
                    + "l_upd_cnt := l_upd_cnt + 1; l_upd_rowids(l_upd_cnt) := l_rowid; l_upd_vers(l_upd_cnt) := l_ins_vers(j); l_upd_dels(l_upd_cnt) := l_ins_dels(j); l_status(pos) := '1'; "
                    + "ELSE l_status(pos) := '0'; END IF; "
                    + "END; END LOOP; "
                    + "END; END IF; "
                    + "IF l_upd_cnt > 0 THEN "
                    + "FORALL j IN 1 .. l_upd_cnt "
                    + "UPDATE " + TABLE + " SET entity_version=l_upd_vers(j), deleted=l_upd_dels(j) WHERE ROWID=l_upd_rowids(j); "
                    + "END IF; "
                    + "FOR idx IN 1 .. l_in_keys.COUNT LOOP l_bits := l_bits || l_status(idx); END LOOP; "
                    + "? := l_bits; "
                    + "END;";

    static final String CLAIM_ORACLE_MIXED_JSON_TABLE_PLSQL =
            "DECLARE "
                    + "l_json VARCHAR2(32767) := ?; "
                    + "TYPE t_rowid_tab IS TABLE OF ROWID INDEX BY PLS_INTEGER; "
                    + "TYPE t_key_tab IS TABLE OF VARCHAR2(64) INDEX BY PLS_INTEGER; "
                    + "TYPE t_id_tab IS TABLE OF VARCHAR2(4000) INDEX BY PLS_INTEGER; "
                    + "TYPE t_num_tab IS TABLE OF NUMBER(19) INDEX BY PLS_INTEGER; "
                    + "TYPE t_del_tab IS TABLE OF NUMBER(5) INDEX BY PLS_INTEGER; "
                    + "TYPE t_idx_map IS TABLE OF PLS_INTEGER INDEX BY VARCHAR2(64); "
                    + "l_ex_rowids t_rowid_tab; l_ex_keys t_key_tab; l_ex_ids t_id_tab; l_ex_vers t_num_tab; l_ex_dels t_del_tab; "
                    + "l_ex_map t_idx_map; "
                    + "l_in_keys t_key_tab; l_in_ids t_id_tab; l_in_vers t_num_tab; l_in_dels t_del_tab; l_in_p t_del_tab; l_in_mp t_num_tab; "
                    + "l_upd_rowids t_rowid_tab; l_upd_vers t_num_tab; l_upd_dels t_del_tab; l_upd_cnt PLS_INTEGER := 0; "
                    + "l_ins_keys t_key_tab; l_ins_ids t_id_tab; l_ins_vers t_num_tab; l_ins_dels t_del_tab; l_ins_pos t_del_tab; l_ins_cnt PLS_INTEGER := 0; "
                    + "TYPE t_char_tab IS TABLE OF CHAR(1) INDEX BY PLS_INTEGER; l_status t_char_tab; "
                    + "l_bits VARCHAR2(4000) := ''; "
                    + "l_rowid ROWID; l_cur_i VARCHAR2(4000); l_cur_v NUMBER(19); l_cur_d NUMBER(5); "
                    + "e_dml_errors EXCEPTION; PRAGMA EXCEPTION_INIT(e_dml_errors, -24381); "
                    + "BEGIN "
                    + "SELECT k, i, v, d, p, mp BULK COLLECT INTO l_in_keys, l_in_ids, l_in_vers, l_in_dels, l_in_p, l_in_mp "
                    + "FROM JSON_TABLE(l_json, '$[*]' COLUMNS ("
                    + "idx FOR ORDINALITY, k VARCHAR2(64) PATH '$.k', i VARCHAR2(4000) PATH '$.i', v NUMBER(19) PATH '$.v', "
                    + "d NUMBER(5) PATH '$.d', p NUMBER(1) PATH '$.p', mp NUMBER(19) PATH '$.mp')) ORDER BY idx; "
                    + "BEGIN "
                    + "SELECT ROWID, fence_key, identity_value, entity_version, deleted "
                    + "BULK COLLECT INTO l_ex_rowids, l_ex_keys, l_ex_ids, l_ex_vers, l_ex_dels "
                    + "FROM " + TABLE + " WHERE fence_key IN (SELECT k FROM JSON_TABLE(l_json, '$[*]' COLUMNS (k VARCHAR2(64) PATH '$.k'))) "
                    + "ORDER BY fence_key FOR UPDATE; "
                    + "EXCEPTION WHEN VALUE_ERROR THEN RAISE_APPLICATION_ERROR(-20999, 'CACHEDB_FENCE_COLLISION'); END; "
                    + "FOR j IN 1 .. l_ex_keys.COUNT LOOP l_ex_map(l_ex_keys(j)) := j; END LOOP; "
                    + "FOR idx IN 1 .. l_in_keys.COUNT LOOP "
                    + "IF l_in_p(idx) = 1 THEN "
                    + "  IF NOT l_ex_map.EXISTS(l_in_keys(idx)) THEN l_status(idx) := 'C'; "
                    + "  ELSE DECLARE p PLS_INTEGER := l_ex_map(l_in_keys(idx)); BEGIN "
                    + "    IF l_ex_ids(p) <> l_in_ids(idx) THEN l_status(idx) := 'X'; "
                    + "    ELSIF l_ex_vers(p) IS NOT NULL AND l_in_vers(idx) <= l_ex_vers(p) THEN l_status(idx) := '0'; "
                    + "    ELSIF l_ex_dels(p) <> 0 THEN l_status(idx) := 'D'; "
                    + "    ELSIF l_ex_vers(p) IS NULL THEN l_status(idx) := 'C'; "
                    + "    ELSIF l_in_mp(idx) > l_ex_vers(p) THEN l_status(idx) := 'G'; "
                    + "    ELSE l_upd_cnt := l_upd_cnt + 1; l_upd_rowids(l_upd_cnt) := l_ex_rowids(p); l_upd_vers(l_upd_cnt) := l_in_vers(idx); l_upd_dels(l_upd_cnt) := 0; l_status(idx) := '1'; END IF; "
                    + "  END; END IF; "
                    + "ELSIF l_ex_map.EXISTS(l_in_keys(idx)) THEN "
                    + "  DECLARE p PLS_INTEGER := l_ex_map(l_in_keys(idx)); BEGIN "
                    + "    IF l_ex_ids(p) <> l_in_ids(idx) THEN l_status(idx) := 'X'; "
                    + "    ELSIF l_ex_vers(p) IS NULL OR l_in_vers(idx) > l_ex_vers(p) OR (l_in_vers(idx) = l_ex_vers(p) AND l_in_dels(idx) > l_ex_dels(p)) THEN "
                    + "      l_upd_cnt := l_upd_cnt + 1; l_upd_rowids(l_upd_cnt) := l_ex_rowids(p); l_upd_vers(l_upd_cnt) := l_in_vers(idx); l_upd_dels(l_upd_cnt) := l_in_dels(idx); l_status(idx) := '1'; "
                    + "    ELSE l_status(idx) := '0'; END IF; "
                    + "  END; "
                    + "ELSE "
                    + "  l_ins_cnt := l_ins_cnt + 1; l_ins_keys(l_ins_cnt) := l_in_keys(idx); l_ins_ids(l_ins_cnt) := l_in_ids(idx); "
                    + "  l_ins_vers(l_ins_cnt) := l_in_vers(idx); l_ins_dels(l_ins_cnt) := l_in_dels(idx); l_ins_pos(l_ins_cnt) := idx; l_status(idx) := '1'; "
                    + "END IF; "
                    + "END LOOP; "
                    + "IF l_ins_cnt > 0 THEN "
                    + "BEGIN FORALL j IN 1 .. l_ins_cnt SAVE EXCEPTIONS "
                    + "INSERT INTO " + TABLE + " (fence_key,identity_value,entity_version,deleted) VALUES (l_ins_keys(j),l_ins_ids(j),l_ins_vers(j),l_ins_dels(j)); "
                    + "EXCEPTION WHEN e_dml_errors THEN FOR e IN 1 .. SQL%BULK_EXCEPTIONS.COUNT LOOP "
                    + "IF SQL%BULK_EXCEPTIONS(e).ERROR_CODE <> 1 THEN RAISE; END IF; "
                    + "DECLARE j PLS_INTEGER := SQL%BULK_EXCEPTIONS(e).ERROR_INDEX; pos PLS_INTEGER := l_ins_pos(j); BEGIN "
                    + "SELECT ROWID, identity_value, entity_version, deleted INTO l_rowid, l_cur_i, l_cur_v, l_cur_d FROM " + TABLE + " WHERE fence_key=l_ins_keys(j) FOR UPDATE; "
                    + "IF l_cur_i <> l_ins_ids(j) THEN l_status(pos) := 'X'; "
                    + "ELSIF l_cur_v IS NULL OR l_ins_vers(j) > l_cur_v OR (l_ins_vers(j) = l_cur_v AND l_ins_dels(j) > l_cur_d) THEN "
                    + "l_upd_cnt := l_upd_cnt + 1; l_upd_rowids(l_upd_cnt) := l_rowid; l_upd_vers(l_upd_cnt) := l_ins_vers(j); l_upd_dels(l_upd_cnt) := l_ins_dels(j); l_status(pos) := '1'; "
                    + "ELSE l_status(pos) := '0'; END IF; END; END LOOP; END; END IF; "
                    + "IF l_upd_cnt > 0 THEN FORALL j IN 1 .. l_upd_cnt UPDATE " + TABLE + " SET entity_version=l_upd_vers(j), deleted=l_upd_dels(j) WHERE ROWID=l_upd_rowids(j); END IF; "
                    + "FOR idx IN 1 .. l_in_keys.COUNT LOOP l_bits := l_bits || l_status(idx); END LOOP; "
                    + "? := l_bits; END;";

    static final String SEED_AND_LOCK_ORACLE_JSON_TABLE_PLSQL =
            "DECLARE l_json VARCHAR2(32767) := ?; BEGIN "
                    + "MERGE INTO " + TABLE + " t "
                    + "USING (SELECT k, i FROM JSON_TABLE(l_json, '$[*]' COLUMNS (k VARCHAR2(64) PATH '$.k', i VARCHAR2(4000) PATH '$.i'))) s "
                    + "ON (t.fence_key = s.k) "
                    + "WHEN NOT MATCHED THEN INSERT (fence_key,identity_value,entity_version,deleted) VALUES (s.k,s.i,NULL,0); "
                    + "OPEN ? FOR SELECT fence_key,identity_value,entity_version,deleted FROM " + TABLE
                    + " WHERE fence_key IN (SELECT k FROM JSON_TABLE(l_json, '$[*]' COLUMNS (k VARCHAR2(64) PATH '$.k')))"
                    + " ORDER BY fence_key FOR UPDATE; END;";

    private static final String SEED_ORACLE_JSON_TABLE_PLSQL =
            "BEGIN MERGE INTO " + TABLE + " t "
                    + "USING (SELECT k, i FROM JSON_TABLE(?, '$[*]' COLUMNS ("
                    + "k VARCHAR2(64) PATH '$.k', i CLOB PATH '$.i'))) s "
                    + "ON (t.fence_key = s.k) "
                    + "WHEN NOT MATCHED THEN INSERT (fence_key,identity_value,entity_version,deleted) VALUES (s.k,s.i,NULL,0); END;";

    private void claimPostgres(Connection connection, List<Entry> entries) throws SQLException {
        if (entries.size() > 1 && JdbcWriteBehindSupport.isRealPostgres(connection)) {
            int n = entries.size();
            String[] keys = new String[n];
            String[] idents = new String[n];
            Long[] versions = new Long[n];
            Short[] deleted = new Short[n];
            for (int i = 0; i < n; i++) {
                Entry entry = entries.get(i);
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
                    if (!result.next()) {
                        throw new SQLException("Malformed PostgreSQL write-fence bit-vector outcome", "CDB03");
                    }
                    String bits = result.getString(1);
                    if (bits == null || bits.length() != n) {
                        throw new SQLException("Malformed PostgreSQL write-fence bit-vector outcome", "CDB03");
                    }
                    for (int i = 0; i < n; i++) {
                        char bit = bits.charAt(i);
                        if (bit == '1') {
                            entries.get(i).changed = true;
                        } else if (bit != '0') {
                            throw collision();
                        }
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
        StringBuilder json = new StringBuilder(entries.size() * 136 + 2);
        json.append('[');
        for (int i = 0; i < entries.size(); i++) {
            Entry entry = entries.get(i);
            if (i > 0) json.append(',');
            json.append("{\"o\":").append(i).append(",\"k\":");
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
                    int ordinal = result.getInt(1);
                    boolean matched = result.getBoolean(2);
                    if (ordinal < 0 || ordinal >= entries.size() || !matched) throw collision();
                    entries.get(ordinal).changed = true;
                }
            }
        }
    }

    private static final int ORACLE_PLSQL_DIRECT_VARCHAR_UTF8_LIMIT = 32_000;
    private static final int ORACLE_SQL_DIRECT_VARCHAR_UTF8_LIMIT = 4_000;

    void claimOracleJsonTable(Connection connection, List<Entry> entries) throws SQLException {
        int n = entries.size();
        StringBuilder rowBuf = new StringBuilder(160);
        StringBuilder json = new StringBuilder(Math.min(n * 128 + 2, ORACLE_PLSQL_DIRECT_VARCHAR_UTF8_LIMIT + 64));
        int chunkStart = 0;
        while (chunkStart < n) {
            json.setLength(0);
            json.append('[');
            int chunkUtf8 = 2;
            int chunkCount = 0;
            boolean allShortIdentities = true;
            int idx = chunkStart;
            while (idx < n) {
                Entry entry = entries.get(idx);
                rowBuf.setLength(0);
                rowBuf.append("{\"k\":");
                appendJsonString(rowBuf, entry.key);
                rowBuf.append(",\"i\":");
                appendJsonString(rowBuf, entry.identity);
                rowBuf.append(",\"v\":").append(entry.candidate.version())
                        .append(",\"d\":").append(entry.candidate.type() == OperationType.DELETE ? 1 : 0).append('}');
                int rowUtf8 = (int) com.reactor.cachedb.core.codec.Utf8Length.of(rowBuf);
                if (chunkCount > 0 && chunkUtf8 + 1 + rowUtf8 > ORACLE_PLSQL_DIRECT_VARCHAR_UTF8_LIMIT) {
                    break;
                }
                if (allShortIdentities
                        && com.reactor.cachedb.core.codec.Utf8Length.of(entry.identity) > ORACLE_SQL_DIRECT_VARCHAR_UTF8_LIMIT) {
                    allShortIdentities = false;
                }
                if (chunkCount > 0) {
                    json.append(',');
                    chunkUtf8++;
                }
                json.append(rowBuf);
                chunkUtf8 += rowUtf8;
                chunkCount++;
                idx++;
            }
            json.append(']');
            String payload = json.toString();
            String plsql = allShortIdentities ? CLAIM_ORACLE_JSON_TABLE_FAST_PLSQL : CLAIM_ORACLE_JSON_TABLE_PLSQL;
            try (java.sql.CallableStatement statement = connection.prepareCall(plsql)) {
                statement.setQueryTimeout(timeout);
                // Byte-budgeted sub-chunking keeps payloads <= 32 KB direct VARCHAR2 (zero temporary CLOBs).
                if (chunkUtf8 <= ORACLE_PLSQL_DIRECT_VARCHAR_UTF8_LIMIT) {
                    statement.setString(1, payload);
                } else {
                    statement.setCharacterStream(1, new java.io.StringReader(payload), payload.length());
                }
                statement.registerOutParameter(2, java.sql.Types.VARCHAR);
                statement.execute();
                String bits = statement.getString(2);
                if (bits == null || bits.length() != chunkCount) {
                    throw new SQLException("Malformed Oracle write-fence bit-vector outcome", "CDB03");
                }
                for (int i = 0; i < chunkCount; i++) {
                    char bit = bits.charAt(i);
                    if (bit == '1') {
                        entries.get(chunkStart + i).changed = true;
                    } else if (bit != '0') {
                        throw collision();
                    }
                }
            } catch (SQLException failure) {
                if (Math.abs(failure.getErrorCode()) == 20999
                        || (failure.getMessage() != null && failure.getMessage().contains("CACHEDB_FENCE_COLLISION"))) {
                    throw collision();
                }
                throw failure;
            }
            chunkStart = idx;
        }
    }

    private ArrayList<Entry> claimPostgresMixed(
            Connection connection, List<Entry> entries, ArrayList<Entry> coldPatches) throws SQLException {
        int n = entries.size();
        String[] keys = new String[n];
        String[] idents = new String[n];
        Long[] versions = new Long[n];
        Short[] deleted = new Short[n];
        Short[] isPatch = new Short[n];
        Long[] minPred = new Long[n];
        for (int i = 0; i < n; i++) {
            Entry e = entries.get(i);
            QueuedWriteOperation op = e.candidate;
            keys[i] = e.key;
            idents[i] = e.identity;
            versions[i] = op.version();
            deleted[i] = (short) (op.type() == OperationType.DELETE ? 1 : 0);
            boolean patch = op.type() == OperationType.PATCH;
            isPatch[i] = (short) (patch ? 1 : 0);
            minPred[i] = patch ? Math.max(op.dependencyVersion(), op.version() - 1) : 0L;
        }
        java.sql.Array kArr = connection.createArrayOf("text", keys);
        java.sql.Array iArr = connection.createArrayOf("text", idents);
        java.sql.Array vArr = connection.createArrayOf("int8", versions);
        java.sql.Array dArr = connection.createArrayOf("int2", deleted);
        java.sql.Array pArr = connection.createArrayOf("int2", isPatch);
        java.sql.Array mpArr = connection.createArrayOf("int8", minPred);
        try (PreparedStatement statement = prepare(connection, CLAIM_POSTGRES_MIXED_UNNEST_SQL)) {
            statement.setArray(1, kArr);
            statement.setArray(2, iArr);
            statement.setArray(3, vArr);
            statement.setArray(4, dArr);
            statement.setArray(5, pArr);
            statement.setArray(6, mpArr);
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) throw new SQLException("Malformed PostgreSQL mixed write-fence outcome", "CDB03");
                String bits = result.getString(1);
                if (bits == null || bits.length() != n)
                    throw new SQLException("Malformed PostgreSQL mixed write-fence outcome", "CDB03");
                coldPatches = applyMixedStatusBits(entries, 0, bits, coldPatches);
            }
        } finally {
            freeQuietly(kArr); freeQuietly(iArr); freeQuietly(vArr);
            freeQuietly(dArr); freeQuietly(pArr); freeQuietly(mpArr);
        }
        return coldPatches;
    }

    private ArrayList<Entry> claimMssqlMixedOpenJson(
            Connection connection, List<Entry> entries, ArrayList<Entry> coldPatches) throws SQLException {
        int n = entries.size();
        StringBuilder json = new StringBuilder(n * 144 + 2);
        json.append('[');
        for (int i = 0; i < n; i++) {
            Entry e = entries.get(i);
            QueuedWriteOperation op = e.candidate;
            boolean patch = op.type() == OperationType.PATCH;
            if (i > 0) json.append(',');
            json.append("{\"o\":").append(i).append(",\"k\":");
            appendJsonString(json, e.key);
            json.append(",\"i\":");
            appendJsonString(json, e.identity);
            json.append(",\"v\":").append(op.version())
                    .append(",\"d\":").append(op.type() == OperationType.DELETE ? 1 : 0)
                    .append(",\"p\":").append(patch ? 1 : 0)
                    .append(",\"mp\":").append(patch ? Math.max(op.dependencyVersion(), op.version() - 1) : 0L)
                    .append('}');
        }
        json.append(']');
        char[] status = new char[n];
        java.util.Arrays.fill(status, '0');
        try (PreparedStatement statement = prepare(connection, CLAIM_MSSQL_MIXED_OPENJSON_SQL)) {
            statement.setString(1, json.toString());
            try (ResultSet result = statement.executeQuery()) {
                while (result.next()) {
                    int ordinal = result.getInt(1);
                    String st = result.getString(2);
                    if (ordinal < 0 || ordinal >= n || st == null || st.isEmpty()) throw collision();
                    status[ordinal] = st.charAt(0);
                }
            }
        }
        return applyMixedStatusBits(entries, 0, new String(status), coldPatches);
    }

    private ArrayList<Entry> claimOracleMixedJsonTable(
            Connection connection, List<Entry> entries, ArrayList<Entry> coldPatches) throws SQLException {
        int n = entries.size();
        StringBuilder rowBuf = new StringBuilder(192);
        StringBuilder json = new StringBuilder(Math.min(n * 144 + 2, ORACLE_PLSQL_DIRECT_VARCHAR_UTF8_LIMIT + 64));
        int chunkStart = 0;
        while (chunkStart < n) {
            json.setLength(0);
            json.append('[');
            int chunkUtf8 = 2;
            int chunkCount = 0;
            boolean allShort = true;
            int idx = chunkStart;
            while (idx < n) {
                Entry e = entries.get(idx);
                QueuedWriteOperation op = e.candidate;
                boolean patch = op.type() == OperationType.PATCH;
                rowBuf.setLength(0);
                rowBuf.append("{\"k\":");
                appendJsonString(rowBuf, e.key);
                rowBuf.append(",\"i\":");
                appendJsonString(rowBuf, e.identity);
                rowBuf.append(",\"v\":").append(op.version())
                        .append(",\"d\":").append(op.type() == OperationType.DELETE ? 1 : 0)
                        .append(",\"p\":").append(patch ? 1 : 0)
                        .append(",\"mp\":").append(patch ? Math.max(op.dependencyVersion(), op.version() - 1) : 0L)
                        .append('}');
                int rowUtf8 = (int) com.reactor.cachedb.core.codec.Utf8Length.of(rowBuf);
                if (chunkCount > 0 && chunkUtf8 + 1 + rowUtf8 > ORACLE_PLSQL_DIRECT_VARCHAR_UTF8_LIMIT) break;
                if (allShort && com.reactor.cachedb.core.codec.Utf8Length.of(e.identity) > ORACLE_SQL_DIRECT_VARCHAR_UTF8_LIMIT) {
                    allShort = false;
                }
                if (chunkCount > 0) { json.append(','); chunkUtf8++; }
                json.append(rowBuf);
                chunkUtf8 += rowUtf8;
                chunkCount++;
                idx++;
            }
            json.append(']');
            if (!allShort || chunkUtf8 > ORACLE_PLSQL_DIRECT_VARCHAR_UTF8_LIMIT) {
                // Rare >4KB identity or >32KB single row: defer chunk to cold resolver cleanly.
                if (coldPatches == null) coldPatches = new ArrayList<>(chunkCount);
                for (int j = chunkStart; j < idx; j++) coldPatches.add(entries.get(j));
                chunkStart = idx;
                continue;
            }
            String payload = json.toString();
            try (java.sql.CallableStatement statement = connection.prepareCall(CLAIM_ORACLE_MIXED_JSON_TABLE_PLSQL)) {
                statement.setQueryTimeout(timeout);
                statement.setString(1, payload);
                statement.registerOutParameter(2, java.sql.Types.VARCHAR);
                statement.execute();
                String bits = statement.getString(2);
                if (bits == null || bits.length() != chunkCount)
                    throw new SQLException("Malformed Oracle mixed write-fence outcome", "CDB03");
                coldPatches = applyMixedStatusBits(entries, chunkStart, bits, coldPatches);
            } catch (SQLException failure) {
                if (Math.abs(failure.getErrorCode()) == 20999
                        || (failure.getMessage() != null && failure.getMessage().contains("CACHEDB_FENCE_COLLISION"))) {
                    throw collision();
                }
                throw failure;
            }
            chunkStart = idx;
        }
        return coldPatches;
    }

    private static ArrayList<Entry> applyMixedStatusBits(
            List<Entry> entries, int offset, String bits, ArrayList<Entry> coldPatches) throws SQLException {
        for (int i = 0; i < bits.length(); i++) {
            char st = bits.charAt(i);
            Entry e = entries.get(offset + i);
            switch (st) {
                case '1' -> e.changed = true;
                case '0' -> { /* stale, ignored */ }
                case 'C' -> {
                    if (coldPatches == null) coldPatches = new ArrayList<>(4);
                    coldPatches.add(e);
                }
                case 'D' -> throw new SQLException("PATCH cannot recreate a deleted entity", "CDB04");
                case 'G' -> throw new java.sql.SQLTransientException("PATCH predecessor has not committed", "CDB02");
                default -> throw collision();
            }
        }
        return coldPatches;
    }

    private void resolveColdPatchSubset(Connection connection, List<Entry> coldEntries) throws SQLException {
        coldEntries.sort((a, b) -> a.key.compareTo(b.key));
        int count = coldEntries.size();
        boolean fusedMssql = provider == Provider.MSSQL && JdbcWriteBehindSupport.isRealSqlServer(connection);
        boolean fusedPg = provider == Provider.POSTGRES && JdbcWriteBehindSupport.isRealPostgres(connection);
        boolean fusedOracle = provider == Provider.ORACLE && JdbcWriteBehindSupport.isRealOracle(connection);
        for (int start = 0; start < count; start += KEY_BATCH_SIZE) {
            List<Entry> chunk = coldEntries.subList(start, Math.min(start + KEY_BATCH_SIZE, count));
            if (fusedMssql && chunk.size() > 1) seedAndLockMssqlOpenJson(connection, chunk);
            else if (fusedPg && chunk.size() > 1) seedAndLockPostgresUnnest(connection, chunk);
            else if (fusedOracle && chunk.size() > 1) seedAndLockOracleJsonTable(connection, chunk);
            else { seed(connection, chunk); lock(connection, chunk); }
        }
        ArrayList<QueuedWriteOperation> ops = new ArrayList<>(count);
        Map<QueuedWriteOperation, Entry> opMap = new java.util.IdentityHashMap<>(count);
        for (int i = 0; i < count; i++) {
            Entry e = coldEntries.get(i);
            ops.add(e.candidate);
            opMap.put(e.candidate, e);
        }
        Map<Entry, Long> baselines = preloadPatchBaselines(connection, ops, opMap);
        for (int i = 0; i < count; i++) {
            Entry e = coldEntries.get(i);
            QueuedWriteOperation op = e.candidate;
            boolean delete = op.type() == OperationType.DELETE;
            if (e.version == null || op.version() > e.version
                    || op.version() == e.version && delete && !e.deleted) {
                if (op.type() == OperationType.PATCH) {
                    if (e.deleted) throw new SQLException("PATCH cannot recreate a deleted entity", "CDB04");
                    Long predecessor = e.version != null ? e.version : baselines.get(e);
                    if (predecessor == null) throw new SQLException("PATCH target does not exist", "CDB04");
                    if (Math.max(op.dependencyVersion(), op.version() - 1) > predecessor)
                        throw new java.sql.SQLTransientException("PATCH predecessor has not committed", "CDB02");
                }
                e.version = op.version();
                e.deleted = delete;
                e.changed = true;
            }
        }
        updateChangedFenceEntries(connection, coldEntries);
    }

    private void seedAndLockOracleJsonTable(Connection connection, List<Entry> entries) throws SQLException {
        int n = entries.size();
        StringBuilder rowBuf = new StringBuilder(160);
        StringBuilder json = new StringBuilder(Math.min(n * 112 + 2, ORACLE_PLSQL_DIRECT_VARCHAR_UTF8_LIMIT + 64));
        int chunkStart = 0;
        while (chunkStart < n) {
            json.setLength(0);
            json.append('[');
            int chunkUtf8 = 2;
            int chunkCount = 0;
            boolean allShort = true;
            int idx = chunkStart;
            while (idx < n) {
                Entry entry = entries.get(idx);
                rowBuf.setLength(0);
                rowBuf.append("{\"k\":");
                appendJsonString(rowBuf, entry.key);
                rowBuf.append(",\"i\":");
                appendJsonString(rowBuf, entry.identity);
                rowBuf.append('}');
                int rowUtf8 = (int) com.reactor.cachedb.core.codec.Utf8Length.of(rowBuf);
                if (chunkCount > 0 && chunkUtf8 + 1 + rowUtf8 > ORACLE_PLSQL_DIRECT_VARCHAR_UTF8_LIMIT) break;
                if (allShort && com.reactor.cachedb.core.codec.Utf8Length.of(entry.identity) > ORACLE_SQL_DIRECT_VARCHAR_UTF8_LIMIT) {
                    allShort = false;
                }
                if (chunkCount > 0) { json.append(','); chunkUtf8++; }
                json.append(rowBuf);
                chunkUtf8 += rowUtf8;
                chunkCount++;
                idx++;
            }
            json.append(']');
            List<Entry> sub = entries.subList(chunkStart, idx);
            if (!allShort || chunkUtf8 > ORACLE_PLSQL_DIRECT_VARCHAR_UTF8_LIMIT) {
                seed(connection, sub);
                lock(connection, sub);
                chunkStart = idx;
                continue;
            }
            Map<String, Entry> byKey = HashMap.newHashMap(chunkCount);
            for (int i = 0; i < chunkCount; i++) {
                Entry e = sub.get(i);
                byKey.put(e.key, e);
            }
            try (java.sql.CallableStatement call = connection.prepareCall(SEED_AND_LOCK_ORACLE_JSON_TABLE_PLSQL)) {
                call.setQueryTimeout(timeout);
                call.setString(1, json.toString());
                call.registerOutParameter(2, java.sql.Types.REF_CURSOR);
                call.execute();
                int found = 0;
                try (ResultSet result = (ResultSet) call.getObject(2)) {
                    try { result.setFetchSize(Math.max(1, chunkCount)); }
                    catch (UnsupportedOperationException ignored) { }
                    while (result.next()) {
                        Entry entry = byKey.get(result.getString(1));
                        if (entry == null || !entry.identity.equals(result.getString(2))) throw collision();
                        long version = result.getLong(3);
                        entry.version = result.wasNull() ? null : version;
                        entry.deleted = result.getInt(4) != 0;
                        found++;
                    }
                }
                if (found != chunkCount) throw new SQLException("Incomplete write-fence lock set", "CDB03");
            }
            chunkStart = idx;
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
        String payload = json.toString();
        try (java.sql.CallableStatement statement = connection.prepareCall(SEED_ORACLE_JSON_TABLE_PLSQL)) {
            statement.setQueryTimeout(timeout);
            if (com.reactor.cachedb.core.codec.Utf8Length.of(payload) <= ORACLE_PLSQL_DIRECT_VARCHAR_UTF8_LIMIT) {
                statement.setString(1, payload);
            } else {
                statement.setCharacterStream(1, new java.io.StringReader(payload), payload.length());
            }
            statement.execute();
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

    private static final String LOCK_ORACLE_JSON_TABLE_PLSQL =
            "BEGIN OPEN ? FOR SELECT fence_key,identity_value,entity_version,deleted FROM "
                    + TABLE
                    + " WHERE fence_key IN (SELECT k FROM JSON_TABLE(?, '$[*]' COLUMNS (k VARCHAR2(64) PATH '$')))"
                    + " ORDER BY fence_key FOR UPDATE; END;";

    private void lock(Connection connection, List<Entry> entries) throws SQLException {
        if (provider == Provider.ORACLE && entries.size() > 1 && JdbcWriteBehindSupport.isRealOracle(connection)) {
            lockOracleJsonTable(connection, entries);
            return;
        }
        if (provider == Provider.POSTGRES && entries.size() > 1 && JdbcWriteBehindSupport.isRealPostgres(connection)) {
            int n = entries.size();
            String[] keys = new String[n];
            Map<String, Entry> byKey = HashMap.newHashMap(n);
            for (int i = 0; i < n; i++) {
                Entry e = entries.get(i);
                keys[i] = e.key;
                byKey.put(e.key, e);
            }
            java.sql.Array kArr = connection.createArrayOf("text", keys);
            try (PreparedStatement statement = prepare(connection, LOCK_POSTGRES_ANY_SQL)) {
                try { statement.setFetchSize(Math.max(1, n)); }
                catch (UnsupportedOperationException ignored) { }
                statement.setArray(1, kArr);
                int found = 0;
                try (ResultSet result = statement.executeQuery()) {
                    while (result.next()) {
                        Entry entry = byKey.get(result.getString(1));
                        if (entry == null || !entry.identity.equals(result.getString(2))) throw collision();
                        long version = result.getLong(3);
                        entry.version = result.wasNull() ? null : version;
                        entry.deleted = result.getInt(4) != 0;
                        found++;
                    }
                }
                if (found != n) {
                    throw new SQLException("Incomplete write-fence lock set", "CDB03");
                }
            } finally {
                freeQuietly(kArr);
            }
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
        String payload = json.toString();
        long payloadUtf8 = com.reactor.cachedb.core.codec.Utf8Length.of(payload);
        if (payloadUtf8 > ORACLE_SQL_DIRECT_VARCHAR_UTF8_LIMIT) {
            try (java.sql.CallableStatement call = connection.prepareCall(LOCK_ORACLE_JSON_TABLE_PLSQL)) {
                call.setQueryTimeout(timeout);
                call.registerOutParameter(1, java.sql.Types.REF_CURSOR);
                if (payloadUtf8 <= ORACLE_PLSQL_DIRECT_VARCHAR_UTF8_LIMIT) {
                    call.setString(2, payload);
                } else {
                    call.setCharacterStream(2, new java.io.StringReader(payload), payload.length());
                }
                call.execute();
                int found = 0;
                try (ResultSet result = (ResultSet) call.getObject(1)) {
                    try { result.setFetchSize(Math.max(1, entries.size())); }
                    catch (UnsupportedOperationException ignored) { }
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
                return;
            }
        }
        try (PreparedStatement statement = prepare(connection, LOCK_ORACLE_JSON_TABLE_SQL)) {
            try { statement.setFetchSize(Math.max(1, entries.size())); }
            catch (UnsupportedOperationException ignored) { }
            statement.setString(1, payload);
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
        String scopePrefix = tableScopePrefixes.get(input);
        if (scopePrefix == null) {
            String scope = resolveTable(connection, operation.tableName());
            scopePrefix = scope.length() + ":" + scope;
            tableScopePrefixes.putIfAbsent(input, scopePrefix);
        }
        String type = JdbcWriteBehindSupport.columnType(registry, operation, operation.idColumn());
        Object value;
        if (type == null || "java.lang.String".equals(type)) {
            value = operation.id();
        } else {
            value = JdbcWriteBehindSupport.convertValue(operation.id(), type);
        }
        if (value == null) throw new SQLException("Null write identity", "CDB03");
        String id = value instanceof BigDecimal decimal ? decimal.stripTrailingZeros().toPlainString() : value.toString();
        return scopePrefix + id.length() + ":" + id;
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
        Connection physical = JdbcWriteBehindSupport.physicalConnection(connection);
        if (physical != null && isRealDriverConnection(physical)) {
            String catalog = Objects.toString(connection.getCatalog(), "");
            int h = System.identityHashCode(physical);
            int slot = (h ^ (h >>> 16)) & VERIFIED_RING_MASK;
            VerifiedConnectionContext cached = verifiedContextRing.get(slot);
            if (cached != null && cached.physicalRef().get() == physical && catalog.equals(cached.catalog())) {
                return cached.context();
            }
            String live = catalog + '\u001f' + Objects.toString(connection.getSchema(), "");
            verifiedContextRing.set(slot, new VerifiedConnectionContext(
                    new java.lang.ref.WeakReference<>(physical), catalog, live));
            return live;
        }
        return context(connection);
    }

    private static boolean isRealDriverConnection(Connection physical) {
        return JdbcWriteBehindSupport.isRealPostgres(physical)
                || JdbcWriteBehindSupport.isRealSqlServer(physical)
                || JdbcWriteBehindSupport.isRealOracle(physical);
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

    static final class Entry {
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
        var digest = borrowSha256();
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
