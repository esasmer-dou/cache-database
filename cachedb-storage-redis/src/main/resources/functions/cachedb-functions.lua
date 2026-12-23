#!lua name=__LIBRARY_NAME__

__CACHEDB_VERSION_ALLOCATOR__

__CACHEDB_UPSERT_BODY__

redis.register_function('__UPSERT_FUNCTION__', cachedb_upsert)

redis.register_function('__UPSERT_FUNCTION___batch', function(keys, args)
    local n = tonumber(args[1])
    if not n or n < 1 or n > 128 or n % 1 ~= 0 or #keys > 16384 or #args > 65536 then
        return redis.error_reply('Invalid batched upsert request')
    end
    local k, p = 1, 2
    local kOffs, kcs, aOffs, acs = {}, {}, {}, {}
    local totalKeys, totalArgs = #keys, #args
    for i = 1, n do
        local kc = tonumber(args[p])
        local ac = tonumber(args[p + 1])
        p = p + 2
        if not kc or not ac or kc < 8 or kc > 16 or ac < 20 or ac > 1024 then
            return redis.error_reply('Invalid batched upsert row')
        end
        if k + kc - 1 > totalKeys then return redis.error_reply('Missing batched upsert key') end
        if p + ac - 1 > totalArgs then return redis.error_reply('Missing batched upsert argument') end
        kOffs[i] = k - 1
        kcs[i] = kc
        aOffs[i] = p - 1
        acs[i] = ac
        k = k + kc
        p = p + ac
    end
    if k ~= totalKeys + 1 or p ~= totalArgs + 1 then
        return redis.error_reply('Trailing batched upsert data')
    end
    local batchCtx = {gen = {}, alloc = {}, runtime = {}, runtimeCounts = {}, pubAcl = {}, runId = nil,
                      payloadDelta = {}, pendingDelta = {}, tombstones = {}, hotAdds = {}}
    local function flushBatchCtx()
        local tombs = batchCtx.tombstones
        for s = 1, #tombs, 500 do
            redis.call('DEL', unpack(tombs, s, math.min(#tombs, s + 499)))
        end
        for statsKey, delta in pairs(batchCtx.payloadDelta) do
            if delta > 0 then redis.call('HINCRBY', statsKey, 'payloadCount', delta) end
        end
        for statsKey, delta in pairs(batchCtx.pendingDelta) do
            if delta > 0 then redis.call('HINCRBY', statsKey, 'pendingCount', delta) end
        end
        local allEvicted = nil
        for hotSetKey, info in pairs(batchCtx.hotAdds) do
            local ha = info.args
            for s = 1, #ha, 1000 do
                redis.call('ZADD', hotSetKey, unpack(ha, s, math.min(#ha, s + 999)))
            end
            if info.lru and info.limit > 0 then
                local card = redis.call('ZCARD', hotSetKey)
                if card > info.limit then
                    local evicted = redis.call('ZRANGE', hotSetKey, 0, card - info.limit - 1)
                    if #evicted > 0 then
                        for s = 1, #evicted, 500 do
                            redis.call('ZREM', hotSetKey, unpack(evicted, s, math.min(#evicted, s + 499)))
                        end
                        if not allEvicted then allEvicted = evicted
                        else
                            for j = 1, #evicted do allEvicted[#allEvicted + 1] = evicted[j] end
                        end
                    end
                end
            end
        end
        return allEvicted
    end
    local versions = {}
    for i = 1, n do
        local res = cachedb_upsert_slice(keys, kOffs[i], kcs[i], args, aOffs[i], acs[i], batchCtx)
        if type(res) == 'table' and res.err then
            flushBatchCtx()
            return res
        end
        versions[i] = res
    end
    local evicted = flushBatchCtx()
    if evicted and #evicted > 0 then
        return {'__CDB_HOT_EVICT__', versions, evicted}
    end
    return versions
end)

__CACHEDB_DELETE_BODY__

local function cachedb_delete_one(keys, args)
    return cachedb_delete(keys, args)
end

redis.register_function('__DELETE_FUNCTION__', cachedb_delete_one)

-- Independent row outcomes. Redis does not roll back an earlier row when a later row fails.
redis.register_function('__DELETE_FUNCTION___bulk', function(keys, args)
    local n = tonumber(args[1])
    if not n or n < 1 or n > 128 or #keys > 16384 or #args > 65536 then
        return redis.error_reply('Invalid bounded delete request')
    end
    local bytes = 0
    for _,v in ipairs(keys) do bytes = bytes + #v end
    for _,v in ipairs(args) do bytes = bytes + #v end
    if bytes > 16777216 then return redis.error_reply('Bounded delete request exceeds 16 MiB') end
    local rows, p, k, commandCount = {}, 2, 1, 0
    local allowed = {DEL=true, SREM=true, ZREM=true, SADD=true, SET=true, CLAMP=true}
    for i=1,n do
        local base, ac, cc = tonumber(args[p]), tonumber(args[p+1]), tonumber(args[p+2])
        p=p+3
        if not base or not ac or not ((base==8 or base==9) and ac==21 or base==12 and ac==29 or base==13 and ac==32)
            or not cc or cc<0 or cc>8192 then
            return redis.error_reply('Invalid bounded delete row')
        end
        commandCount=commandCount+cc
        if commandCount>8192 then return redis.error_reply('Too many delete maintenance commands') end
        local row={keys={}, args={}, commands={}}
        for j=1,base do
            if not keys[k] then return redis.error_reply('Missing bounded delete key') end
            row.keys[j]=keys[k]; k=k+1
        end
        for j=1,ac do
            if not args[p] then return redis.error_reply('Missing bounded delete argument') end
            row.args[j]=args[p]; p=p+1
        end
        row.hotKey=keys[k]; k=k+1
        row.hotExpected=args[p]; p=p+1
        if not row.hotKey or not row.hotExpected then return redis.error_reply('Missing hot-owner guard') end
        for j=1,cc do
            local op, arity=args[p],tonumber(args[p+1]); p=p+2
            if not allowed[op] or not arity or arity<2 or arity>4 or not keys[k] then
                return redis.error_reply('Invalid delete maintenance command')
            end
            local c={op,keys[k]}; k=k+1
            for x=3,arity do
                if not args[p] then return redis.error_reply('Missing maintenance operand') end
                c[x]=args[p]; p=p+1
            end
            if op=='CLAMP' and (arity~=3 or not tonumber(c[3]) or tonumber(c[3])<0) then
                return redis.error_reply('Invalid tenant byte decrement')
            end
            row.commands[j]=c
        end
        rows[i]=row
    end
    if k~=#keys+1 or p~=#args+1 then return redis.error_reply('Trailing bounded delete data') end
    local output, stopped, bulkRunId={},false,nil
    local batchCtx={gen={},alloc={},runtime={},runtimeCounts={},pubAcl={},runId=nil,payloadDelta={},pendingDelta={}}
    for i,row in ipairs(rows) do
        if stopped then output[i]={'N','0','N'}
        else
            if bulkRunId == nil and row.args[22] ~= nil and row.args[22] ~= '' then
                local okRun, resolvedRun = pcall(cachedb_version_run_id)
                if okRun then bulkRunId = resolvedRun; batchCtx.runId = resolvedRun end
            end
            local ok,value=pcall(cachedb_delete,row.keys,row.args,bulkRunId,batchCtx)
            if not ok then output[i]={'U','0','N'}; stopped=true
            elseif type(value)=='table' and value.err then output[i]={'R','0','N'}; stopped=true
            elseif type(value)~='number' or value<=0 then output[i]={'R','0','N'}; stopped=true
            else
                local hot = redis.pcall('GET',row.hotKey)
                local clean = (type(hot)~='table') and (hot or '')==row.hotExpected
                if clean then
                    for _,c in ipairs(row.commands) do
                        local result
                        if c[1]=='CLAMP' then
                            result=redis.pcall('DECRBY',c[2],c[3])
                            if type(result)=='number' and result<=0 then result=redis.pcall('DEL',c[2]) end
                        else result=redis.pcall(unpack(c)) end
                        if type(result)=='table' and result.err then clean=false; break end
                    end
                end
                output[i]={'A',tostring(value),clean and 'C' or 'F'}
                if not clean then stopped=true end
            end
        end
    end
    for statsKey, delta in pairs(batchCtx.payloadDelta) do
        if delta > 0 then redis.pcall('HINCRBY', statsKey, 'payloadCount', delta) end
    end
    for statsKey, delta in pairs(batchCtx.pendingDelta) do
        if delta > 0 then redis.pcall('HINCRBY', statsKey, 'pendingCount', delta) end
    end
    return output
end)

redis.register_function('__COMPACTION_COMPLETE_FUNCTION__', function(keys, args)
    local compactionPendingKey = keys[1]
    local compactionPayloadKey = keys[2]
    local compactionStreamKey = keys[3]
    local compactionStatsKey = keys[4]
    local namespace = args[1]
    local id = args[2]
    local flushedVersion = tonumber(args[3])
    local pendingVersion = tonumber(redis.call('GET', compactionPendingKey))

    if pendingVersion == nil then
        local payloadRemoved = redis.call('DEL', compactionPayloadKey)
        if payloadRemoved > 0 then
            redis.call('HINCRBY', compactionStatsKey, 'payloadCount', -payloadRemoved)
        end
        return 'CLEARED'
    end

    if pendingVersion <= flushedVersion then
        local pendingRemoved = redis.call('DEL', compactionPendingKey)
        local payloadRemoved = redis.call('DEL', compactionPayloadKey)
        if pendingRemoved > 0 then
            redis.call('HINCRBY', compactionStatsKey, 'pendingCount', -pendingRemoved)
        end
        if payloadRemoved > 0 then
            redis.call('HINCRBY', compactionStatsKey, 'payloadCount', -payloadRemoved)
        end
        return 'CLEARED'
    end

    redis.call('XADD', compactionStreamKey, '*',
        'namespace', namespace,
        'id', id,
        'version', tostring(pendingVersion))
    return 'REQUEUED'
end)

redis.register_function('__COMPACTION_COMPLETE_FUNCTION___batch', function(keys, args)
    local n = tonumber(args[1])
    if not n or n < 1 or n > 128 or n % 1 ~= 0 or #keys ~= (1 + n * 3) or #args ~= (1 + n * 3) then
        return redis.error_reply('Invalid batched compaction complete request')
    end
    local compactionStatsKey = keys[1]
    local pendingKeys = {}
    for i = 1, n do
        pendingKeys[i] = keys[2 + ((i - 1) * 3)]
    end
    local pendingValues = redis.call('MGET', unpack(pendingKeys))
    local pendingToDelete = {}
    local payloadToDelete = {}
    local seenPending = {}
    local seenPayload = {}
    local outcomes = {}
    for i = 1, n do
        local kBase = 1 + ((i - 1) * 3)
        local aBase = 1 + ((i - 1) * 3)
        local compactionPendingKey = keys[kBase + 1]
        local compactionPayloadKey = keys[kBase + 2]
        local compactionStreamKey = keys[kBase + 3]
        local namespace = args[aBase + 1]
        local id = args[aBase + 2]
        local flushedVersion = tonumber(args[aBase + 3])
        local pendingVersion = tonumber(pendingValues[i])
        if pendingVersion == nil then
            if not seenPayload[compactionPayloadKey] then
                seenPayload[compactionPayloadKey] = true
                payloadToDelete[#payloadToDelete + 1] = compactionPayloadKey
            end
            outcomes[i] = 'CLEARED'
        elseif pendingVersion <= flushedVersion then
            if not seenPending[compactionPendingKey] then
                seenPending[compactionPendingKey] = true
                pendingToDelete[#pendingToDelete + 1] = compactionPendingKey
            end
            if not seenPayload[compactionPayloadKey] then
                seenPayload[compactionPayloadKey] = true
                payloadToDelete[#payloadToDelete + 1] = compactionPayloadKey
            end
            outcomes[i] = 'CLEARED'
        else
            redis.call('XADD', compactionStreamKey, '*',
                'namespace', namespace,
                'id', id,
                'version', tostring(pendingVersion))
            outcomes[i] = 'REQUEUED'
        end
    end
    if #pendingToDelete > 0 then
        local pendingRemoved = redis.call('DEL', unpack(pendingToDelete))
        if pendingRemoved > 0 then
            redis.call('HINCRBY', compactionStatsKey, 'pendingCount', -pendingRemoved)
        end
    end
    if #payloadToDelete > 0 then
        local payloadRemoved = redis.call('DEL', unpack(payloadToDelete))
        if payloadRemoved > 0 then
            redis.call('HINCRBY', compactionStatsKey, 'payloadCount', -payloadRemoved)
        end
    end
    return outcomes
end)

redis.register_function('__COMPACTION_COMPLETE_FUNCTION___finalize', function(keys, args)
    local durCount = tonumber(args[1])
    local compCount = tonumber(args[2])
    local streamCount = tonumber(args[3])
    local groupName = args[4]
    if not durCount or durCount < 0 or durCount > 128 or durCount % 1 ~= 0
        or not compCount or compCount < 0 or compCount > 128 or compCount % 1 ~= 0
        or not streamCount or streamCount < 0 or streamCount > 32 or streamCount % 1 ~= 0
        or not groupName or groupName == '' then
        return redis.error_reply('Invalid flush finalize request')
    end
    local compKeyOffset = durCount + (compCount > 0 and 1 or 0)
    local streamKeyOffset = compKeyOffset + (compCount * 3)
    if #keys ~= streamKeyOffset + streamCount then
        return redis.error_reply('Invalid flush finalize key count')
    end
    local advanced = 0
    local aPos = 5
    if durCount > 0 then
        local durKeys = {}
        for i = 1, durCount do durKeys[i] = keys[i] end
        local curVals = redis.call('MGET', unpack(durKeys))
        local toSet = {}
        local sLen = 0
        for i = 1, durCount do
            local cand = tonumber(args[aPos])
            local cur = tonumber(curVals[i] or '0')
            if cand and cand > cur then
                sLen = sLen + 1; toSet[sLen] = durKeys[i]
                sLen = sLen + 1; toSet[sLen] = args[aPos]
                advanced = advanced + 1
            end
            aPos = aPos + 1
        end
        if sLen > 0 then redis.call('MSET', unpack(toSet)) end
    end
    if compCount > 0 then
        local compactionStatsKey = keys[durCount + 1]
        local pendingKeys = {}
        for i = 1, compCount do
            pendingKeys[i] = keys[compKeyOffset + ((i - 1) * 3) + 1]
        end
        local pendingValues = redis.call('MGET', unpack(pendingKeys))
        local pendingToDelete, payloadToDelete = {}, {}
        local seenPending, seenPayload = {}, {}
        for i = 1, compCount do
            local kBase = compKeyOffset + ((i - 1) * 3)
            local pKey = keys[kBase + 1]
            local payKey = keys[kBase + 2]
            local sKey = keys[kBase + 3]
            local ns = args[aPos]
            local id = args[aPos + 1]
            local flushedVersion = tonumber(args[aPos + 2])
            aPos = aPos + 3
            local pendingVersion = tonumber(pendingValues[i])
            if pendingVersion == nil then
                if not seenPayload[payKey] then
                    seenPayload[payKey] = true
                    payloadToDelete[#payloadToDelete + 1] = payKey
                end
            elseif pendingVersion <= flushedVersion then
                if not seenPending[pKey] then
                    seenPending[pKey] = true
                    pendingToDelete[#pendingToDelete + 1] = pKey
                end
                if not seenPayload[payKey] then
                    seenPayload[payKey] = true
                    payloadToDelete[#payloadToDelete + 1] = payKey
                end
            else
                redis.call('XADD', sKey, '*', 'namespace', ns, 'id', id, 'version', tostring(pendingVersion))
            end
        end
        if #pendingToDelete > 0 then
            local removed = redis.call('DEL', unpack(pendingToDelete))
            if removed > 0 then redis.call('HINCRBY', compactionStatsKey, 'pendingCount', -removed) end
        end
        if #payloadToDelete > 0 then
            local removed = redis.call('DEL', unpack(payloadToDelete))
            if removed > 0 then redis.call('HINCRBY', compactionStatsKey, 'payloadCount', -removed) end
        end
    end
    for s = 1, streamCount do
        local sKey = keys[streamKeyOffset + s]
        local idCount = tonumber(args[aPos]); aPos = aPos + 1
        if not idCount or idCount < 1 or idCount > 512 or aPos + idCount - 1 > #args then
            return redis.error_reply('Invalid flush finalize ack ids')
        end
        local ids = {}
        for j = 1, idCount do
            ids[j] = args[aPos]; aPos = aPos + 1
        end
        redis.call('XACK', sKey, groupName, unpack(ids))
        redis.call('XDEL', sKey, unpack(ids))
    end
    if aPos ~= #args + 1 then
        return redis.error_reply('Trailing flush finalize args')
    end
    return {advanced, compCount}
end)
