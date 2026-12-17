package com.reactor.cachedb.spring.boot.observe;

import com.reactor.cachedb.core.observe.*;
import io.micrometer.common.KeyValue;
import io.micrometer.common.KeyValues;
import io.micrometer.observation.Observation;
import java.util.List;
import java.util.function.Supplier;

/**
 * Handler contract only: putting origins here does NOT automatically export native links.
 *
 * <p>Stores CacheDB's bounded low-cardinality tags in 6 lock-free volatile slots instead of
 * mutating {@link Observation.Context}'s unsynchronized {@code LinkedHashMap}, avoiding both
 * per-operation map allocation and concurrent tag-mutation races across virtual threads.
 */
public final class CacheMicrometerObservationContext extends Observation.Context
        implements Supplier<Observation.Context> {
    public static final String ORIGIN_LINKS_KEY = "cachedb.origin.links";
    private final CacheOperation operation;
    private final KeyValue operationTag;
    private List<CacheSpanLink> links = List.of();
    private volatile KeyValue entityTag;
    private volatile KeyValue outcomeTag;
    private volatile KeyValue routeTag;
    private volatile KeyValue tierTag;
    private volatile KeyValue dbSystemTag;
    private volatile boolean hasExternalLowCardinality;

    CacheMicrometerObservationContext(CacheOperation operation) {
        this(operation, null, null, null);
    }

    CacheMicrometerObservationContext(CacheOperation operation, KeyValue operationTag,
            KeyValue defaultDbSystemTag, KeyValue defaultEntityTag) {
        this.operation = operation;
        this.operationTag = operationTag;
        this.dbSystemTag = defaultDbSystemTag;
        this.entityTag = defaultEntityTag;
    }

    @Override
    public Observation.Context get() {
        return this;
    }

    public CacheOperation operation() { return operation; }
    public List<CacheSpanLink> originLinks() { return links; }
    void originLinks(List<CacheSpanLink> links) {
        this.links = List.copyOf(links);
        if (!this.links.isEmpty()) {
            put(ORIGIN_LINKS_KEY, this.links);
        }
    }

    void setEntityTag(KeyValue tag) { this.entityTag = tag; }
    void setRouteTag(KeyValue tag) { this.routeTag = tag; }
    void setDbSystemTag(KeyValue tag) { this.dbSystemTag = tag; }
    void setTierTag(KeyValue tag) { this.tierTag = tag; }
    void setOutcomeTag(KeyValue tag) { this.outcomeTag = tag; }

    @Override
    public Observation.Context addLowCardinalityKeyValue(KeyValue keyValue) {
        hasExternalLowCardinality = true;
        return super.addLowCardinalityKeyValue(keyValue);
    }

    @Override
    public Observation.Context addLowCardinalityKeyValues(KeyValues keyValues) {
        hasExternalLowCardinality = true;
        return super.addLowCardinalityKeyValues(keyValues);
    }

    @Override
    public Observation.Context removeLowCardinalityKeyValue(String key) {
        if ("cachedb.entity".equals(key)) entityTag = null;
        else if ("cachedb.outcome".equals(key)) outcomeTag = null;
        else if ("cachedb.route".equals(key)) routeTag = null;
        else if ("cachedb.tier".equals(key)) tierTag = null;
        else if ("db.system".equals(key)) dbSystemTag = null;
        hasExternalLowCardinality = true;
        return super.removeLowCardinalityKeyValue(key);
    }

    @Override
    public KeyValue getLowCardinalityKeyValue(String key) {
        if (hasExternalLowCardinality) {
            KeyValue ext = super.getLowCardinalityKeyValue(key);
            if (ext != null) return ext;
        }
        if (key == null) return null;
        return switch (key) {
            case "cachedb.entity" -> entityTag;
            case "cachedb.operation" -> operationTag;
            case "cachedb.outcome" -> outcomeTag;
            case "cachedb.route" -> routeTag;
            case "cachedb.tier" -> tierTag;
            case "db.system" -> dbSystemTag;
            default -> null;
        };
    }

    @Override
    public KeyValues getLowCardinalityKeyValues() {
        KeyValue e = entityTag;
        KeyValue op = operationTag;
        KeyValue out = outcomeTag;
        KeyValue r = routeTag;
        KeyValue t = tierTag;
        KeyValue db = dbSystemTag;
        int n = (e != null ? 1 : 0) + (op != null ? 1 : 0) + (out != null ? 1 : 0)
                + (r != null ? 1 : 0) + (t != null ? 1 : 0) + (db != null ? 1 : 0);
        KeyValue[] arr = new KeyValue[n];
        int i = 0;
        if (e != null) arr[i++] = e;
        if (op != null) arr[i++] = op;
        if (out != null) arr[i++] = out;
        if (r != null) arr[i++] = r;
        if (t != null) arr[i++] = t;
        if (db != null) arr[i] = db;
        KeyValues built = KeyValues.of(arr);
        if (!hasExternalLowCardinality) {
            return built;
        }
        KeyValues external = super.getLowCardinalityKeyValues();
        return built.and(external);
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T> T get(Object key) {
        if (ORIGIN_LINKS_KEY.equals(key)) {
            return (T) links;
        }
        return super.get(key);
    }

    @Override
    public boolean containsKey(Object key) {
        return ORIGIN_LINKS_KEY.equals(key) || super.containsKey(key);
    }
}
