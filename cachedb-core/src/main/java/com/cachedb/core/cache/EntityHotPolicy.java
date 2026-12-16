package com.reactor.cachedb.core.cache;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeParseException;
import java.util.Collection;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Objects;

public record EntityHotPolicy(
        EntityHotPolicyMode mode,
        String timeColumn,
        long hotForSeconds,
        String stateColumn,
        List<String> stateValues,
        boolean admitOnWrite,
        boolean admitOnRead,
        boolean admitOnWarm,
        boolean evictWhenRejected,
        CacheAdmissionPredicate customPredicate,
        EntityHotPolicyCompositeOperator compositeOperator,
        List<EntityHotPolicy> children) {
    public static final int UNBOUNDED = CachePolicy.UNBOUNDED;
    public static final int DISABLED = CachePolicy.DISABLED;

    public static EntityHotPolicy disabled() {
        return customPredicate(columns -> false);
    }

    public EntityHotPolicy(
            EntityHotPolicyMode mode,
            String timeColumn,
            long hotForSeconds,
            String stateColumn,
            List<String> stateValues,
            boolean admitOnWrite,
            boolean admitOnRead,
            boolean admitOnWarm,
            boolean evictWhenRejected,
            CacheAdmissionPredicate customPredicate) {
        this(
                mode,
                timeColumn,
                hotForSeconds,
                stateColumn,
                stateValues,
                admitOnWrite,
                admitOnRead,
                admitOnWarm,
                evictWhenRejected,
                customPredicate,
                EntityHotPolicyCompositeOperator.ALL,
                List.of());
    }

    public EntityHotPolicy {
        mode = mode == null ? EntityHotPolicyMode.COUNT_WINDOW : mode;
        timeColumn = blankToNull(timeColumn);
        stateColumn = blankToNull(stateColumn);
        stateValues = stateValues == null ? List.of() : List.copyOf(stateValues);
        compositeOperator =
                compositeOperator == null
                        ? EntityHotPolicyCompositeOperator.ALL
                        : compositeOperator;
        if (children == null) {
            children = List.of();
        } else if (children.isEmpty()) {
            children = java.util.Collections.emptyList();
        } else {
            java.util.ArrayList<EntityHotPolicy> present =
                    new java.util.ArrayList<>(children.size());
            for (EntityHotPolicy child : children) if (child != null) present.add(child);
            children = java.util.Collections.unmodifiableList(present);
        }
    }

    @Override
    public final boolean equals(Object other) {
        if (this == other) return true;
        if (!(other instanceof EntityHotPolicy value)) return false;
        return mode == value.mode
                && hotForSeconds == value.hotForSeconds
                && admitOnWrite == value.admitOnWrite
                && admitOnRead == value.admitOnRead
                && admitOnWarm == value.admitOnWarm
                && evictWhenRejected == value.evictWhenRejected
                && Objects.equals(timeColumn, value.timeColumn)
                && Objects.equals(stateColumn, value.stateColumn)
                && Objects.equals(stateValues, value.stateValues)
                && Objects.equals(customPredicate, value.customPredicate)
                && compositeOperator == value.compositeOperator
                && Objects.equals(children, value.children);
    }

    @Override
    public final int hashCode() {
        int hash = Objects.hashCode(mode);
        hash = 31 * hash + Objects.hashCode(timeColumn);
        hash = 31 * hash + Long.hashCode(hotForSeconds);
        hash = 31 * hash + Objects.hashCode(stateColumn);
        hash = 31 * hash + Objects.hashCode(stateValues);
        hash = 31 * hash + Boolean.hashCode(admitOnWrite);
        hash = 31 * hash + Boolean.hashCode(admitOnRead);
        hash = 31 * hash + Boolean.hashCode(admitOnWarm);
        hash = 31 * hash + Boolean.hashCode(evictWhenRejected);
        hash = 31 * hash + Objects.hashCode(customPredicate);
        hash = 31 * hash + Objects.hashCode(compositeOperator);
        return 31 * hash + Objects.hashCode(children);
    }

    public static EntityHotPolicy countWindow() {
        return new EntityHotPolicy(
                EntityHotPolicyMode.COUNT_WINDOW,
                null,
                0,
                null,
                List.of(),
                true,
                true,
                true,
                true,
                null,
                EntityHotPolicyCompositeOperator.ALL,
                List.of());
    }

    public static EntityHotPolicy timeWindow(String timeColumn, long hotForSeconds) {
        return builder()
                .mode(EntityHotPolicyMode.TIME_WINDOW)
                .timeColumn(timeColumn)
                .hotForSeconds(hotForSeconds)
                .build();
    }

    public static EntityHotPolicy stateWindow(String stateColumn, Collection<String> stateValues) {
        return builder()
                .mode(EntityHotPolicyMode.STATE_WINDOW)
                .stateColumn(stateColumn)
                .stateValues(stateValues)
                .build();
    }

    public static EntityHotPolicy customPredicate(CacheAdmissionPredicate predicate) {
        return builder()
                .mode(EntityHotPolicyMode.CUSTOM_PREDICATE)
                .customPredicate(predicate)
                .build();
    }

    public static EntityHotPolicy allOf(Collection<EntityHotPolicy> children) {
        return builder()
                .mode(EntityHotPolicyMode.COMPOSITE)
                .compositeOperator(EntityHotPolicyCompositeOperator.ALL)
                .children(children)
                .build();
    }

    public static EntityHotPolicy anyOf(Collection<EntityHotPolicy> children) {
        return builder()
                .mode(EntityHotPolicyMode.COMPOSITE)
                .compositeOperator(EntityHotPolicyCompositeOperator.ANY)
                .children(children)
                .build();
    }

    public static Builder builder() {
        return new Builder();
    }

    public <T> boolean shouldAdmit(
            T entity,
            com.reactor.cachedb.core.model.EntityCodec<T> codec,
            CacheAdmissionSource source) {
        return shouldAdmit(entity, codec, source, null);
    }

    public <T> boolean shouldAdmit(
            T entity,
            com.reactor.cachedb.core.model.EntityMetadata<T, ?> metadata,
            com.reactor.cachedb.core.model.EntityCodec<T> codec,
            CacheAdmissionSource source) {
        return shouldAdmit(entity, metadata, codec, source, null);
    }

    public <T> boolean shouldAdmit(
            T entity,
            com.reactor.cachedb.core.model.EntityMetadata<T, ?> metadata,
            com.reactor.cachedb.core.model.EntityCodec<T> codec,
            CacheAdmissionSource source,
            Instant now) {
        if (mode == EntityHotPolicyMode.CUSTOM_PREDICATE && entity != null && codec != null && metadata != null && codec.directColumnAccess()) {
            return shouldAdmit(
                    com.reactor.cachedb.core.model.DirectEntityColumnMap.viewOrColumns(entity, metadata, codec),
                    source,
                    now);
        }
        return shouldAdmit(entity, codec, source, now);
    }

    public <T> boolean shouldAdmit(
            T entity,
            com.reactor.cachedb.core.model.EntityCodec<T> codec,
            CacheAdmissionSource source,
            Instant now) {
        if (!sourceAllowed(source)) {
            return false;
        }
        if (mode == EntityHotPolicyMode.COUNT_WINDOW) {
            return true;
        }
        if (entity == null || codec == null) {
            return shouldAdmit(Map.of(), source, now);
        }
        if (!codec.directColumnAccess() || mode == EntityHotPolicyMode.CUSTOM_PREDICATE) {
            return shouldAdmit(codec.toColumns(entity), source, now);
        }
        return switch (mode) {
            case COUNT_WINDOW -> true;
            case TIME_WINDOW -> {
                if (timeColumn == null || hotForSeconds <= 0L) yield false;
                yield isWithinTimeWindow(codec.entityColumnValue(entity, timeColumn), now);
            }
            case STATE_WINDOW -> {
                if (stateColumn == null || stateValues.isEmpty()) yield false;
                Object value = codec.entityColumnValue(entity, stateColumn);
                if (value == null) yield false;
                yield matchesStateValue(value);
            }
            case COMPOSITE -> {
                if (children.isEmpty()) yield false;
                Instant effectiveNow = now == null && requiresClock(children) ? Instant.now() : now;
                if (compositeOperator == EntityHotPolicyCompositeOperator.ANY) {
                    boolean any = false;
                    for (int i = 0, n = children.size(); i < n; i++) {
                        if (children.get(i).shouldAdmit(entity, codec, source, effectiveNow)) {
                            any = true;
                            break;
                        }
                    }
                    yield any;
                }
                boolean all = true;
                for (int i = 0, n = children.size(); i < n; i++) {
                    if (!children.get(i).shouldAdmit(entity, codec, source, effectiveNow)) {
                        all = false;
                        break;
                    }
                }
                yield all;
            }
            case CUSTOM_PREDICATE -> shouldAdmit(codec.toColumns(entity), source, now);
        };
    }

    public boolean shouldAdmit(Map<String, Object> columns, CacheAdmissionSource source) {
        return shouldAdmit(columns, source, null);
    }

    public boolean shouldAdmit(
            Map<String, Object> columns, CacheAdmissionSource source, Instant now) {
        if (!sourceAllowed(source)) {
            return false;
        }
        if (mode == EntityHotPolicyMode.COUNT_WINDOW) {
            return true;
        }
        Map<String, Object> safeColumns = columns == null ? Map.of() : columns;
        return switch (mode) {
            case COUNT_WINDOW -> true;
            case TIME_WINDOW -> withinTimeWindow(safeColumns, now);
            case STATE_WINDOW -> withinStateWindow(safeColumns);
            case CUSTOM_PREDICATE -> customPredicate != null && customPredicate.admit(safeColumns);
            case COMPOSITE ->
                    withinCompositePolicy(
                            safeColumns,
                            source,
                            now == null && requiresClock(children) ? Instant.now() : now);
        };
    }

    private boolean withinCompositePolicy(
            Map<String, Object> columns, CacheAdmissionSource source, Instant now) {
        if (children.isEmpty()) {
            return false;
        }
        if (compositeOperator == EntityHotPolicyCompositeOperator.ANY) {
            for (EntityHotPolicy child : children) {
                if (child.shouldAdmit(columns, source, now)) {
                    return true;
                }
            }
            return false;
        }
        for (EntityHotPolicy child : children) {
            if (!child.shouldAdmit(columns, source, now)) {
                return false;
            }
        }
        return true;
    }

    private boolean sourceAllowed(CacheAdmissionSource source) {
        CacheAdmissionSource normalized = source == null ? CacheAdmissionSource.READ : source;
        return switch (normalized) {
            case WRITE -> admitOnWrite;
            case READ -> admitOnRead;
            case WARM -> admitOnWarm;
            case SERVE -> true;
        };
    }

    private boolean withinTimeWindow(Map<String, Object> columns, Instant now) {
        if (timeColumn == null || hotForSeconds <= 0L) {
            return false;
        }
        return isWithinTimeWindow(columnValue(columns, timeColumn), now);
    }

    private boolean isWithinTimeWindow(Object rawValue, Instant now) {
        if (rawValue == null) {
            return false;
        }
        if (now == null && hotForSeconds <= Long.MAX_VALUE / 1000L) {
            long cutoffMillis = System.currentTimeMillis() - hotForSeconds * 1000L;
            if (rawValue instanceof Instant instant) {
                long epochSec = instant.getEpochSecond();
                long cutoffSec = Math.floorDiv(cutoffMillis, 1000L);
                if (epochSec != cutoffSec) {
                    return epochSec > cutoffSec;
                }
                return instant.getNano() >= Math.floorMod(cutoffMillis, 1000L) * 1_000_000L;
            }
            if (rawValue instanceof Date date) {
                return date.getTime() >= cutoffMillis;
            }
            if (rawValue instanceof Number number) {
                long epoch = number.longValue();
                long millis = epoch > 9_999_999_999L ? epoch : epoch * 1000L;
                return millis >= cutoffMillis;
            }
        }
        Instant value = toInstant(rawValue);
        if (value == null) {
            return false;
        }
        Instant effectiveNow = now == null ? Instant.now() : now;
        return !value.isBefore(effectiveNow.minusSeconds(hotForSeconds));
    }

    private static boolean requiresClock(List<EntityHotPolicy> policies) {
        for (int i = 0, n = policies.size(); i < n; i++) {
            EntityHotPolicy child = policies.get(i);
            if (child.mode == EntityHotPolicyMode.TIME_WINDOW
                    || (child.mode == EntityHotPolicyMode.COMPOSITE && requiresClock(child.children))) {
                return true;
            }
        }
        return false;
    }

    private boolean withinStateWindow(Map<String, Object> columns) {
        if (stateColumn == null || stateValues.isEmpty()) {
            return false;
        }
        Object value = columnValue(columns, stateColumn);
        if (value == null) {
            return false;
        }
        return matchesStateValue(value);
    }

    private boolean matchesStateValue(Object value) {
        String normalized = value instanceof String s ? s : String.valueOf(value);
        for (int i = 0, n = stateValues.size(); i < n; i++) {
            if (normalized.equals(stateValues.get(i))) {
                return true;
            }
        }
        return false;
    }

    private Object columnValue(Map<String, Object> columns, String columnName) {
        if (columns.containsKey(columnName)) {
            return columns.get(columnName);
        }
        for (Map.Entry<String, Object> entry : columns.entrySet()) {
            String key = entry.getKey();
            if (key != null && key.equalsIgnoreCase(columnName)) {
                return entry.getValue();
            }
        }
        return null;
    }

    private Instant toInstant(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Instant instant) {
            return instant;
        }
        if (value instanceof OffsetDateTime offsetDateTime) {
            return offsetDateTime.toInstant();
        }
        if (value instanceof ZonedDateTime zonedDateTime) {
            return zonedDateTime.toInstant();
        }
        if (value instanceof LocalDateTime localDateTime) {
            return localDateTime.toInstant(ZoneOffset.UTC);
        }
        if (value instanceof LocalDate localDate) {
            return localDate.atStartOfDay().toInstant(ZoneOffset.UTC);
        }
        if (value instanceof Date date) {
            return date.toInstant();
        }
        if (value instanceof Number number) {
            long epoch = number.longValue();
            return epoch > 9_999_999_999L
                    ? Instant.ofEpochMilli(epoch)
                    : Instant.ofEpochSecond(epoch);
        }
        String rawStr = value instanceof String s ? s : String.valueOf(value);
        int rawLen = rawStr.length();
        String raw = (rawLen > 0 && rawStr.charAt(0) > ' ' && rawStr.charAt(rawLen - 1) > ' ')
                ? rawStr
                : rawStr.trim();
        if (raw.isEmpty()) {
            return null;
        }
        int len = raw.length();
        // Fast structural dispatch avoids cascading DateTimeParseException stack traces on common ISO formats.
        if (len == 10 && raw.charAt(4) == '-' && raw.charAt(7) == '-') {
            try {
                return LocalDate.parse(raw).atStartOfDay().toInstant(ZoneOffset.UTC);
            } catch (DateTimeParseException ignored) {
                return null;
            }
        }
        char last = raw.charAt(len - 1);
        if (last == 'Z' || last == 'z') {
            try {
                return Instant.parse(raw);
            } catch (DateTimeParseException ignored) {
                // Fall through to full fallback chain.
            }
        } else {
            int tIndex = raw.indexOf('T');
            if (tIndex < 0) {
                tIndex = raw.indexOf('t');
            }
            if (tIndex > 0) {
                boolean hasOffset = raw.indexOf('+', tIndex) >= 0 || raw.indexOf('-', tIndex) >= 0;
                if (hasOffset) {
                    try {
                        return OffsetDateTime.parse(raw).toInstant();
                    } catch (DateTimeParseException ignored) {
                        // Fall through to full fallback chain.
                    }
                } else {
                    try {
                        return LocalDateTime.parse(raw).toInstant(ZoneOffset.UTC);
                    } catch (DateTimeParseException ignored) {
                        // Fall through to full fallback chain.
                    }
                }
            }
        }
        try {
            return Instant.parse(raw);
        } catch (DateTimeParseException ignored) {
        }
        try {
            return OffsetDateTime.parse(raw).toInstant();
        } catch (DateTimeParseException ignored) {
        }
        try {
            return LocalDateTime.parse(raw).toInstant(ZoneOffset.UTC);
        } catch (DateTimeParseException ignored) {
        }
        try {
            return LocalDate.parse(raw).atStartOfDay().toInstant(ZoneOffset.UTC);
        } catch (DateTimeParseException ignored) {
            return null;
        }
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    public static final class Builder {
        private EntityHotPolicyMode mode = EntityHotPolicyMode.COUNT_WINDOW;
        private String timeColumn;
        private long hotForSeconds;
        private String stateColumn;
        private List<String> stateValues = List.of();
        private boolean admitOnWrite = true;
        private boolean admitOnRead = true;
        private boolean admitOnWarm = true;
        private boolean evictWhenRejected = true;
        private CacheAdmissionPredicate customPredicate;
        private EntityHotPolicyCompositeOperator compositeOperator =
                EntityHotPolicyCompositeOperator.ALL;
        private List<EntityHotPolicy> children = List.of();

        public Builder mode(EntityHotPolicyMode mode) {
            this.mode = mode;
            return this;
        }

        public Builder timeColumn(String timeColumn) {
            this.timeColumn = timeColumn;
            return this;
        }

        public Builder hotForSeconds(long hotForSeconds) {
            this.hotForSeconds = hotForSeconds;
            return this;
        }

        public Builder hotForDays(long hotForDays) {
            this.hotForSeconds = Math.max(0L, hotForDays) * 86_400L;
            return this;
        }

        public Builder stateColumn(String stateColumn) {
            this.stateColumn = stateColumn;
            return this;
        }

        public Builder stateValues(Collection<String> stateValues) {
            this.stateValues = stateValues == null ? List.of() : cleanStates(stateValues);
            return this;
        }

        public Builder stateValues(String... stateValues) {
            return stateValues(
                    stateValues == null ? List.of() : java.util.Arrays.asList(stateValues));
        }

        public Builder admitOnWrite(boolean admitOnWrite) {
            this.admitOnWrite = admitOnWrite;
            return this;
        }

        public Builder admitOnRead(boolean admitOnRead) {
            this.admitOnRead = admitOnRead;
            return this;
        }

        public Builder admitOnWarm(boolean admitOnWarm) {
            this.admitOnWarm = admitOnWarm;
            return this;
        }

        public Builder evictWhenRejected(boolean evictWhenRejected) {
            this.evictWhenRejected = evictWhenRejected;
            return this;
        }

        public Builder customPredicate(CacheAdmissionPredicate customPredicate) {
            this.customPredicate = customPredicate;
            return this;
        }

        public Builder compositeOperator(EntityHotPolicyCompositeOperator compositeOperator) {
            this.compositeOperator = compositeOperator;
            return this;
        }

        public Builder children(Collection<EntityHotPolicy> children) {
            this.children = children == null ? List.of() : cleanChildren(children);
            return this;
        }

        private static List<String> cleanStates(Collection<String> input) {
            var values = new java.util.ArrayList<String>(input.size());
            for (String value : input)
                if (value != null && !value.isBlank()) values.add(value.trim());
            return java.util.Collections.unmodifiableList(values);
        }

        private static List<EntityHotPolicy> cleanChildren(Collection<EntityHotPolicy> input) {
            var values = new java.util.ArrayList<EntityHotPolicy>(input.size());
            for (EntityHotPolicy value : input) if (value != null) values.add(value);
            return java.util.Collections.unmodifiableList(values);
        }

        public Builder child(EntityHotPolicy child) {
            if (child == null) {
                return this;
            }
            java.util.ArrayList<EntityHotPolicy> next = new java.util.ArrayList<>(children);
            next.add(child);
            this.children = List.copyOf(next);
            return this;
        }

        public Builder allOf(Collection<EntityHotPolicy> children) {
            this.mode = EntityHotPolicyMode.COMPOSITE;
            this.compositeOperator = EntityHotPolicyCompositeOperator.ALL;
            return children(children);
        }

        public Builder anyOf(Collection<EntityHotPolicy> children) {
            this.mode = EntityHotPolicyMode.COMPOSITE;
            this.compositeOperator = EntityHotPolicyCompositeOperator.ANY;
            return children(children);
        }

        public EntityHotPolicy build() {
            return new EntityHotPolicy(
                    mode,
                    timeColumn,
                    hotForSeconds,
                    stateColumn,
                    stateValues,
                    admitOnWrite,
                    admitOnRead,
                    admitOnWarm,
                    evictWhenRejected,
                    customPredicate,
                    compositeOperator,
                    children);
        }
    }
}
