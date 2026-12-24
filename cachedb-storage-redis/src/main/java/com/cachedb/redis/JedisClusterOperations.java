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

    @Override public Optional<List<String>> zrangeWithPayloads(String indexKey, String tombstonePrefix,
            String entityPrefix, boolean reverse, int offset, int limit, boolean emptyOnMissing) {
        return fetchOrderedPayloads(indexKey, tombstonePrefix, entityPrefix, reverse, offset, limit, emptyOnMissing);
    }

    @Override public Optional<List<OrderedPayload>> orderedPayloadWindow(String indexKey, String tombstonePrefix,
            String entityPrefix, boolean reverse, int offset, int limit) {
        return fetchOrderedPayloadWindow(indexKey, tombstonePrefix, entityPrefix, reverse, offset, limit, true);
    }

    @Override public Optional<List<OrderedPayload>> orderedPayloadWindow(String indexKey, String tombstonePrefix,
            String entityPrefix, boolean reverse, int offset, int limit, boolean includeTtl) {
        return fetchOrderedPayloadWindow(indexKey, tombstonePrefix, entityPrefix, reverse, offset, limit, includeTtl);
    }

    @Override public Optional<List<OrderedPayload>> orderedPayloadWindow(String indexKey, String tombstonePrefix,
            String entityPrefix, String degradedKey, boolean reverse, int offset, int limit, boolean includeTtl) {
        return fetchOrderedPayloadWindow(indexKey, tombstonePrefix, entityPrefix, degradedKey, reverse, offset, limit, includeTtl, false);
    }

    @Override public Optional<List<OrderedBinaryPayload>> orderedBinaryPayloadWindow(String indexKey,
            String tombstonePrefix, String entityPrefix, boolean reverse, int offset, int limit, boolean includeTtl) {
        return fetchOrderedBinaryPayloadWindow(indexKey, tombstonePrefix, entityPrefix, reverse, offset, limit, includeTtl);
    }

    @Override public Optional<List<OrderedBinaryPayload>> orderedBinaryPayloadWindow(String indexKey,
            String tombstonePrefix, String entityPrefix, String degradedKey, boolean reverse, int offset, int limit, boolean includeTtl) {
        return fetchOrderedBinaryPayloadWindow(indexKey, tombstonePrefix, entityPrefix, degradedKey, reverse, offset, limit, includeTtl);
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

    @Override
    public boolean supportsUnownedIndexCounts() {
        return true;
    }

    @Override
    public java.util.OptionalLong aggregateIndexCounts(
            int candidates,
            java.util.function.IntFunction<IndexReadKeys> windows,
            String tenant) {
        var batches = aggregateIndexBatches(candidates, windows, tenant, "*", true);
        if (batches.isEmpty()) {
            return java.util.OptionalLong.empty();
        }
        long total = 0L;
        for (IndexAggregateBatch batch : batches.get()) {
            total += batch.count();
        }
        return java.util.OptionalLong.of(total);
    }

    @Override
    public Optional<List<IndexAggregateBatch>> aggregateIndexBatches(
            int candidates,
            java.util.function.IntFunction<IndexReadKeys> windows,
            String tenant,
            String field,
            boolean countOnly) {
        if (candidates <= 512) {
            return Optional.empty();
        }
        int windowCount = (candidates - 1) / 512 + 1;
        if (windowCount > 256) {
            return Optional.empty();
        }
        ArrayList<IndexReadCommand> cmds = new ArrayList<>(windowCount);
        int[] sizes = new int[windowCount];
        for (int start = 0, w = 0; start < candidates; start += 512, w++) {
            var window = Objects.requireNonNull(windows.apply(start), "aggregate window");
            int expected = Math.min(512, candidates - start);
            sizes[w] = expected;
            var cmd = RedisClientOperations.indexAggregateCommand(
                    window.entities(), window.tombstones(), window.indexMetadata(), window.owners(),
                    tenant, field, countOnly);
            if (!allSameSlotList(cmd.keys())) {
                return Optional.empty();
            }
            cmds.add(cmd);
        }
        ClusterPipeline pipe = client.pipelined();
        if (pipe == null) {
            return Optional.empty();
        }
        List<Object> rawReplies = executeClusterPipelinedIndexEvals(pipe, cmds);
        if (rawReplies == null) {
            return Optional.empty();
        }
        ArrayList<IndexAggregateBatch> out = new ArrayList<>(windowCount);
        for (int w = 0; w < windowCount; w++) {
            out.add(RedisClientOperations.parseIndexAggregateResponse(rawReplies.get(w), sizes[w], countOnly).orElseThrow());
        }
        return Optional.of(out);
    }

    @Override
    public Optional<List<FacetIndexBatch>> facetIndexBatches(
            int candidates,
            java.util.function.IntFunction<IndexReadKeys> windows,
            String tenant,
            String groupField,
            String valueField) {
        int rowsPerBatch = valueField == null ? 512 : 256;
        if (candidates <= rowsPerBatch) {
            return Optional.empty();
        }
        int windowCount = (candidates - 1) / rowsPerBatch + 1;
        if (windowCount > 256) {
            return Optional.empty();
        }
        ArrayList<IndexReadCommand> cmds = new ArrayList<>(windowCount);
        int[] sizes = new int[windowCount];
        for (int start = 0, w = 0; start < candidates; start += rowsPerBatch, w++) {
            var window = Objects.requireNonNull(windows.apply(start), "facet window");
            int expected = Math.min(rowsPerBatch, candidates - start);
            sizes[w] = expected;
            var cmd = RedisClientOperations.facetIndexCommand(
                    window.entities(), window.tombstones(), window.indexMetadata(), window.owners(),
                    tenant, groupField, valueField, 0);
            if (!allSameSlotList(cmd.keys())) {
                return Optional.empty();
            }
            cmds.add(cmd);
        }
        ClusterPipeline pipe = client.pipelined();
        if (pipe == null) {
            return Optional.empty();
        }
        List<Object> rawReplies = executeClusterPipelinedIndexEvals(pipe, cmds);
        if (rawReplies == null) {
            return Optional.empty();
        }
        ArrayList<FacetIndexBatch> out = new ArrayList<>(windowCount);
        for (int w = 0; w < windowCount; w++) {
            out.add(RedisClientOperations.parseFacetIndexResponse(
                    rawReplies.get(w), sizes[w], valueField, 16L * 1024 * 1024).orElseThrow());
        }
        return Optional.of(out);
    }

    @Override
    public FacetPhaseResult<FacetIndexCounts> facetIndexCountsPhase(
            int candidates,
            java.util.function.IntFunction<IndexReadKeys> windows,
            String tenant,
            String groupField) {
        if (candidates <= 512) {
            return FacetPhaseResult.declined(FacetPhaseDecline.UNSUPPORTED);
        }
        int windowCount = (candidates - 1) / 512 + 1;
        if (windowCount > 256) {
            return FacetPhaseResult.declined(FacetPhaseDecline.UNSUPPORTED);
        }
        ArrayList<IndexReadCommand> cmds = new ArrayList<>(windowCount);
        int[] sizes = new int[windowCount];
        for (int start = 0, w = 0; start < candidates; start += 512, w++) {
            var window = Objects.requireNonNull(windows.apply(start), "facet window");
            int expected = Math.min(512, candidates - start);
            sizes[w] = expected;
            var cmd = RedisClientOperations.facetIndexCommand(
                    window.entities(), window.tombstones(), window.indexMetadata(), window.owners(),
                    tenant, groupField, null, 16L * 1024 * 1024, true);
            if (!allSameSlotList(cmd.keys())) {
                return FacetPhaseResult.declined(FacetPhaseDecline.UNSUPPORTED);
            }
            cmds.add(cmd);
        }
        ClusterPipeline pipe = client.pipelined();
        if (pipe == null) {
            return FacetPhaseResult.declined(FacetPhaseDecline.UNSUPPORTED);
        }
        List<Object> rawReplies = executeClusterPipelinedIndexEvals(pipe, cmds);
        if (rawReplies == null) {
            return FacetPhaseResult.declined(FacetPhaseDecline.UNSUPPORTED);
        }
        ArrayList<FacetIndexCounts> out = new ArrayList<>(windowCount);
        for (int w = 0; w < windowCount; w++) {
            Object reply = rawReplies.get(w);
            if (reply instanceof List<?> list && !list.isEmpty()
                    && "cachedb-facet-phase-budget-v1".equals(list.get(0))) {
                return FacetPhaseResult.declined(FacetPhaseDecline.SOFT_BYTE_BUDGET);
            }
            out.add(RedisClientOperations.parseFacetIndexCounts(reply, sizes[w], 16L * 1024 * 1024));
        }
        return FacetPhaseResult.available(out);
    }

    private List<Object> executeClusterPipelinedIndexEvals(
            ClusterPipeline initialPipe, List<IndexReadCommand> cmds) {
        int n = cmds.size();
        String sha = RedisScriptCache.sha1Hex(cmds.get(0).script());
        boolean useSha = RedisScriptCache.supportsEvalsha(client);
        ArrayList<Response<Object>> responses = new ArrayList<>(n);
        try (ClusterPipeline pipe = initialPipe) {
            for (int i = 0; i < n; i++) {
                IndexReadCommand cmd = cmds.get(i);
                responses.add(useSha
                        ? pipe.evalsha(sha, cmd.keys(), cmd.arguments())
                        : pipe.eval(cmd.script(), cmd.keys(), cmd.arguments()));
            }
            pipe.sync();
        } catch (RuntimeException failure) {
            RedisTopologyChangeSource.failure(this, failure);
            return null;
        }
        Object[] replies = new Object[n];
        ArrayList<Integer> retryIndices = null;
        for (int i = 0; i < n; i++) {
            try {
                replies[i] = responses.get(i).get();
            } catch (redis.clients.jedis.exceptions.JedisNoScriptException missing) {
                if (retryIndices == null) retryIndices = new ArrayList<>();
                retryIndices.add(i);
            } catch (redis.clients.jedis.exceptions.JedisAccessControlException denied) {
                String msg = denied.getMessage();
                if (msg != null && msg.toLowerCase(java.util.Locale.ROOT).contains("evalsha")) {
                    if (retryIndices == null) retryIndices = new ArrayList<>();
                    retryIndices.add(i);
                } else {
                    return null;
                }
            } catch (RuntimeException failure) {
                RedisTopologyChangeSource.failure(this, failure);
                throw failure;
            }
        }
        if (retryIndices != null) {
            ClusterPipeline retryPipe = client.pipelined();
            if (retryPipe == null) {
                return null;
            }
            ArrayList<Response<Object>> retryResps = new ArrayList<>(retryIndices.size());
            try (ClusterPipeline pipe = retryPipe) {
                for (int idx : retryIndices) {
                    IndexReadCommand cmd = cmds.get(idx);
                    retryResps.add(pipe.eval(cmd.script(), cmd.keys(), cmd.arguments()));
                }
                pipe.sync();
            } catch (RuntimeException failure) {
                RedisTopologyChangeSource.failure(this, failure);
                throw failure;
            }
            for (int j = 0; j < retryIndices.size(); j++) {
                replies[retryIndices.get(j)] = retryResps.get(j).get();
            }
        }
        return Arrays.asList(replies);
    }

    static boolean allSameSlotList(List<String> keys) {
        int n = keys.size();
        if (n <= 1) return true;
        String first = keys.get(0);
        int s = first.indexOf('{');
        int e = s >= 0 ? first.indexOf('}', s + 1) : -1;
        if (e > s + 1) {
            int tagLen = e - s - 1;
            boolean allMatched = true;
            for (int i = 1; i < n; i++) {
                String k = keys.get(i);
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
        for (int i = 1; i < n; i++) {
            if (redis.clients.jedis.util.JedisClusterCRC16.getSlot(keys.get(i)) != slot) {
                return false;
            }
        }
        return true;
    }

    private static boolean allSameSlotBytes(byte[][] keys) {
        if (keys.length <= 1) return true;
        byte[] first = keys[0];
        int s = indexOfByte(first, (byte) '{', 0);
        int e = s >= 0 ? indexOfByte(first, (byte) '}', s + 1) : -1;
        if (e > s + 1) {
            int tagLen = e - s - 1;
            boolean allMatched = true;
            for (int i = 1; i < keys.length; i++) {
                byte[] k = keys[i];
                int ks = indexOfByte(k, (byte) '{', 0);
                int ke = ks >= 0 ? indexOfByte(k, (byte) '}', ks + 1) : -1;
                if (ke - ks - 1 != tagLen || !Arrays.equals(first, s + 1, e, k, ks + 1, ke)) {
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

    private static int indexOfByte(byte[] arr, byte target, int from) {
        for (int i = from; i < arr.length; i++) {
            if (arr[i] == target) return i;
        }
        return -1;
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
