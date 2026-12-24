package com.reactor.cachedb.redis;

import static org.junit.jupiter.api.Assertions.*;

import com.reactor.cachedb.core.model.EntityCodec;
import com.reactor.cachedb.core.query.QueryOperator;
import com.reactor.cachedb.core.query.QuerySortDirection;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Contract tests for modular collaborators extracted from {@link RedisEntityRepository} and
 * {@link RedisQueryIndexManager}: {@link RedisVerifiedOwnersCache}, {@link RedisSingleFlightBoxes},
 * {@link RedisScoreRangePlanner}, and {@link RedisQueryScriptCatalog}.
 */
class RedisModularComponentsContractTest {

    @Test
    void verifiedOwnersCacheMaintainsZeroDriftAcrossChurnUpdatesAndGuards() {
        RedisVerifiedOwnersCache cache = new RedisVerifiedOwnersCache();
        // Reject oversized keys (> 4096 chars)
        String hugeKey = "k".repeat(RedisVerifiedOwnersCache.MAX_KEY_LENGTH + 1);
        cache.put(hugeKey, "tenant-a");
        assertNull(cache.get(hugeKey));
        assertEquals(0, cache.size());
        assertEquals(0L, cache.approxBytes());

        // Overwrite value with different length updates byte accounting accurately
        cache.put("id-1", "t1");
        long b1 = cache.approxBytes();
        cache.put("id-1", "tenant-much-longer-name");
        assertEquals(cache.exactBytesForVerification(), cache.approxBytes());
        assertTrue(cache.approxBytes() > b1);

        // 40,000 inserts trigger multiple partial 25% evictions with 0B drift
        for (int i = 0; i < 40_000; i++) {
            cache.put("entity-" + i, "tenant-" + (i % 13));
        }
        assertEquals(cache.exactBytesForVerification(), cache.approxBytes());
        assertTrue(cache.size() > 8_000 && cache.size() <= RedisVerifiedOwnersCache.MAX_ENTRIES + 1);
        assertTrue(cache.approxBytes() <= RedisVerifiedOwnersCache.MAX_BYTES + 1024);
    }

    @Test
    void scoreRangePlannerPreservesTighterBoundsAndInclusivityInAnyOrder() {
        // >= 50 AND > 10 must keep >= 50 (never wrongly turn into > 50!)
        var r1 = RedisScoreRangePlanner.merge(null, QueryOperator.GTE, 50.0);
        r1 = RedisScoreRangePlanner.merge(r1, QueryOperator.GT, 10.0);
        assertEquals(50.0, r1.min());
        assertTrue(r1.minInclusive());
        assertTrue(r1.matches(50.0));
        assertEquals("50.0", r1.minBound());

        // > 50 AND >= 10 must keep > 50 (never wrongly turn into >= 50!)
        var r2 = RedisScoreRangePlanner.merge(null, QueryOperator.GT, 50.0);
        r2 = RedisScoreRangePlanner.merge(r2, QueryOperator.GTE, 10.0);
        assertEquals(50.0, r2.min());
        assertFalse(r2.minInclusive());
        assertFalse(r2.matches(50.0));
        assertTrue(r2.matches(50.0001));
        assertEquals("(50.0", r2.minBound());

        // >= 50 AND > 50 must tighten to > 50
        var r3 = RedisScoreRangePlanner.merge(
                RedisScoreRangePlanner.merge(null, QueryOperator.GTE, 50.0), QueryOperator.GT, 50.0);
        assertFalse(r3.minInclusive());

        // <= 50 AND < 100 must keep <= 50
        var r4 = RedisScoreRangePlanner.merge(
                RedisScoreRangePlanner.merge(null, QueryOperator.LTE, 50.0), QueryOperator.LT, 100.0);
        assertEquals(50.0, r4.max());
        assertTrue(r4.maxInclusive());
        assertTrue(r4.matches(50.0));

        // < 50 AND <= 100 must keep < 50
        var r5 = RedisScoreRangePlanner.merge(
                RedisScoreRangePlanner.merge(null, QueryOperator.LT, 50.0), QueryOperator.LTE, 100.0);
        assertEquals(50.0, r5.max());
        assertFalse(r5.maxInclusive());
        assertFalse(r5.matches(50.0));

        // Singleton [50, 50] is NOT empty; (50, 50] and [50, 50) and (50, 10) ARE provably empty
        var singleton = RedisScoreRangePlanner.merge(
                RedisScoreRangePlanner.merge(null, QueryOperator.GTE, 50.0), QueryOperator.LTE, 50.0);
        assertFalse(singleton.isEmpty());
        assertFalse(RedisScoreRangePlanner.isProvablyEmpty(singleton));
        assertTrue(singleton.matches(50.0));

        var openLeft = RedisScoreRangePlanner.merge(
                RedisScoreRangePlanner.merge(null, QueryOperator.GT, 50.0), QueryOperator.LTE, 50.0);
        assertTrue(openLeft.isEmpty());
        assertTrue(RedisScoreRangePlanner.isProvablyEmpty(openLeft));

        var inverted = RedisScoreRangePlanner.merge(
                RedisScoreRangePlanner.merge(null, QueryOperator.GT, 50.0), QueryOperator.LT, 10.0);
        assertTrue(inverted.isEmpty());
        assertTrue(RedisScoreRangePlanner.isProvablyEmpty(inverted));

        // Beyond 2^53 equal-point boundary must NOT claim provablyEmpty (IEEE-754 aliasing guard)
        double huge = 9_007_199_254_740_994.0;
        var beyond53 = RedisScoreRangePlanner.merge(
                RedisScoreRangePlanner.merge(null, QueryOperator.GT, huge), QueryOperator.LTE, huge);
        assertTrue(beyond53.isEmpty());
        assertFalse(RedisScoreRangePlanner.isProvablyEmpty(beyond53));

        // canStop checks for ASC & DESC scans
        var bounded = RedisScoreRangePlanner.merge(
                RedisScoreRangePlanner.merge(null, QueryOperator.GTE, 10.0), QueryOperator.LT, 20.0);
        assertFalse(bounded.canStop(19.9, QuerySortDirection.ASC));
        assertTrue(bounded.canStop(20.0, QuerySortDirection.ASC));
        assertFalse(bounded.canStop(10.0, QuerySortDirection.DESC));
        assertTrue(bounded.canStop(9.9, QuerySortDirection.DESC));

        assertTrue(RedisScoreRangePlanner.isRangeOperator(QueryOperator.GT));
        assertTrue(RedisScoreRangePlanner.isRangeOperator(QueryOperator.LTE));
        assertFalse(RedisScoreRangePlanner.isRangeOperator(QueryOperator.EQ));
    }

