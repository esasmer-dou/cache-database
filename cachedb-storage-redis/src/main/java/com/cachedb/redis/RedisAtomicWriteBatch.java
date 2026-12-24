package com.reactor.cachedb.redis;

import com.reactor.cachedb.core.api.*;
import com.reactor.cachedb.core.cache.CacheAdmissionSource;
import com.reactor.cachedb.core.config.*;
import com.reactor.cachedb.core.model.*;
import com.reactor.cachedb.core.queue.QueuedWriteOperation;
import com.reactor.cachedb.core.registry.*;

import redis.clients.jedis.JedisPooled;

import java.nio.charset.StandardCharsets;
import java.security.*;
import java.time.Instant;
import java.util.*;

/** A single stream envelope cannot be split across consumers or retries. */
public final class RedisAtomicWriteBatch implements CacheWriteBatch {
    private java.util.function.BooleanSupplier nearInvalidationPublisher = () -> true;
    public RedisAtomicWriteBatch withNearInvalidationPublisher(java.util.function.BooleanSupplier publisher) {
        if (!items.isEmpty()) throw new IllegalStateException("Configure invalidation before adding operations");
        nearInvalidationPublisher = Objects.requireNonNull(publisher, "publisher"); return this;
    }
    private static final int MAX_ITEMS = 100;
    private static final long MAX_BYTES = 4L * 1024 * 1024;
    private static final String APPLY =
            """
local function invalidIdentity() return redis.error_reply('Invalid batch replay identity') end
local function hex(value) return #value==64 and not string.find(value,'[^0-9a-f]') end
local function decimal(value,maximum,positive)
  return value and #value>0 and #value<=#maximum and not string.find(value,'[^0-9]')
    and (#value==1 or string.sub(value,1,1)~='0') and (not positive or value~='0')
    and (#value<#maximum or value<=maximum)
end
local function streamId(value)
  if not value or #value>41 then return false end
  local ms,seq=string.match(value,'^(%d+)%-(%d+)$')
  return decimal(ms,'18446744073709551615',false) and decimal(seq,'18446744073709551615',false)
    and value~='0-0'
end
local legacy,logical=ARGV[1],nil
if #legacy==133 and string.sub(legacy,1,4)=='~L2:' and string.sub(legacy,69,69)==':' then
  legacy,logical=string.sub(legacy,5,68),string.sub(legacy,70,133)
  if not hex(legacy) or not hex(logical) then return invalidIdentity() end
elseif not hex(legacy) and not (#legacy==47 and string.sub(legacy,1,4)=='~I1:') then
  return invalidIdentity()
end
local count=tonumber(ARGV[2])
if not count or count<1 or count>100 or count~=math.floor(count) then return invalidIdentity() end
-- Bound persisted metadata BEFORE materializing it, including corrupted receipts.
if redis.call('HSTRLEN',KEYS[2],'fingerprint')>64
  or redis.call('HSTRLEN',KEYS[2],'logicalFingerprint')>64 then return invalidIdentity() end
local priorVals=redis.call('HMGET',KEYS[2],'fingerprint','logicalFingerprint')
local prior=priorVals[1]
local priorLogical=priorVals[2]
if priorLogical and (not prior or not hex(priorLogical) or not hex(prior)) then return invalidIdentity() end
if prior then
  if not hex(prior) and not (#prior==47 and string.sub(prior,1,4)=='~I1:') then return invalidIdentity() end
  local same=logical and priorLogical and logical==priorLogical or (not logical or not priorLogical) and legacy==prior
  if not same then return redis.error_reply('Batch id reused with different operations') end
  if redis.call('HLEN',KEYS[2])~=count+2+(priorLogical and 1 or 0)
    or redis.call('HSTRLEN',KEYS[2],'stream')>41 then return invalidIdentity() end
  local replayFields={'stream'}
  for i=1,count do
    local vf='v'..i
    local length=redis.call('HSTRLEN',KEYS[2],vf)
    if length<1 or length>16 then return invalidIdentity() end
    replayFields[i+1]=vf
  end
  local replayVals=redis.call('HMGET',KEYS[2],unpack(replayFields))
  local stream=replayVals[1]
  if not streamId(stream) then return invalidIdentity() end
  local result={stream}
  for i=1,count do
    local version=replayVals[i+1]
    if not decimal(version,'9007199254740991',true) then return invalidIdentity() end
    result[i+1]=version
  end
  return result
end
if redis.call('HLEN',KEYS[2])~=0 then return invalidIdentity() end
local streamType=redis.call('TYPE',KEYS[1]).ok
if streamType ~= 'none' and streamType ~= 'stream' then return redis.error_reply('Invalid batch stream type') end
local backlogLimit=tonumber(ARGV[3])
if backlogLimit > 0 and redis.call('XLEN',KEYS[1]) >= backlogLimit then
  return redis.error_reply('Write-behind batch backlog limit exceeded') end
local protectedBatch=string.sub(ARGV[1],1,4)=='~I1:'
local itemWidth=protectedBatch and 12 or 11
local pos=5
local items={}
local sharedType={}
local existsCache={}
local zcardCache={}
local function cachedType(key)
  local t=sharedType[key]
  if t == nil then t=redis.call('TYPE',key).ok; sharedType[key]=t end
  return t
end
local function cachedExists(key)
  local e=existsCache[key]
  if e == nil then e=redis.call('EXISTS',key); existsCache[key]=e end
  return e
end
local verKeys={}
local tenantOwnerKeys={}
local tenantOwnerIdx={}
local tLen=0
do
  local scanPos=5
  for i=1,count do
    local base=3+(i-1)*7
    verKeys[i]=KEYS[base+1]
    local tenant=ARGV[scanPos+10]
    if tenant~='' then
      tLen=tLen+1
      tenantOwnerKeys[tLen]=KEYS[base+6]
      tenantOwnerIdx[i]=tLen
    end
    scanPos=scanPos+itemWidth
  end
end
local verVals=redis.call('MGET',unpack(verKeys))
local ownerVals=tLen > 0 and redis.call('MGET',unpack(tenantOwnerKeys)) or nil
for i=1,count do
  local base=3+(i-1)*7
  local current=tonumber(verVals[i] or '0')
  local expected=tonumber(ARGV[pos+2])
  if current >= 9007199254740990 then return redis.error_reply('Entity version exhausted') end
  if expected >= 0 and expected ~= current then return redis.error_reply('Batch optimistic version conflict') end
  for j=0,2 do
    local kind=redis.call('TYPE',KEYS[base+j]).ok
    if kind ~= 'none' and kind ~= 'string' then return redis.error_reply('Invalid entity key type') end
  end
  local idxAllKey=KEYS[base+5]
  if ARGV[pos+9] == '1' or cachedExists(idxAllKey) == 1 then
    local degradation=cachedType(KEYS[base+4])
    if degradation ~= 'none' and degradation ~= 'string' then return redis.error_reply('Invalid index degradation key type') end
  end
  local hotKey=KEYS[base+3]
  local hot=cachedType(hotKey)
  if hot ~= 'none' and hot ~= 'zset' then return redis.error_reply('Invalid hot set type') end
  local limit=tonumber(ARGV[pos+7])
  if limit > 0 then
    local zc=zcardCache[hotKey]
    if zc == nil then zc=redis.call('ZCARD',hotKey); zcardCache[hotKey]=zc end
    if zc+count-limit > 100 then
      return redis.error_reply('Hot set requires explicit reconciliation before this atomic batch') end
  end
  local tenant=ARGV[pos+10]
  if tenant~='' then
    local owner=ownerVals[tenantOwnerIdx[i]]
    if (owner and owner~=tenant) or (not owner and (ARGV[pos+3]=='DELETE' or (protectedBatch and ARGV[pos+11]=='1'))) then
      return redis.error_reply('ERR TENANT_MISMATCH')
    end
  end
  items[i]={base,ARGV[pos],ARGV[pos+1],ARGV[pos+3],ARGV[pos+4],ARGV[pos+5],ARGV[pos+6],ARGV[pos+7],ARGV[pos+8],ARGV[pos+9],tenant}
  pos=pos+itemWidth
end
local views={}
local viewCount=tonumber(ARGV[pos]) pos=pos+1
for i=1,viewCount do
  local base=tonumber(ARGV[pos])
  for j=0,1 do
    local kind=redis.call('TYPE',KEYS[base+j]).ok
    if kind ~= 'none' and kind ~= 'string' then return redis.error_reply('Invalid projection key type') end
  end
  if ARGV[pos+5] == '1' or cachedExists(KEYS[base+3]) == 1 then
    local degradation=cachedType(KEYS[base+2])
    if degradation ~= 'none' and degradation ~= 'string' then return redis.error_reply('Invalid projection degradation key type') end
  end
  views[i]={base,ARGV[pos+1],ARGV[pos+2],ARGV[pos+3],ARGV[pos+4],ARGV[pos+5]} pos=pos+6
end
local fields={}
local fLen=0
local channel=''
local invMsgs={}
local invLen=0
for i=pos,#ARGV,2 do
  local fk,fv=ARGV[i],ARGV[i+1]
  fLen=fLen+1; fields[fLen]=fk
  fLen=fLen+1; fields[fLen]=fv
  if fk == 'nearInvalidationChannel' then
    channel=fv
  elseif string.byte(fk,1) == 98 and string.sub(fk,-17) == ':nearInvalidation'
    and string.match(fk, '^b%d+:nearInvalidation$') then
    invLen=invLen+1; invMsgs[invLen]=fv
  end
end
if channel ~= '' and invLen > 0 then
  if not redis.acl_check_cmd('PUBLISH',channel,invMsgs[1]) then
    return redis.error_reply('Near-cache requires PUBLISH permission before batch acceptance')
  end
end
-- Invalidate index publication before the first payload write; Lua errors do not roll writes back.
local degradedMarked={}
for _,item in ipairs(items) do
  local base=item[1]
  local degKey=KEYS[base+4]
  if not degradedMarked[degKey] and (item[10] == '1' or cachedExists(KEYS[base+5]) == 1) then
    redis.call('SET',degKey,'atomic-batch')
    degradedMarked[degKey]=true
  end
end
for _,view in ipairs(views) do
  local base=view[1]
  local degKey=KEYS[base+2]
  if not degradedMarked[degKey] and (view[6] == '1' or cachedExists(KEYS[base+3]) == 1) then
    redis.call('SET',degKey,'atomic-batch')
    degradedMarked[degKey]=true
  end
end
local result={}
local receiptFields={}
local rfLen=0
local msetArgs={}
local msetLen=0
local delKeys={}
local delLen=0
local hotAdds={}
local hotAddOrder={}
local hotRems={}
local hotRemOrder={}
local hotTrim={}
local hotTrimOrder={}
for i,item in ipairs(items) do
  local base=item[1]
  if item[11]~='' then
    msetLen=msetLen+1; msetArgs[msetLen]=KEYS[base+6]
    msetLen=msetLen+1; msetArgs[msetLen]=item[11]
  end
  local version=redis.call('INCR',KEYS[base+1])
  -- Lua tostring may use scientific notation even for exact, safe integer versions.
  local versionText=version < 100000000000000 and tostring(version) or string.format('%.0f',version)
  local hotKey=KEYS[base+3]
  if item[4] == 'DELETE' then
    delLen=delLen+1; delKeys[delLen]=KEYS[base]
    msetLen=msetLen+1; msetArgs[msetLen]=KEYS[base+2]
    msetLen=msetLen+1; msetArgs[msetLen]=versionText
    local rem=hotRems[hotKey]
    if not rem then rem={}; hotRems[hotKey]=rem; hotRemOrder[#hotRemOrder+1]=hotKey end
    rem[#rem+1]=item[2]
  else
    delLen=delLen+1; delKeys[delLen]=KEYS[base+2]
    if item[6] == '1' then
      local ttl=tonumber(item[5])
      if ttl > 0 then redis.call('SETEX',KEYS[base],ttl,item[3])
      else
        msetLen=msetLen+1; msetArgs[msetLen]=KEYS[base]
        msetLen=msetLen+1; msetArgs[msetLen]=item[3]
      end
      local add=hotAdds[hotKey]
      if not add then add={}; hotAdds[hotKey]=add; hotAddOrder[#hotAddOrder+1]=hotKey end
      add[#add+1]=ARGV[4]; add[#add+1]=item[2]
      local limit=tonumber(item[8])
      if limit > 0 and not hotTrim[hotKey] then
        hotTrim[hotKey]={limit, item[9]}
        hotTrimOrder[#hotTrimOrder+1]=hotKey
      end
    else
      delLen=delLen+1; delKeys[delLen]=KEYS[base]
      local rem=hotRems[hotKey]
      if not rem then rem={}; hotRems[hotKey]=rem; hotRemOrder[#hotRemOrder+1]=hotKey end
      rem[#rem+1]=item[2]
    end
  end
  local prefix='b'..(i-1)
  fLen=fLen+1; fields[fLen]=prefix..':version'
  fLen=fLen+1; fields[fLen]=versionText
  fLen=fLen+1; fields[fLen]=prefix..':col:'..item[7]
  fLen=fLen+1; fields[fLen]=versionText
  result[i]=versionText
  rfLen=rfLen+1; receiptFields[rfLen]='v'..i
  rfLen=rfLen+1; receiptFields[rfLen]=versionText
end
for _,view in ipairs(views) do
  local base=view[1]
  if view[3] == 'DELETE' or view[5] ~= '1' then
    delLen=delLen+1; delKeys[delLen]=KEYS[base]
    msetLen=msetLen+1; msetArgs[msetLen]=KEYS[base+1]
    msetLen=msetLen+1; msetArgs[msetLen]='1'
  else
    local vttl=tonumber(view[4])
    if vttl > 0 then redis.call('SETEX',KEYS[base],vttl,view[2])
    else
      msetLen=msetLen+1; msetArgs[msetLen]=KEYS[base]
      msetLen=msetLen+1; msetArgs[msetLen]=view[2]
    end
    delLen=delLen+1; delKeys[delLen]=KEYS[base+1]
  end
end
if msetLen > 0 then redis.call('MSET',unpack(msetArgs)) end
if delLen > 0 then redis.call('DEL',unpack(delKeys)) end
for _,hk in ipairs(hotAddOrder) do redis.call('ZADD',hk,unpack(hotAdds[hk])) end
for _,hk in ipairs(hotRemOrder) do redis.call('ZREM',hk,unpack(hotRems[hk])) end
for _,hk in ipairs(hotTrimOrder) do
  local spec=hotTrim[hk]
  local excess=redis.call('ZCARD',hk)-spec[1]
  if excess > 0 then
    local evicted=redis.call('ZRANGE',hk,0,excess-1)
    if #evicted > 0 then
      local evDel={}
      local pfx=spec[2]
      for k=1,#evicted do evDel[k]=pfx..evicted[k] end
      redis.call('DEL',unpack(evDel))
      redis.call('ZREM',hk,unpack(evicted))
    end
  end
end
local stream=redis.call('XADD',KEYS[1],'*',unpack(fields))
if channel ~= '' and invLen > 0 then
  for i=1,invLen do redis.call('PUBLISH',channel,invMsgs[i]) end
end
rfLen=rfLen+1; receiptFields[rfLen]='fingerprint'; rfLen=rfLen+1; receiptFields[rfLen]=legacy
rfLen=rfLen+1; receiptFields[rfLen]='stream'; rfLen=rfLen+1; receiptFields[rfLen]=stream
if logical then
  rfLen=rfLen+1; receiptFields[rfLen]='logicalFingerprint'; rfLen=rfLen+1; receiptFields[rfLen]=logical
end
redis.call('HSET',KEYS[2],unpack(receiptFields))
redis.call('EXPIRE',KEYS[2],86400)
table.insert(result,1,stream)
return result
""";

