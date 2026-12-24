package com.reactor.cachedb.redis;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import redis.clients.jedis.exceptions.JedisAccessControlException;
import redis.clients.jedis.exceptions.JedisNoScriptException;
import redis.clients.jedis.util.JedisClusterCRC16;

/** No post-MGET admission: every slot must pass STRLEN before any values are materialized. */
final class RedisBoundedPointRead {
    static final String SCRIPT = """
            if #KEYS<1 or #KEYS>1024 or #ARGV~=#KEYS+1 then
              return redis.error_reply('CACHEDB_READ_SHAPE')
            end
            local budget=tonumber(ARGV[1])
            if not budget or budget<0 or budget>16777216 then
              return redis.error_reply('CACHEDB_READ_BUDGET')
            end
            local bytes=0
            for _,key in ipairs(KEYS) do
              bytes=bytes+redis.call('STRLEN',key)
              if bytes>budget then return redis.error_reply('CACHEDB_READ_BUDGET') end
            end
            local values=redis.call('MGET',unpack(KEYS))
            local ttls={}
            for i,key in ipairs(KEYS) do
              if ARGV[i+1]=='1' then ttls[i]=values[i] and redis.call('PTTL',key) or -2
              elseif ARGV[i+1]=='0' then ttls[i]=-3
              else return redis.error_reply('CACHEDB_READ_SHAPE') end
            end
            return {values,ttls}
            """;
    static final byte[] SCRIPT_BYTES = SCRIPT.getBytes(StandardCharsets.UTF_8);
    static final byte[] SCRIPT_SHA = sha1Ascii(SCRIPT_BYTES);
    private static final byte[] ONE_BYTES = {'1'};
    private static final byte[] ZERO_BYTES = {'0'};
    private static final long HARD_MAX_BYTES = 16L * 1024 * 1024;
    private static final byte[] HARD_MAX_BYTES_ASCII = "16777216".getBytes(StandardCharsets.US_ASCII);

    private static byte[] encodeBudgetBytes(long bytes) {
        return bytes == HARD_MAX_BYTES ? HARD_MAX_BYTES_ASCII : RedisBinaryKeyPrefixes.encodeLongAscii(bytes);
    }

