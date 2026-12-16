package com.reactor.cachedb.redis;

import com.reactor.cachedb.core.model.WriteDependency;
import com.reactor.cachedb.core.model.WriteReceipt;

import redis.clients.jedis.JedisPooled;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Objects;

/** Shared, monotonic SQL-durability markers written by write-behind workers. */
public final class RedisDurabilityTracker {
    public boolean awaitBatch(com.reactor.cachedb.core.api.CacheWriteBatchReceipt receipt, Duration timeout) {
        if (receipt.dependencies().isEmpty()) throw new IllegalArgumentException("Batch receipt has no durability dependencies");
        if (receipt.dependencies().size() > 100) throw new IllegalArgumentException("Batch exceeds 100 dependencies");
        var receipts = new java.util.ArrayList<WriteReceipt<?, ?>>(receipt.dependencies().size());
        for (var dependency : receipt.dependencies()) receipts.add(new WriteReceipt<>(null,
                dependency.id(), dependency.redisNamespace(), com.reactor.cachedb.core.model.OperationType.UPSERT,
                dependency.version(), java.time.Instant.EPOCH));
        return awaitAll(receipts, timeout, null);
    }

    private static final String ADVANCE_SCRIPT =
            """
            local current = tonumber(redis.call('GET', KEYS[1]) or '0')
            local candidate = tonumber(ARGV[1])
            if candidate > current then
                redis.call('SET', KEYS[1], tostring(candidate))
                return candidate
            end
            return current
            """;

    private static final String ADVANCE_BATCH_SCRIPT =
            """
            local total = #KEYS
            local chunk = 256
            local pos = 1
            while pos <= total do
                local stop = pos + chunk - 1
                if stop > total then stop = total end
                local cur = redis.call('MGET', unpack(KEYS, pos, stop))
                local updates = {}
                local u = 0
                for i = pos, stop do
                    local current = tonumber(cur[i - pos + 1] or '0')
                    local candidate = tonumber(ARGV[i])
                    if candidate > current then
                        u = u + 1
                        updates[u] = KEYS[i]
                        u = u + 1
                        updates[u] = tostring(candidate)
                    end
                end
                if u > 0 then
                    redis.call('MSET', unpack(updates))
                end
                pos = stop + 1
            end
            return total
            """;

    private final RedisClientOperations jedis;
    private final RedisKeyStrategy keyStrategy;

    public RedisDurabilityTracker(JedisPooled jedis, RedisKeyStrategy keyStrategy) {
        this(JedisPooledOperations.of(jedis), keyStrategy);
    }

    public RedisDurabilityTracker(RedisClientOperations jedis, RedisKeyStrategy keyStrategy) {
        this.jedis = Objects.requireNonNull(jedis, "jedis");
        this.keyStrategy = Objects.requireNonNull(keyStrategy, "keyStrategy");
    }

    public long advance(String namespace, Object id, long version) {
        if (version <= 0) {
            throw new IllegalArgumentException("version must be greater than zero");
        }
        Object result =
                jedis.eval(
                        ADVANCE_SCRIPT,
                        List.of(keyStrategy.durabilityKey(namespace, id)),
                        List.of(String.valueOf(version)));
        long advanced = result instanceof Number number
                ? number.longValue()
                : Long.parseLong(String.valueOf(result));
        LocalDurabilitySignals.advance(jedis.commands(), keyStrategy.durabilityKey(namespace, id), advanced);
        return advanced;
    }

    public void advanceBatch(String namespace, List<?> ids, List<Long> versions) {
        if (ids == null || ids.isEmpty()) {
            return;
        }
        if (versions == null || versions.size() != ids.size()) {
            throw new IllegalArgumentException("versions must align with ids");
        }
        if (ids.size() > 10_000) throw new IllegalArgumentException("At most 10000 durability advances per batch");
        ArrayList<String> keys = new ArrayList<>(ids.size());
        for (int index = 0; index < ids.size(); index++) {
            keys.add(keyStrategy.durabilityKey(namespace, ids.get(index)));
        }
        advanceBatchKeys(keys, versions);
    }