    private record Item(
            EntityBinding<Object, Object> binding,
            Object id,
            String payload,
            Map<String, String> columns,
            Map<String, Object> admissionColumns,
            Map<String, String> projections,
            OperationType type,
            long expected,
            String tenant,
            String intentToken) {}

    private final RedisClientOperations redis;
    private final EntityRegistry registry;
    private final RedisKeyStrategy keys;
    private final WriteBehindConfig config;
    private final RedisGuardrailConfig guardrail;
    private final RedisProducerGuard producer;
    private final String batchId;
    private final List<Item> items = new ArrayList<>();
    private final Set<String> identities = new HashSet<>();
    private boolean committed;
    private boolean encryptionRejected;
    private int maxColumns = 256;
    private boolean queryIndexesEnabled = true;
    private boolean compactBinaryStream;
    private com.reactor.cachedb.core.trace.TraceContextPropagator trace = com.reactor.cachedb.core.trace.TraceContexts.threadLocal();

    public RedisAtomicWriteBatch withCompactBinaryStream(boolean enabled) {
        if (!items.isEmpty()) throw new IllegalStateException("Configure stream encoding before adding operations");
        this.compactBinaryStream = enabled;
        return this;
    }

    public RedisAtomicWriteBatch withTraceContextPropagator(com.reactor.cachedb.core.trace.TraceContextPropagator value) {
        trace = Objects.requireNonNull(value); return this;
    }

