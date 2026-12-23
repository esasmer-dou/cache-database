package com.reactor.cachedb.redis;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import redis.clients.jedis.JedisCluster;
import redis.clients.jedis.JedisPooled;
import redis.clients.jedis.UnifiedJedis;
import redis.clients.jedis.exceptions.JedisAccessControlException;
import redis.clients.jedis.exceptions.JedisNoScriptException;

/**
 * Thread-safe, reflection-free SHA-1 script digest cache that routes {@code EVAL} calls through
 * {@code EVALSHA} for real {@link JedisPooled} and {@link JedisCluster} transports while falling
 * back transparently on {@code NOSCRIPT} or ACL {@code EVALSHA} denial.
 */
final class RedisScriptCache {
    private static final int MAX_CACHED_SCRIPTS = 512;
    private static final MessageDigest SHA1_PROTOTYPE = createSha1();
    private static final Map<String, String> SHA1_BY_SCRIPT = new ConcurrentHashMap<>(64);

    private RedisScriptCache() {}

    private static MessageDigest createSha1() {
        try {
            return MessageDigest.getInstance("SHA-1");
        } catch (NoSuchAlgorithmException impossible) {
            throw new ExceptionInInitializerError(impossible);
        }
    }

    private static final int CLUSTER_SUPPORT_CACHE_SLOTS = 16;
    private static final int CLUSTER_SUPPORT_CACHE_MASK = CLUSTER_SUPPORT_CACHE_SLOTS - 1;
    private static final java.util.concurrent.atomic.AtomicReferenceArray<java.lang.ref.WeakReference<JedisCluster>>
            VERIFIED_CLUSTERS = new java.util.concurrent.atomic.AtomicReferenceArray<>(CLUSTER_SUPPORT_CACHE_SLOTS);

    static boolean supportsEvalsha(UnifiedJedis client) {
        if (client != null && client.getClass() == JedisPooled.class) {
            var pool = ((JedisPooled) client).getPool();
            return pool != null && pool.getClass() == redis.clients.jedis.ConnectionPool.class;
        }
        if (client != null && client.getClass() == JedisCluster.class) {
            JedisCluster cluster = (JedisCluster) client;
            int slot = System.identityHashCode(cluster) & CLUSTER_SUPPORT_CACHE_MASK;
            var cached = VERIFIED_CLUSTERS.getOpaque(slot);
            if (cached != null && cached.get() == cluster) {
                return true;
            }
            var nodes = cluster.getClusterNodes();
            if (nodes != null && !nodes.isEmpty()) {
                VERIFIED_CLUSTERS.setRelease(slot, new java.lang.ref.WeakReference<>(cluster));
                return true;
            }
            return false;
        }
        return false;
    }

    static String computeSha1Hex(String value) {
        MessageDigest md;
        try {
            md = (MessageDigest) SHA1_PROTOTYPE.clone();
        } catch (CloneNotSupportedException fallback) {
            md = createSha1();
        }
        return HexFormat.of().formatHex(md.digest(value.getBytes(StandardCharsets.UTF_8)));
    }

    static String sha1Hex(String script) {
        String cached = SHA1_BY_SCRIPT.get(script);
        if (cached != null) {
            return cached;
        }
        String computed = computeSha1Hex(script);
        if (SHA1_BY_SCRIPT.size() < MAX_CACHED_SCRIPTS) {
            SHA1_BY_SCRIPT.putIfAbsent(script, computed);
        }
        return computed;
    }

    static Object eval(UnifiedJedis client, String script, List<String> keys, List<String> args) {
        if (!supportsEvalsha(client)) {
            return client.eval(script, keys, args);
        }
        String sha1 = sha1Hex(script);
        try {
            return client.evalsha(sha1, keys, args);
        } catch (JedisNoScriptException missing) {
            return client.eval(script, keys, args);
        } catch (JedisAccessControlException denied) {
            if (isEvalshaCommandDenied(denied)) {
                return client.eval(script, keys, args);
            }
            throw denied;
        }
    }

    static Object eval(UnifiedJedis client, String script, int keyCount, String... params) {
        if (!supportsEvalsha(client)) {
            return client.eval(script, keyCount, params);
        }
        String sha1 = sha1Hex(script);
        try {
            return client.evalsha(sha1, keyCount, params);
        } catch (JedisNoScriptException missing) {
            return client.eval(script, keyCount, params);
        } catch (JedisAccessControlException denied) {
            if (isEvalshaCommandDenied(denied)) {
                return client.eval(script, keyCount, params);
            }
            throw denied;
        }
    }

    private static boolean isEvalshaCommandDenied(JedisAccessControlException denied) {
        String msg = denied.getMessage();
        return msg != null && msg.toLowerCase(java.util.Locale.ROOT).contains("evalsha");
    }
}
