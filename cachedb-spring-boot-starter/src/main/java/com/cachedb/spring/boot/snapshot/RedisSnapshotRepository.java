package com.reactor.cachedb.spring.boot.snapshot;

import com.reactor.cachedb.core.repository.CursorPage;
import com.reactor.cachedb.core.repository.WindowRequest;
import com.reactor.cachedb.redis.JedisPooledOperations;
import com.reactor.cachedb.redis.RedisClientOperations;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.function.Function;
import redis.clients.jedis.JedisPooled;

/** Pointer and payload reads share one Redis operation, without JDBC. */
final class RedisSnapshotRepository implements SnapshotRepository {
    private static final String MULTI_POINT =
            """
local active=redis.call('GET',KEYS[1])
if not active then return {} end
local gen,at=string.match(active,'^([^:]+):(%d+)$')
if not gen then return redis.error_reply('Invalid snapshot marker') end
local dataKey=ARGV[1]..':data:'..gen
local timesKey=ARGV[1]..':times:'..gen
local content=redis.call('GET',ARGV[1]..':format:'..gen) == 'content'
local contentPrefix=ARGV[1]..':content:'
local maxBytes=tonumber(ARGV[2])
local result={gen,at}
local bytes=0
if #ARGV == 3 then
  local id=ARGV[3]
  local value=redis.call('HGET',dataKey,id)
  local state='ABSENT_IN_GENERATION'
  if value then
    if content then value=redis.call('GET',contentPrefix..value) end
    if not value then return redis.error_reply('Snapshot content expired') end
    state='FOUND'
    bytes=string.len(value)
    if bytes > maxBytes then return redis.error_reply('Snapshot page byte budget exceeded; use fewer IDs') end
  end
  result[3]=id
  result[4]=state
  result[5]=redis.call('HGET',timesKey,id) or at
  result[6]=value or ''
  return result
end
local out=3
local total=#ARGV
for chunkStart=3,total,64 do
  local chunkEnd=math.min(total,chunkStart+63)
  local rawVals=redis.call('HMGET',dataKey,unpack(ARGV,chunkStart,chunkEnd))
  local rawTimes=redis.call('HMGET',timesKey,unpack(ARGV,chunkStart,chunkEnd))
  local resolvedVals=rawVals
  if content then
    local cKeys={}
    local cPos={}
    for j=1,#rawVals do
      if rawVals[j] then
        cKeys[#cKeys+1]=contentPrefix..rawVals[j]
        cPos[#cPos+1]=j
      end
    end
    if #cKeys > 0 then
      local fetched=redis.call('MGET',unpack(cKeys))
      for k=1,#cPos do
        if not fetched[k] then return redis.error_reply('Snapshot content expired') end
        resolvedVals[cPos[k]]=fetched[k]
      end
    end
  end
  for j=1,(chunkEnd-chunkStart+1) do
    local id=ARGV[chunkStart+j-1]
    local value=resolvedVals[j]
    local state='ABSENT_IN_GENERATION'
    if value then
      state='FOUND'
      bytes=bytes+string.len(value)
      if bytes > maxBytes then return redis.error_reply('Snapshot page byte budget exceeded; use fewer IDs') end
    end
    result[out]=id
    result[out+1]=state
    result[out+2]=rawTimes[j] or at
    result[out+3]=value or ''
    out=out+4
  end
end
return result
""";
    private static final String PAGE =
            """
local active=redis.call('GET',KEYS[1])
if not active then return {} end
local gen,at=string.match(active,'^([^:]+):(%d+)$')
if not gen then return redis.error_reply('Invalid snapshot marker') end
local key=ARGV[1]..':idx:'..gen..':'..ARGV[2]
local revision=redis.call('HGET',ARGV[1]..':partition-revisions:'..gen,key) or '0'
if ARGV[9] == '+inf' or ARGV[10] == '-inf' then return {gen,at,revision} end
local start=0
if ARGV[9] and ARGV[9] ~= '-inf' then start=redis.call('ZCOUNT',key,'-inf','('..ARGV[9]) end
if ARGV[3] ~= '' then
  if ARGV[3] ~= gen or ARGV[4] ~= revision then
    return redis.error_reply('Snapshot cursor expired; restart pagination') end
  local rank=redis.call('ZRANK',key,ARGV[5])
  if not rank then return redis.error_reply('Snapshot cursor member missing') end
  if ARGV[8] ~= '' and tonumber(redis.call('ZSCORE',key,ARGV[5])) ~= tonumber(ARGV[8]) then
    return redis.error_reply('Snapshot cursor score changed') end
  start=rank+1
end
local limit=tonumber(ARGV[6])
local maxBytes=tonumber(ARGV[7])
local maxScore=(ARGV[10] and ARGV[10] ~= '+inf') and tonumber(ARGV[10]) or nil
local raw=redis.call('ZRANGE',key,start,start+limit,'WITHSCORES')
local result={gen,at,revision}
if #raw == 0 then return result end
local pageIds={}
local pageScores={}
local lookaheadId=nil
local idx=0
for r=1,#raw,2 do
  local id=raw[r]
  local rowScore=raw[r+1]
  if maxScore and tonumber(rowScore) > maxScore then break end
  idx=idx+1
  if idx > limit then
    lookaheadId=id
    break
  end
  pageIds[idx]=id
  pageScores[idx]=rowScore
end
local count=#pageIds
local out=4
if count > 0 then
  local dataKey=ARGV[1]..':data:'..gen
  local timesKey=ARGV[1]..':times:'..gen
  local content=redis.call('GET',ARGV[1]..':format:'..gen) == 'content'
  local contentPrefix=ARGV[1]..':content:'
  local bytes=0
  for cStart=1,count,64 do
    local cEnd=math.min(count,cStart+63)
    local rawVals=redis.call('HMGET',dataKey,unpack(pageIds,cStart,cEnd))
    local rawTimes=redis.call('HMGET',timesKey,unpack(pageIds,cStart,cEnd))
    local resolvedVals=rawVals
    for j=1,#rawVals do
      if not rawVals[j] then return redis.error_reply('Snapshot index/payload mismatch') end
    end
    if content then
      local cKeys={}
      for j=1,#rawVals do cKeys[j]=contentPrefix..rawVals[j] end
      local fetched=redis.call('MGET',unpack(cKeys))
      for j=1,#fetched do
        if not fetched[j] then return redis.error_reply('Snapshot content expired') end
        resolvedVals[j]=fetched[j]
      end
    end
    for j=1,(cEnd-cStart+1) do
      local value=resolvedVals[j]
      bytes=bytes+string.len(value)
      if bytes > maxBytes then return redis.error_reply('Snapshot page byte budget exceeded; use a smaller window') end
      local pos=cStart+j-1
      result[out]=pageIds[pos]
      result[out+1]=rawTimes[j] or at
      result[out+2]=value
      result[out+3]=pageScores[pos]
      out=out+4
    end
  end
end
if lookaheadId then
  result[out]=lookaheadId
  result[out+1]=at
  result[out+2]=''
  result[out+3]='0'
end
return result
""";
    private static final String SINGLE_POINT_MAX_BUDGET = Long.toString(Integer.MAX_VALUE - 8L);
    private final RedisClientOperations redis;
    private final String prefix;
    private final boolean indexed;
    private final long maxPageBytes;
    private final java.time.Clock clock;
    private final long warnAgeMillis;
    private final Function<Collection<String>, SnapshotRefreshResult> refresh;

