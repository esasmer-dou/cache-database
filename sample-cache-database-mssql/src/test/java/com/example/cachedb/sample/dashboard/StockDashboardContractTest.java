package com.example.cachedb.sample.dashboard;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import com.example.cachedb.sample.controls.ControlsAccess;
import com.example.cachedb.sample.domain.TenantStockCacheBinding;
import com.reactor.cachedb.core.causal.CacheCausalContext;
import com.reactor.cachedb.core.readmodel.*;
import com.reactor.cachedb.core.tenant.CacheTenantContext;
import java.sql.*;
import java.time.Instant;
import java.util.*;
import java.util.function.Supplier;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class StockDashboardContractTest {
    final CountFacetReadModel model = mock(CountFacetReadModel.class);
    final DataSource source = mock(DataSource.class);
    final Connection connection = mock(Connection.class);
    final PreparedStatement query = mock(PreparedStatement.class);
    final ResultSet rows = mock(ResultSet.class);
    final StockDashboard dashboard = new StockDashboard(model, source);
    final StockDashboardController controller = new StockDashboardController(
            new ControlsAccess("supplier", "a", "b"), dashboard);

    @BeforeEach void setup() throws Exception {
        when(source.getConnection()).thenReturn(connection);
        when(connection.prepareStatement(anyString())).thenReturn(query);
        when(query.executeQuery()).thenReturn(rows);
    }

    void runSupplier() {
        when(model.refresh(any())).thenAnswer(call -> {
            CountFacetValues values = call.<Supplier<CountFacetValues>>getArgument(0).get();
            var now = Instant.now();
            return new CountFacetRefresh(CountFacetRefresh.Status.PUBLISHED,
                    Optional.of(new CountFacetSnapshot(1, now, now, now, values)));
        });
    }

    @Test void oneBoundTenantQueryExcludesDeletedAndClosesAllResources() throws Exception {
        runSupplier();
        when(rows.next()).thenReturn(true, true, false);
        when(rows.getString(1)).thenReturn("AVAILABLE", "HELD");
        when(rows.getLong(2)).thenReturn(7L, 2L);
        try (var scope = CacheTenantContext.withTenant("shop-a")) {
            var result = dashboard.refresh().snapshot().orElseThrow().values();
            assertEquals(9, result.count());
            assertEquals(Map.of("AVAILABLE", 7L, "HELD", 2L), result.groups());
        }
        verify(connection).prepareStatement(argThat(sql -> sql.contains("COUNT_BIG(*)")
                && sql.contains("tenant_id = ?") && sql.contains("deleted IS NULL OR deleted <> ?")));
        verify(query).setString(1, "shop-a");
        verify(query).setString(2, TenantStockCacheBinding.METADATA.deletedMarkerValue());
        verify(query).setQueryTimeout(5);
        verify(query).setMaxRows(4);
        verify(query).setFetchSize(3);
        verify(rows).close(); verify(query).close(); verify(connection).close();
    }

    @Test void missingAndFreshInspectionAndBusyRefreshNeverQuerySql() throws Exception {
        when(model.inspect()).thenReturn(new CountFacetRead(CountFacetRead.Status.MISSING, Instant.now(), Optional.empty()));
        assertNull(controller.inspect("Bearer a", "").snapshot());
        when(model.refresh(any())).thenReturn(new CountFacetRefresh(CountFacetRefresh.Status.BUSY, Optional.empty()));
        assertEquals(409, controller.refresh("Bearer a", "").getStatusCode().value());
        verifyNoInteractions(source);
    }

    @Test void emptySqlIsAPublishedZeroRatherThanMissing() throws Exception {
        runSupplier();
        try (var scope = CacheTenantContext.withTenant("shop-a")) {
            var values = dashboard.refresh().snapshot().orElseThrow().values();
            assertEquals(0, values.count()); assertTrue(values.groups().isEmpty());
        }
    }

    @Test void invalidOrDuplicateSqlGroupsFailInsteadOfPublishingTruncatedCounts() throws Exception {
        runSupplier();
        when(rows.next()).thenReturn(true, true, false);
        when(rows.getString(1)).thenReturn("HELD", "HELD");
        when(rows.getLong(2)).thenReturn(1L);
        try (var scope = CacheTenantContext.withTenant("shop-a")) {
            assertThrows(IllegalStateException.class, dashboard::refresh);
        }
        verify(connection).close();
    }

    @Test void sqlFailureRemainsAFailureAndDoesNotBecomeZero() throws Exception {
        runSupplier();
        when(query.executeQuery()).thenThrow(new SQLException("private-source-detail"));
        try (var scope = CacheTenantContext.withTenant("shop-a")) {
            assertInstanceOf(SQLException.class, assertThrows(IllegalStateException.class, dashboard::refresh).getCause());
        }
    }

    @Test void credentialsAndCausalRequirementsFailBeforeSqlOrRedis() throws Exception {
        var mvc = MockMvcBuilders.standaloneSetup(controller).build();
        mvc.perform(get("/api/examples/v019/stock-dashboard")).andExpect(status().isUnauthorized());
        mvc.perform(post("/api/examples/v019/stock-dashboard/refresh")
                .header("Authorization", "Bearer supplier")).andExpect(status().isForbidden());
        mvc.perform(get("/api/examples/v019/stock-dashboard")
                .header("Authorization", "Bearer a").header("X-CacheDB-Causal", "required"))
                .andExpect(status().isConflict());
        try (var scope = CacheCausalContext.withMinVersion("stock", "1", 1)) {
            assertThrows(org.springframework.web.server.ResponseStatusException.class,
                    () -> controller.inspect("Bearer a", ""));
        }
        verifyNoInteractions(source, model);
    }

    @Test void authenticatedScopeOverridesAmbientAndIsRestored() {
        when(model.inspect()).thenAnswer(call -> {
            assertEquals("shop-a", CacheTenantContext.currentTenant().orElseThrow());
            assertFalse(CacheTenantContext.isAdministrative());
            return new CountFacetRead(CountFacetRead.Status.MISSING, Instant.now(), Optional.empty());
        });
        try (var scope = CacheTenantContext.withTenant("other")) {
            controller.inspect("Bearer a", "");
            assertEquals("other", CacheTenantContext.currentTenant().orElseThrow());
        }
        assertTrue(CacheTenantContext.currentTenant().isEmpty());
    }

    @Test void staleMissingBusyLeaseLossAndInfrastructureFailureHaveDistinctHttpResults() throws Exception {
        var mvc = MockMvcBuilders.standaloneSetup(controller).build();
        var now = Instant.now();
        var snapshot = new CountFacetSnapshot(1, now.minusSeconds(16), now, now,
                new CountFacetValues(2, Map.of("HELD", 2L)));
        when(model.inspect()).thenReturn(new CountFacetRead(CountFacetRead.Status.STALE, now, Optional.of(snapshot)));
        mvc.perform(get("/api/examples/v019/stock-dashboard").header("Authorization", "Bearer a"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("STALE"))
                .andExpect(jsonPath("$.snapshot.values.count").value(2));
        mvc.perform(get("/api/examples/v019/stock-dashboard/fresh").header("Authorization", "Bearer a"))
                .andExpect(status().isConflict());
        when(model.inspect()).thenReturn(new CountFacetRead(CountFacetRead.Status.MISSING, now, Optional.empty()));
        mvc.perform(get("/api/examples/v019/stock-dashboard/fresh").header("Authorization", "Bearer a"))
                .andExpect(status().isConflict());
        when(model.refresh(any())).thenReturn(new CountFacetRefresh(CountFacetRefresh.Status.BUSY, Optional.empty()));
        mvc.perform(post("/api/examples/v019/stock-dashboard/refresh").header("Authorization", "Bearer a"))
                .andExpect(status().isConflict()).andExpect(header().string("Retry-After", "1"));
        when(model.refresh(any())).thenReturn(new CountFacetRefresh(CountFacetRefresh.Status.LEASE_LOST, Optional.empty()));
        mvc.perform(post("/api/examples/v019/stock-dashboard/refresh").header("Authorization", "Bearer a"))
                .andExpect(status().isServiceUnavailable());
        when(model.inspect()).thenThrow(new IllegalStateException("private-source-detail"));
        mvc.perform(get("/api/examples/v019/stock-dashboard").header("Authorization", "Bearer a"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("private-source-detail"))));
        verifyNoInteractions(source);
    }
}
