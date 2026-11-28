package com.example.cachedb.sample.dashboard;

import static org.junit.jupiter.api.Assertions.*;
import com.example.cachedb.sample.ExternalSampleFixtures;
import com.example.cachedb.sample.domain.TenantStockCacheBinding;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@EnabledIfEnvironmentVariable(named = "CACHEDB_TEST_NAMESPACE", matches = "cachedb-[a-z0-9-]+")
@ActiveProfiles("demo")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "sample.stock-dashboard.enabled=true", "sample.scheduled-warm.enabled=false",
        "sample.controls.supplier-token=test-supplier",
        "sample.controls.tenant-a-token=test-a", "sample.controls.tenant-b-token=test-b"})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@Timeout(60)
class StockDashboardExternalIT {
    @DynamicPropertySource static void fixtures(DynamicPropertyRegistry registry) {
        if (!ExternalSampleFixtures.configure(registry))
            throw new IllegalStateException("Dedicated external fixtures required");
    }
    @Autowired TestRestTemplate rest;
    @Autowired JdbcTemplate sql;

    @Test void sourceRefreshRedisSnapshotTenantIsolationDeletionAndExplicitRefresh() {
        var requests = new org.springframework.http.client.SimpleClientHttpRequestFactory();
        requests.setConnectTimeout(2000); requests.setReadTimeout(7000);
        rest.getRestTemplate().setRequestFactory(requests);
        String path = "/api/examples/v019/stock-dashboard";
        assertEquals("MISSING", exchange(path, HttpMethod.GET, "test-a").getBody().get("status"));
        assertEquals(409, exchange(path + "/fresh", HttpMethod.GET, "test-a").getStatusCode().value());
        long id = ThreadLocalRandom.current().nextLong(3_000_000_000_000L, 4_000_000_000_000L);
        int baseAvailA = activeCount("shop-a", "AVAILABLE");
        int baseHeldA = activeCount("shop-a", "HELD");
        int baseTotalA = activeTotal("shop-a");
        int baseTotalB = activeTotal("shop-b");
        try {
            insert(id, "shop-a", "AVAILABLE", null);
            insert(id + 1, "shop-a", "HELD", null);
            insert(id + 2, "shop-a", "HELD", TenantStockCacheBinding.METADATA.deletedMarkerValue());
            insert(id + 3, "shop-b", "HELD", null);
            assertEquals(200, exchange(path + "/refresh", HttpMethod.POST, "test-a").getStatusCode().value());
            var first = exchange(path + "/fresh", HttpMethod.GET, "test-a");
            assertEquals(200, first.getStatusCode().value());
            assertEquals(baseTotalA + 2, ((Number) values(first).get("count")).intValue());
            @SuppressWarnings("unchecked")
            var groups = (Map<String, Number>) values(first).get("groups");
            assertEquals(baseAvailA + 1, groups.get("AVAILABLE").intValue());
            assertEquals(baseHeldA + 1, groups.get("HELD").intValue());
            assertEquals("MISSING", exchange(path, HttpMethod.GET, "test-b").getBody().get("status"));
            assertEquals(200, exchange(path + "/refresh", HttpMethod.POST, "test-b").getStatusCode().value());
            assertEquals(baseTotalB + 1, ((Number) values(exchange(path + "/fresh", HttpMethod.GET, "test-b")).get("count")).intValue());
            insert(id + 4, "shop-a", "AVAILABLE", null);
            assertEquals(baseTotalA + 2, ((Number) values(exchange(path, HttpMethod.GET, "test-a")).get("count")).intValue());
            assertEquals(200, exchange(path + "/refresh", HttpMethod.POST, "test-a").getStatusCode().value());
            assertEquals(baseTotalA + 3, ((Number) values(exchange(path + "/fresh", HttpMethod.GET, "test-a")).get("count")).intValue());
            assertEquals(401, exchange(path, HttpMethod.GET, null).getStatusCode().value());
            assertEquals(403, exchange(path, HttpMethod.GET, "test-supplier").getStatusCode().value());
            var headers = headers("test-a"); headers.set("X-CacheDB-Causal", "required");
            assertEquals(409, rest.exchange(path, HttpMethod.GET, new HttpEntity<>(headers), Map.class).getStatusCode().value());
            System.out.println("Stock dashboard SQL/Redis/tenant/deletion/explicit-refresh contract verified at " + Instant.now());
        } finally {
            sql.update("DELETE FROM sample_tenant_stock WHERE stock_id BETWEEN ? AND ?", id, id + 4);
        }
    }

    private int activeCount(String tenant, String status) {
        Integer count = sql.queryForObject(
                "SELECT COUNT(*) FROM sample_tenant_stock WHERE tenant_id = ? AND status = ? AND (deleted IS NULL OR deleted <> ?)",
                Integer.class, tenant, status, TenantStockCacheBinding.METADATA.deletedMarkerValue());
        return count == null ? 0 : count;
    }

    private int activeTotal(String tenant) {
        Integer count = sql.queryForObject(
                "SELECT COUNT(*) FROM sample_tenant_stock WHERE tenant_id = ? AND (deleted IS NULL OR deleted <> ?)",
                Integer.class, tenant, TenantStockCacheBinding.METADATA.deletedMarkerValue());
        return count == null ? 0 : count;
    }

    private void insert(long id, String tenant, String status, String deleted) {
        sql.update("INSERT INTO sample_tenant_stock (stock_id,tenant_id,warehouse,status,available_units,entity_version,deleted) VALUES (?,?,?,?,?,?,?)",
                id, tenant, "DASH", status, 10, 0, deleted);
    }
    @SuppressWarnings("unchecked")
    private Map<String, Object> values(ResponseEntity<Map> response) {
        return (Map<String, Object>) ((Map<?, ?>) response.getBody().get("snapshot")).get("values");
    }
    private HttpHeaders headers(String token) {
        var headers = new HttpHeaders();
        if (token != null) headers.setBearerAuth(token);
        return headers;
    }
    private ResponseEntity<Map> exchange(String path, HttpMethod method, String token) {
        return rest.exchange(path, method, new HttpEntity<>(headers(token)), Map.class);
    }
}
