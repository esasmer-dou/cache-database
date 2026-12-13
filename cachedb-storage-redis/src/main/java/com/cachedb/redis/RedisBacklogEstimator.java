package com.reactor.cachedb.redis;

import com.reactor.cachedb.core.config.WriteBehindConfig;

import redis.clients.jedis.JedisPooled;

import java.util.Map;

public final class RedisBacklogEstimator {

    private RedisBacklogEstimator() {}

    public static long estimateWriteBehindBacklog(
            JedisPooled jedis, RedisKeyStrategy keyStrategy, WriteBehindConfig writeBehindConfig) {
        return estimateWriteBehindBacklog(
                JedisPooledOperations.of(jedis), keyStrategy, writeBehindConfig);
    }

    public static long estimateWriteBehindBacklog(
            RedisClientOperations jedis,
            RedisKeyStrategy keyStrategy,
            WriteBehindConfig writeBehindConfig) {
        if (keyStrategy instanceof ClusterHashTagKeyStrategy cluster
                && cluster.namespaceSharded()) {
            var namespaces = cluster.namespaces();
            var streams = writeBehindConfig.activeStreamKeys();
            boolean durable = writeBehindConfig.durableCompactionEnabled();
            var pipe = openPipelineQuietly(jedis);
            if (pipe != null) {
                var streamResps = new java.util.ArrayList<java.util.List<redis.clients.jedis.Response<Long>>>(namespaces.size());
                var statsResps = durable
                        ? new java.util.ArrayList<redis.clients.jedis.Response<Map<String, String>>>(namespaces.size())
                        : null;
                try (pipe) {
                    for (String namespace : namespaces) {
                        var nsStreams = new java.util.ArrayList<redis.clients.jedis.Response<Long>>(streams.size());
                        for (String stream : streams) {
                            nsStreams.add(pipe.xlen(cluster.writeStreamKey(stream, namespace)));
                        }
                        streamResps.add(nsStreams);
                        if (statsResps != null) {
                            statsResps.add(pipe.hgetAll(cluster.compactionStatsKey(namespace)));
                        }
                    }
                    pipe.sync();
                    long total = 0L;
                    for (int i = 0; i < namespaces.size(); i++) {
                        long streamCount = 0L;
                        for (var resp : streamResps.get(i)) {
                            streamCount += safePipelineLong(resp);
                        }
                        if (statsResps != null) {
                            Map<String, String> stats = safePipelineMap(statsResps.get(i));
                            if (!stats.isEmpty()) {
                                total += Math.max(parseLong(stats.get("pendingCount")), streamCount);
                                continue;
                            }
                        }
                        total += streamCount;
                    }
                    return total;
                } catch (RuntimeException ignored) {
                    // Fall back to direct commands if pipeline is unsupported.
                }
            }
            long total = 0;
            for (String namespace : namespaces) {
                long streamCount = 0;
                for (String stream : streams) {
                    streamCount +=
                            safeStreamLength(jedis, cluster.writeStreamKey(stream, namespace));
                }
                if (durable) {
                    Map<String, String> stats =
                            safeStats(jedis, cluster.compactionStatsKey(namespace));
                    if (!stats.isEmpty()) {
                        // Atomic envelopes share the streams but are not compaction-stat entries.
                        total += Math.max(parseLong(stats.get("pendingCount")), streamCount);
                        continue;
                    }
                }
                total += streamCount;
            }
            return total;
        }
        return estimateWriteBehindBacklog(
                jedis,
                keyStrategy,
                writeBehindConfig.activeStreamKeys(),
                writeBehindConfig.durableCompactionEnabled());
    }

    public static long estimateWriteBehindBacklog(
            JedisPooled jedis,
            RedisKeyStrategy keyStrategy,
            java.util.List<String> activeStreamKeys,
            boolean durableCompactionEnabled) {
        return estimateWriteBehindBacklog(
                JedisPooledOperations.of(jedis),
                keyStrategy,
                activeStreamKeys,
                durableCompactionEnabled);
    }

