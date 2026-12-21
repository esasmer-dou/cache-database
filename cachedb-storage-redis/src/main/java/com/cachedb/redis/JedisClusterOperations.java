package com.reactor.cachedb.redis;

import redis.clients.jedis.*;
import redis.clients.jedis.params.ScanParams;
import redis.clients.jedis.resps.ScanResult;

import java.nio.charset.StandardCharsets;
import java.util.*;

public final class JedisClusterOperations implements RedisClientOperations, RedisTrackingConnectionProvider, RedisTopologyChangeSource {
    private final JedisCluster client;
    private final java.util.concurrent.CopyOnWriteArrayList<Runnable> topologyListeners = new java.util.concurrent.CopyOnWriteArrayList<>();
    private final java.util.concurrent.Semaphore topologyListenerBudget = new java.util.concurrent.Semaphore(64);

    @Override public AutoCloseable onTopologyChange(Runnable listener) {
        Objects.requireNonNull(listener, "listener");
        if (!topologyListenerBudget.tryAcquire()) throw new IllegalStateException("Topology listener budget exceeded");
        topologyListeners.add(listener);
        var removed = new java.util.concurrent.atomic.AtomicBoolean();
        return () -> {
            if (removed.compareAndSet(false, true)) {
                topologyListeners.remove(listener); topologyListenerBudget.release();
            }
        };
    }
    @Override public void topologyChanged() {
        for (Runnable listener : topologyListeners) {
            try { listener.run(); }
            catch (RuntimeException failure) {
                System.getLogger(getClass().getName()).log(System.Logger.Level.WARNING,
                        "Topology notification failed (" + failure.getClass().getSimpleName() + ")");
            }
        }
    }

    public JedisClusterOperations(JedisCluster client) {
        this.client = Objects.requireNonNull(client, "client");
    }

    @Override public Optional<GuardedSetMembers> guardedSetMembers(
            String degradedKey, String membershipKey, int maxMembers) {
        if (redis.clients.jedis.util.JedisClusterCRC16.getSlot(degradedKey)
                != redis.clients.jedis.util.JedisClusterCRC16.getSlot(membershipKey)) {
            return Optional.empty();
        }
        return JedisPooledOperations.guardedSetMembers(this, degradedKey, membershipKey, maxMembers);
    }

    @Override public int physicalPoolCapacity() {
        var pools = client.getClusterNodes().values();
        if (pools.isEmpty()) return 2;
        int minimum = Integer.MAX_VALUE;
        for (var pool : pools) {
            int maximum = pool.getMaxTotal();
            if (maximum <= 0) throw new IllegalStateException("Point reads require finite positive maxTotal on every cluster node");
            minimum = Math.min(minimum, maximum);
        }
        return minimum;
    }

    @Override public boolean trackingClustered() { return true; }

    @Override public List<RedisTrackingNode> trackingNodes(int maximumNodes) {
        if (maximumNodes < 1 || maximumNodes > 64) throw new IllegalArgumentException("Node limit must be 1..64");
        var nodes = client.getClusterNodes();
        if (nodes.size() > maximumNodes) throw new IllegalStateException("Cluster node budget exceeded");
        var result = new ArrayList<RedisTrackingNode>();
        for (var entry : nodes.entrySet()) {
            if (result.size() >= maximumNodes) throw new IllegalStateException("Cluster node budget exceeded");
            result.add(new RedisTrackingNode(entry.getKey(), entry.getValue().getFactory()));
        }
        result.sort(java.util.Comparator.comparing(RedisTrackingNode::key));
        return List.copyOf(result);
    }

    public JedisCluster commands() {
        return client;
    }

    public boolean clustered() {
        return true;
    }

    @Override public boolean supportsBinaryTransport() {
        return true;
    }

    @Override public boolean supportsDirectHotSetZadd() {
        return true;
    }

    @Override public boolean supportsBatchUpsertPipeline() {
        return true;
    }

    @Override public Optional<List<String>> zrangeWithPayloads(String indexKey, String tombstonePrefix,
            String entityPrefix, boolean reverse, int offset, int limit) {
        return fetchOrderedPayloads(indexKey, tombstonePrefix, entityPrefix, reverse, offset, limit);
    }

