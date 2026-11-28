package com.example.cachedb.sample.dashboard;

import com.example.cachedb.sample.domain.TenantStockCacheBinding;
import com.reactor.cachedb.core.readmodel.*;
import com.reactor.cachedb.core.tenant.CacheTenantContext;
import com.reactor.cachedb.starter.CacheDatabase;
import java.sql.SQLException;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Set;
import javax.sql.DataSource;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

/** SQL is read only by explicit refresh; inspect never falls back to SQL. */
@Service
@ConditionalOnProperty(prefix = "sample.stock-dashboard", name = "enabled", havingValue = "true")
public final class StockDashboard {
    public static final CountFacetDefinition DEFINITION = new CountFacetDefinition(
            "stock-status-v1", Duration.ofSeconds(15), Duration.ofMinutes(5), Duration.ofSeconds(30));
    private static final Set<String> GROUPS = Set.of("AVAILABLE", "HELD", "OTHER");
    private static final String SQL = """
            SELECT dashboard.status_group, COUNT_BIG(*) AS row_count
            FROM (
                SELECT CASE status WHEN 'AVAILABLE' THEN 'AVAILABLE'
                    WHEN 'HELD' THEN 'HELD' ELSE 'OTHER' END AS status_group
                FROM sample_tenant_stock
                WHERE tenant_id = ? AND (deleted IS NULL OR deleted <> ?)
            ) dashboard
            GROUP BY dashboard.status_group
            """;
    private final CountFacetReadModel model;
    private final DataSource source;

    @org.springframework.beans.factory.annotation.Autowired
    public StockDashboard(CacheDatabase database, DataSource source) {
        TenantStockCacheBinding.repository(database);
        this.model = database.countFacetReadModel(TenantStockCacheBinding.METADATA, DEFINITION);
        this.source = source;
    }

    StockDashboard(CountFacetReadModel model, DataSource source) {
        this.model = model;
        this.source = source;
    }

    public CountFacetRead inspect() { return model.inspect(); }
    public CountFacetRefresh refresh() { return model.refresh(this::loadValues); }

    private CountFacetValues loadValues() {
        String tenant = CacheTenantContext.currentTenant().orElseThrow();
        var groups = new LinkedHashMap<String, Long>();
        long total = 0;
        try (var connection = source.getConnection(); var query = connection.prepareStatement(SQL)) {
            query.setString(1, tenant);
            query.setString(2, TenantStockCacheBinding.METADATA.deletedMarkerValue());
            query.setQueryTimeout(5);
            query.setFetchSize(3);
            // Fetch one extra group to reject contract drift rather than truncate silently.
            query.setMaxRows(4);
            try (var rows = query.executeQuery()) {
                while (rows.next()) {
                    String group = rows.getString(1);
                    long count = rows.getLong(2);
                    if (rows.wasNull() || count <= 0 || !GROUPS.contains(group)
                            || groups.putIfAbsent(group, count) != null)
                        throw new IllegalStateException("Invalid stock aggregate result");
                    total = Math.addExact(total, count);
                }
            }
            return new CountFacetValues(total, groups);
        } catch (SQLException failure) {
            throw new IllegalStateException("Stock aggregate source is unavailable", failure);
        }
    }
}
