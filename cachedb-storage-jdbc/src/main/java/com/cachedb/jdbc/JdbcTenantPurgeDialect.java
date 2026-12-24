package com.reactor.cachedb.jdbc;

import com.reactor.cachedb.core.protection.TenantPurgeProtocol.SourcePlan;

/** SQL is provider-explicit. All runtime user data is bound, never interpolated. DDL is migration-only. */
public enum JdbcTenantPurgeDialect {
    POSTGRES, MSSQL, ORACLE;

    public String now() {
        return switch (this) {
            case POSTGRES -> "clock_timestamp()";
            case MSSQL -> "SYSUTCDATETIME()";
            case ORACLE -> "SYSTIMESTAMP";
        };
    }
    public String expires(int seconds) {
        if (seconds < 15 || seconds > 120) throw new IllegalArgumentException("Invalid lease duration");
        return switch (this) {
            case POSTGRES -> "clock_timestamp() + INTERVAL '" + seconds + " seconds'";
            case MSSQL -> "DATEADD(second," + seconds + ",SYSUTCDATETIME())";
            case ORACLE -> "SYSTIMESTAMP + NUMTODSINTERVAL(" + seconds + ",'SECOND')";
        };
    }
    public String lockSql() {
        return "SELECT generation,gate_state,operation_id,lease_epoch,lease_owner,"
                + "CASE WHEN lease_until > " + now() + " THEN 1 ELSE 0 END AS lease_live"
                + " FROM cachedb_tenant_guard" + (this == MSSQL ? " WITH (UPDLOCK,HOLDLOCK,ROWLOCK)" : "")
                + " WHERE " + InitialSqlTokens.pair(this, true)
                + (this == MSSQL ? "" : this == ORACLE ? " FOR UPDATE WAIT 5" : " FOR UPDATE");
    }
    /**
     * Lightweight 2-column write-authorization lock allowing concurrent writers on the same tenant
     * (Postgres FOR SHARE, MSSQL HOLDLOCK/ROWLOCK) while still conflicting with exclusive purge/gate locks.
     */
    public String authorizeWriteSql() {
        return switch (this) {
            case POSTGRES -> "SELECT generation,gate_state FROM cachedb_tenant_guard"
                    + " WHERE " + InitialSqlTokens.pair(this, true) + " FOR SHARE";
            case MSSQL -> "SELECT generation,gate_state FROM cachedb_tenant_guard WITH (HOLDLOCK,ROWLOCK)"
                    + " WHERE " + InitialSqlTokens.pair(this, true);
            case ORACLE -> "SELECT generation,gate_state FROM cachedb_tenant_guard"
                    + " WHERE " + InitialSqlTokens.pair(this, true) + " FOR UPDATE WAIT 5";
        };
    }
    String authorizeWriteFallbackSql() {
        return "SELECT generation,gate_state FROM cachedb_tenant_guard"
                + (this == MSSQL ? " WITH (HOLDLOCK,ROWLOCK)" : "")
                + " WHERE " + InitialSqlTokens.pair(this, true)
                + (this == MSSQL ? "" : this == ORACLE ? " FOR UPDATE WAIT 5" : " FOR UPDATE");
    }
    /** Fixed-plan set-based multi-tenant authorization query eliminating variable-arity OR chains. */
    public String authorizeWritesFixedSql() {
        return switch (this) {
            case POSTGRES -> "SELECT g.scope_token,g.tenant_token,g.generation,g.gate_state"
                    + " FROM cachedb_tenant_guard g"
                    + " JOIN UNNEST(?::text[], ?::text[]) AS k(s,t)"
                    + " ON g.scope_token=CAST(k.s AS CHAR(64)) AND g.tenant_token=CAST(k.t AS CHAR(64))"
                    + " ORDER BY g.scope_token, g.tenant_token FOR SHARE";
            case MSSQL -> "SELECT g.scope_token,g.tenant_token,g.generation,g.gate_state"
                    + " FROM cachedb_tenant_guard g WITH (HOLDLOCK,ROWLOCK)"
                    + " INNER JOIN OPENJSON(?) WITH (s CHAR(64) '$.s', t CHAR(64) '$.t') AS k"
                    + " ON g.scope_token=k.s AND g.tenant_token=k.t"
                    + " ORDER BY g.scope_token, g.tenant_token";
            case ORACLE -> "SELECT g.scope_token,g.tenant_token,g.generation,g.gate_state"
                    + " FROM cachedb_tenant_guard g"
                    + " WHERE (g.scope_token,g.tenant_token) IN ("
                    + "SELECT s,t FROM JSON_TABLE(?, '$[*]' COLUMNS (s VARCHAR2(64) PATH '$.s', t VARCHAR2(64) PATH '$.t')))"
                    + " ORDER BY g.scope_token, g.tenant_token FOR UPDATE WAIT 5";
        };
    }
    /**
     * 1-RTT Oracle shared-mode write authorization: acquires table-level {@code IN SHARE MODE WAIT 5}
     * (compatible with concurrent writers on the same tenant, mutually exclusive with admin purge
     * {@code FOR UPDATE} RX locks) and reads the guard row without taking an exclusive TX row lock.
     */
    static final String AUTHORIZE_WRITE_ORACLE_SHARED_PLSQL =
            "DECLARE l_gen NUMBER(19) := -1; l_state VARCHAR2(32) := NULL; "
                    + "BEGIN LOCK TABLE cachedb_tenant_guard IN SHARE MODE WAIT 5; "
                    + "BEGIN SELECT generation, gate_state INTO l_gen, l_state FROM cachedb_tenant_guard "
                    + "WHERE scope_token=? AND tenant_token=?; "
                    + "EXCEPTION WHEN NO_DATA_FOUND THEN l_gen := -1; l_state := NULL; END; "
                    + "? := l_gen; ? := l_state; END;";
    static final String AUTHORIZE_WRITES_ORACLE_PLSQL =
            "BEGIN LOCK TABLE cachedb_tenant_guard IN SHARE MODE WAIT 5; "
                    + "OPEN ? FOR SELECT g.scope_token,g.tenant_token,g.generation,g.gate_state"
                    + " FROM cachedb_tenant_guard g"
                    + " WHERE (g.scope_token,g.tenant_token) IN ("
                    + "SELECT s,t FROM JSON_TABLE(?, '$[*]' COLUMNS (s VARCHAR2(64) PATH '$.s', t VARCHAR2(64) PATH '$.t')))"
                    + " ORDER BY g.scope_token, g.tenant_token; END;";
    public String provisionSql() {
        String columns = " (scope_token,tenant_token,generation,gate_state,lease_epoch)";
        return switch (this) {
            case POSTGRES -> "INSERT INTO cachedb_tenant_guard" + columns
                    + " VALUES (?,?,?,'CLOSED',0) ON CONFLICT (scope_token,tenant_token) DO NOTHING";
            case MSSQL -> "INSERT INTO cachedb_tenant_guard" + columns
                    + " SELECT ?,?,?,'CLOSED',0 WHERE NOT EXISTS (SELECT 1 FROM cachedb_tenant_guard"
                    + " WITH (UPDLOCK,HOLDLOCK) WHERE " + InitialSqlTokens.pair(this, true) + ")";
            case ORACLE -> "BEGIN INSERT INTO cachedb_tenant_guard" + columns
                    + " VALUES (?,?,?,'CLOSED',0); EXCEPTION WHEN DUP_VAL_ON_INDEX THEN NULL; END;";
        };
    }
    private String quote(String identifier) {
        String[] parts = identifier.split("\\.", -1);
        var joined = new java.util.StringJoiner(".");
        for (String part : parts) {
            String folded = this == ORACLE ? part.toUpperCase(java.util.Locale.ROOT)
                    : this == POSTGRES ? part.toLowerCase(java.util.Locale.ROOT) : part;
            joined.add(this == MSSQL ? "[" + folded + "]" : "\"" + folded + "\"");
        }
        return joined.toString();
    }
    /** Indexed logical predicate PLUS exact bytes: case/padding-insensitive collations cannot erase a peer tenant. */
    public String tenantPredicate(SourcePlan plan) {
        String tenant = quote(plan.tenantColumn());
        return switch (this) {
            case POSTGRES -> tenant + "=? AND " + tenant + " COLLATE \"C\"=CAST(? AS TEXT) COLLATE \"C\"";
            case MSSQL -> tenant + "=? AND CONVERT(VARBINARY(MAX)," + tenant + ")"
                    + "=CONVERT(VARBINARY(MAX),CAST(? AS NVARCHAR(256)))"
                    + " AND DATALENGTH(" + tenant + ")=DATALENGTH(CAST(? AS NVARCHAR(256)))";
            case ORACLE -> tenant + "=? AND UTL_RAW.CAST_TO_RAW(" + tenant + ")=UTL_RAW.CAST_TO_RAW(?)";
        };
    }
    public int tenantParameterCount() { return this == MSSQL ? 3 : 2; }
    public void bindTenant(java.sql.PreparedStatement statement, String tenant, int predicates) throws java.sql.SQLException {
        if (predicates < 1 || predicates > 2) throw new IllegalArgumentException("Invalid tenant predicate count");
        for (int i = 1; i <= tenantParameterCount() * predicates; i++) {
            if (this == MSSQL) statement.setNString(i, tenant); else statement.setString(i, tenant);
        }
    }
    /** Existence only, uses the reviewed leading tenant index plus exact-byte predicate. */
    public String sourceProbeSql(SourcePlan plan) {
        String sql="SELECT "+(this==MSSQL?"TOP (1) ":"")+"1 FROM "+quote(plan.table())+" WHERE "+tenantPredicate(plan);
        return sql+(this==POSTGRES?" LIMIT 1":this==ORACLE?" FETCH FIRST 1 ROWS ONLY":"");
    }
    /** Constant limit is validated 1..128; guard row is locked in the same transaction first. */
    public String deleteSourceSql(SourcePlan plan, int limit) {
        if (limit < 1 || limit > 128) throw new IllegalArgumentException("Invalid source chunk");
        String table = quote(plan.table()), id = quote(plan.idColumn()), where = tenantPredicate(plan);
        return switch (this) {
            case POSTGRES -> "DELETE FROM " + table + " WHERE " + where + " AND (tableoid,ctid)"
                    + " IN (SELECT tableoid,ctid FROM " + table + " WHERE " + where + " ORDER BY " + id
                    + " LIMIT " + limit + " FOR UPDATE)";
            case MSSQL -> "DELETE TOP (" + limit + ") FROM " + table + " WITH (ROWLOCK) WHERE " + where;
            case ORACLE -> "DELETE FROM " + table + " WHERE " + where + " AND ROWID IN"
                    + " (SELECT ROWID FROM " + table + " WHERE " + where + " AND ROWNUM<=" + limit + ")";
        };
    }
}