    public RedisAtomicWriteBatch withQueryIndexConfig(QueryIndexConfig config) {
        if (!items.isEmpty()) throw new IllegalStateException("Configure indexes before adding operations");
        Objects.requireNonNull(config);
        queryIndexesEnabled = config.exactIndexEnabled() || config.rangeIndexEnabled() || config.prefixIndexEnabled() || config.textIndexEnabled();
        return this;
    }

    public RedisAtomicWriteBatch withMaxColumnsPerOperation(int limit) {
        if (limit < 1) throw new IllegalArgumentException("Column limit must be positive");
        if (!items.isEmpty())
            throw new IllegalStateException("Configure limits before adding operations");
        maxColumns = limit;
        return this;
    }

    public RedisAtomicWriteBatch(
            JedisPooled redis,
            EntityRegistry registry,
            RedisKeyStrategy keys,
            WriteBehindConfig config,
            RedisGuardrailConfig guardrail,
            RedisProducerGuard producer,
            String batchId) {
        this(JedisPooledOperations.of(redis), registry, keys, config, guardrail, producer, batchId);
    }

    private static final java.util.regex.Pattern BATCH_ID_PATTERN =
            java.util.regex.Pattern.compile("[A-Za-z0-9_-]{1,100}");
    private static final MessageDigest SHA_256_PROTOTYPE = createSha256Prototype();

