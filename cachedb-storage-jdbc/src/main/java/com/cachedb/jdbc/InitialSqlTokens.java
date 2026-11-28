package com.reactor.cachedb.jdbc;

/** Parameter-side types for fixed ASCII security metadata only. Never business values or SQL parsing. */
final class InitialSqlTokens {
    private InitialSqlTokens() {}
    static String varchar(JdbcTenantPurgeDialect dialect, int width) {
        if (width != 6 && width != 16 && width != 20 && width != 24 && width != 32
                && width != 36 && width != 40 && width != 64 && width != 96)
            throw new IllegalArgumentException("Invalid metadata token width");
        return dialect == JdbcTenantPurgeDialect.MSSQL ? "CAST(? AS VARCHAR(" + width + "))" : "?";
    }
    static String char64(JdbcTenantPurgeDialect dialect) {
        return dialect == JdbcTenantPurgeDialect.MSSQL ? "CAST(? AS CHAR(64))" : "?";
    }
    static String pair(JdbcTenantPurgeDialect dialect, boolean fixed) {
        String p = fixed ? char64(dialect) : varchar(dialect, 64);
        return "scope_token=" + p + " AND tenant_token=" + p;
    }
    /** Preserves ASCII/UTF-8 byte keyset order when an Oracle client locale sets linguistic NLS_SORT. */
    static String binaryOrder(JdbcTenantPurgeDialect dialect, String columns) {
        if (dialect != JdbcTenantPurgeDialect.ORACLE) return columns;
        var joined = new java.util.StringJoiner(",");
        for (String column : columns.split(",", -1)) {
            String trimmed = column.strip();
            joined.add("page_no".equals(trimmed) ? trimmed : "NLSSORT(" + trimmed + ",'NLS_SORT=BINARY')");
        }
        return joined.toString();
    }
}
