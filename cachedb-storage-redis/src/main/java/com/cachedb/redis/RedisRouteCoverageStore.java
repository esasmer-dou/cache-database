package com.reactor.cachedb.redis;

import com.reactor.cachedb.core.route.RouteCoverage;
import com.reactor.cachedb.core.route.RouteCoverageStatus;
import com.reactor.cachedb.core.route.RouteCoverageStore;

import redis.clients.jedis.JedisPooled;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Redis-backed route coverage shared by all application pods.
 *
 * <p>Optionally fronts foreground reads with a bounded, lock-free short-TTL micro-cache so
 * {@code @HotRoute} lookups do not execute a second synchronous Redis {@code HGETALL} RTT on
 * every call or contend with background worker pools. Local writes immediately update the
 * micro-cache so same-pod warm updates are visible with zero staleness.
 */
public final class RedisRouteCoverageStore implements RouteCoverageStore {
    private static final int MAX_CACHED_ENTRIES = 4_096;
    private static final Base64.Encoder URL_ENCODER = Base64.getUrlEncoder().withoutPadding();

    private record CoverageKey(String route, String scope) {}
    private record CachedCoverage(RouteCoverage coverage, long expiresAtNanos) {}

    private final RedisClientOperations readJedis;
    private final RedisClientOperations writeJedis;
    private final String keyPrefix;
    private final long readCacheTtlNanos;
    private final ConcurrentHashMap<CoverageKey, String> keyCache = new ConcurrentHashMap<>(64);
    private final ConcurrentHashMap<CoverageKey, CachedCoverage> readCache;

    public RedisRouteCoverageStore(JedisPooled jedis, String keyPrefix) {
        this(JedisPooledOperations.of(jedis), keyPrefix);
    }

    public RedisRouteCoverageStore(RedisClientOperations jedis, String keyPrefix) {
        this(jedis, jedis, keyPrefix, 0L);
    }

    public RedisRouteCoverageStore(
            RedisClientOperations readJedis,
            RedisClientOperations writeJedis,
            String keyPrefix,
            long readCacheTtlMillis) {
        this.readJedis = Objects.requireNonNull(readJedis, "readJedis");
        this.writeJedis = Objects.requireNonNull(writeJedis, "writeJedis");
        String normalized = keyPrefix == null || keyPrefix.isBlank() ? "cachedb" : keyPrefix.trim();
        this.keyPrefix = normalized + ":route-coverage:";
        this.readCacheTtlNanos = readCacheTtlMillis > 0L ? readCacheTtlMillis * 1_000_000L : 0L;
        this.readCache = this.readCacheTtlNanos > 0L ? new ConcurrentHashMap<>(64) : null;
    }

    @Override
    public RouteCoverage get(String routeName, String scope, Duration maxAge) {
        String normalizedRoute = requireText(routeName, "routeName");
        String normalizedScope = normalizeScope(scope);
        CoverageKey cacheKey = new CoverageKey(normalizedRoute, normalizedScope);
        if (readCache != null) {
            CachedCoverage cached = readCache.get(cacheKey);
            if (cached != null && System.nanoTime() - cached.expiresAtNanos() < 0L) {
                return cached.coverage().withStaleness(maxAge, Instant.now());
            }
        }
        Map<String, String> values = readJedis.commands().hgetAll(key(cacheKey));
        RouteCoverage raw;
        if (values == null || values.isEmpty()) {
            raw = RouteCoverage.notWarmed(normalizedRoute, normalizedScope);
            cacheRead(cacheKey, raw);
            return raw;
        }
        try {
            raw = new RouteCoverage(
                    normalizedRoute,
                    normalizedScope,
                    RouteCoverageStatus.valueOf(
                            values.getOrDefault("status", RouteCoverageStatus.NOT_WARMED.name())),
                    parseLong(values.get("sourceRows")),
                    parseLong(values.get("submittedRows")),
                    parseInstant(values.get("warmedAt")),
                    parseInstant(values.get("updatedAt")),
                    values.getOrDefault("detail", ""));
            cacheRead(cacheKey, raw);
            return raw.withStaleness(maxAge, Instant.now());
        } catch (RuntimeException invalidState) {
            return new RouteCoverage(
                    normalizedRoute,
                    normalizedScope,
                    RouteCoverageStatus.FAILED,
                    0,
                    0,
                    null,
                    Instant.now(),
                    "Invalid Redis coverage state: " + invalidState.getMessage());
        }
    }