    /** Multi-namespace batched durability advance executed in 1 RTT (or 1 pipelined batch across Cluster slots). */
    void advanceBatchKeys(List<String> keys, List<Long> versions) {
        if (keys == null || keys.isEmpty()) {
            return;
        }
        if (versions == null || versions.size() != keys.size()) {
            throw new IllegalArgumentException("versions must align with keys");
        }
        if (keys.size() > 10_000) throw new IllegalArgumentException("At most 10000 durability advances per batch");
        ArrayList<String> args = new ArrayList<>(keys.size());
        for (int index = 0; index < keys.size(); index++) {
            Long version = versions.get(index);
            if (version == null || version <= 0) {
                throw new IllegalArgumentException("versions must be greater than zero");
            }
            args.add(String.valueOf(version));
        }
        if (jedis.clustered()) {
            // Group by Cluster CRC16 slot so same-slot ({namespace}) keys execute in 1 batched MGET/MSET EVALSHA.
            java.util.LinkedHashMap<Integer, ArrayList<Integer>> bySlot = new java.util.LinkedHashMap<>(4);
            for (int i = 0; i < keys.size(); i++) {
                int slot = redis.clients.jedis.util.JedisClusterCRC16.getSlot(keys.get(i));
                bySlot.computeIfAbsent(slot, ignored -> new ArrayList<>()).add(i);
            }
            if (bySlot.size() == 1) {
                jedis.eval(ADVANCE_BATCH_SCRIPT, keys, args);
            } else {
                boolean useEvalsha = RedisScriptCache.supportsEvalsha(jedis.commands());
                String batchSha1 = useEvalsha ? RedisScriptCache.sha1Hex(ADVANCE_BATCH_SCRIPT) : null;
                String singleSha1 = useEvalsha ? RedisScriptCache.sha1Hex(ADVANCE_SCRIPT) : null;
                ArrayList<List<String>> slotKeyLists = new ArrayList<>(bySlot.size());
                ArrayList<List<String>> slotArgLists = new ArrayList<>(bySlot.size());
                ArrayList<redis.clients.jedis.Response<Object>> responses = new ArrayList<>(bySlot.size());
                try (var pipeline = jedis.pipeline()) {
                    for (ArrayList<Integer> indices : bySlot.values()) {
                        int n = indices.size();
                        ArrayList<String> sk = new ArrayList<>(n);
                        ArrayList<String> sa = new ArrayList<>(n);
                        for (int j = 0; j < n; j++) {
                            int idx = indices.get(j);
                            sk.add(keys.get(idx));
                            sa.add(args.get(idx));
                        }
                        slotKeyLists.add(sk);
                        slotArgLists.add(sa);
                        String script = n == 1 ? ADVANCE_SCRIPT : ADVANCE_BATCH_SCRIPT;
                        String sha1 = n == 1 ? singleSha1 : batchSha1;
                        responses.add(
                                useEvalsha
                                        ? pipeline.evalsha(sha1, sk, sa)
                                        : pipeline.eval(script, sk, sa));
                    }
                    pipeline.sync();
                }
                if (useEvalsha) {
                    for (int i = 0; i < responses.size(); i++) {
                        try {
                            responses.get(i).get();
                        } catch (redis.clients.jedis.exceptions.JedisNoScriptException
                                | redis.clients.jedis.exceptions.JedisAccessControlException fallback) {
                            List<String> sk = slotKeyLists.get(i);
                            String script = sk.size() == 1 ? ADVANCE_SCRIPT : ADVANCE_BATCH_SCRIPT;
                            jedis.eval(script, sk, slotArgLists.get(i));
                        }
                    }
                }
            }
        } else jedis.eval(ADVANCE_BATCH_SCRIPT, keys, args);
        for (int index = 0; index < keys.size(); index++)
            LocalDurabilitySignals.advance(jedis.commands(), keys.get(index), versions.get(index));
    }

    public boolean isDurable(WriteDependency dependency) {
        Objects.requireNonNull(dependency, "dependency");
        return durableVersion(dependency.redisNamespace(), dependency.id()) >= dependency.version();
    }

    public boolean isDurable(WriteReceipt<?, ?> receipt) {
        Objects.requireNonNull(receipt, "receipt");
        return durableVersion(receipt.redisNamespace(), receipt.id()) >= receipt.version();
    }

    public boolean areDurable(Collection<? extends WriteReceipt<?, ?>> receipts) {
        if (receipts == null || receipts.isEmpty()) {
            return true;
        }
        ArrayList<WriteReceipt<?, ?>> ordered = new ArrayList<>(receipts.size());
        ArrayList<String> keys = new ArrayList<>(receipts.size());
        for (WriteReceipt<?, ?> receipt : receipts) {
            if (receipt == null) {
                continue;
            }
            ordered.add(receipt);
            keys.add(keyStrategy.durabilityKey(receipt.redisNamespace(), receipt.id()));
        }
        if (ordered.isEmpty()) {
            return true;
        }
        List<String> durableVersions = jedis.mget(keys.toArray(String[]::new));
        for (int index = 0; index < ordered.size(); index++) {
            if (parseVersion(durableVersions.get(index)) < ordered.get(index).version()) {
                return false;
            }
        }
        return true;
    }