    RedisSnapshotRepository(JedisPooled redis, String prefix) {
        this(JedisPooledOperations.of(redis), prefix);
    }

    RedisSnapshotRepository(RedisClientOperations redis, String prefix) {
        this(redis, prefix, false, null);
    }

    RedisSnapshotRepository(
            JedisPooled redis,
            String prefix,
            boolean indexed,
            Function<Collection<String>, SnapshotRefreshResult> refresh) {
        this(JedisPooledOperations.of(redis), prefix, indexed, refresh);
    }

    RedisSnapshotRepository(
            RedisClientOperations redis,
            String prefix,
            boolean indexed,
            Function<Collection<String>, SnapshotRefreshResult> refresh) {
        this(redis, prefix, indexed, refresh, 4L * 1024 * 1024);
    }

    RedisSnapshotRepository(
            RedisClientOperations redis,
            String prefix,
            boolean indexed,
            Function<Collection<String>, SnapshotRefreshResult> refresh,
            long maxPageBytes) {
        this(
                redis,
                prefix,
                indexed,
                refresh,
                maxPageBytes,
                java.time.Clock.systemUTC(),
                java.time.Duration.ZERO);
    }

    RedisSnapshotRepository(
            RedisClientOperations redis,
            String prefix,
            boolean indexed,
            Function<Collection<String>, SnapshotRefreshResult> refresh,
            long maxPageBytes,
            java.time.Clock clock,
            java.time.Duration warnAge) {
        this.redis = redis;
        this.prefix = prefix;
        this.indexed = indexed;
        this.refresh = refresh;
        if (maxPageBytes < 1)
            throw new IllegalArgumentException("Snapshot byte budget must be positive");
        this.maxPageBytes = Math.min(maxPageBytes, 4L * 1024 * 1024);
        this.clock = clock;
        this.warnAgeMillis = warnAge.toMillis();
    }

