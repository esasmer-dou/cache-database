package com.reactor.cachedb.spring.boot.observe;

import com.reactor.cachedb.core.observe.*;
import io.micrometer.observation.Observation;
import java.util.List;

/** Handler contract only: putting origins here does NOT automatically export native links. */
public final class CacheMicrometerObservationContext extends Observation.Context {
    public static final String ORIGIN_LINKS_KEY = "cachedb.origin.links";
    private final CacheOperation operation;
    private List<CacheSpanLink> links = List.of();
    CacheMicrometerObservationContext(CacheOperation operation) {
        this.operation = operation;
    }
    public CacheOperation operation() { return operation; }
    public List<CacheSpanLink> originLinks() { return links; }
    void originLinks(List<CacheSpanLink> links) {
        this.links = List.copyOf(links);
        if (!this.links.isEmpty()) {
            put(ORIGIN_LINKS_KEY, this.links);
        }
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
