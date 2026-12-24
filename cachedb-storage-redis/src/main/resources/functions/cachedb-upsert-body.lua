-- Explicit canonical UPSERT/PATCH body shared by native producers.
local function cachedb_upsert_slice(keys, kOff, kc, args, aOff, ac, batchCtx)
    local function argAt(idx)
        if idx <= ac then return args[aOff + idx] end
        return nil
    end
    local entityKey = keys[kOff + 1]
    local versionKey = keys[kOff + 2]
    local tombstoneKey = keys[kOff + 3]
    local streamKey = keys[kOff + 4]
    local compactionPayloadKey = keys[kOff + 5]
    local compactionPendingKey = keys[kOff + 6]
    local compactionStreamKey = keys[kOff + 7]
    local compactionStatsKey = keys[kOff + 8]
    local payload = args[aOff + 1]
    local cacheEntity = args[aOff + 2] == '1'
    local ttl = tonumber(args[aOff + 3])
    local compactionPayloadTtl = tonumber(args[aOff + 4])
    local compactionPendingTtl = tonumber(args[aOff + 5])
    local versionKeyTtl = tonumber(args[aOff + 6])
    local compactFlag = args[aOff + 8]
    local compactMode = compactFlag == '1C' or compactFlag == '0C'
    local durableCompaction = compactFlag == '1' or compactFlag == '1C'
    local observationTag = args[aOff + 9]
    local operationType = args[aOff + 10]
    local entityName = args[aOff + 11]
    local tableName = args[aOff + 12]
    local namespace = args[aOff + 13]
    local idColumn = args[aOff + 14]
    local versionColumn = args[aOff + 15]
    local deletedColumn = args[aOff + 16]
    local activeMarkerValue = args[aOff + 17]
    local id = args[aOff + 18]
    local createdAt = args[aOff + 19]
    local columnCount = tonumber(args[aOff + 20])
    local trailerIndex = 21 + (columnCount * 2)
    local expectedVersion = tonumber(argAt(trailerIndex) or '-1')
    local dependencyNamespace = argAt(trailerIndex + 1) or ''
    local dependencyId = argAt(trailerIndex + 2) or ''
    local dependencyVersion = tonumber(argAt(trailerIndex + 3) or '0')
    local traceMetadata = argAt(trailerIndex + 4) or ''
    local invalidationChannel = argAt(trailerIndex + 5) or ''
    local invalidationMessage = argAt(trailerIndex + 6) or ''
    if invalidationChannel ~= '' then
        local pubOk = batchCtx and batchCtx.pubAcl and batchCtx.pubAcl[invalidationChannel]
        if not pubOk then
            if not redis.acl_check_cmd('PUBLISH', invalidationChannel, invalidationMessage) then
                return redis.error_reply('Near-cache requires PUBLISH permission before write acceptance')
            end
            if batchCtx and batchCtx.pubAcl then batchCtx.pubAcl[invalidationChannel] = true end
        end
    end
    local generation, tenantToken, generationScope
    local gi, ai, ci
    local isHotSetAt7 = (argAt(trailerIndex + 7) == 'cachedb:hotset:v1')
    local isHotSetAt9 = (argAt(trailerIndex + 7) == 'cachedb:tenant:v1' and argAt(trailerIndex + 9) == 'cachedb:hotset:v1')
    local genMarker = nil
    if not (isHotSetAt7 or isHotSetAt9) then
        genMarker = argAt(trailerIndex + 9)
    end
    if genMarker ~= nil and genMarker ~= '' then
        gi = tonumber(argAt(trailerIndex + 10))
        generation = argAt(trailerIndex + 11)
        tenantToken = argAt(trailerIndex + 12)
        generationScope = argAt(trailerIndex + 13)
        ai = tonumber(argAt(trailerIndex + 15))
        ci = tonumber(argAt(trailerIndex + 16))
        if genMarker ~= 'cachedb:generation:v1'
            or argAt(trailerIndex + 14) ~= 'cachedb:version-range:v1'
            or not gi or not ai or not ci or gi % 1 ~= 0 or ai % 1 ~= 0 or ci % 1 ~= 0
            or gi < 9 or ai < 9 or ci < 9 or gi >= kc or ai >= kc or ci >= kc
            or gi == ai or gi == ci or ai == ci
            or not generation or not string.match(generation, '^[1-9][0-9]*$') or #generation > 19
            or (#generation == 19 and generation > '9223372036854775807')
            or not tenantToken or #tenantToken ~= 64 or not string.match(tenantToken, '^[0-9a-f]+$')
            or not generationScope or #generationScope ~= 64 or not string.match(generationScope, '^[0-9a-f]+$')
            or argAt(trailerIndex + 7) ~= 'cachedb:tenant:v1' then
            return redis.error_reply('CacheDB generation protocol invalid')
        end
        local gKey = keys[kOff + gi]
        local genMemo = batchCtx and batchCtx.gen and batchCtx.gen[gKey]
        if genMemo ~= generation then
            local gVals = redis.call('HMGET', gKey, 'state', 'generation')
            if gVals[1] ~= 'OPEN' or gVals[2] ~= generation then
                return redis.error_reply('CacheDB generation closed or changed')
            end
            if batchCtx and batchCtx.gen then batchCtx.gen[gKey] = generation end
        end
    end
    if argAt(trailerIndex + 7) == 'cachedb:tenant:v1' then
        local tenant = argAt(trailerIndex + 8)
        if tenant == nil or redis.call('GET', keys[kOff + kc]) ~= tenant then
            if generation ~= nil then
                return redis.error_reply('CDB_TENANT_OWNER_MIGRATION_REQUIRED')
            end
            return redis.error_reply('CacheDB tenant access denied')
        end
    end
    local currentVersion = 0
    if generation or (expectedVersion ~= nil and expectedVersion >= 0) then
        currentVersion = tonumber(redis.call('GET', versionKey) or '0')
    end
    local cachedRunId = batchCtx and batchCtx.runId or nil
    local runtimeMarker = argAt(trailerIndex + 17)
    if runtimeMarker ~= nil then
        local ri = tonumber(argAt(trailerIndex + 18) or '')
        if not generation or runtimeMarker ~= 'cachedb:runtime:v1' or not ri
            or ri % 1 ~= 0 or ri < 9 or ri >= kc or ri == gi or ri == ai or ri == ci
            or ac ~= trailerIndex + 19 then return redis.error_reply('CDB_RUNTIME_INCOMPLETE') end
        if not cachedRunId then
            cachedRunId = cachedb_version_run_id()
            if batchCtx then batchCtx.runId = cachedRunId end
        end
        cachedb_runtime_admit(keys[kOff + ri], argAt(trailerIndex + 19), cachedRunId, batchCtx)
    end
    if expectedVersion ~= nil and expectedVersion >= 0 and currentVersion ~= expectedVersion then
        return -(currentVersion + 1)
    end
    if operationType == 'PATCH' and redis.call('EXISTS', tombstoneKey) == 1 then
        return redis.error_reply('PATCH cannot recreate a deleted entity')
    end
    local hotKeyIdx, hotNowMs, hotLimit, hotLruEvict
    local hotMarkerIdx = nil
    if genMarker == nil or genMarker == '' then
        if argAt(trailerIndex + 7) == 'cachedb:tenant:v1' then
            hotMarkerIdx = trailerIndex + 9
        else
            hotMarkerIdx = trailerIndex + 7
        end
    end
    if hotMarkerIdx ~= nil and argAt(hotMarkerIdx) == 'cachedb:hotset:v1' then
        local hki = tonumber(argAt(hotMarkerIdx + 1))
        local hNow = tonumber(argAt(hotMarkerIdx + 2))
        local hLim = tonumber(argAt(hotMarkerIdx + 3))
        if hki and hki % 1 == 0 and hki >= 9 and hki <= kc and hNow and hLim then
            hotKeyIdx = hki
            hotNowMs = hNow
            hotLimit = hLim
            hotLruEvict = (argAt(hotMarkerIdx + 4) == '1')
        end
    end
    local versionText
    if generation then
        versionText = cachedb_version_next(keys[kOff + gi], keys[kOff + ai], keys[kOff + ci], generation,
            tostring(currentVersion), cachedRunId, batchCtx)
        redis.call('SET', versionKey, versionText)
    else
        local nextVer = redis.call('INCR', versionKey)
        versionText = nextVer < 100000000000000 and tostring(nextVer) or redis.call('GET', versionKey)
    end
    local version = tonumber(versionText)

    -- Hot PATCHes (cacheEntity == true) are reindexed immediately under withCompositeMutation
    -- identically to UPSERT; only cold/evicting PATCHes on an existing cached key degrade indexes.
    if operationType == 'PATCH' and (not cacheEntity) and kc >= 9 and keys[kOff + 9] ~= nil then
        if redis.call('EXISTS', entityKey) == 1 then
            redis.call('SET', keys[kOff + 9], 'patch')
        end
    end

    if not generation and versionKeyTtl ~= nil and versionKeyTtl > 0 then
        redis.call('EXPIRE', versionKey, versionKeyTtl)
    end

    if cacheEntity then
        if ttl ~= nil and ttl > 0 then
            redis.call('SETEX', entityKey, ttl, payload)
        else
            redis.call('SET', entityKey, payload)
        end
    else
        redis.call('DEL', entityKey)
    end
    if batchCtx and batchCtx.tombstones then
        batchCtx.tombstones[#batchCtx.tombstones + 1] = tombstoneKey
    else
        redis.call('DEL', tombstoneKey)
    end

    local fields
    if compactMode then
        fields = {
            '_b', args[aOff + 22],
            'namespace', namespace,
            'id', id,
            'entity', entityName,
            'version', versionText
        }
        if operationType == 'PATCH' then
            fields[#fields + 1] = 'type'
            fields[#fields + 1] = 'PATCH'
        end
        if operationType ~= 'PATCH' and deletedColumn ~= nil and deletedColumn ~= '' then
            fields[#fields + 1] = 'col:' .. deletedColumn
            fields[#fields + 1] = activeMarkerValue
        end
        if generation then
            fields[#fields + 1] = 'tenantGeneration'; fields[#fields + 1] = generation
            fields[#fields + 1] = 'tenantToken'; fields[#fields + 1] = tenantToken
            fields[#fields + 1] = 'generationScope'; fields[#fields + 1] = generationScope
        end
    else
        fields = {
            'type', operationType,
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
            'col:' .. versionColumn, versionText
        }

        if operationType ~= 'PATCH' and deletedColumn ~= nil and deletedColumn ~= '' then
            fields[#fields + 1] = 'col:' .. deletedColumn
            fields[#fields + 1] = activeMarkerValue
        end

        if dependencyNamespace ~= '' and dependencyId ~= '' and dependencyVersion > 0 then
            fields[#fields + 1] = 'dependencyNamespace'
            fields[#fields + 1] = dependencyNamespace
            fields[#fields + 1] = 'dependencyId'
            fields[#fields + 1] = dependencyId
            fields[#fields + 1] = 'dependencyVersion'
            fields[#fields + 1] = argAt(trailerIndex + 3)
        end

        local index = aOff + 21
        for i = 1, columnCount do
            fields[#fields + 1] = 'col:' .. args[index]
            fields[#fields + 1] = args[index + 1]
            index = index + 2
        end

        if generation then
            fields[#fields + 1] = 'tenantGeneration'; fields[#fields + 1] = generation
            fields[#fields + 1] = 'tenantToken'; fields[#fields + 1] = tenantToken
            fields[#fields + 1] = 'generationScope'; fields[#fields + 1] = generationScope
        end

        if traceMetadata ~= '' then
            fields[#fields + 1] = 'traceMetadata'
            fields[#fields + 1] = traceMetadata
        end
    end

    if durableCompaction then
        local payloadCreated
        if compactMode then
            local expectedFields = #fields / 2
            local added = redis.call('HSET', compactionPayloadKey, unpack(fields))
            if added == expectedFields then
                payloadCreated = true
            else
                payloadCreated = false
                if added > 0 or redis.call('HLEN', compactionPayloadKey) ~= expectedFields then
                    redis.call('DEL', compactionPayloadKey)
                    redis.call('HSET', compactionPayloadKey, unpack(fields))
                end
            end
        else
            local payloadExists = redis.call('EXISTS', compactionPayloadKey)
            payloadCreated = (payloadExists == 0)
            if payloadExists == 1 then
                if traceMetadata == '' then
                    redis.call('HDEL', compactionPayloadKey, 'traceMetadata', '_b')
                else
                    redis.call('HDEL', compactionPayloadKey, '_b')
                end
                if not generation then
                    redis.call('HDEL', compactionPayloadKey, 'tenantGeneration', 'tenantToken', 'generationScope')
                end
            end
            redis.call('HSET', compactionPayloadKey, unpack(fields))
        end
        if payloadCreated then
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
            local notification = {'namespace', namespace, 'id', id, 'version', versionText,
                'entity', entityName, 'observationTag', observationTag}
            if generation then
                notification[#notification + 1] = 'tenantGeneration'; notification[#notification + 1] = generation
                notification[#notification + 1] = 'tenantToken'; notification[#notification + 1] = tenantToken
                notification[#notification + 1] = 'generationScope'; notification[#notification + 1] = generationScope
            end
            redis.call('XADD', compactionStreamKey, '*', unpack(notification))
        end
    else
        redis.call('XADD', streamKey, '*', unpack(fields))
    end
    if invalidationChannel ~= '' then redis.call('PUBLISH', invalidationChannel, invalidationMessage) end
    if cacheEntity and hotKeyIdx ~= nil then
        local hotSetKey = keys[kOff + hotKeyIdx]
        if batchCtx and batchCtx.hotAdds then
            local entry = batchCtx.hotAdds[hotSetKey]
            if not entry then
                entry = {args = {}, limit = hotLimit, lru = hotLruEvict}
                batchCtx.hotAdds[hotSetKey] = entry
            end
            local ha = entry.args
            ha[#ha + 1] = hotNowMs
            ha[#ha + 1] = id
        else
            redis.call('ZADD', hotSetKey, hotNowMs, id)
            if hotLruEvict and hotLimit > 0 then
                local card = redis.call('ZCARD', hotSetKey)
                if card > hotLimit then
                    local evicted = redis.call('ZRANGE', hotSetKey, 0, card - hotLimit - 1)
                    if #evicted > 0 then
                        redis.call('ZREM', hotSetKey, unpack(evicted))
                        return {version, evicted}
                    end
                end
            end
        end
    end
    return version
end
local function cachedb_upsert(keys, args)
    return cachedb_upsert_slice(keys, 0, #keys, args, 0, #args, nil)
end