    @Override public Optional<List<OrderedPayload>> orderedPayloadWindow(String indexKey, String tombstonePrefix,
            String entityPrefix, boolean reverse, int offset, int limit) {
        return fetchOrderedPayloadWindow(indexKey, tombstonePrefix, entityPrefix, reverse, offset, limit, true);
    }

    @Override public Optional<List<OrderedPayload>> orderedPayloadWindow(String indexKey, String tombstonePrefix,
            String entityPrefix, boolean reverse, int offset, int limit, boolean includeTtl) {
        return fetchOrderedPayloadWindow(indexKey, tombstonePrefix, entityPrefix, reverse, offset, limit, includeTtl);
    }

    @Override public Optional<List<OrderedBinaryPayload>> orderedBinaryPayloadWindow(String indexKey,
            String tombstonePrefix, String entityPrefix, boolean reverse, int offset, int limit, boolean includeTtl) {
        return fetchOrderedBinaryPayloadWindow(indexKey, tombstonePrefix, entityPrefix, reverse, offset, limit, includeTtl);
    }

    @Override public Object memoryInfo(String routingKey) {
        String selected = null;
        double worst = -1;
        long largestUsed = -1;
        for (var pool : client.getClusterNodes().values()) {
            try (var jedis = new Jedis(pool.getResource())) {
                Response<String> replResp;
                Response<String> memResp;
                try (Pipeline p = jedis.pipelined()) {
                    replResp = p.appendCommand(new CommandObject<>(
                            new CommandArguments(Protocol.Command.INFO).add("replication"), BuilderFactory.STRING));
                    memResp = p.appendCommand(new CommandObject<>(
                            new CommandArguments(Protocol.Command.INFO).add("memory"), BuilderFactory.STRING));
                    p.sync();
                }
                String repl = replResp.get();
                if (repl == null || !repl.contains("role:master")) continue;
                String info = memResp.get();
                if (info == null) continue;
                long used = 0, max = 0;
                int len = info.length(), start = 0;
                while (start < len) {
                    int end = info.indexOf('\n', start);
                    if (end < 0) end = len;
                    int lineEnd = (end > start && info.charAt(end - 1) == '\r') ? end - 1 : end;
                    if (info.startsWith("used_memory:", start)) {
                        used = Long.parseLong(info, start + 12, lineEnd, 10);
                    } else if (info.startsWith("maxmemory:", start)) {
                        max = Long.parseLong(info, start + 10, lineEnd, 10);
                    }
                    start = end + 1;
                }
                double pressure = max > 0 ? (double) used / max : 0;
                if (pressure > worst || (pressure == worst && used > largestUsed)) {
                    worst = pressure; largestUsed = used; selected = info;
                }
            }
        }
        if (selected == null) throw new IllegalStateException("Redis Cluster has no reachable primary");
        return selected;
    }

    @Override
    public Object serverInfo(String section, String routingKey) {
        try (var jedis =
                new Jedis(
                        client.getConnectionFromSlot(
                                redis.clients.jedis.util.JedisClusterCRC16.getSlot(routingKey)))) {
            return jedis.info(section);
        }
    }

    @Override
    public String ping(String routingKey) {
        try (var jedis =
                new Jedis(
                        client.getConnectionFromSlot(
                                redis.clients.jedis.util.JedisClusterCRC16.getSlot(routingKey)))) {
            return jedis.ping();
        }
    }

    @Override
    public long delete(String... keys) {
        if (keys.length == 0) return 0L;
        if (keys.length == 1 || allSameSlot(keys)) {
            try { return client.del(keys); }
            catch (RuntimeException failure) { RedisTopologyChangeSource.failure(this, failure); throw failure; }
        }
        Map<Integer, List<String>> groups = HashMap.newHashMap(Math.min(keys.length, 64));
        for (var key : keys)
            groups.computeIfAbsent(
                            redis.clients.jedis.util.JedisClusterCRC16.getSlot(key),
                            ignored -> new ArrayList<>())
                    .add(key);
        ClusterPipeline pipeline = client.pipelined();
        if (pipeline != null) {
            try (pipeline) {
                var responses = new ArrayList<Response<Long>>(groups.size());
                for (var group : groups.values()) {
                    responses.add(pipeline.del(group.toArray(String[]::new)));
                }
                pipeline.sync();
                long removed = 0;
                for (var resp : responses) removed += resp.get();
                return removed;
            } catch (RuntimeException failure) {
                RedisTopologyChangeSource.failure(this, failure);
                throw failure;
            }
        }
        long removed = 0;
        for (var group : groups.values()) removed += client.del(group.toArray(String[]::new));
        return removed;
    }