    public Optional<SnapshotValue> findById(String id) {
        SnapshotLookup<String> value = lookupRaw(id);
        return value.isPresent()
                ? Optional.of(
                        new SnapshotValue(
                                id, value.rawPayload(), value.refreshedAt(), value.generation()))
                : Optional.empty();
    }

    @Override
    public SnapshotLookup<String> lookupRaw(String id) {
        if (id == null || id.isBlank() || id.length() > 512 || id.indexOf('\n') >= 0) {
            throw new IllegalArgumentException("Invalid snapshot root id");
        }
        // Zero-collection single-ID fast path (0.13 point reads allow one large root).
        List<?> reply = (List<?>) redis.eval(
                MULTI_POINT, List.of(prefix + ":active"), List.of(prefix, SINGLE_POINT_MAX_BUDGET, id));
        if (reply.isEmpty()) {
            return new SnapshotLookup<>(
                    id, SnapshotStatus.SNAPSHOT_UNAVAILABLE, List.of(), null, 0, 0, null);
        }
        String generation = (String) reply.get(0);
        if (!validGeneration(generation) || reply.size() != 6) {
            throw new IllegalArgumentException("Invalid snapshot generation marker");
        }
        long at = Long.parseLong((String) reply.get(4));
        return "FOUND".equals(reply.get(3))
                ? describe(new SnapshotValue(id, (String) reply.get(5), at, generation))
                : new SnapshotLookup<>(
                        id, SnapshotStatus.ABSENT_IN_GENERATION, List.of(), null, at, age(at), generation);
    }

    @Override
    public Map<String, SnapshotLookup<String>> lookupRawAll(Collection<String> ids) {
        return lookupRawAll(ids, maxPageBytes);
    }

    private Map<String, SnapshotLookup<String>> lookupRawAll(
            Collection<String> ids, long byteBudget) {
        Objects.requireNonNull(ids, "ids");
        if (ids.size() > 1000) throw new IllegalArgumentException("At most 1000 snapshot IDs");
        if (ids.isEmpty()) return Map.of();
        List<String> args = new ArrayList<>(List.of(prefix, Long.toString(byteBudget)));
        for (String id : new LinkedHashSet<>(ids)) {
            if (id == null || id.isBlank() || id.length() > 512 || id.indexOf('\n') >= 0)
                throw new IllegalArgumentException("Invalid snapshot root id");
            args.add(id);
        }
        List<?> reply = (List<?>) redis.eval(MULTI_POINT, List.of(prefix + ":active"), args);
        Map<String, SnapshotLookup<String>> result = new LinkedHashMap<>();
        if (reply.isEmpty()) {
            for (int i = 2; i < args.size(); i++)
                result.put(
                        args.get(i),
                        new SnapshotLookup<>(
                                args.get(i),
                                SnapshotStatus.SNAPSHOT_UNAVAILABLE,
                                List.of(),
                                null,
                                0,
                                0,
                                null));
        } else {
            String generation = (String) reply.get(0);
            if (!validGeneration(generation) || (reply.size() - 2) % 4 != 0)
                throw new IllegalArgumentException("Invalid snapshot generation marker");
            for (int i = 2; i < reply.size(); i += 4) {
                String id = (String) reply.get(i);
                long at = Long.parseLong((String) reply.get(i + 2));
                result.put(
                        id,
                        "FOUND".equals(reply.get(i + 1))
                                ? describe(
                                        new SnapshotValue(
                                                id, (String) reply.get(i + 3), at, generation))
                                : new SnapshotLookup<>(
                                        id,
                                        SnapshotStatus.ABSENT_IN_GENERATION,
                                        List.of(),
                                        null,
                                        at,
                                        age(at),
                                        generation));
            }
        }
        return Collections.unmodifiableMap(result);
    }