    public long durableVersion(String namespace, Object id) {
        return parseVersion(jedis.commands().get(keyStrategy.durabilityKey(namespace, id)));
    }

    public boolean areDurableDependencies(Collection<WriteDependency> dependencies) {
        Objects.requireNonNull(dependencies, "dependencies");
        if (dependencies.isEmpty() || dependencies.size() > 1_000)
            throw new IllegalArgumentException("Expected 1..1000 durability dependencies");
        var ordered = List.copyOf(dependencies);
        String[] keys =
                ordered.stream()
                        .map(
                                dependency ->
                                        keyStrategy.durabilityKey(
                                                dependency.redisNamespace(), dependency.id()))
                        .toArray(String[]::new);
        var versions = jedis.mget(keys);
        for (int i = 0; i < ordered.size(); i++)
            if (parseVersion(versions.get(i)) < ordered.get(i).version()) return false;
        return true;
    }

    public boolean await(WriteReceipt<?, ?> receipt, Duration timeout, Duration pollInterval) {
        Objects.requireNonNull(receipt, "receipt");
        Duration effectiveTimeout = timeout == null ? Duration.ofSeconds(30) : timeout;
        if (effectiveTimeout.isNegative() || effectiveTimeout.isZero()) {
            return isDurable(receipt);
        }
        try (var waiter = LocalDurabilitySignals.register(jedis.commands(),
                keyStrategy.durabilityKey(receipt.redisNamespace(), receipt.id()), receipt.version())) {
            return awaitSignal(waiter.future(), () -> isDurable(receipt), effectiveTimeout, pollInterval);
        }
    }

    public boolean awaitAll(
            Collection<? extends WriteReceipt<?, ?>> receipts,
            Duration timeout,
            Duration pollInterval) {
        Duration effectiveTimeout = timeout == null ? Duration.ofSeconds(30) : timeout;
        if (effectiveTimeout.isNegative() || effectiveTimeout.isZero()) {
            return areDurable(receipts);
        }
        if (receipts == null || receipts.isEmpty()) return true;
        if (receipts.size() > 16_384) throw new IllegalArgumentException("Too many durability receipts");
        var registrations = new ArrayList<LocalDurabilitySignals.Registration>();
        try {
            for (var receipt : receipts) if (receipt != null)
                registrations.add(LocalDurabilitySignals.register(jedis.commands(),
                        keyStrategy.durabilityKey(receipt.redisNamespace(), receipt.id()), receipt.version()));
            var signal = java.util.concurrent.CompletableFuture.allOf(registrations.stream()
                    .map(LocalDurabilitySignals.Registration::future).toArray(java.util.concurrent.CompletableFuture[]::new));
            return awaitSignal(signal, () -> areDurable(receipts), effectiveTimeout, pollInterval);
        } finally {
            registrations.forEach(LocalDurabilitySignals.Registration::close);
        }
    }

    private boolean awaitSignal(java.util.concurrent.CompletableFuture<?> signal,
            java.util.function.BooleanSupplier durable, Duration timeout, Duration pollInterval) {
        long timeoutNanos = timeout.toNanos();
        if (timeoutNanos > java.util.concurrent.TimeUnit.MINUTES.toNanos(5))
            throw new IllegalArgumentException("Durability timeout exceeds five minutes");
        long deadline = System.nanoTime() + timeoutNanos;
        long cap = pollInterval == null ? 25 : Math.max(1, pollInterval.toMillis());
        long delay = Math.min(2, cap);
        while (true) {
            if (durable.getAsBoolean()) return true;
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) return false;
            try {
                signal.get(Math.min(remaining, java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(delay)),
                        java.util.concurrent.TimeUnit.NANOSECONDS);
                if (signal.isDone()) signal = new java.util.concurrent.CompletableFuture<>();
            } catch (java.util.concurrent.TimeoutException expected) {
                delay = Math.min(cap, delay < 8 ? delay * 2 : (delay < 15 ? 15 : (delay < 25 ? 25 : delay * 2)));
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return false;
            } catch (java.util.concurrent.ExecutionException failure) {
                throw new IllegalStateException("Durability signal failed", failure.getCause());
            }
        }
    }

    private long parseVersion(String value) {
        if (value == null || value.isBlank()) {
            return 0L;
        }
        try {
            return Math.max(0L, Long.parseLong(value));
        } catch (NumberFormatException ignored) {
            return 0L;
        }
    }
}