    public static long estimateWriteBehindBacklog(
            RedisClientOperations jedis,
            RedisKeyStrategy keyStrategy,
            java.util.List<String> activeStreamKeys,
            boolean durableCompactionEnabled) {
        if (durableCompactionEnabled) {
            if (keyStrategy instanceof ClusterHashTagKeyStrategy cluster
                    && cluster.namespaceSharded()) {
                long pendingCount = pendingCount(jedis, keyStrategy);
                if (pendingCount > 0L) {
                    return pendingCount;
                }
            } else {
                Map<String, String> stats = safeStats(jedis, keyStrategy);
                if (!stats.isEmpty()) {
                    return parseLong(stats.get("pendingCount"));
                }
            }
        }

        if (activeStreamKeys.size() > 1) {
            var pipe = openPipelineQuietly(jedis);
            if (pipe != null) {
                var resps = new java.util.ArrayList<redis.clients.jedis.Response<Long>>(activeStreamKeys.size());
                try (pipe) {
                    for (String streamKey : activeStreamKeys) {
                        resps.add(pipe.xlen(streamKey));
                    }
                    pipe.sync();
                    long total = 0L;
                    for (var resp : resps) {
                        total += safePipelineLong(resp);
                    }
                    return total;
                } catch (RuntimeException ignored) {
                    // Fall back to serial xlen.
                }
            }
        }
        long total = 0L;
        for (String streamKey : activeStreamKeys) {
            total += safeStreamLength(jedis, streamKey);
        }
        return total;
    }

    private static redis.clients.jedis.AbstractPipeline openPipelineQuietly(RedisClientOperations jedis) {
        try {
            return jedis.pipeline();
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private static long safePipelineLong(redis.clients.jedis.Response<Long> resp) {
        try {
            Long value = resp.get();
            return value == null ? 0L : Math.max(0L, value);
        } catch (RuntimeException ignored) {
            return 0L;
        }
    }

    private static Map<String, String> safePipelineMap(
            redis.clients.jedis.Response<Map<String, String>> resp) {
        try {
            Map<String, String> value = resp.get();
            return value == null ? Map.of() : value;
        } catch (RuntimeException ignored) {
            return Map.of();
        }
    }

    public static long pendingCount(JedisPooled jedis, RedisKeyStrategy keyStrategy) {
        return pendingCount(JedisPooledOperations.of(jedis), keyStrategy);
    }

    public static long pendingCount(RedisClientOperations jedis, RedisKeyStrategy keyStrategy) {
        if (keyStrategy instanceof ClusterHashTagKeyStrategy cluster
                && cluster.namespaceSharded()) {
            long total = 0;
            for (String namespace : cluster.namespaces())
                total +=
                        parseLong(
                                safeStats(jedis, cluster.compactionStatsKey(namespace))
                                        .get("pendingCount"));
            return total;
        }
        return parseLong(safeStats(jedis, keyStrategy).get("pendingCount"));
    }

    private static Map<String, String> safeStats(JedisPooled jedis, RedisKeyStrategy keyStrategy) {
        return safeStats(JedisPooledOperations.of(jedis), keyStrategy);
    }

    private static Map<String, String> safeStats(
            RedisClientOperations jedis, RedisKeyStrategy keyStrategy) {
        return safeStats(jedis, keyStrategy.compactionStatsKey());
    }

    private static Map<String, String> safeStats(RedisClientOperations jedis, String statsKey) {
        try {
            return jedis.commands().hgetAll(statsKey);
        } catch (RuntimeException exception) {
            return Map.of();
        }
    }

    private static long safeStreamLength(JedisPooled jedis, String streamKey) {
        return safeStreamLength(JedisPooledOperations.of(jedis), streamKey);
    }

    private static long safeStreamLength(RedisClientOperations jedis, String streamKey) {
        try {
            return jedis.commands().xlen(streamKey);
        } catch (RuntimeException exception) {
            return 0L;
        }
    }

    private static long parseLong(String value) {
        if (value == null || value.isBlank()) {
            return 0L;
        }
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException exception) {
            return 0L;
        }
    }
}
