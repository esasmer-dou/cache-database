package com.example.cachedb.sample;

import java.net.URI;
import java.util.Objects;
import org.springframework.test.context.DynamicPropertyRegistry;

/** Explicit disposable Kubernetes or opt-in local loopback fixture support; never discovers shared or production databases. */
public final class ExternalSampleFixtures {
    public static boolean configure(DynamicPropertyRegistry registry) {
        String namespace = System.getenv("CACHEDB_TEST_NAMESPACE");
        if (namespace == null) return false;
        if (!namespace.matches("cachedb-[a-z0-9-]+")) throw new IllegalStateException("Dedicated CacheDB test namespace required");
        String url = required("CACHEDB_TEST_DATASOURCE_URL");
        String redis = required("CACHEDB_TEST_REDIS_URI");
        if (!isAllowedEndpoint(url, namespace) || !isAllowedEndpoint(redis, namespace))
            throw new IllegalStateException("External fixtures must use services inside the dedicated test namespace");
        registry.add("spring.datasource.url", () -> url);
        registry.add("spring.datasource.username", () -> required("CACHEDB_TEST_DATASOURCE_USERNAME"));
        registry.add("spring.datasource.password", () -> required("CACHEDB_TEST_DATASOURCE_PASSWORD"));
        registry.add("cachedb.redis.uri", () -> SampleRedisAuth.withPassword(redis,
                System.getenv("CACHEDB_TEST_REDIS_PASSWORD")));
        registry.add("cachedb.admin.enabled", () -> false);
        return true;
    }

    public static String splitRedisUri() {
        String namespace = System.getenv("CACHEDB_TEST_NAMESPACE");
        if (namespace == null) return null;
        String value = required("CACHEDB_TEST_SPLIT_REDIS_URI");
        if (!isAllowedEndpoint(value, namespace))
            throw new IllegalStateException("Split-role Redis must stay in the dedicated test namespace");
        return SampleRedisAuth.withPassword(value, System.getenv("CACHEDB_TEST_REDIS_PASSWORD"));
    }

    public static boolean isAllowedEndpoint(String endpoint, String namespace) {
        if (endpoint == null || namespace == null || !namespace.matches("cachedb-[a-z0-9-]+")) return false;
        if (endpoint.contains("." + namespace + ".svc.cluster.local")) return true;
        if (!"true".equals(System.getenv("CACHEDB_ALLOW_LOCAL_DISPOSABLE_FIXTURES"))) return false;
        return isLocalDisposableEndpoint(endpoint);
    }

    private static boolean isLocalDisposableEndpoint(String endpoint) {
        if (endpoint.startsWith("redis://")) {
            try {
                URI uri = URI.create(endpoint);
                return isLoopbackOrDockerHost(uri.getHost());
            } catch (IllegalArgumentException ignored) {
                return false;
            }
        }
        return endpoint.matches("^jdbc:(?:postgresql|sqlserver)://(?:127\\.0\\.0\\.1|localhost|host\\.docker\\.internal)(?::\\d+)?[;/].*")
                || endpoint.matches("^jdbc:oracle:thin:@//(?:127\\.0\\.0\\.1|localhost|host\\.docker\\.internal)(?::\\d+)?/.*");
    }

    private static boolean isLoopbackOrDockerHost(String host) {
        return "127.0.0.1".equals(host)
                || "localhost".equalsIgnoreCase(host)
                || "[::1]".equals(host)
                || "::1".equals(host)
                || "host.docker.internal".equalsIgnoreCase(host);
    }

    private static String required(String name) { return Objects.requireNonNull(System.getenv(name), "Missing test fixture variable " + name); }
    private ExternalSampleFixtures() {}
}