    private static byte[] sha1Ascii(byte[] script) {
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-1").digest(script);
            return java.util.HexFormat.of().formatHex(digest).getBytes(StandardCharsets.US_ASCII);
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-1 unavailable", impossible);
        }
    }

    record KeyPair(String entity, String tombstone, boolean needTtl) {}
    record Result(RedisPointRead[] reads, long contentBytes) {}
    record RawRead(byte[] payload, byte[] tombstone, long ttlMillis, long observedAtNanos) {
        RedisPointRead toPointRead() {
            return new RedisPointRead(
                    payload == null ? null : new String(payload, StandardCharsets.UTF_8),
                    tombstone == null ? null : new String(tombstone, StandardCharsets.UTF_8),
                    ttlMillis,
                    observedAtNanos);
        }
    }
    record RawResult(RawRead[] reads, long contentBytes) {}
    private record Position(int request, boolean entity, boolean needTtl) {}
    private static final class Group {
        final List<byte[]> keys = new ArrayList<>();
        final List<Position> positions = new ArrayList<>();
    }

    static RedisPointRead[] read(RedisClientOperations client, List<KeyPair> requests, long maxBytes) {
        return readMeasured(client, requests, maxBytes).reads();
    }

    static Result readMeasured(RedisClientOperations client, List<KeyPair> requests, long maxBytes) {
        RawResult raw = readMeasuredRaw(client, requests, maxBytes);
        RawRead[] rawReads = raw.reads();
        RedisPointRead[] results = new RedisPointRead[rawReads.length];
        for (int i = 0; i < rawReads.length; i++) {
            results[i] = rawReads[i].toPointRead();
        }
        return new Result(results, raw.contentBytes());
    }

    static RawResult readMeasuredRaw(RedisClientOperations client, List<KeyPair> requests, long maxBytes) {
        if (requests.isEmpty() || requests.size() > 512 || maxBytes < 1 || maxBytes > 16L * 1024 * 1024)
            throw new IllegalArgumentException("Invalid bounded point-read batch");
        int count = requests.size();
        boolean clustered = client.clustered();
        if (!clustered || isSingleSlot(requests)) {
            return readSingleSlotRaw(client, requests, maxBytes);
        }
        var groups = LinkedHashMap.<Integer, Group>newLinkedHashMap(Math.min(count * 2, 64));
        for (int i = 0; i < count; i++) {
            KeyPair request = requests.get(i);
            add(groups, true, request.entity(), new Position(i, true, request.needTtl()));
            add(groups, true, request.tombstone(), new Position(i, false, false));
        }
        long observed = System.nanoTime(); // Conservative TTL origin, before every network/decoding cost.
        if (groups.size() > 1 && client instanceof JedisClusterOperations clusterOps) {
            RawResult pipelined = tryReadClusterPipelined(clusterOps, groups, count, maxBytes, observed);
            if (pipelined != null) {
                return pipelined;
            }
        }
        var payloads = new byte[count][];
        var tombstones = new byte[count][];
        var ttls = new long[count];
        Arrays.fill(ttls, RedisPointRead.TTL_NOT_REQUESTED);
        long totalBytes = 0;
        // Sequential slot reads avoid static quotas and never materialize N independent 16 MiB replies.
        for (Group group : groups.values()) {
            long remaining = maxBytes - totalBytes;
            var arguments = new ArrayList<byte[]>(group.keys.size() + 1);
            arguments.add(encodeBudgetBytes(remaining));
            for (Position position : group.positions)
                arguments.add(position.needTtl() ? ONE_BYTES : ZERO_BYTES);
            Object raw = fetch(client, group.keys, arguments);
            totalBytes = applyGroupReply(raw, group, payloads, tombstones, ttls, totalBytes, maxBytes);
        }
        var results = new RawRead[count];
        for (int i = 0; i < results.length; i++)
            results[i] = new RawRead(payloads[i], tombstones[i], ttls[i], observed);
        return new RawResult(results, totalBytes);
    }

    private static boolean isSingleSlot(List<KeyPair> requests) {
        int slot = JedisClusterCRC16.getSlot(requests.get(0).entity());
        for (int i = 0; i < requests.size(); i++) {
            KeyPair kp = requests.get(i);
            if (JedisClusterCRC16.getSlot(kp.entity()) != slot
                    || JedisClusterCRC16.getSlot(kp.tombstone()) != slot) {
                return false;
            }
        }
        return true;
    }

    /** Zero-HashMap single-slot fast path for standalone and hash-tagged cluster point reads. */
    private static RawResult readSingleSlotRaw(RedisClientOperations client, List<KeyPair> requests, long maxBytes) {
        int count = requests.size();
        int keyCount = count << 1;
        var keys = new ArrayList<byte[]>(keyCount);
        var arguments = new ArrayList<byte[]>(keyCount + 1);
        arguments.add(encodeBudgetBytes(maxBytes));
        for (int i = 0; i < count; i++) {
            KeyPair kp = requests.get(i);
            keys.add(RedisBinaryKeyPrefixes.encodeAsciiOrUtf8(kp.entity()));
            keys.add(RedisBinaryKeyPrefixes.encodeAsciiOrUtf8(kp.tombstone()));
            arguments.add(kp.needTtl() ? ONE_BYTES : ZERO_BYTES);
            arguments.add(ZERO_BYTES);
        }
        long observed = System.nanoTime();
        Object raw = fetch(client, keys, arguments);
        if (!(raw instanceof List<?> pair) || pair.size() != 2
                || !(pair.get(0) instanceof List<?> values)
                || !(pair.get(1) instanceof List<?> expiries)
                || values.size() != keyCount || expiries.size() != keyCount) {
            throw malformed();
        }
        var results = new RawRead[count];
        long totalBytes = 0L;
        for (int i = 0; i < count; i++) {
            int eIdx = i << 1;
            int tIdx = eIdx + 1;
            Object eObj = values.get(eIdx);
            Object tObj = values.get(tIdx);
            if ((eObj != null && !(eObj instanceof byte[])) || (tObj != null && !(tObj instanceof byte[]))) {
                throw malformed();
            }
            byte[] eBytes = (byte[]) eObj;
            byte[] tBytes = (byte[]) tObj;
            if (eBytes != null) {
                totalBytes = Math.addExact(totalBytes, eBytes.length);
                if (totalBytes > maxBytes) throw malformed();
            }
            if (tBytes != null) {
                totalBytes = Math.addExact(totalBytes, tBytes.length);
                if (totalBytes > maxBytes) throw malformed();
            }
            if (!(expiries.get(eIdx) instanceof Long eTtl) || !(expiries.get(tIdx) instanceof Long tTtl)) {
                throw malformed();
            }
            boolean needTtl = requests.get(i).needTtl();
            if ((needTtl ? eTtl < -2 : eTtl != RedisPointRead.TTL_NOT_REQUESTED)
                    || tTtl != RedisPointRead.TTL_NOT_REQUESTED) {
                throw malformed();
            }
            results[i] = new RawRead(eBytes, tBytes, eTtl, observed);
        }
        return new RawResult(results, totalBytes);
    }

    /**
     * 2-RTT bounded ClusterPipeline read:
     * RTT 1 pipelines STRLEN across every slot to certify the global byte budget before any value
     * is materialized; RTT 2 pipelines per-slot EVALSHA bounded by each slot's exact pre-checked quota.
     */
    private static RawResult tryReadClusterPipelined(
            JedisClusterOperations clusterOps,
            LinkedHashMap<Integer, Group> groups,
            int requestCount,
            long maxBytes,
            long observed) {
        redis.clients.jedis.ClusterPipeline probePipe = clusterOps.commands().pipelined();
        if (probePipe == null) return null;
        var groupList = new ArrayList<Group>(groups.values());
        long[] slotBytes = new long[groupList.size()];
        long totalProbed = 0L;
        try (probePipe) {
            var lenResponses = new ArrayList<List<redis.clients.jedis.Response<Long>>>(groupList.size());
            for (Group g : groupList) {
                var perGroup = new ArrayList<redis.clients.jedis.Response<Long>>(g.keys.size());
                for (byte[] key : g.keys) {
                    perGroup.add(probePipe.strlen(key));
                }
                lenResponses.add(perGroup);
            }
            probePipe.sync();
            for (int gIdx = 0; gIdx < lenResponses.size(); gIdx++) {
                long sSum = 0L;
                for (var resp : lenResponses.get(gIdx)) {
                    Long len = resp.get();
                    if (len != null && len > 0L) {
                        sSum = Math.addExact(sSum, len);
                    }
                }
                slotBytes[gIdx] = sSum;
                totalProbed = Math.addExact(totalProbed, sSum);
                if (totalProbed > maxBytes) {
                    throw new redis.clients.jedis.exceptions.JedisDataException("CACHEDB_READ_BUDGET");
                }
            }
        } catch (redis.clients.jedis.exceptions.JedisDataException budgetOrType) {
            throw budgetOrType;
        } catch (RuntimeException fallback) {
            return null;
        }
        // RTT 2: pipeline per-slot EVALSHA distributing remaining budget slack across all slots.
        long slack = maxBytes - totalProbed;
        int groupCount = groupList.size();
        long perSlotSlack = groupCount > 0 ? slack / groupCount : 0L;
        long remSlack = groupCount > 0 ? slack % groupCount : 0L;
        redis.clients.jedis.ClusterPipeline readPipe = clusterOps.commands().pipelined();
        if (readPipe == null) return null;
        var payloads = new byte[requestCount][];
        var tombstones = new byte[requestCount][];
        var ttls = new long[requestCount];
        Arrays.fill(ttls, RedisPointRead.TTL_NOT_REQUESTED);
        long totalBytes = 0L;
        ArrayList<List<byte[]>> allArgs = new ArrayList<>(groupCount);
        ArrayList<redis.clients.jedis.Response<Object>> responses = new ArrayList<>(groupCount);
        try (readPipe) {
            for (int gIdx = 0; gIdx < groupCount; gIdx++) {
                Group group = groupList.get(gIdx);
                long slotQuota = slotBytes[gIdx] + perSlotSlack + (gIdx == 0 ? remSlack : 0L);
                var arguments = new ArrayList<byte[]>(group.keys.size() + 1);
                arguments.add(encodeBudgetBytes(slotQuota));
                for (Position position : group.positions) {
                    arguments.add(position.needTtl() ? ONE_BYTES : ZERO_BYTES);
                }
                allArgs.add(arguments);
                responses.add(readPipe.evalsha(SCRIPT_SHA, group.keys, arguments));
            }
            readPipe.sync();
        } catch (RuntimeException fallback) {
            return null;
        }
        ArrayList<Integer> noscriptSlots = null;
        for (int gIdx = 0; gIdx < groupCount; gIdx++) {
            try {
                Object raw = responses.get(gIdx).get();
                totalBytes = applyGroupReply(raw, groupList.get(gIdx), payloads, tombstones, ttls, totalBytes, maxBytes);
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
                    retryResps.add(retryPipe.eval(SCRIPT_BYTES, groupList.get(gIdx).keys, allArgs.get(gIdx)));
                }
                retryPipe.sync();
                for (int j = 0; j < noscriptSlots.size(); j++) {
                    int gIdx = noscriptSlots.get(j);
                    totalBytes = applyGroupReply(
                            retryResps.get(j).get(), groupList.get(gIdx), payloads, tombstones, ttls, totalBytes, maxBytes);
                }
            } catch (RuntimeException fallback) {
                return null;
            }
        }
        var results = new RawRead[requestCount];
        for (int i = 0; i < results.length; i++) {
            results[i] = new RawRead(payloads[i], tombstones[i], ttls[i], observed);
        }
        return new RawResult(results, totalBytes);
    }

    private static long applyGroupReply(
            Object raw,
            Group group,
            byte[][] payloads,
            byte[][] tombstones,
            long[] ttls,
            long totalBytes,
            long maxBytes) {
        if (!(raw instanceof List<?> pair) || pair.size() != 2
                || !(pair.get(0) instanceof List<?> values)
                || !(pair.get(1) instanceof List<?> expiries)
                || values.size() != group.keys.size() || expiries.size() != group.keys.size())
            throw malformed();
        for (int i = 0; i < values.size(); i++) {
            Object value = values.get(i);
            if (value != null && !(value instanceof byte[])) throw malformed();
            byte[] bytes = (byte[]) value;
            if (bytes != null) {
                totalBytes = Math.addExact(totalBytes, bytes.length);
                if (totalBytes > maxBytes) throw malformed();
            }
            if (!(expiries.get(i) instanceof Long ttl)) throw malformed();
            Position position = group.positions.get(i);
            if (position.needTtl() ? ttl < -2 : ttl != RedisPointRead.TTL_NOT_REQUESTED)
                throw malformed();
            if (position.entity()) {
                payloads[position.request()] = bytes;
                ttls[position.request()] = ttl;
            } else tombstones[position.request()] = bytes;
        }
        return totalBytes;
    }

    static Object fetch(RedisClientOperations client, List<byte[]> keys, List<byte[]> arguments) {
        // Binary script execution retains Jedis Cluster MOVED/ASK handling without a SCRIPT LOAD round trip.
        try {
            var commands = client.commands();
            try { return commands.evalsha(SCRIPT_SHA, keys, arguments); }
            catch (JedisNoScriptException missing) {
                // The slot owner may have restarted or flushed its script cache.
            }
            catch (JedisAccessControlException denied) {
                if (!evalshaCommandDenied(denied)) throw denied;
            }
            return commands.eval(SCRIPT_BYTES, keys, arguments);
        }
        catch (RuntimeException failure) { RedisTopologyChangeSource.failure(client, failure); throw failure; }
    }

    private static boolean evalshaCommandDenied(JedisAccessControlException denied) {
        if (denied.getCause() != null || denied.getSuppressed().length != 0) return false;
        String message = denied.getMessage();
        if (message == null) return false;
        String suffix = " has no permissions to run the 'evalsha' command";
        return message.equals("NOPERM this user" + suffix)
                || message.startsWith("NOPERM User ")
                && message.length() > "NOPERM User ".length() + suffix.length()
                && message.endsWith(suffix);
    }

    private static void add(LinkedHashMap<Integer, Group> groups, boolean clustered, String key, Position position) {
        Group group = groups.computeIfAbsent(clustered ? JedisClusterCRC16.getSlot(key) : 0, ignored -> new Group());
        group.keys.add(RedisBinaryKeyPrefixes.encodeAsciiOrUtf8(key));
        group.positions.add(position);
    }

    private static IllegalStateException malformed() {
        return new IllegalStateException("Malformed or oversized bounded Redis point-read reply");
    }

    private RedisBoundedPointRead() {}
}
