package com.reactor.cachedb.spring.boot;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.reactor.cachedb.core.observe.CacheOperation;
import com.reactor.cachedb.core.observe.Outcome;
import com.reactor.cachedb.core.observe.Tier;
import com.reactor.cachedb.spring.boot.observe.MicrometerCacheObservationRecorder;
import com.reactor.cachedb.starter.CacheDatabase;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.observation.DefaultMeterObservationHandler;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.observation.ObservationRegistry;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * Contract test proving every Prometheus metric referenced in
 * {@code docs/observability/grafana-cachedb-overview.json} and
 * {@code docs/observability/prometheus-cachedb-alerts.yml} maps to a real Micrometer meter
 * registered by {@link CacheDatabaseMetrics}, {@link CacheDatabaseMetricsMeterBinder}, or
 * {@link MicrometerCacheObservationRecorder}.
 */
class ObservabilityArtifactsContractTest {

    private static final Pattern PROMQL_CACHEDB_METRIC = Pattern.compile("\\b(cachedb_[a-z0-9_]+)\\b");

    private static Path repoRoot() {
        Path current = Path.of("").toAbsolutePath().normalize();
        for (int i = 0; i < 6 && current != null; i++) {
            if (Files.isRegularFile(current.resolve("docs/observability/grafana-cachedb-overview.json"))) {
                return current;
            }
            current = current.getParent();
        }
        throw new IllegalStateException("Unable to locate repository root containing docs/observability");
    }

    private static Set<String> registeredPrometheusMetrics() {
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        CacheDatabase db = mock(CacheDatabase.class, RETURNS_DEEP_STUBS);
        new CacheDatabaseMetrics(db, CacheDbRouteInventory.empty(), null).bindTo(meterRegistry);

        ObservationRegistry observationRegistry = ObservationRegistry.create();
        observationRegistry.observationConfig().observationHandler(new DefaultMeterObservationHandler(meterRegistry));
        MicrometerCacheObservationRecorder recorder = new MicrometerCacheObservationRecorder(observationRegistry);
        try (var scope = recorder.start(CacheOperation.FIND_BY_ID)) {
            scope.tier(Tier.L1);
            scope.outcome(Outcome.HIT);
        }

        Set<String> promNames = new LinkedHashSet<>();
        for (Meter meter : meterRegistry.getMeters()) {
            Meter.Id id = meter.getId();
            String base = id.getName().replace('.', '_');
            String unit = id.getBaseUnit();
            switch (id.getType()) {
                case COUNTER -> promNames.add(base.endsWith("_total") ? base : base + "_total");
                case GAUGE -> {
                    if (unit != null && !unit.isBlank() && !base.endsWith("_" + unit)) {
                        promNames.add(base + "_" + unit);
                    } else {
                        promNames.add(base);
                    }
                }
                case TIMER, LONG_TASK_TIMER -> {
                    String prefix = base.endsWith("_seconds") ? base : base + "_seconds";
                    promNames.add(prefix + "_count");
                    promNames.add(prefix + "_sum");
                    promNames.add(prefix + "_max");
                    promNames.add(prefix + "_bucket");
                }
                default -> promNames.add(base);
            }
        }
        return promNames;
    }

    @Test
    void grafanaDashboardIsValidJsonAndReferencesOnlyRegisteredMeters() throws Exception {
        Path dashboardPath = repoRoot().resolve("docs/observability/grafana-cachedb-overview.json");
        String json = Files.readString(dashboardPath, StandardCharsets.UTF_8);
        ObjectMapper mapper = new ObjectMapper();
        JsonNode root = mapper.readTree(json);

        assertEquals("cachedb-overview-v1", root.path("uid").asText());
        assertTrue(root.path("panels").isArray() && root.path("panels").size() >= 10,
                "Dashboard must define operational panels");

        Set<String> validMetrics = registeredPrometheusMetrics();
        Set<String> referencedMetrics = new LinkedHashSet<>();
        for (JsonNode panel : root.path("panels")) {
            for (JsonNode target : panel.path("targets")) {
                String expr = target.path("expr").asText("");
                collectMetricNames(expr, referencedMetrics);
            }
        }
        for (JsonNode templateVar : root.path("templating").path("list")) {
            collectMetricNames(templateVar.path("query").asText(""), referencedMetrics);
        }

        assertFalse(referencedMetrics.isEmpty(), "Dashboard must query CacheDB Prometheus metrics");
        for (String metric : referencedMetrics) {
            assertTrue(validMetrics.contains(metric),
                    "Grafana dashboard references unknown Prometheus metric '" + metric
                            + "'. Valid registered metrics: " + validMetrics);
        }
    }

    @Test
    void prometheusAlertRulesReferenceOnlyRegisteredMeters() throws Exception {
        Path alertsPath = repoRoot().resolve("docs/observability/prometheus-cachedb-alerts.yml");
        String yaml = Files.readString(alertsPath, StandardCharsets.UTF_8);
        assertTrue(yaml.contains("groups:"), "Prometheus alerts file must define groups:");
        assertTrue(yaml.contains("alert: CacheDbWriteBehindDeadLettersDetected"));
        assertTrue(yaml.contains("alert: CacheDbOperationP99LatencyHigh"));

        Set<String> validMetrics = registeredPrometheusMetrics();
        Set<String> referencedMetrics = new LinkedHashSet<>();
        for (String line : yaml.split("\\R")) {
            String trimmed = line.trim();
            if (trimmed.startsWith("expr:")) {
                collectMetricNames(trimmed.substring("expr:".length()), referencedMetrics);
            }
        }
        assertFalse(referencedMetrics.isEmpty(), "Alert rules must query CacheDB Prometheus metrics");
        for (String metric : referencedMetrics) {
            assertTrue(validMetrics.contains(metric),
                    "Prometheus alert rule references unknown metric '" + metric
                            + "'. Valid registered metrics: " + validMetrics);
        }
    }

    private static void collectMetricNames(String expr, Set<String> out) {
        // Ignore label keys like cachedb_outcome / cachedb_tier / cachedb_operation / cachedb_entity / cachedb_route
        Set<String> labelKeys = Set.of(
                "cachedb_outcome", "cachedb_tier", "cachedb_operation", "cachedb_entity", "cachedb_route");
        Matcher matcher = PROMQL_CACHEDB_METRIC.matcher(expr);
        while (matcher.find()) {
            String token = matcher.group(1);
            if (!labelKeys.contains(token)) {
                out.add(token);
            }
        }
    }
}