    public List<String> mget(String... keys) {
        if (keys.length == 0) return List.of();
        if (keys.length == 1 || allSameSlot(keys)) {
            try { return client.mget(keys); }
            catch (RuntimeException failure) { RedisTopologyChangeSource.failure(this, failure); throw failure; }
        }
        List<String> values = new ArrayList<>(Collections.nCopies(keys.length, null));
        Map<Integer, List<Integer>> groups = LinkedHashMap.newLinkedHashMap(Math.min(keys.length, 64));
        for (int i = 0; i < keys.length; i++)
            groups.computeIfAbsent(
                            redis.clients.jedis.util.JedisClusterCRC16.getSlot(keys[i]),
                            s -> new ArrayList<>())
                    .add(i);
        ClusterPipeline pipeline = client.pipelined();
        if (pipeline != null) {
            try (pipeline) {
                var groupOrder = new ArrayList<List<Integer>>(groups.size());
                var responses = new ArrayList<Response<List<String>>>(groups.size());
                for (var indices : groups.values()) {
                    String[] slotKeys = new String[indices.size()];
                    for (int i = 0; i < indices.size(); i++) slotKeys[i] = keys[indices.get(i)];
                    groupOrder.add(indices);
                    responses.add(pipeline.mget(slotKeys));
                }
                pipeline.sync();
                for (int g = 0; g < groupOrder.size(); g++) {
                    List<Integer> indices = groupOrder.get(g);
                    List<String> group = responses.get(g).get();
                    for (int i = 0; i < indices.size(); i++) values.set(indices.get(i), group.get(i));
                }
                return values;
            } catch (RuntimeException failure) {
                RedisTopologyChangeSource.failure(this, failure);
                throw failure;
            }
        }
        for (var indices : groups.values()) {
            List<String> group;
            try { group = client.mget(indices.stream().map(i -> keys[i]).toArray(String[]::new)); }
            catch (RuntimeException failure) { RedisTopologyChangeSource.failure(this, failure); throw failure; }
            for (int i = 0; i < indices.size(); i++) values.set(indices.get(i), group.get(i));
        }
        return values;
    }

    @Override
    public List<byte[]> mgetBytes(byte[]... keys) {
        if (keys.length == 0) return List.of();
        if (keys.length == 1 || allSameSlotBytes(keys)) {
            try { return client.mget(keys); }
            catch (RuntimeException failure) { RedisTopologyChangeSource.failure(this, failure); throw failure; }
        }
        List<byte[]> values = new ArrayList<>(Collections.nCopies(keys.length, null));
        Map<Integer, List<Integer>> groups = LinkedHashMap.newLinkedHashMap(Math.min(keys.length, 64));
        for (int i = 0; i < keys.length; i++) {
            groups.computeIfAbsent(
                            redis.clients.jedis.util.JedisClusterCRC16.getSlot(keys[i]),
                            s -> new ArrayList<>())
                    .add(i);
        }
        ClusterPipeline pipeline = client.pipelined();
        if (pipeline != null) {
            try (pipeline) {
                var groupOrder = new ArrayList<List<Integer>>(groups.size());
                var responses = new ArrayList<Response<List<byte[]>>>(groups.size());
                for (var indices : groups.values()) {
                    byte[][] slotKeys = new byte[indices.size()][];
                    for (int i = 0; i < indices.size(); i++) slotKeys[i] = keys[indices.get(i)];
                    groupOrder.add(indices);
                    responses.add(pipeline.mget(slotKeys));
                }
                pipeline.sync();
                for (int g = 0; g < groupOrder.size(); g++) {
                    List<Integer> indices = groupOrder.get(g);
                    List<byte[]> group = responses.get(g).get();
                    for (int i = 0; i < indices.size(); i++) values.set(indices.get(i), group.get(i));
                }
                return values;
            } catch (RuntimeException failure) {
                RedisTopologyChangeSource.failure(this, failure);
                throw failure;
            }
        }
        for (var indices : groups.values()) {
            byte[][] slotKeys = new byte[indices.size()][];
            for (int i = 0; i < indices.size(); i++) slotKeys[i] = keys[indices.get(i)];
            List<byte[]> group;
            try { group = client.mget(slotKeys); }
            catch (RuntimeException failure) { RedisTopologyChangeSource.failure(this, failure); throw failure; }
            for (int i = 0; i < indices.size(); i++) values.set(indices.get(i), group.get(i));
        }
        return values;
    }