    @Override
    public void markWarming(String routeName, String scope, Duration ttl) {
        write(routeName, scope, RouteCoverageStatus.WARMING, 0, 0, null, "Warm is running", ttl);
    }

    @Override
    public void markComplete(
            String routeName, String scope, long sourceRows, long submittedRows, Duration ttl) {
        write(
                routeName,
                scope,
                RouteCoverageStatus.COMPLETE,
                sourceRows,
                submittedRows,
                Instant.now(),
                "",
                ttl);
    }

    @Override
    public void markPartial(
            String routeName,
            String scope,
            long sourceRows,
            long submittedRows,
            String detail,
            Duration ttl) {
        write(
                routeName,
                scope,
                RouteCoverageStatus.PARTIAL,
                sourceRows,
                submittedRows,
                Instant.now(),
                detail,
                ttl);
    }

    @Override
    public void markFailed(String routeName, String scope, String detail, Duration ttl) {
        write(routeName, scope, RouteCoverageStatus.FAILED, 0, 0, null, detail, ttl);
    }

    private void write(
            String routeName,
            String scope,
            RouteCoverageStatus status,
            long sourceRows,
            long submittedRows,
            Instant warmedAt,
            String detail,
            Duration ttl) {
        String normalizedRoute = requireText(routeName, "routeName");
        String normalizedScope = normalizeScope(scope);
        long safeSource = Math.max(0L, sourceRows);
        long safeSubmitted = Math.max(0L, submittedRows);
        String safeDetail = detail == null ? "" : truncate(detail, 1_024);
        Instant now = Instant.now();
        LinkedHashMap<String, String> values = LinkedHashMap.newLinkedHashMap(6);
        values.put("status", status.name());
        values.put("sourceRows", String.valueOf(safeSource));
        values.put("submittedRows", String.valueOf(safeSubmitted));
        values.put("warmedAt", warmedAt == null ? "" : warmedAt.toString());
        values.put("updatedAt", now.toString());
        values.put("detail", safeDetail);
        CoverageKey cacheKey = new CoverageKey(normalizedRoute, normalizedScope);
        String key = key(cacheKey);
        long ttlSeconds = ttl == null ? 86_400L : Math.max(60L, ttl.toSeconds());
        try (var pipe = writeJedis.pipeline()) {
            pipe.hset(key, values);
            pipe.expire(key, ttlSeconds);
            pipe.sync();
        } catch (UnsupportedOperationException fallback) {
            writeJedis.commands().hset(key, values);
            writeJedis.commands().expire(key, ttlSeconds);
        }
        cacheRead(cacheKey, new RouteCoverage(
                normalizedRoute, normalizedScope, status, safeSource, safeSubmitted, warmedAt, now, safeDetail));
    }

    private void cacheRead(CoverageKey cacheKey, RouteCoverage coverage) {
        if (readCache == null) return;
        if (readCache.size() >= MAX_CACHED_ENTRIES && !readCache.containsKey(cacheKey)) {
            readCache.clear();
        }
        readCache.put(cacheKey, new CachedCoverage(coverage, System.nanoTime() + readCacheTtlNanos));
    }

    private String key(CoverageKey cacheKey) {
        String cached = keyCache.get(cacheKey);
        if (cached != null) return cached;
        String computed = keyPrefix + encode(cacheKey.route()) + ':' + encode(cacheKey.scope());
        if (keyCache.size() < MAX_CACHED_ENTRIES) {
            keyCache.putIfAbsent(cacheKey, computed);
        }
        return computed;
    }

    private static String encode(String value) {
        return URL_ENCODER.encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }

    private static String normalizeScope(String value) {
        return value == null || value.isBlank() ? "global" : value.trim();
    }

    private static String requireText(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + " must not be blank");
        }
        return value.trim();
    }

    private static long parseLong(String value) {
        return value == null || value.isBlank() ? 0L : Long.parseLong(value);
    }

    private static Instant parseInstant(String value) {
        return value == null || value.isBlank() ? null : Instant.parse(value);
    }

    private static String truncate(String value, int maxLength) {
        return value.length() <= maxLength ? value : value.substring(0, maxLength);
    }
}
