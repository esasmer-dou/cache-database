package com.reactor.cachedb.spring.boot.observe;

import static org.junit.jupiter.api.Assertions.*;

import com.reactor.cachedb.core.observe.CacheOperation;
import com.reactor.cachedb.core.observe.CacheSpanLink;
import com.reactor.cachedb.core.observe.Outcome;
import com.reactor.cachedb.core.observe.Tier;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import io.micrometer.observation.ObservationRegistry;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class Faz3MicrometerObservationTest {

    @Test
    void observationContextAvoidsUpfrontOriginMapAndBatchesInitialTags() {
        CacheMicrometerObservationContext ctx = new CacheMicrometerObservationContext(CacheOperation.FIND_BY_ID);
        assertTrue(ctx.containsKey(CacheMicrometerObservationContext.ORIGIN_LINKS_KEY));
        assertTrue(ctx.originLinks().isEmpty());
        assertEquals(List.of(), ctx.get(CacheMicrometerObservationContext.ORIGIN_LINKS_KEY));

        ctx.originLinks(List.of(new CacheSpanLink("00-0123456789abcdef0123456789abcdef-0123456789abcdef-01")));
        assertEquals(1, ctx.originLinks().size());
        assertEquals(1, ((List<?>) ctx.get(CacheMicrometerObservationContext.ORIGIN_LINKS_KEY)).size());

        List<Observation.Context> recorded = new ArrayList<>();
        ObservationRegistry registry = ObservationRegistry.create();
        registry.observationConfig().observationHandler(new ObservationHandler<>() {
            @Override public boolean supportsContext(Observation.Context context) { return true; }
            @Override public void onStop(Observation.Context context) { recorded.add(context); }
        });

        MicrometerCacheObservationRecorder recorder = new MicrometerCacheObservationRecorder(
                registry, new CacheObservationTagPolicy(java.util.Set.of("Order"), java.util.Set.of("orders-hot")));
        try (var scope = recorder.start(CacheOperation.FIND_BY_ID)) {
            scope.entity("Order");
            scope.route("orders-hot");
            scope.tier(Tier.L1);
            scope.outcome(Outcome.HIT);
        }
        assertEquals(1, recorded.size());
        var kv = recorded.get(0).getLowCardinalityKeyValues();
        assertEquals(CacheOperation.FIND_BY_ID.tag(), kv.stream().filter(k -> k.getKey().equals("cachedb.operation")).findFirst().orElseThrow().getValue());
        assertEquals("Order", kv.stream().filter(k -> k.getKey().equals("cachedb.entity")).findFirst().orElseThrow().getValue());
        assertEquals("orders-hot", kv.stream().filter(k -> k.getKey().equals("cachedb.route")).findFirst().orElseThrow().getValue());
        assertEquals("L1", kv.stream().filter(k -> k.getKey().equals("cachedb.tier")).findFirst().orElseThrow().getValue());
        assertEquals(Outcome.HIT.tag(), kv.stream().filter(k -> k.getKey().equals("cachedb.outcome")).findFirst().orElseThrow().getValue());
        assertEquals(0L, recorder.instrumentationFailures());
    }
}
