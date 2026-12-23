package com.reactor.cachedb.redis;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import redis.clients.jedis.util.JedisClusterCRC16;

/** Bounded metadata reads through the ordinary cluster executor; no cross-slot pipeline fallback. */
final class RedisAsyncBoundedValues {
    private record Key(int index, byte[] name) {}
    private static final byte[] SCRIPT = RedisBoundedPointRead.SCRIPT.getBytes(StandardCharsets.UTF_8);
    private static final byte[] ZERO_BYTES = {'0'};

    static List<String> read(RedisClientOperations client, List<String> keys, long maximum) {
        if (keys.isEmpty()) return List.of();
        if (keys.size() > 512 || maximum < 1 || maximum > RedisAsyncReadBudget.CONTENT_BYTES)
            throw new IllegalArgumentException("Invalid native metadata read bound");
        int count = keys.size();
        boolean clustered = client.clustered();
        if (!clustered || allSameSlot(keys)) {
            var names = new ArrayList<byte[]>(count);
            var args = new ArrayList<byte[]>(count + 1);
            args.add(Long.toString(maximum).getBytes(StandardCharsets.US_ASCII));
            for (int i = 0; i < count; i++) {
                names.add(RedisBinaryKeyPrefixes.encodeAsciiOrUtf8(keys.get(i)));
                args.add(ZERO_BYTES);
            }
            Object raw = executeSlot(client, names, args);
            var result = new String[count];
            unpackSingleSlot(raw, result, maximum);
            return Arrays.asList(result);
        }
        var groups = LinkedHashMap.<Integer, ArrayList<Key>>newLinkedHashMap(Math.min(count, 64));
        for (int i = 0; i < count; i++) {
            String key = keys.get(i);
            groups.computeIfAbsent(JedisClusterCRC16.getSlot(key),
                    ignored -> new ArrayList<>()).add(new Key(i, RedisBinaryKeyPrefixes.encodeAsciiOrUtf8(key)));
        }
        if (groups.size() > 1 && client instanceof JedisClusterOperations clusterOps) {
            List<String> pipelined = tryReadClusterPipelined(clusterOps, groups, count, maximum);
            if (pipelined != null) {
                return pipelined;
            }
        }
        var result = new String[count];
        long used = 0;
        for (var group : groups.values()) {
            var names = new ArrayList<byte[]>(group.size());
            var args = new ArrayList<byte[]>(group.size() + 1);
            args.add(Long.toString(maximum - used).getBytes(StandardCharsets.US_ASCII));
            for (var key : group) { names.add(key.name()); args.add(ZERO_BYTES); }
            Object raw = executeSlot(client, names, args);
            used = unpackGroup(raw, group, result, used, maximum);
        }
        return Arrays.asList(result);
    }

    private static boolean allSameSlot(List<String> keys) {
        int slot = JedisClusterCRC16.getSlot(keys.get(0));
        for (int i = 1; i < keys.size(); i++) {
            if (JedisClusterCRC16.getSlot(keys.get(i)) != slot) return false;
        }
        return true;
    }

    private static Object executeSlot(RedisClientOperations client, List<byte[]> names, List<byte[]> args) {
        if (client.clustered()) {
            return RedisBoundedPointRead.fetch(client, names, args);
        }
        try {
            return RedisBoundedPointRead.fetch(client, names, args);
        } catch (UnsupportedOperationException fallback) {
            try (var pipeline = client.pipeline()) {
                var response = pipeline.eval(SCRIPT, names, args);
                pipeline.sync();
                return response.get();
            }
        }
    }