    private static boolean validGeneration(String value) {
        if (value.length() != 36) return false;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c != '-' && (c < '0' || c > '9') && (c < 'a' || c > 'f')) return false;
        }
        return true;
    }

    private long age(long at) {
        return Math.max(0, clock.millis() - at);
    }

    @Override
    public SnapshotLookup<String> describe(SnapshotValue value) {
        long age = age(value.refreshedAt());
        return new SnapshotLookup<>(
                value.id(),
                warnAgeMillis > 0 && age >= warnAgeMillis
                        ? SnapshotStatus.STALE_WARNING
                        : SnapshotStatus.FOUND,
                List.of(value.payload()),
                value.payload(),
                value.refreshedAt(),
                age,
                value.generation());
    }

    public SnapshotRefreshResult refreshRoots(Collection<String> ids) {
        if (refresh == null) return SnapshotRepository.super.refreshRoots(ids);
        return refresh.apply(ids);
    }

    public CursorPage<SnapshotValue> findPage(String partitionKey, WindowRequest window) {
        return findPage(new SnapshotPageRequest(partitionKey, Double.NEGATIVE_INFINITY, Double.POSITIVE_INFINITY, window));
    }

    public CursorPage<SnapshotValue> findPage(SnapshotPageRequest request) {
        String partitionKey = request.partitionKey();
        WindowRequest window = request.window();
        if (!indexed) return SnapshotRepository.super.findPage(partitionKey, window);
        Objects.requireNonNull(window, "window");
        String partition = SnapshotIndexSpec.partition(partitionKey);
        String gen = "", revision = "", last = "", score = "";
        if (window.after() != null) {
            if (window.after().length() > 8192)
                throw new IllegalArgumentException("Invalid snapshot cursor");
            String[] cursor =
                    new String(
                                    Base64.getUrlDecoder().decode(window.after()),
                                    StandardCharsets.UTF_8)
                            .split("\\n", -1);
            if ((cursor.length != 5 && cursor.length != 6 && cursor.length != 8)
                    || !cursor[0].equals(prefix)
                    || !cursor[1].equals(partition))
                throw new IllegalArgumentException(
                        "Snapshot cursor belongs to another plan or partition");
            if (request.unbounded() ? cursor.length == 8 : cursor.length != 8
                    || !cursor[6].equals(request.redisMinimum()) || !cursor[7].equals(request.redisMaximum()))
                throw new IllegalArgumentException("Snapshot cursor belongs to another score range");
            gen = cursor[2];
            revision = cursor[3];
            last = cursor[4];
            if (cursor.length >= 6) score = cursor[5];
        }
        var result =
                (List<?>)
                        redis.eval(
                                PAGE,
                                List.of(prefix + ":active"),
                                List.of(
                                        prefix,
                                        partition,
                                        gen,
                                        revision,
                                        last,
                                        Integer.toString(window.limit()),
                                        Long.toString(maxPageBytes),
                                        score, request.redisMinimum(), request.redisMaximum()));
        if (result.isEmpty()) return new CursorPage<>(List.of(), null);
        gen = (String) result.get(0);
        revision = (String) result.get(2);
        List<SnapshotValue> items = new ArrayList<>();
        int count = (result.size() - 3) / 4;
        for (int i = 0; i < Math.min(window.limit(), count); i++) {
            int p = 3 + 4 * i;
            items.add(
                    new SnapshotValue(
                            (String) result.get(p),
                            (String) result.get(p + 2),
                            Long.parseLong((String) result.get(p + 1)),
                            gen));
        }
        String next =
                count > window.limit()
                        ? Base64.getUrlEncoder()
                                .withoutPadding()
                                .encodeToString(
                                        (prefix
                                                        + "\n"
                                                        + partition
                                                        + "\n"
                                                        + gen
                                                        + "\n"
                                                        + revision
                                                        + "\n"
                                                        + items.get(items.size() - 1).id()
                                                        + "\n"
                                                        + result.get(
                                                                3 + 4 * (items.size() - 1) + 3)
                                                        + (request.unbounded() ? "" : "\n" + request.redisMinimum() + "\n" + request.redisMaximum()))
                                                .getBytes(StandardCharsets.UTF_8))
                        : null;
        return new CursorPage<>(items, next);
    }
}