    private static MessageDigest createSha256Prototype() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException failure) {
            throw new ExceptionInInitializerError(failure);
        }
    }

    private static MessageDigest newSha256() {
        try {
            return (MessageDigest) SHA_256_PROTOTYPE.clone();
        } catch (CloneNotSupportedException fallback) {
            try {
                return MessageDigest.getInstance("SHA-256");
            } catch (NoSuchAlgorithmException impossible) {
                throw new IllegalStateException(impossible);
            }
        }
    }

    public RedisAtomicWriteBatch(
            RedisClientOperations redis,
            EntityRegistry registry,
            RedisKeyStrategy keys,
            WriteBehindConfig config,
            RedisGuardrailConfig guardrail,
            RedisProducerGuard producer,
            String batchId) {
        if (batchId == null || !BATCH_ID_PATTERN.matcher(batchId).matches())
            throw new IllegalArgumentException("Invalid batch id");
        this.redis = redis;
        this.registry = registry;
        this.keys = keys;
        this.config = config;
        this.guardrail = guardrail;
        this.producer = producer;
        this.batchId = batchId;
    }

    @SuppressWarnings("unchecked")
    private EntityBinding<Object, Object> binding(Class<?> type) {
        if (encryptionRejected) throw new com.reactor.cachedb.core.crypto.CacheEncryptionException(
                com.reactor.cachedb.core.crypto.CacheEncryptionException.Code.INTENT_KEY_UNAVAILABLE);
        var found = registry.findByType(type);
        if (found.isPresent()) {
            var binding = found.get();
            com.reactor.cachedb.core.protection.TenantProtectionGate.requireLegacy(binding.metadata());
            com.reactor.cachedb.core.crypto.EncryptedStorageChecks.requireBound(binding.metadata(), binding.codec());
            requireTenant(binding.metadata());
            return (EntityBinding<Object, Object>) binding;
        }
        throw new IllegalArgumentException("Unregistered entity type: " + type.getName());
    }

    public <T> CacheWriteBatch put(T entity) {
        return put(entity, -1);
    }

    public <T> CacheWriteBatch put(T entity, long expectedVersion) {
        Objects.requireNonNull(entity, "entity");
        if (expectedVersion < -1) throw new IllegalArgumentException("Invalid expected version");
        var binding = binding(entity.getClass());
        try {
            try { com.reactor.cachedb.core.tenant.TenantAccess.verify(binding.metadata(), entity); }
            catch (com.reactor.cachedb.core.exception.CacheTenantAccessDeniedException denied) { throw new IllegalStateException("Atomic batch tenant mismatch", denied); }
            Object id =
                    Objects.requireNonNull(
                            binding.metadata().idAccessor().apply(entity), "Entity ID is required");
            var columns = new LinkedHashMap<String, String>();
            Map<String, Object> admission = DirectEntityColumnMap.viewOrColumns(entity, binding.metadata(), binding.codec());
            String intent = protectedBinding(binding) ? intentToken(binding.codec().encryptionIntentToken(entity,
                    new HashSet<>(binding.metadata().columns()))) : null;
            String redisPayload;
            if (protectedBinding(binding)) {
                // Single-pass AES-GCM encryption shared between Redis wire payload and write-behind queue!
                EntityCodec.EncodedWrite encoded = binding.codec().encodeWrite(entity);
                encoded.queuedColumns().forEach((k, v) -> columns.put(k, v == null ? null : v.toString()));
                redisPayload = encoded.wireText();
            } else {
                admission.forEach((k, v) -> columns.put(k, v == null ? null : v.toString()));
                redisPayload = binding.codec().toRedisValue(entity);
            }
            add(
                    new Item(
                            binding,
                            id,
                            redisPayload,
                            columns,
                            admission,
                            projectionPayloads(binding, entity, id),
                            OperationType.UPSERT,
                            expectedVersion, requireTenant(binding.metadata()), intent));
            return this;
        } catch (RuntimeException failure) {
            if (protectedBinding(binding)) {
                encryptionRejected = true;
                if (failure instanceof com.reactor.cachedb.core.crypto.CacheEncryptionException safe)
                    throw new com.reactor.cachedb.core.crypto.CacheEncryptionException(safe.code());
                throw com.reactor.cachedb.core.crypto.EncryptedCodecSupport.invalidValue();
            }
            throw failure;
        }
    }

    public <T, ID> CacheWriteBatch delete(Class<T> type, ID id) {
        var binding = binding(type);
        try {
            Objects.requireNonNull(id, "id");
            String intent = protectedBinding(binding) ? intentToken(binding.codec().encryptionIntentFingerprint(
                    List.of("delete-v1", com.reactor.cachedb.core.crypto.EncryptedCodecSupport.rowId(id.toString()), requireTenant(binding.metadata())))) : null;
            var projections = new LinkedHashMap<String, String>();
            for (var view : registry.projections(binding.metadata().entityName()))
                projections.put(view.projection().name(), "");
            add(
                    new Item(
                            binding,
                            id,
                            "",
                            new LinkedHashMap<>(),
                            Map.of(),
                            projections,
                            OperationType.DELETE,
                            -1, requireTenant(binding.metadata()), intent));
            return this;
        } catch (RuntimeException failure) {
            if (protectedBinding(binding)) {
                encryptionRejected = true;
                if (failure instanceof com.reactor.cachedb.core.crypto.CacheEncryptionException safe)
                    throw new com.reactor.cachedb.core.crypto.CacheEncryptionException(safe.code());
                throw com.reactor.cachedb.core.crypto.EncryptedCodecSupport.invalidValue();
            }
            throw failure;
        }
    }

    public <T, ID> CacheWriteBatch patch(Class<T> type, ID id, Map<String, Object> updates) {
        var binding = binding(type); var metadata = binding.metadata();
        try {
            Objects.requireNonNull(id, "id");
            if (updates == null || updates.isEmpty() || updates.size() > maxColumns)
                throw new IllegalArgumentException("Atomic PATCH requires a bounded nonempty column set");
            for (String column : updates.keySet()) if (!metadata.columns().contains(column)
                    || column.equals(metadata.idColumn()) || column.equals(metadata.versionColumn())
                    || column.equals(metadata.tenantFieldName())
                    || column.equals(metadata.deletedColumn())) throw new IllegalArgumentException("Invalid PATCH column");
            if (protectedBinding(binding)) {
                intentToken(binding.codec().encryptionIntentFingerprint(List.of("availability-v1")));
                for (var update : updates.entrySet())
                    if (update.getValue() instanceof PatchDeltaSpec)
                        throw com.reactor.cachedb.core.crypto.EncryptedCodecSupport.invalidValue();
            }
            var delta = binding.codec().normalizePatchColumns(updates);
            var values = redis.mget(keys.entityKey(metadata.redisNamespace(), id),
                    keys.versionKey(metadata.redisNamespace(), id), keys.tombstoneKey(metadata.redisNamespace(), id));
            if (values.get(0) == null || values.get(1) == null || values.get(2) != null)
                throw new IllegalStateException("Atomic PATCH requires a complete hot, versioned, nondeleted entity");
            addPatchedEntity(binding, metadata, id, delta, values.get(0), values.get(1));
            return this;
        } catch (RuntimeException failure) {
            if (protectedBinding(binding)) {
                encryptionRejected = true;
                if (failure instanceof com.reactor.cachedb.core.crypto.CacheEncryptionException safe)
                    throw new com.reactor.cachedb.core.crypto.CacheEncryptionException(safe.code());
                throw com.reactor.cachedb.core.crypto.EncryptedCodecSupport.invalidValue();
            }
            throw failure;
        }
    }

    /**
     * Batched atomic PATCH across multiple entities of {@code type} using a single {@code MGET} RTT
     * for all {@code (entity, version, tombstone)} triples instead of N sequential {@code MGET} RTTs.
     */
    public <T, ID> CacheWriteBatch patchAll(Class<T> type, Map<ID, Map<String, Object>> updatesById) {
        Objects.requireNonNull(updatesById, "updatesById");
        if (updatesById.isEmpty()) {
            return this;
        }
        if (updatesById.size() == 1) {
            var only = updatesById.entrySet().iterator().next();
            return patch(type, only.getKey(), only.getValue());
        }
        var binding = binding(type);
        var metadata = binding.metadata();
        boolean isProtected = protectedBinding(binding);
        try {
            if (isProtected) {
                intentToken(binding.codec().encryptionIntentFingerprint(List.of("availability-v1")));
            }
            int count = updatesById.size();
            ArrayList<ID> ids = new ArrayList<>(count);
            ArrayList<Map<String, Object>> normalizedDeltas = new ArrayList<>(count);
            String[] mgetKeys = new String[count * 3];
            String ns = metadata.redisNamespace();
            int idx = 0;
            for (var entry : updatesById.entrySet()) {
                ID id = Objects.requireNonNull(entry.getKey(), "id");
                Map<String, Object> updates = entry.getValue();
                if (updates == null || updates.isEmpty() || updates.size() > maxColumns)
                    throw new IllegalArgumentException("Atomic PATCH requires a bounded nonempty column set");
                for (String column : updates.keySet()) {
                    if (!metadata.columns().contains(column)
                            || column.equals(metadata.idColumn()) || column.equals(metadata.versionColumn())
                            || column.equals(metadata.tenantFieldName())
                            || column.equals(metadata.deletedColumn())) {
                        throw new IllegalArgumentException("Invalid PATCH column");
                    }
                }
                if (isProtected) {
                    for (var update : updates.entrySet()) {
                        if (update.getValue() instanceof PatchDeltaSpec) {
                            throw com.reactor.cachedb.core.crypto.EncryptedCodecSupport.invalidValue();
                        }
                    }
                }
                ids.add(id);
                normalizedDeltas.add(binding.codec().normalizePatchColumns(updates));
                int base = idx * 3;
                mgetKeys[base] = keys.entityKey(ns, id);
                mgetKeys[base + 1] = keys.versionKey(ns, id);
                mgetKeys[base + 2] = keys.tombstoneKey(ns, id);
                idx++;
            }
            List<String> values = redis.mget(mgetKeys);
            for (int i = 0; i < count; i++) {
                int base = i * 3;
                String rawEntity = values.get(base);
                String rawVersion = values.get(base + 1);
                String rawTombstone = values.get(base + 2);
                if (rawEntity == null || rawVersion == null || rawTombstone != null) {
                    throw new IllegalStateException("Atomic PATCH requires a complete hot, versioned, nondeleted entity");
                }
                addPatchedEntity(binding, metadata, ids.get(i), normalizedDeltas.get(i), rawEntity, rawVersion);
            }
            return this;
        } catch (RuntimeException failure) {
            if (isProtected) {
                encryptionRejected = true;
                if (failure instanceof com.reactor.cachedb.core.crypto.CacheEncryptionException safe)
                    throw new com.reactor.cachedb.core.crypto.CacheEncryptionException(safe.code());
                throw com.reactor.cachedb.core.crypto.EncryptedCodecSupport.invalidValue();
            }
            throw failure;
        }
    }

    private void addPatchedEntity(
            EntityBinding<Object, Object> binding,
            EntityMetadata<Object, Object> metadata,
            Object id,
            Map<String, Object> delta,
            String rawEntity,
            String rawVersion) {
        Object previous = binding.codec().fromRedisValue(rawEntity);
        com.reactor.cachedb.core.tenant.TenantAccess.verify(metadata, previous);
        Object entity = binding.codec().applyPatch(previous, delta);
        Map<String, Object> full = DirectEntityColumnMap.viewOrColumns(entity, metadata, binding.codec());
        var columns = new LinkedHashMap<String, String>(delta.size() + 3);
        String intent;
        String redisPayload;
        if (protectedBinding(binding)) {
            intent = intentToken(binding.codec().encryptionIntentToken(entity, new HashSet<>(delta.keySet())));
            // Single-pass AES-GCM encryption shared between Redis wire payload and write-behind delta!
            EntityCodec.EncodedWrite encoded = binding.codec().encodeWrite(entity);
            Map<String, Object> allQueued = encoded.queuedColumns();
            for (String col : delta.keySet()) {
                Object val = allQueued.get(col);
                columns.put(col, val == null ? null : val.toString());
            }
            Object qFmt = allQueued.get(com.reactor.cachedb.core.crypto.EncryptedCodecSupport.QUEUE_FORMAT);
            if (qFmt != null) {
                columns.put(com.reactor.cachedb.core.crypto.EncryptedCodecSupport.QUEUE_FORMAT, qFmt.toString());
            }
            Object qTenant = allQueued.get(com.reactor.cachedb.core.crypto.EncryptedCodecSupport.QUEUE_TENANT);
            if (qTenant != null) {
                columns.put(com.reactor.cachedb.core.crypto.EncryptedCodecSupport.QUEUE_TENANT, qTenant.toString());
            }
            redisPayload = encoded.wireText();
        } else {
            intent = null;
            delta.forEach((column, value) -> columns.put(column, value == null ? null : value.toString()));
            redisPayload = binding.codec().toRedisValue(entity);
        }
        add(new Item(binding, id, redisPayload, columns, full,
                projectionPayloads(binding, entity, id), OperationType.PATCH,
                Long.parseLong(rawVersion), requireTenant(metadata), intent));
    }

    private void add(Item item) {
        var route = com.reactor.cachedb.core.route.RouteCacheContext.currentContract();
        if (route != null && route.tenantQuota().bounded())
            throw new IllegalStateException(
                    "Atomic batches cannot bypass a bounded tenant admission contract");
        if (item.columns.size() + 2 > maxColumns + (protectedBinding(item.binding) ? 2 : 0))
            throw new IllegalArgumentException("Atomic write exceeds the configured column limit");
        if (committed) throw new IllegalStateException("Batch already committed");
        if (items.size() >= MAX_ITEMS)
            throw new IllegalArgumentException("Atomic batch exceeds 100 operations");
        String identity = keys.entityKey(item.binding.metadata().redisNamespace(), item.id);
        if (!identities.add(identity))
            throw new IllegalArgumentException("Duplicate entity in atomic batch");
        items.add(item);
    }

    private static String requireTenant(EntityMetadata<?, ?> metadata) {
        if (metadata.tenantFieldName() == null) return "";
        String tenant;
        try { tenant = com.reactor.cachedb.core.tenant.TenantAccess.active(metadata); }
        catch (com.reactor.cachedb.core.exception.CacheTenantAccessDeniedException denied) {
            throw new IllegalStateException("Tenant atomic batches require an explicit tenant scope", denied);
        }
        if (tenant == null) throw new IllegalStateException("Tenant atomic batches require an explicit tenant scope");
        return tenant;
    }

    @SuppressWarnings("unchecked")
    private void verifyTenantItems() {
        var unknown = new LinkedHashMap<EntityBinding<Object, Object>, List<Item>>();
        var ownerKeys = new ArrayList<String>();
        var tenantItems = new ArrayList<Item>();
        for (Item item : items) {
            if (item.tenant.isEmpty()) continue;
            if (!item.tenant.equals(requireTenant(item.binding.metadata()))) throw new IllegalStateException("Atomic batch tenant scope changed");
            tenantItems.add(item);
            ownerKeys.add(keys.versionKey(item.binding.metadata().redisNamespace(), item.id) + ":tenant");
        }
        if (tenantItems.isEmpty()) return;
        var owners = redis.mget(ownerKeys.toArray(String[]::new));
        for (int i = 0; i < tenantItems.size(); i++) {
            var item = tenantItems.get(i); String owner = owners.get(i);
            if (owner != null && !owner.equals(item.tenant) || owner == null && item.type == OperationType.DELETE)
                throw new IllegalStateException("Atomic batch tenant mismatch");
            if (owner == null && hasProtectedItems())
                throw com.reactor.cachedb.core.crypto.EncryptedCodecSupport.invalidValue();
            if (owner == null) unknown.computeIfAbsent(item.binding, ignored -> new ArrayList<>()).add(item);
        }
        for (var group : unknown.entrySet()) {
            if (!(group.getKey().byIdLoader() instanceof com.reactor.cachedb.core.page.EntityOwnershipLoader<?> loader))
                throw new IllegalStateException("Tenant batch bootstrap requires a complete EntityOwnershipLoader");
            var ids = group.getValue().stream().map(Item::id).toList();
            Map<Object, String> source;
            try (var admin = com.reactor.cachedb.core.tenant.CacheTenantContext.administrative()) {
                source = ((com.reactor.cachedb.core.page.EntityOwnershipLoader<Object>) loader).loadTenantOwners(ids);
            }
            if (source == null || !new HashSet<>(ids).containsAll(source.keySet())) throw new IllegalStateException("Invalid source ownership result");
            for (Item item : group.getValue()) {
                String owner = source.get(item.id);
                if (source.containsKey(item.id) && !item.tenant.equals(owner))
                    throw new IllegalStateException("Atomic batch source tenant mismatch");
            }
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, String> projectionPayloads(
            EntityBinding<Object, Object> binding, Object entity, Object id) {
        var projections = registry.projections(binding.metadata().entityName());
        if (projections.isEmpty()) {
            return Map.of();
        }
        Map<String, String> result = LinkedHashMap.newLinkedHashMap(projections.size());
        for (var view : projections) {
            var projection =
                    (com.reactor.cachedb.core.projection.EntityProjection<Object, Object, Object>)
                            view.projection();
            Object value =
                    Objects.requireNonNull(
                            projection.projector().apply(entity), "Null batch projection");
            if (!id.equals(projection.idAccessor().apply(value)))
                throw new IllegalArgumentException("Batch projection must retain entity identity");
            var projCodec = projection.codec();
            result.put(
                    projection.name(),
                    projCodec.binaryWireCodec()
                            ? projCodec.toBinaryRedisValue(value)
                            : projCodec.toRedisValue(value));
        }
        return result;
    }

    public CacheWriteBatchReceipt commit() {
        if (encryptionRejected) throw new com.reactor.cachedb.core.crypto.CacheEncryptionException(
                com.reactor.cachedb.core.crypto.CacheEncryptionException.Code.INTENT_KEY_UNAVAILABLE);
        var route = com.reactor.cachedb.core.route.RouteCacheContext.currentContract();
        if (route != null && route.tenantQuota().bounded())
            throw new IllegalStateException("Atomic batches cannot bypass a bounded tenant admission contract");
        if (committed || items.isEmpty())
            throw new IllegalStateException("Empty or committed batch");
        if (!config.enabled())
            throw new IllegalStateException("Atomic batch requires write-behind");
        boolean protectedBatch = hasProtectedItems();
        if (!protectedBatch) {
            verifyTenantItems();
            if (producer != null) producer.applyBackpressure();
        }
        List<String> redisKeys = new ArrayList<>();
        String batchStream = keys.writeStreamKey(config.activeStreamKey(), items.get(0).binding.metadata().redisNamespace());
        redisKeys.add(batchStream);
        redisKeys.add(batchStream + ":batch:" + batchId);
        List<String> arguments =
                new ArrayList<>(
                        List.of(
                                "",
                                Integer.toString(items.size()),
                                Long.toString(
                                        guardrail.enabled() && guardrail.rejectWritesOnHardLimit()
                                                ? guardrail.writeBehindBacklogHardLimit()
                                                : 0),
                                Long.toString(System.currentTimeMillis())));
        var mapper = new RedisWriteOperationMapper(trace, registry)
                .withCompactBinaryStream(compactBinaryStream);
        var traceMetadata = com.reactor.cachedb.core.trace.TraceContexts.boundedCopy(trace.capture());
        Map<String, String> fields = new LinkedHashMap<>();
        if (!traceMetadata.isEmpty()) fields.put("traceMetadata", com.reactor.cachedb.core.trace.TraceMetadataCodec.encode(traceMetadata));
        fields.put("type", "UPSERT");
        fields.put("entity", "__atomic_batch");
        fields.put("table", "__atomic_batch");
        fields.put("namespace", "__atomic_batch");
        fields.put("id", batchId);
        fields.put("version", "1");
        fields.put("idColumn", "id");
        fields.put("versionColumn", "entity_version");
        fields.put("createdAt", Instant.now().toString());
        fields.put("transactionGroupId", batchId);
        fields.put("batchCount", Integer.toString(items.size()));
        boolean publishInvalidations = nearInvalidationPublisher.getAsBoolean();
        List<String> viewArguments = new ArrayList<>();
        int viewCount = 0;
        for (int i = 0; i < items.size(); i++) {
            var item = items.get(i);
            var metadata = item.binding.metadata();
            String ns = metadata.redisNamespace();
            redisKeys.addAll(
                    List.of(
                            keys.entityKey(ns, item.id),
                            keys.versionKey(ns, item.id),
                            keys.tombstoneKey(ns, item.id),
                            keys.hotSetKey(ns),
                            keys.indexDegradedKey(ns), keys.indexAllKey(ns), keys.versionKey(ns, item.id) + ":tenant"));
            var policy =
                    producer == null
                            ? item.binding.cachePolicy()
                            : producer.effectiveCachePolicy(item.binding.cachePolicy());
            if (!policy.nearCachePolicy().enabled() && metadata.nearCachePolicy().enabled())
                policy = policy.withNearCachePolicy(metadata.nearCachePolicy());
            if (policy.nearCachePolicy().enabled() && publishInvalidations) {
                fields.put("nearInvalidationChannel", keys.nearInvalidationChannel());
                fields.put("b" + i + ":nearInvalidation", RedisNearCacheCoordinator.message(ns, item.id));
            }
            boolean admit =
                    item.type != OperationType.DELETE
                            && policy.shouldAdmit(
                                    item.admissionColumns, CacheAdmissionSource.WRITE);
            String payloadKey = keys.entityKey(ns, item.id);
            arguments.addAll(
                    List.of(
                            item.id.toString(),
                            item.payload,
                            Long.toString(item.expected),
                            item.type.name(),
                            Long.toString(policy.entityTtlSeconds()),
                            admit ? "1" : "0",
                            metadata.versionColumn(),
                            Integer.toString(policy.hotEntityLimit()),
                            payloadKey.substring(
                                    0, payloadKey.length() - item.id.toString().length()),
                            queryIndexesEnabled || !metadata.partitionedSortIndexes().isEmpty()
                                    || !metadata.compositeSortColumns().isEmpty() ? "1" : "0", item.tenant));
            if (protectedBatch) arguments.add(item.tenant.isEmpty() ? "0" : "1");
            for (var view : item.projections.entrySet()) {
                String viewNamespace = ns + ":projection:" + view.getKey();
                int base = redisKeys.size() + 1;
                redisKeys.addAll(
                        List.of(
                                keys.entityKey(viewNamespace, item.id),
                                keys.tombstoneKey(viewNamespace, item.id),
                                keys.indexDegradedKey(viewNamespace), keys.indexAllKey(viewNamespace)));
                viewArguments.addAll(
                        List.of(
                                Integer.toString(base),
                                view.getValue(),
                                item.type.name(),
                                Long.toString(policy.entityTtlSeconds()),
                                admit ? "1" : "0", queryIndexesEnabled ? "1" : "0"));
                viewCount++;
            }
            var columns = new LinkedHashMap<>(item.columns);
            if (metadata.deletedColumn() != null && item.type != OperationType.PATCH)
                columns.put(
                        metadata.deletedColumn(),
                        item.type == OperationType.DELETE
                                ? metadata.deletedMarkerValue()
                                : metadata.activeMarkerValue());
            columns.put(metadata.idColumn(), item.id.toString());
            var operation =
                    new QueuedWriteOperation(
                                    item.type,
                                    metadata.entityName(),
                                    metadata.tableName(),
                                    ns,
                                    "",
                                    metadata.idColumn(),
                                    metadata.versionColumn(),
                                    metadata.deletedColumn(),
                                    item.id.toString(),
                                    columns,
                                    0,
                                    Instant.now(),
                                    item.type == OperationType.PATCH ? ns : "",
                                    item.type == OperationType.PATCH ? item.id.toString() : "",
                                    item.type == OperationType.PATCH ? item.expected : 0,
                                    "", List.of(), traceMetadata)
                            .inTransaction(batchId);
            for (var field : mapper.toBody(operation).entrySet())
                fields.put("b" + i + ":" + field.getKey(), field.getValue());
            fields.remove("b" + i + ":version");
            fields.remove("b" + i + ":col:" + metadata.versionColumn());
        }
        // Projection keys follow all fixed entity key blocks.
        List<String> fixedKeys = new ArrayList<>(List.of(redisKeys.get(0), redisKeys.get(1)));
        List<String> projectionKeys = new ArrayList<>();
        int cursor = 2;
        for (var item : items) {
            fixedKeys.addAll(redisKeys.subList(cursor, cursor + 7));
            cursor += 7;
            int length = item.projections.size() * 4;
            projectionKeys.addAll(redisKeys.subList(cursor, cursor + length));
            cursor += length;
        }
        fixedKeys.addAll(projectionKeys);
        redisKeys = fixedKeys;
        for (int i = 0; i < viewArguments.size(); i += 6)
            viewArguments.set(i, Integer.toString(3 + items.size() * 7 + (i / 6) * 4));
        arguments.add(Integer.toString(viewCount));
        arguments.addAll(viewArguments);
        if (fields.size() > 2000)
            throw new IllegalArgumentException("Atomic batch exceeds 2000 stream fields");
        int streamFieldsStart = arguments.size();
        for (var field : fields.entrySet()) {
            arguments.add(field.getKey());
            arguments.add(field.getValue());
        }
        long bytes = 0;
        for (String argument : arguments) bytes += com.reactor.cachedb.core.codec.Utf8Length.of(argument);
        if (bytes > MAX_BYTES) throw new IllegalArgumentException("Atomic batch exceeds 4 MiB");
        if (protectedBatch) arguments.set(0, protectedFingerprint(redisKeys));
        else {
            // Keep the old wire hash byte-for-byte for old scripts/callers and old receipts.
            String legacy = fingerprint(redisKeys, arguments, streamFieldsStart);
            arguments.set(0, "~L2:" + legacy + ":" + logicalFingerprint(redisKeys));
        }
        if (bytes > MAX_BYTES - com.reactor.cachedb.core.codec.Utf8Length.of(arguments.get(0)))
            throw new IllegalArgumentException("Atomic batch exceeds 4 MiB");
        if (protectedBatch) {
            verifyTenantItems();
            if (producer != null) producer.applyBackpressure();
        }
        if (redis.clustered()) {
            try { redis.requireSameSlot(redisKeys); }
            catch (IllegalArgumentException crossSlot) {
                throw new IllegalArgumentException("Atomic write batch across different Redis Cluster slots requires a shared hash-tag scope", crossSlot);
            }
        }
        List<?> reply;
        try {
            Object raw = redis.eval(APPLY, redisKeys, arguments);
            if (!(raw instanceof List<?> values) || values.size() != items.size() + 1
                    || !validStreamId(receiptScalar(values.getFirst(), true)))
                throw new IllegalStateException("Invalid batch receipt response");
            reply = values;
        }
        catch (redis.clients.jedis.exceptions.JedisDataException denied) {
            if (denied.getMessage() != null && denied.getMessage().contains("TENANT_MISMATCH"))
                throw new IllegalStateException("Atomic batch tenant mismatch", denied);
            throw denied;
        }
        List<Long> versions = new ArrayList<>();
        for (int i = 1; i < reply.size(); i++) {
            String version = receiptScalar(reply.get(i), false);
            if (!decimal(version, "9007199254740991", true))
                throw new IllegalStateException("Invalid batch receipt response");
            versions.add(Long.parseLong(version));
        }
        committed = true;
        List<WriteDependency> dependencies = new ArrayList<>();
        for (int i = 0; i < items.size(); i++) {
            var item = items.get(i);
            dependencies.add(
                    new WriteDependency(
                            item.binding.metadata().redisNamespace(),
                            item.id.toString(),
                            versions.get(i)));
        }
        return new CacheWriteBatchReceipt(batchId, receiptScalar(reply.getFirst(), true), versions, dependencies);
    }

    private static String receiptScalar(Object value, boolean stream) {
        if (value instanceof String text) return text;
        if (stream && value != null && value.getClass() == redis.clients.jedis.StreamEntryID.class)
            return value.toString();
        if (!stream && (value instanceof Byte || value instanceof Short
                || value instanceof Integer || value instanceof Long)) return value.toString();
        throw new IllegalStateException("Invalid batch receipt response");
    }

    private static boolean decimal(String value, String maximum, boolean positive) {
        int length = value.length();
        if (length == 0 || length > maximum.length() || length > 1 && value.charAt(0) == '0'
                || positive && value.equals("0")) return false;
        for (int i = 0; i < length; i++)
            if (value.charAt(i) < '0' || value.charAt(i) > '9') return false;
        return length < maximum.length() || value.compareTo(maximum) <= 0;
    }

    private static boolean validStreamId(String value) {
        if (value.length() > 41 || value.equals("0-0")) return false;
        int separator = value.indexOf('-');
        return separator > 0 && decimal(value.substring(0, separator), "18446744073709551615", false)
                && decimal(value.substring(separator + 1), "18446744073709551615", false);
    }

    private static boolean protectedBinding(EntityBinding<?, ?> binding) {
        return com.reactor.cachedb.core.crypto.EncryptedStorageChecks.protectedEntity(binding.metadata());
    }

    private boolean hasProtectedItems() { return items.stream().anyMatch(item -> protectedBinding(item.binding)); }

    private static String intentToken(String token) {
        if (token == null || token.length() != 47 || !token.startsWith("~I1:"))
            throw new com.reactor.cachedb.core.crypto.CacheEncryptionException(
                    com.reactor.cachedb.core.crypto.CacheEncryptionException.Code.INTENT_KEY_UNAVAILABLE);
        for (int i = 4; i < token.length(); i++) {
            char c = token.charAt(i);
            if (!(c >= 'A' && c <= 'Z' || c >= 'a' && c <= 'z' || c >= '0' && c <= '9' || c == '-' || c == '_'))
                throw new com.reactor.cachedb.core.crypto.CacheEncryptionException(
                        com.reactor.cachedb.core.crypto.CacheEncryptionException.Code.INTENT_KEY_UNAVAILABLE);
        }
        if ("AEIMQUYcgkosw048".indexOf(token.charAt(46)) < 0)
            throw new com.reactor.cachedb.core.crypto.CacheEncryptionException(
                    com.reactor.cachedb.core.crypto.CacheEncryptionException.Code.INTENT_KEY_UNAVAILABLE);
        return token;
    }

    private String protectedFingerprint(List<String> redisKeys) {
        var parts = new ArrayList<String>();
        parts.add("atomic-business-v1"); parts.add(batchId);
        parts.add(Integer.toString(redisKeys.size())); parts.addAll(redisKeys);
        EntityCodec<Object> signingCodec = null;
        for (Item item : items) {
            var metadata = item.binding.metadata();
            parts.add("member"); parts.add(item.type.name());
            parts.add(metadata.entityName()); parts.add(metadata.tableName()); parts.add(metadata.redisNamespace());
            parts.add(metadata.idColumn()); parts.add(metadata.versionColumn()); parts.add(metadata.deletedColumn());
            parts.add(metadata.activeMarkerValue()); parts.add(metadata.deletedMarkerValue());
            parts.add(item.id.toString()); parts.add(item.tenant);
            // PATCH's hot read/CAS version is derived state, not the caller's assignment intent.
            parts.add(item.type == OperationType.PATCH ? "hot-patch" : Long.toString(item.expected));
            if (protectedBinding(item.binding)) {
                if (signingCodec == null) signingCodec = item.binding.codec();
                parts.add("protected"); parts.add(intentToken(item.intentToken));
            } else {
                parts.add("logical");
                if (item.type == OperationType.UPSERT) parts.add(item.payload);
                var columns = new TreeMap<>(item.columns);
                parts.add(Integer.toString(columns.size()));
                for (var entry : columns.entrySet()) { parts.add(entry.getKey()); parts.add(entry.getValue()); }
            }
            parts.add(Integer.toString(item.projections.size()));
            for (var projection : new TreeMap<>(item.projections).entrySet()) {
                parts.add(projection.getKey());
                if (item.type == OperationType.UPSERT) parts.add(projection.getValue());
            }
        }
        if (signingCodec == null) throw com.reactor.cachedb.core.crypto.EncryptedCodecSupport.unbound();
        return intentToken(signingCodec.encryptionIntentFingerprint(parts));
    }

    private String logicalFingerprint(List<String> redisKeys) {
        var hash = newSha256();
        frame(hash, "cachedb-batch-logical-v2");
        frame(hash, redisKeys.get(0)); frame(hash, redisKeys.get(1));
        frame(hash, Integer.toString(items.size()));
        int member = 0, projectionOffset = 2 + items.size() * 7;
        for (Item item : items) {
            var metadata = item.binding.metadata();
            frame(hash, "member");
            for (int k = 0; k < 7; k++) frame(hash, redisKeys.get(2 + member * 7 + k));
            member++;
            frame(hash, metadata.entityName()); frame(hash, metadata.tableName());
            frame(hash, metadata.redisNamespace()); frame(hash, metadata.idColumn());
            frame(hash, metadata.versionColumn()); frame(hash, metadata.deletedColumn());
            frame(hash, metadata.activeMarkerValue()); frame(hash, metadata.deletedMarkerValue());
            frame(hash, item.id.toString()); frame(hash, item.tenant); frame(hash, item.type.name());
            frame(hash, item.type == OperationType.PATCH ? "hot-patch" : Long.toString(item.expected));
            if (item.type == OperationType.UPSERT) frame(hash, item.payload);
            var columns = new TreeMap<>(item.columns);
            frame(hash, Integer.toString(columns.size()));
            for (var column : columns.entrySet()) { frame(hash, column.getKey()); frame(hash, column.getValue()); }
            var projections = new TreeMap<String, Integer>();
            for (String name : item.projections.keySet()) { projections.put(name, projectionOffset); projectionOffset += 4; }
            frame(hash, Integer.toString(projections.size()));
            for (var projection : projections.entrySet()) {
                frame(hash, projection.getKey());
                if (item.type == OperationType.UPSERT) frame(hash, item.projections.get(projection.getKey()));
                for (int k = 0; k < 4; k++) frame(hash, redisKeys.get(projection.getValue() + k));
            }
        }
        return HexFormat.of().formatHex(hash.digest());
    }

    private static final ThreadLocal<byte[]> DIGEST_SCRATCH = ThreadLocal.withInitial(() -> new byte[2048]);

    private static void updateUtf8(MessageDigest hash, String value, byte[] scratch) {
        int len = value.length();
        int pos = 0;
        int limit = scratch.length - 4;
        for (int i = 0; i < len; i++) {
            if (pos > limit) {
                hash.update(scratch, 0, pos);
                pos = 0;
            }
            char c = value.charAt(i);
            if (c < 0x80) {
                scratch[pos++] = (byte) c;
            } else if (c < 0x800) {
                scratch[pos++] = (byte) (0xc0 | (c >>> 6));
                scratch[pos++] = (byte) (0x80 | (c & 0x3f));
            } else if (Character.isHighSurrogate(c) && i + 1 < len && Character.isLowSurrogate(value.charAt(i + 1))) {
                int cp = Character.toCodePoint(c, value.charAt(++i));
                scratch[pos++] = (byte) (0xf0 | (cp >>> 18));
                scratch[pos++] = (byte) (0x80 | ((cp >>> 12) & 0x3f));
                scratch[pos++] = (byte) (0x80 | ((cp >>> 6) & 0x3f));
                scratch[pos++] = (byte) (0x80 | (cp & 0x3f));
            } else if (Character.isSurrogate(c)) {
                scratch[pos++] = (byte) '?';
            } else {
                scratch[pos++] = (byte) (0xe0 | (c >>> 12));
                scratch[pos++] = (byte) (0x80 | ((c >>> 6) & 0x3f));
                scratch[pos++] = (byte) (0x80 | (c & 0x3f));
            }
        }
        if (pos > 0) {
            hash.update(scratch, 0, pos);
        }
    }

    /** A negative length represents null; embedded NULs cannot alias field boundaries. */
    private static void frame(MessageDigest hash, String value) {
        if (value == null) {
            byte[] s = DIGEST_SCRATCH.get();
            s[0] = -1; s[1] = -1; s[2] = -1; s[3] = -1;
            hash.update(s, 0, 4);
            return;
        }
        int length = (int) com.reactor.cachedb.core.codec.Utf8Length.of(value);
        byte[] s = DIGEST_SCRATCH.get();
        s[0] = (byte) (length >>> 24);
        s[1] = (byte) (length >>> 16);
        s[2] = (byte) (length >>> 8);
        s[3] = (byte) length;
        hash.update(s, 0, 4);
        if (length > 0) {
            updateUtf8(hash, value, s);
        }
    }

    private static String fingerprint(List<String> keys, List<String> args, int streamFieldsStart) {
        var hash = newSha256();
        byte[] scratch = DIGEST_SCRATCH.get();
        for (int i = 0, n = keys.size(); i < n; i++) {
            updateUtf8(hash, keys.get(i), scratch);
            hash.update((byte) 0);
        }
        for (int i = 1, n = args.size(); i < n; i++) {
            String arg = args.get(i);
            if (i >= streamFieldsStart && (i - streamFieldsStart) % 2 == 0
                    && (arg.equals("traceMetadata") || arg.endsWith(":traceMetadata")
                        || arg.equals("nearInvalidationChannel") || arg.endsWith(":nearInvalidation"))) { i++; continue; }
            if (i == 3) continue; // Acceptance clock is not part of the retry identity.
            if (i > 0 && args.get(i - 1).endsWith("createdAt")) continue;
            updateUtf8(hash, arg, scratch);
            hash.update((byte) 0);
        }
        return HexFormat.of().formatHex(hash.digest());
    }
}