    private static List<String> tryReadClusterPipelined(
            JedisClusterOperations clusterOps,
            LinkedHashMap<Integer, ArrayList<Key>> groups,
            int totalKeys,
            long maximum) {
        redis.clients.jedis.ClusterPipeline probePipe = clusterOps.commands().pipelined();
        if (probePipe == null) return null;
        var groupList = new ArrayList<ArrayList<Key>>(groups.values());
        long[] slotBytes = new long[groupList.size()];
        long totalProbed = 0L;
        try (probePipe) {
            var lenResponses = new ArrayList<List<redis.clients.jedis.Response<Long>>>(groupList.size());
            for (var group : groupList) {
                var perGroup = new ArrayList<redis.clients.jedis.Response<Long>>(group.size());
                for (var key : group) {
                    perGroup.add(probePipe.strlen(key.name()));
                }
                lenResponses.add(perGroup);
            }
            probePipe.sync();
            for (int gIdx = 0; gIdx < lenResponses.size(); gIdx++) {
                long sSum = 0L;
                for (var resp : lenResponses.get(gIdx)) {
                    Long len = resp.get();
                    if (len != null && len > 0L) sSum = Math.addExact(sSum, len);
                }
                slotBytes[gIdx] = sSum;
                totalProbed = Math.addExact(totalProbed, sSum);
                if (totalProbed > maximum) {
                    throw new redis.clients.jedis.exceptions.JedisDataException("CACHEDB_READ_BUDGET");
                }
            }
        } catch (redis.clients.jedis.exceptions.JedisDataException budgetOrType) {
            throw budgetOrType;
        } catch (RuntimeException fallback) {
            return null;
        }
        long slack = maximum - totalProbed;
        int groupCount = groupList.size();
        long perSlotSlack = groupCount > 0 ? slack / groupCount : 0L;
        long remSlack = groupCount > 0 ? slack % groupCount : 0L;
        redis.clients.jedis.ClusterPipeline readPipe = clusterOps.commands().pipelined();
        if (readPipe == null) return null;
        var result = new String[totalKeys];
        long used = 0L;
        ArrayList<List<byte[]>> allNames = new ArrayList<>(groupCount);
        ArrayList<List<byte[]>> allArgs = new ArrayList<>(groupCount);
        ArrayList<redis.clients.jedis.Response<Object>> responses = new ArrayList<>(groupCount);
        try (readPipe) {
            for (int gIdx = 0; gIdx < groupCount; gIdx++) {
                var group = groupList.get(gIdx);
                var names = new ArrayList<byte[]>(group.size());
                var args = new ArrayList<byte[]>(group.size() + 1);
                args.add(Long.toString(slotBytes[gIdx] + perSlotSlack + (gIdx == 0 ? remSlack : 0L))
                        .getBytes(StandardCharsets.US_ASCII));
                for (var key : group) { names.add(key.name()); args.add(ZERO_BYTES); }
                allNames.add(names);
                allArgs.add(args);
                responses.add(readPipe.evalsha(RedisBoundedPointRead.SCRIPT_SHA, names, args));
            }
            readPipe.sync();
        } catch (RuntimeException fallback) {
            return null;
        }
        ArrayList<Integer> noscriptSlots = null;
        for (int gIdx = 0; gIdx < groupCount; gIdx++) {
            try {
                used = unpackGroup(responses.get(gIdx).get(), groupList.get(gIdx), result, used, maximum);
            } catch (redis.clients.jedis.exceptions.JedisNoScriptException missing) {
                if (noscriptSlots == null) noscriptSlots = new ArrayList<>();
                noscriptSlots.add(gIdx);
            } catch (RuntimeException fallback) {
                return null;
            }
        }
        if (noscriptSlots != null) {
            redis.clients.jedis.ClusterPipeline retryPipe = clusterOps.commands().pipelined();
            if (retryPipe == null) return null;
            ArrayList<redis.clients.jedis.Response<Object>> retryResps = new ArrayList<>(noscriptSlots.size());
            try (retryPipe) {
                for (int gIdx : noscriptSlots) {
                    retryResps.add(retryPipe.eval(
                            RedisBoundedPointRead.SCRIPT_BYTES, allNames.get(gIdx), allArgs.get(gIdx)));
                }
                retryPipe.sync();
                for (int j = 0; j < noscriptSlots.size(); j++) {
                    int gIdx = noscriptSlots.get(j);
                    used = unpackGroup(retryResps.get(j).get(), groupList.get(gIdx), result, used, maximum);
                }
            } catch (RuntimeException fallback) {
                return null;
            }
        }
        return Arrays.asList(result);
    }

    private static void unpackSingleSlot(Object raw, String[] result, long maximum) {
        if (!(raw instanceof List<?> pair) || pair.size() != 2 || !(pair.get(0) instanceof List<?> values)
                || !(pair.get(1) instanceof List<?> ttls) || values.size() != result.length || ttls.size() != result.length)
            throw new IllegalStateException("Malformed native metadata reply");
        long used = 0L;
        for (int i = 0; i < result.length; i++) {
            Object value = values.get(i);
            if (value != null && !(value instanceof byte[]) || !Long.valueOf(-3).equals(ttls.get(i)))
                throw new IllegalStateException("Malformed native metadata position");
            byte[] bytes = (byte[]) value;
            used += bytes == null ? 0 : bytes.length;
            if (used > maximum) throw new IllegalStateException("Oversized native metadata reply");
            result[i] = bytes == null ? null : new String(bytes, StandardCharsets.UTF_8);
        }
    }

    private static long unpackGroup(Object raw, ArrayList<Key> group, String[] result, long used, long maximum) {
        if (!(raw instanceof List<?> pair) || pair.size() != 2 || !(pair.get(0) instanceof List<?> values)
                || !(pair.get(1) instanceof List<?> ttls) || values.size() != group.size() || ttls.size() != group.size())
            throw new IllegalStateException("Malformed native metadata reply");
        for (int i = 0; i < group.size(); i++) {
            Object value = values.get(i);
            if (value != null && !(value instanceof byte[]) || !Long.valueOf(-3).equals(ttls.get(i)))
                throw new IllegalStateException("Malformed native metadata position");
            byte[] bytes = (byte[]) value;
            used += bytes == null ? 0 : bytes.length;
            if (used > maximum) throw new IllegalStateException("Oversized native metadata reply");
            result[group.get(i).index()] = bytes == null ? null : new String(bytes, StandardCharsets.UTF_8);
        }
        return used;
    }

    private RedisAsyncBoundedValues() {}
}
