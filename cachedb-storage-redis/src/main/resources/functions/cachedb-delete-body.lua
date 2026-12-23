-- Shared DELETE producer. Both FCALL and bounded retention call this exact function.
local function cachedb_delete(keys, args, allocatorRunId, batchCtx)
    local entityKey = keys[1]
    local versionKey = keys[2]
    local tombstoneKey = keys[3]
    local streamKey = keys[4]
    local compactionPayloadKey = keys[5]
    local compactionPendingKey = keys[6]
    local compactionStreamKey = keys[7]
    local compactionStatsKey = keys[8]
    local versionKeyTtl = tonumber(args[3])
    local tombstoneTtl = tonumber(args[4])
    local durableCompaction = args[5] == '1'
    local observationTag = args[6]
    local entityName = args[7]
    local tableName = args[8]
    local namespace = args[9]
    local idColumn = args[10]
    local versionColumn = args[11]
    local deletedColumn = args[12]
    local deletedMarkerValue = args[13]
    local id = args[14]
    local createdAt = args[15]
    local traceMetadata = args[16] or ''
    local invalidationChannel = args[17] or ''
    local invalidationMessage = args[18] or ''
    local expectedVersion = tonumber(args[21] or '-1')
    local generation = nil
    local tenantToken = nil
    local generationScope = nil
    local generationMarker = args[22] or ''
    if generationMarker ~= '' then
        local generationIndex = tonumber(args[23] or '')
        generation = args[24] or ''
        tenantToken = args[25] or ''
        generationScope = args[26] or ''
        if generationMarker ~= 'cachedb:generation:v1'
                or generationIndex == nil or generationIndex % 1 ~= 0
                or generationIndex < 9 or generationIndex >= #keys
                or not string.match(generation, '^[1-9][0-9]*$') or #generation > 19
                or (#generation == 19 and generation > '9223372036854775807')
                or #tenantToken ~= 64 or not string.match(tenantToken, '^[0-9a-f]+$')
                or #generationScope ~= 64 or not string.match(generationScope, '^[0-9a-f]+$') then
            return redis.error_reply('CacheDB generation protocol invalid')
        end
        local generationKey = keys[generationIndex]
        local genMemo = batchCtx and batchCtx.gen and batchCtx.gen[generationKey]
        if genMemo ~= generation then
            local gVals = redis.call('HMGET', generationKey, 'state', 'generation')
            if gVals[1] ~= 'OPEN' or gVals[2] ~= generation then
                return redis.error_reply('CacheDB generation closed or changed')
            end
            if batchCtx and batchCtx.gen then batchCtx.gen[generationKey] = generation end
        end
    end
    if args[19] == 'cachedb:tenant:v1' then
        local tenant = args[20]
        if tenant == nil or redis.call('GET', keys[#keys]) ~= tenant then
            if generation ~= nil then
                return redis.error_reply('CDB_TENANT_OWNER_MIGRATION_REQUIRED')
            end
            return redis.error_reply('CacheDB tenant access denied')
        end
    end
    local currentVersion = 0
    if generation ~= nil or (expectedVersion ~= nil and expectedVersion >= 0) then
        currentVersion = tonumber(redis.call('GET', versionKey) or '0')
    end
    if args[30]~=nil then
        local ri=tonumber(args[31] or '')
        if not generation or args[30]~='cachedb:runtime:v1' or not ri or ri%1~=0
            or ri<9 or ri>=#keys or ri==tonumber(args[23]) or ri==tonumber(args[28])
            or ri==tonumber(args[29]) or #args~=32 then return redis.error_reply('CDB_RUNTIME_INCOMPLETE') end
        cachedb_runtime_admit(keys[ri],args[32],allocatorRunId,batchCtx)
    end
    if expectedVersion ~= nil and expectedVersion >= 0 and currentVersion ~= expectedVersion then
        return -(currentVersion + 1)
    end
    if invalidationChannel ~= '' then
        local pubOk = batchCtx and batchCtx.pubAcl and batchCtx.pubAcl[invalidationChannel]
        if not pubOk then
            if not redis.acl_check_cmd('PUBLISH', invalidationChannel, invalidationMessage) then
                return redis.error_reply('Near-cache requires PUBLISH permission before write acceptance')
            end
            if batchCtx and batchCtx.pubAcl then batchCtx.pubAcl[invalidationChannel] = true end
        end
    end
    local versionText
    if generation ~= nil then
        local allocatorIndex=tonumber(args[28] or '')
        local counterIndex=tonumber(args[29] or '')
        if args[27]~='cachedb:version-range:v1' or allocatorIndex==nil or counterIndex==nil
            or allocatorIndex%1~=0 or counterIndex%1~=0 or allocatorIndex<9 or counterIndex<9
            or allocatorIndex>=#keys or counterIndex>=#keys or allocatorIndex==counterIndex then
            return redis.error_reply('CDB_VERSION_MIGRATION_REQUIRED')
        end
        versionText=cachedb_version_next(keys[tonumber(args[23])],keys[allocatorIndex],keys[counterIndex],
            generation,tostring(currentVersion),allocatorRunId,batchCtx)
        redis.call('SET',versionKey,versionText)
    else
        local nextVer = redis.call('INCR',versionKey)
        versionText = nextVer < 100000000000000 and tostring(nextVer) or redis.call('GET',versionKey)
    end
    local version=tonumber(versionText)
    if generation == nil and versionKeyTtl ~= nil and versionKeyTtl > 0 then
        redis.call('EXPIRE', versionKey, versionKeyTtl)
    end
    redis.call('DEL', entityKey)
    if tombstoneTtl ~= nil and tombstoneTtl > 0 then
        redis.call('SETEX', tombstoneKey, tombstoneTtl, versionText)
    else
        redis.call('SET', tombstoneKey, versionText)
    end
    local fields = {
        'type', 'DELETE',
        'entity', entityName,
        'table', tableName,
        'namespace', namespace,
        'observationTag', observationTag,
        'idColumn', idColumn,
        'versionColumn', versionColumn,
        'deletedColumn', deletedColumn,
        'id', id,
        'version', versionText,
        'createdAt', createdAt,
        'col:' .. idColumn, id,
        'col:' .. versionColumn, versionText
    }
    if deletedColumn ~= nil and deletedColumn ~= '' then
        fields[#fields + 1] = 'col:' .. deletedColumn
        fields[#fields + 1] = deletedMarkerValue
    end
    if generation ~= nil then
        fields[#fields + 1] = 'tenantGeneration'; fields[#fields + 1] = generation
        fields[#fields + 1] = 'tenantToken'; fields[#fields + 1] = tenantToken
        fields[#fields + 1] = 'generationScope'; fields[#fields + 1] = generationScope
    end
    if traceMetadata ~= '' then
        fields[#fields + 1] = 'traceMetadata'
        fields[#fields + 1] = traceMetadata
    end
    if durableCompaction then
        local payloadExists = redis.call('EXISTS', compactionPayloadKey)
        if payloadExists == 1 then
            if traceMetadata == '' then
                redis.call('HDEL', compactionPayloadKey, 'traceMetadata', '_b')
            else
                redis.call('HDEL', compactionPayloadKey, '_b')
            end
            if generation == nil then
                redis.call('HDEL', compactionPayloadKey, 'tenantGeneration', 'tenantToken', 'generationScope')
            end
        end
        redis.call('HSET', compactionPayloadKey, unpack(fields))
        if payloadExists == 0 then
            if batchCtx and batchCtx.payloadDelta then
                batchCtx.payloadDelta[compactionStatsKey] = (batchCtx.payloadDelta[compactionStatsKey] or 0) + 1
            else
                redis.call('HINCRBY', compactionStatsKey, 'payloadCount', 1)
            end
        end
        local prevPending = redis.call('SET', compactionPendingKey, versionText, 'GET')
        if prevPending == false then
            if batchCtx and batchCtx.pendingDelta then
                batchCtx.pendingDelta[compactionStatsKey] = (batchCtx.pendingDelta[compactionStatsKey] or 0) + 1
            else
                redis.call('HINCRBY', compactionStatsKey, 'pendingCount', 1)
            end
            local notice = {'namespace', namespace, 'id', id, 'version', versionText,
                'entity', entityName, 'observationTag', observationTag}
            if generation ~= nil then
                notice[#notice + 1] = 'tenantGeneration'; notice[#notice + 1] = generation
                notice[#notice + 1] = 'tenantToken'; notice[#notice + 1] = tenantToken
                notice[#notice + 1] = 'generationScope'; notice[#notice + 1] = generationScope
            end
            redis.call('XADD', compactionStreamKey, '*', unpack(notice))
        end
    else
        redis.call('XADD', streamKey, '*', unpack(fields))
    end
    if invalidationChannel ~= '' then redis.call('PUBLISH', invalidationChannel, invalidationMessage) end
    return version
end
