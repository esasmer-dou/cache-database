package com.reactor.cachedb.redis;

import com.reactor.cachedb.core.query.QueryOperator;
import com.reactor.cachedb.core.query.QuerySortDirection;

/**
 * Pure numeric score-range interval algebra used by {@link RedisQueryIndexManager} for range
 * predicate coalescing, early empty-interval short-circuiting, and lazy sorted-scan pruning.
 */
final class RedisScoreRangePlanner {

    /** IEEE-754 exact integer threshold (2^53): integers beyond this may alias in double scores. */
    static final double IEEE754_EXACT_INT_LIMIT = 9_007_199_254_740_992.0;

    private RedisScoreRangePlanner() {}

    static boolean isRangeOperator(QueryOperator operator) {
        return operator == QueryOperator.GT
                || operator == QueryOperator.GTE
                || operator == QueryOperator.LT
                || operator == QueryOperator.LTE;
    }

    /**
     * Intersects {@code current} (or unbounded {@code [-inf, +inf]} if {@code null}) with
     * {@code (operator, score)}, strictly preserving the tighter bound and its inclusivity.
     */
    static ScoreRange merge(ScoreRange current, QueryOperator operator, double score) {
        ScoreRange base =
                current == null
                        ? new ScoreRange(
                                Double.NEGATIVE_INFINITY, true, Double.POSITIVE_INFINITY, true)
                        : current;
        return switch (operator) {
            case GT -> tightenMin(base, score, false);
            case GTE -> tightenMin(base, score, true);
            case LT -> tightenMax(base, score, false);
            case LTE -> tightenMax(base, score, true);
            default -> base;
        };
    }

    /**
     * Returns {@code true} only when the merged range is provably unsatisfiable without false
     * positives from IEEE-754 double rounding of 64-bit longs exceeding {@code 2^53}.
     */
    static boolean isProvablyEmpty(ScoreRange range) {
        return range != null
                && range.isEmpty()
                && (range.min() > range.max() || Math.abs(range.min()) <= IEEE754_EXACT_INT_LIMIT);
    }

    private static ScoreRange tightenMin(ScoreRange base, double score, boolean inclusive) {
        if (score > base.min()) {
            return new ScoreRange(score, inclusive, base.max(), base.maxInclusive());
        }
        if (Double.compare(score, base.min()) == 0) {
            return new ScoreRange(base.min(), base.minInclusive() && inclusive, base.max(), base.maxInclusive());
        }
        return base;
    }

    private static ScoreRange tightenMax(ScoreRange base, double score, boolean inclusive) {
        if (score < base.max()) {
            return new ScoreRange(base.min(), base.minInclusive(), score, inclusive);
        }
        if (Double.compare(score, base.max()) == 0) {
            return new ScoreRange(base.min(), base.minInclusive(), base.max(), base.maxInclusive() && inclusive);
        }
        return base;
    }

    record ScoreRange(double min, boolean minInclusive, double max, boolean maxInclusive) {
        String minBound() {
            if (Double.isInfinite(min) && min < 0) return "-inf";
            return minInclusive ? Double.toString(min) : "(" + min;
        }

        String maxBound() {
            if (Double.isInfinite(max) && max > 0) return "+inf";
            return maxInclusive ? Double.toString(max) : "(" + max;
        }

        boolean isEmpty() {
            return min > max || (Double.compare(min, max) == 0 && (!minInclusive || !maxInclusive));
        }

        boolean matches(double score) {
            boolean lower = minInclusive ? score >= min : score > min;
            boolean upper = maxInclusive ? score <= max : score < max;
            return lower && upper;
        }

        boolean canStop(double score, QuerySortDirection direction) {
            if (direction == QuerySortDirection.DESC) {
                return minInclusive ? score < min : score <= min;
            }
            return maxInclusive ? score > max : score >= max;
        }
    }
}