    static boolean allSameSlot(String[] keys) {
        if (keys.length <= 1) return true;
        String first = keys[0];
        int s = first.indexOf('{');
        int e = s >= 0 ? first.indexOf('}', s + 1) : -1;
        if (e > s + 1) {
            int tagLen = e - s - 1;
            boolean allMatched = true;
            for (int i = 1; i < keys.length; i++) {
                String k = keys[i];
                int ks = k.indexOf('{');
                int ke = ks >= 0 ? k.indexOf('}', ks + 1) : -1;
                if (ke - ks - 1 != tagLen || !first.regionMatches(s + 1, k, ks + 1, tagLen)) {
                    allMatched = false;
                    break;
                }
            }
            if (allMatched) return true;
        }
        int slot = redis.clients.jedis.util.JedisClusterCRC16.getSlot(first);
        for (int i = 1; i < keys.length; i++) {
            if (redis.clients.jedis.util.JedisClusterCRC16.getSlot(keys[i]) != slot) {
                return false;
            }
        }
        return true;
    }

    private static boolean allSameSlotBytes(byte[][] keys) {
        int slot = redis.clients.jedis.util.JedisClusterCRC16.getSlot(keys[0]);
        for (int i = 1; i < keys.length; i++) {
            if (redis.clients.jedis.util.JedisClusterCRC16.getSlot(keys[i]) != slot) {
                return false;
            }
        }
        return true;
    }

    public ScanResult<String> scan(String cursor, ScanParams params) {
        var names = new ArrayList<>(client.getClusterNodes().keySet());
        Collections.sort(names);
        String node = null, redisCursor = "0";
        if (!cursor.equals("0")) {
            String[] decoded =
                    new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8)
                            .split("\n", -1);
            if (decoded.length != 2)
                throw new IllegalArgumentException("Invalid cluster scan cursor");
            node = decoded[0];
            redisCursor = decoded[1];
        }
        int start = node == null ? 0 : names.indexOf(node);
        if (start < 0) throw new IllegalStateException("Cluster topology changed; restart scan");
        for (int i = start; i < names.size(); i++) {
            try (var jedis = new Jedis(client.getClusterNodes().get(names.get(i)).getResource())) {
                if (!jedis.info("replication").contains("role:master")) continue;
                var result = jedis.scan(i == start ? redisCursor : "0", params);
                String next =
                        result.getCursor().equals("0")
                                ? (i + 1 == names.size() ? "0" : cursor(names.get(i + 1), "0"))
                                : cursor(names.get(i), result.getCursor());
                return new ScanResult<>(next, result.getResult());
            }
        }
        return new ScanResult<>("0", List.of());
    }

    private static String cursor(String node, String cursor) {
        return Base64.getUrlEncoder()
                .withoutPadding()
                .encodeToString((node + "\n" + cursor).getBytes(StandardCharsets.UTF_8));
    }

    public String functionLoad(String code) {
        return load(code, false);
    }

    public String functionLoadReplace(String code) {
        return load(code, true);
    }

    private String load(String code, boolean replace) {
        String name = null;
        for (var pool : client.getClusterNodes().values()) {
            try (var jedis = new Jedis(pool.getResource())) {
                if (!jedis.info("replication").contains("role:master")) continue;
                name = replace ? jedis.functionLoadReplace(code) : jedis.functionLoad(code);
            }
        }
        if (name == null) throw new IllegalStateException("Redis Cluster has no reachable primary");
        return name;
    }
}