    @Test
    void singleFlightBoxesShareImmutableAndCloneMutableOnConcurrentUnwrap() {
        EntityCodec<StringBuilder> mutableCodec = new EntityCodec<>() {
            @Override public String toRedisValue(StringBuilder e) { return e.toString(); }
            @Override public StringBuilder fromRedisValue(String s) { return new StringBuilder(s); }
            @Override public Map<String, Object> toColumns(StringBuilder e) { return Map.of("v", e.toString()); }
        };

        // Mutable entity: first caller gets direct instance, second gets an isolated clone
        StringBuilder original = new StringBuilder("payload");
        var entityBox = new RedisSingleFlightBoxes.SingleFlightEntity<>(original, null);
        StringBuilder first = RedisSingleFlightBoxes.unwrapEntity(entityBox, false, mutableCodec).orElseThrow();
        StringBuilder second = RedisSingleFlightBoxes.unwrapEntity(entityBox, false, mutableCodec).orElseThrow();
        assertSame(original, first);
        assertNotSame(original, second);
        assertEquals("payload", second.toString());

        // Deeply immutable entity: both callers share the exact same instance without encoding
        var immutableBox = new RedisSingleFlightBoxes.SingleFlightEntity<>(original, null);
        assertSame(original, RedisSingleFlightBoxes.unwrapEntity(immutableBox, true, mutableCodec).orElseThrow());
        assertSame(original, RedisSingleFlightBoxes.unwrapEntity(immutableBox, true, mutableCodec).orElseThrow());

        // List budget enforcement on clone path
        List<StringBuilder> list = new ArrayList<>();
        list.add(new StringBuilder("1234567890"));
        var listBox = new RedisSingleFlightBoxes.SingleFlightList<>(list);
        assertEquals(1, RedisSingleFlightBoxes.unwrapList(listBox, false, mutableCodec, 5).size());
        assertThrows(IllegalArgumentException.class,
                () -> RedisSingleFlightBoxes.unwrapList(listBox, false, mutableCodec, 5));
    }

    @Test
    void queryScriptCatalogHasNoLuaNilTernaryTraps() {
        List<String> scripts = List.of(
                RedisQueryScriptCatalog.BOUNDED_SMEMBERS_SCRIPT,
                RedisQueryScriptCatalog.BOUNDED_ZRANGE_BY_SCORE_SCRIPT,
                RedisQueryScriptCatalog.HISTOGRAM_SCRIPT,
                RedisQueryScriptCatalog.COMPOSITE_SIGNATURE_INIT_SCRIPT,
                RedisQueryScriptCatalog.COMPOSITE_RANGE,
                RedisQueryScriptCatalog.COMPOSITE_RANGE_PAYLOADS);
        for (String script : scripts) {
            assertNotNull(script);
            assertFalse(script.isBlank());
            assertFalse(script.contains("and nil or"), "Script must not use Lua 'and nil or'");
            assertFalse(script.contains("and false or"), "Script must not use Lua 'and false or'");
        }
    }
}
