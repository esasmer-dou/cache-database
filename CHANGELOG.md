# Changelog

All notable user-facing changes to **CacheDB** are documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/). For per-release upgrade guidance and links to feature documentation, see [Release History](docs/release-history.md) ([Türkçe](tr/docs/surum-gecmisi.md)).

---

## [0.19.5] - 2026-12-12

High-throughput binary transport, off-heap L1 slab, atomic Lua quota, write coalescing, and virtual-thread hot-path release on the Java 21 `0.19.x` line ([EN Notes](docs/releases/v0.19.5.md) · [TR Notlar](tr/docs/releases/v0.19.5.md)).

### Added
- **End-to-end raw `byte[]` binary Redis transport (`RedisEntityRepository.withBinaryWireTransport`, `RedisBinaryKeyPrefixes`, `RedisClientOperations`):** Pre-encoded binary UTF-8 key prefixes (zero-`String` ASCII/numeric key encoding), binary `getBytes`/`mgetBytes`/`setBytes`/`setexBytes`/`fcallBytes` with slot-grouped pipelined Cluster `mgetBytes`, cached binary entity metadata in `RedisFunctionArgsMapper.upsertBinaryArgs`, and `RedisFunctionExecutor.upsertBinary`/`upsertBatchBinary` with transparent decoding of legacy `~B2:` and JSON payloads (**-48.1% heap / +34.0% RPS** on point reads, **-34.0% heap / +54.8% RPS** on bulk `findAll(64)`, **-34.4% heap / +49.0% RPS** on writes).
- **Zero-GC native off-heap ring-slab L1 near-cache tier (`OffHeapNearCacheConfig`, `OffHeapNearCacheSlab`, `RedisNearCacheCoordinator.register`):** Standard Java 21 16-stripe direct-memory ring slab scaling up to **2 GiB / 4,000,000 entries** with off-heap Knuth backward-shift open-addressed indexing, O(1) wrap-around eviction, `StampedLock` lock-free optimistic reads, and full RESP3/PubSub invalidation parity (**-99.5% retained Java heap** for 60,000 entries: `22.06 MiB → 0.10 MiB`, **3.33M lookups/s** at **7–8 µs p99**).
- **Opt-in adaptive concurrent write micro-batcher (`RedisWriteCoalescingConfig`, `RedisWriteCoalescer`, `RedisEntityRepository.withWriteCoalescing`):** Carrier-pin-free RocksDB-style single-batch leader handoff and `LockSupport` waiter with strict tenant isolation and per-ID conflict splitting (**-95.5% TCP RTTs**, **+41.6% write RPS**, **-26.2% avg latency** across 32 concurrent virtual threads).
- **Compact binary write-behind stream framing (`RedisCompactStreamCodec`, `RedisWriteOperationMapper.withCompactBinaryStream`):** Schema-ordinal `~SC2:` / sparse `~SC1:` single-field `_b` stream encoding with transparent legacy `"col:*"` decoding (**-55.6% stream wire bytes**, **-85.7% stream fields**).
- **Zero-Map hot policy admission (`DirectEntityColumnMap`, `EntityHotPolicy.shouldAdmit`):** Eliminates per-row `toColumns()` `LinkedHashMap` materialization across `STATE_WINDOW`/`TIME_WINDOW` checks and save-path column views (**100% `toColumns()` elimination** on admission, **-10.2% save allocation**).

### Changed
- **Single-RTT atomic Lua tenant quota admission & touch (`RedisPageCacheManager`):** Added `ATOMIC_TENANT_ADMIT_SCRIPT` and `ATOMIC_TENANT_TOUCH_SCRIPT` fast paths replacing multi-RTT distributed lock loops on steady-state bounded-tenant writes (**29 → 5 RTT/write**, **-82.8%**).
- **Cache-line padded virtual-thread scratch pools (`BinaryPayloadCodec`):** Added 64-stripe false-sharing-free `AtomicReferenceArray` byte/char scratch pools for virtual threads (**-51.8% heap allocation** on `~B2:`, **-36.8%** on raw `byte[]`, up to **+10.6% throughput**).
- **1-RTT L1-miss `MGET+PTTL`, O(N) atomic batch decode & batched `reconcileHotSet` (`RedisEntityRepository`, `RedisWriteOperationMapper`):** Combined L1-miss `findById()`/`refreshNear()` into 1 pipelined RTT (**-50% RTTs**), replaced O(N×M) `decodeAtomicBatchMembers` scanning with single-pass O(N) decoding (**2.6×–2.95× faster**), switched `compositeCandidatePayloads` to `Utf8Length.of(...)`, and batched `reconcileHotSet` via `MGET` per `ZSCAN` page (**101 → 2 RTTs**, **-98.0%**).

### Upgrade Notes
- Drop-in upgrade from `0.19.0` through `0.19.4`.
- `RedisFunctionsConfig` retains `libraryVersion = "0.19.4"` on `cachedb_v019`; rolling restarts require no Redis Function reload or `FUNCTION FLUSH`.

---

## [0.19.4] - 2026-11-28

Deep performance, memory, and round-trip optimization release on the Java 21 `0.19.x` line ([EN Notes](docs/releases/v0.19.4.md) · [TR Notlar](tr/docs/releases/v0.19.4.md)).

### Added
- **Direct generated JDBC `ResultSet` hydration (`EntityCodec.fromResultSet`, `CacheEntityProcessor`):** Compile-time generated ordinal-indexed `ResultSet` decoders for unencrypted entities plus O(1) case-insensitive `RowSchema`/`IndexedRowMap` fallback, cutting JDBC hydration heap allocation by ~76% and accelerating row loading by ~56%.
- **Request-scoped query index planning & single-RTT Lua helpers (`RedisQueryIndexManager`):** Added `IndexQueryScope` request memoization and `EVALSHA` Lua scripts for histograms (`51 → 1 RTT`) and bounded `SMEMBERS`/`ZRANGEBYSCORE` (`2 → 1 RTT`), cutting combined index planning RTTs by ~81%.
- **Lock-free entity registry & O(1) type lookup (`DefaultEntityRegistry`, `EntityRegistry.findByType`):** Replaced read-locked registry snapshots with a Copy-On-Write `RegistrySnapshot` (**31.6× faster** under 8-thread contention, **-91% allocation**).
- **Decoded-only L1 near-cache storage (`RedisNearCacheCoordinator.Store.putDecoded`):** Eliminated duplicate raw payload retention for deeply-immutable entities (**3× more entries** in the same byte budget) with intrusive doubly-linked LRU eviction and single-`nanoTime` lookups (**+22% 8-thread L1 TPS**).

### Changed
- **Zero-CAS `BinaryPayloadCodec` & `VERSION_3_ENVELOPE`:** Platform-thread `ThreadLocal` scratch buffers, single-pass C2-inlined ASCII encoding, zero-allocation `OffsetDateTime`, 64-bit `lowPresenceMask`, cached `Enum` constant arrays, and binary schema-version envelopes (**+18–21% faster**, **-27% to -38% allocation**).
- **Multi-provider SQL & write-behind batching:** Cached physical JDBC connection schema context in `JdbcWriteFence`, constant-SQL PostgreSQL `UNNEST` claims/upserts/deletes, 1-RTT SQL Server `OPENJSON` claims & combined `LOCK_TIMEOUT` swap, Oracle `JSON_TABLE` seeding & O(log N) `ORA-00001` bisect recovery, single-query batched `JdbcTenantPurgeGuard.authorizeWrites` (`16 → 1 SQL RTT`), pipelined `XACK + XDEL` in `RedisWriteBehindWorker`, and `EVALSHA` in `RedisDurabilityTracker` / `RedisVersionedHydrator` / `RedisStandaloneIndexSnapshot`.
- **Redis index diffs, residual preload & Spring/JSON/Spool tuning:** Preloaded residual filter entities (-50% `MGET`+decode), diff-only index metadata updates with non-score `ZREM` skipped (-33% commands), lock-free `CacheDbCache` L1 + cached scalars, lower-allocation `MicrometerCacheObservationRecorder` (-17% allocation), single/final-page `count()` skip in `AbstractCacheDbSpringDataRepository` (-50% calls), raw binary DEFLATE in `SnapshotSpool` (-25% disk, 2× faster, -83% allocation), single-pass `JsonTokenWriter` + `UnsynchronizedStringReader`, and lock-free CAS `JdbcPooledSequenceIdGenerator`.

### Fixed
- **`ProjectionSchema` null-field `BINARY_V2` decoding:** Marked all schema ordinals present in `fromWireBytes` and `fromBinaryRedisValue` so nullable projection columns decode cleanly as `null` instead of throwing `IllegalArgumentException`.
- **`RedisWriteBehindWorker` dead-code compaction guard & `MssqlWriteBehindFlusher` probe sizing:** Fixed the unreachable protection guard before batch compaction and corrected `maxProbeRows` to use SQL Server's 2-parameter-per-row probe limit.

### Upgrade Notes
- Drop-in upgrade from `0.19.0` through `0.19.3`.
- `RedisFunctionsConfig` advances `libraryVersion` to `"0.19.4"` on `cachedb_v019` so startup performs automatic lease-coordinated `FUNCTION LOAD REPLACE` without `FUNCTION FLUSH`.

---

## [0.19.3] - 2026-11-28

Maintenance release on the Java 21 `0.19.x` line ([EN Notes](docs/releases/v0.19.3.md) · [TR Notlar](tr/docs/releases/v0.19.3.md)).

### Fixed
- **Custom Jedis subclass `eval` interception (`RedisScriptCache`):** Scoped automatic `EVALSHA` execution to exact `JedisPooled` and `JedisCluster` instances so custom client subclasses overriding `eval(...)` are never bypassed after server script caching.
- **`@CacheEncrypted` resident envelope visibility (`CacheEntityProcessor`):** Retained single-pass pooled `AES/GCM` encryption in `encodeWrite` while preserving literal `~E1:<keyId>:` envelope prefixes on Redis payloads for online key-rotation scanners and security checks.

### Upgrade Notes
- Drop-in upgrade from `0.19.0` through `0.19.2`. `RedisFunctionsConfig` retains `libraryVersion = "0.19.2"` on `cachedb_v019`.

---

## [0.19.2] - 2026-11-28

Performance and memory efficiency release on the Java 21 `0.19.x` line ([EN Notes](docs/releases/v0.19.2.md) · [TR Notlar](tr/docs/releases/v0.19.2.md)).

### Added
- **Compact `BINARY_V2` wire protocol (`BinaryPayloadCodec`):** Compile-time generated binary codecs (`~B2:` CompactStrings-safe envelopes and raw `byte[]`) for entities and `@CacheProjectionRecord` models with transparent fallback decoding for existing `V1` payloads.
- **Direct generated column access (`entityColumnValue`):** Zero-allocation O(1) column lookup across sorting, filtering, and keyset cursor extraction without per-row `Map` materialization.
- **Redis `EVALSHA` digest cache (`RedisScriptCache`):** Reflection-free SHA-1 Lua script caching across `JedisPooled` and `JedisCluster` with automatic `NOSCRIPT` and ACL fallback to `EVAL`.

### Changed
- **Lock-free L1 near cache & telemetry:** Replaced monitor-synchronized L1 hit lookups in `RedisNearCacheCoordinator.Store` with lock-free `ConcurrentHashMap` reads, entry-local saturating counters, and lazy CLOCK/W-TinyLFU eviction; upgraded `StoragePerformanceCollector` to `LongAdder` and `VarHandle` ring buffers.
- **Pooled compression, single-pass field encryption & lightweight JSON encoding:** Added virtual-thread-safe `Deflater`/`Inflater` pools with binary DEFLATE framing (`PayloadCompressionCodec`), pooled `AES/GCM` + `HmacSHA256` engines with single-pass `@CacheEncrypted` write encoding (`JcaFieldEncryption`), and lightweight `BoundedStringBuilderWriter` single-DTO `@CacheJsonRecord` encoding.
- **Batched Redis & JDBC round-trips:** Pipelined `PTTL + HGET` L1 backfills in `findByIds`, lazy single-digest Spring Data `Window<T>` cursors, linear ASCII key validation in `ClusterHashTagKeyStrategy`, batched `WHERE id IN (...)` version checks in `VersionGuardedWriteSupport`, and single-CTE PostgreSQL `JdbcWriteFence` claims with `UNNEST` batch upserts.

### Upgrade Notes
- Drop-in upgrade from `0.19.0` and `0.19.1`; existing `V1` Redis payloads decode transparently alongside new `BINARY_V2` writes.
- `RedisFunctionsConfig` advances `libraryVersion` to `"0.19.2"` on `cachedb_v019` so startup performs lease-coordinated `FUNCTION LOAD REPLACE` automatically without `FUNCTION FLUSH`.

---

## [0.19.1] - 2026-11-28

Maintenance release on the Java 21 `0.19.x` line ([EN Notes](docs/releases/v0.19.1.md) · [TR Notlar](tr/docs/releases/v0.19.1.md)).

### Added
- Synchronized `StockDashboard` (`CountFacetReadModel`) sample endpoints (`/api/examples/v019/stock-dashboard`) and Postman requests across the PostgreSQL, SQL Server, and Oracle sample applications.

### Fixed
- **Oracle binary keyset pagination under linguistic locales:** Wrapped Oracle string keyset `ORDER BY` expressions in `NLSSORT(..., 'NLS_SORT=BINARY')` so pagination tokens match `NLS_COMP=BINARY` predicates and B-tree index order under every client JVM locale (such as `tr_TR`).
- **Multi-vendor JDK 21 JFR compatibility:** Removed hard compile-time `jdk.jfr` coupling in virtual-thread pinning instrumentation so builds and diagnostics run cleanly across HotSpot, Temurin, GraalVM, and Eclipse OpenJ9 / IBM Semeru JDK 21 distributions.
- Completed SQL protection migration ordering (`V019` through `V019_7`), `@CacheEncrypted` AAD delimiter documentation, and bilateral English/Turkish documentation navigation links.

### Upgrade Notes
- Drop-in upgrade from `0.19.0`. Redis Function library identity remains `cachedb_v019` (`0.19.0`), allowing rolling restarts without flushing Redis Functions.

---

## [0.19.0] - 2026-11-14

Major platform and feature release moving CacheDB to Java 21 LTS ([EN Notes](docs/releases/v0.19.0.md) · [TR Notlar](tr/docs/releases/v0.19.0.md) · [Upgrade Guide](docs/upgrading-to-0.19.md)).

### Breaking Changes
- **Java 21+ baseline:** Minimum runtime, bytecode, and annotation-processor target is now **Java 21 LTS** (with Maven `3.9+` for builds). Java 17 applications remain supported on the `0.18.x` line (`0.18.1`).

### Added
- **Virtual-thread execution:** Lifecycle-managed virtual-thread executors and monitor-free I/O paths designed for JDK 21 carrier threads.
- **Async & Reactor repositories:** Bounded `CompletableFuture` repository operations and optional cold `Mono`/`Flux` adapters (`cachedb-reactor`) with automatic caller context propagation.
- **Spring Data & Spring Cache integrations:** Compile-time Spring Data CRUD and derived query repositories (`cachedb-spring-data`) without runtime reflection, plus an opt-in synchronous Spring `@Cacheable` / `@CachePut` / `@CacheEvict` adapter.
- **Server-assisted L1 invalidation:** RESP2 `CLIENT TRACKING` invalidation support alongside pub/sub compatibility mode for near-cache deployments.
- **Opt-in Redis point-read coalescing:** Concurrent cache-miss merging for high-concurrency hot keys (`cachedb.redis.read-coalescing.enabled=true`, disabled by default).
- **Composite range & ordered seek indexes:** Multi-column equality prefixes combined with `sortBy`, range bounds, and keyset seek pagination.
- **COUNT / FACET read models & tenant Lua aggregations:** Dedicated `CountFacetReadModel` with leased background refresh and `FRESH`/`STALE`/`MISSING` inspection, plus atomic tenant-verified scalar and facet evaluation.
- **Field-level encryption, retention & tenant purge:** Authenticated `@CacheEncrypted` field codecs (with optional blind equality indexes), resident-set retention policies, and entity-scoped tenant generation/purge workflows.
- **Low-cardinality observability:** Dependency-free observation hooks in core with optional Micrometer Observation and OpenTelemetry tracing adapters.

### Upgrade Notes
- Align `cachedb-bom`, `cachedb-processor`, your SQL provider starter, and optional modules at `0.19.0`, and recompile generated bindings on JDK 21.
- New runtime options use `CacheRuntimeOptions.builder()`; Redis Functions deploy side-by-side under `cachedb_v019` without requiring `FUNCTION FLUSH`.

---

## [0.18.1] - 2026-10-27

Maintenance and hardening release for the Java 17 `0.18.x` line ([EN Notes](docs/releases/v0.18.1.md) · [TR Notlar](tr/docs/releases/v0.18.1.md)).

### Added
- Composite-index schema signatures reporting `VERIFIED`, `PENDING_REBUILD`, or `NONE`, automatically falling back to single-column indexes until `rebuildIndexes` completes.
- Planning telemetry counters (`reorderedBatches`, `reorderedOperations`, `reorderSkippedMixedOptIn`) for opt-in independent JDBC write regrouping.
- Bounded `Runnable`, `Callable`, and `Supplier` context wrappers for propagating tenant and causal read tokens across background tasks.

### Fixed
- Grouped causal bulk reads by Redis Cluster hash slot and verified minimum entity versions before decoding split payloads.
- Consolidated soft-TTL near-cache refresh into a lazy, bounded per-runtime coordinator with deterministic shutdown.

---

## [0.18.0] - 2026-10-27

Near-cache enhancements, causal read tokens, facets, and composite exact indexes ([EN Notes](docs/releases/v0.18.0.md) · [TR Notlar](tr/docs/releases/v0.18.0.md)).

### Added
- **Bulk & soft-TTL L1 near cache:** Deduplicated bulk L1 miss fetching that preserves caller ordering, optional stale-while-revalidate soft TTL, and scan-resistant frequency admission.
- **Causal read tokens:** Per-entity minimum Redis version tokens ensuring read-your-writes consistency without falling back to stale SQL rows.
- **Declarative facets & scalar aggregations:** Indexed `COUNT`, `SUM`, `MIN`, `MAX`, `AVG` (with exact `BigDecimal` precision) and grouped `@CacheFacet` queries over active Redis sets.
- **Composite exact indexes:** Compile-time generated multi-column equality indexes for selective hot-path filtering.
- **Tenant-scoped batch, partition & projection reads:** Ownership preflight checks on atomic batches and tenant filtering prior to pagination.
- **Opt-in independent JDBC write compaction:** `independentWriteReordering = true` on `@CacheEntity` to batch non-adjacent SQL statements for order-independent tables.

---

## [0.17.0] - 2026-10-26

Declarative deltas, tenant scopes, local watchers, and payload schema evolution ([EN Notes](docs/releases/v0.17.0.md) · [TR Notlar](tr/docs/releases/v0.17.0.md)).

### Added
- **Declarative numeric deltas & aggregates:** `@CacheDelta` for optimistic atomic numeric adjustments without floating-point drift, and `@CacheAggregate` / derived `countBy...` methods.
- **Declarative tenant isolation:** `@CacheTenantId` and `CacheTenantContext` enforcing tenant ownership across reads, queries, and atomic writes.
- **Local predicate watchers:** `registerWatcher` and `@CacheWatcher` callbacks for observing local repository state transitions.
- **Schema upcasting & payload compression:** `@CacheSchemaVersion` with `CachePayloadUpcaster` for zero-downtime payload evolution, plus optional DEFLATE threshold compression for entities and snapshot spools.
- **Grouped JDBC PATCH batching & access-ordered L1:** Batched consecutive `PATCH` statements across PostgreSQL, SQL Server, and Oracle, and access-ordered L1 eviction with zero-copy sharing for immutable records.

---

## [0.16.0] - 2026-10-26

Partial updates, units of work, bounded L1 near cache, and typed column metamodels ([EN Notes](docs/releases/v0.16.0.md) · [TR Notlar](tr/docs/releases/v0.16.0.md)).

### Added
- **Compile-time `@CachePatch`:** Delta-only Redis updates and fenced SQL `UPDATE` statements across PostgreSQL, SQL Server, and Oracle.
- **Atomic units of work:** Programmatic transactions and Spring `@CacheTransactional` support with post-commit durability receipts.
- **Opt-in bounded L1 near cache:** Segmented in-memory L1 cache with TTL, entry/byte limits, cross-node pub/sub invalidation, and disconnect safety.
- **Typed `Columns` metamodel & single-flight source loads:** Generated `Binding.Columns` references, bounded local single-flight deduplication for cold reads, debounced access tracking, and snapshot dirty-root notifications.
- **Observability:** Trace context propagation across write-behind streams and distributed jobs, plus Micrometer Redis/SQL timers.

---

## [0.15.1] - 2026-10-24

Database-aware column limits and wide-entity code generation ([EN Notes](docs/releases/v0.15.1.md) · [TR Notlar](tr/docs/releases/v0.15.1.md)).

### Added
- Provider-aware JDBC column-count validation (defaulting to `1000` for Oracle, `1024` for SQL Server, and `1600` for PostgreSQL) across schema bootstrap, DDL export, migration planning, and write-behind.
- Chunked code generation supporting wide mutable entities up to `4,096` persisted fields without exceeding JVM method-size limits, plus compile-time diagnostics for oversized Java record constructors.

---

## [0.15.0] - 2026-10-24

Direct payload codecs, `@CacheSeek` pagination, method-level job handlers, and content-reusing snapshots ([EN Notes](docs/releases/v0.15.0.md) · [TR Notlar](tr/docs/releases/v0.15.0.md)).

### Added
- Direct length-prefixed entity/projection codecs and shared immutable generated metadata maps.
- `@CacheSeek` for compile-time validated multi-column keyset pagination and `@CacheJobHandler` for reflection-free distributed job methods.
- Streaming SHA-256 snapshot spooling that skips re-uploading unchanged root payloads, plus inclusive snapshot score ranges and bounded dirty-root claims.
- Automatic publisher-only configuration for `CLIENT_ONLY` nodes and coalesced conditional PostgreSQL write fences for `LATEST_STATE` entities.

### Fixed
- Kept non-web `WORKER_ONLY` Spring Boot processes alive automatically when running without an embedded HTTP server.

---

## [0.14.0] - 2026-10-21

Typed snapshot repositories, Jackson-free JSON codecs, runtime roles, and durable SQL write fences ([EN Notes](docs/releases/v0.14.0.md) · [TR Notlar](tr/docs/releases/v0.14.0.md)).

### Added
- **Typed `SnapshotRepository` & `cachedb-json`:** State-aware typed snapshot reads, partition-local cursor revisions, and opt-in `@CacheJsonRecord` compile-time streaming JSON codecs with zero Jackson reflection.
- **Client / worker runtime roles:** `FULL`, `CLIENT_ONLY`, and `WORKER_ONLY` deployment modes to separate stateless API pods from SQL write-behind and snapshot workers.
- **Durable SQL write fences (`cachedb_write_fence`):** Persistent entity and tombstone version tracking across PostgreSQL, SQL Server, and Oracle to prevent stale out-of-order upserts from resurrecting deleted rows.
- **Namespace-sharded Redis Cluster streams & in-memory test kit:** Slot-local write-behind streams, automatic single-retry Redis Function recovery, and infrastructure-free `InMemoryCacheRepository` fixtures.

---

## [0.13.0] - 2026-10-14

Parameterized snapshot predicates, indexed snapshot pagination, atomic write batches, and Redis Cluster adapters ([EN Notes](docs/releases/v0.13.0.md) · [TR Notlar](tr/docs/releases/v0.13.0.md)).

### Added
- Extended `@CacheSourceRecord` scalar support (`OffsetDateTime`, `LocalTime`, `BigInteger`, `Float`, `Short`, `Byte`, enums) and bidirectional `Long`/`UUID` snapshot relations.
- Parameterized comparison, range, null, and `IN` snapshot predicates, plus indexed `CursorPage` pagination and selected-root snapshot refresh.
- `CacheWriteBatch` for single-envelope Redis acceptance and single-transaction SQL flushing, partitioned outbox consumers, pooled SQL sequence allocators, and Redis Cluster client adapters.

### Changed
- Nullable SQL `BOOLEAN` columns mapped to primitive `boolean` now fail fast instead of coercing `NULL` to `false` (use boxed `Boolean`).
- `hotEntityLimit = 0` now explicitly disables hot admission; use `-1` for unbounded count (`1,000` remains the default).

---

## [0.12.0] - 2026-09-11

Compile-time snapshot source decoders and declarative relation builders ([EN Notes](docs/releases/v0.12.0.md) · [TR Notlar](tr/docs/releases/v0.12.0.md)).

### Added
- Generated entity `SOURCE` constants and `@CacheSourceRecord` constructor decoders for boilerplate-free snapshot SQL reading.
- Parameterized `SnapshotPredicate` (`EQ`, `AND`, `OR`, nested `IN`) and directional `SnapshotRelation` helpers for one-pass sorted child lists and membership sets.

---

## [0.11.0] - 2026-09-10

First-class Oracle Database provider and declarative `SnapshotPlan` engine ([EN Notes](docs/releases/v0.11.0.md) · [TR Notlar](tr/docs/releases/v0.11.0.md)).

### Added
- **Oracle Database support:** `cachedb-storage-oracle` and `cachedb-spring-boot-starter-oracle` (`ojdbc17`), featuring version-guarded batched `MERGE`, guarded deletes, `900`-element `IN` chunking, outbox checkpointing, migration discovery, and a runnable Oracle sample project.
- **Declarative `SnapshotPlan`:** Framework-managed snapshot spooling, renewable Redis leases, bounded batch publication, and atomic generation switching across PostgreSQL, SQL Server, and Oracle.
- Provider-specific `JdbcSchemaDialect` DDL generation and fail-fast startup schema validation.

---

## [0.10.1] - 2026-08-13

Anonymous Maven repository alignment across standalone and embedded samples ([EN Notes](docs/releases/v0.10.1.md) · [TR Notlar](tr/docs/releases/v0.10.1.md)).

### Fixed
- Aligned embedded and standalone sample POMs on the token-free public Maven repository (`https://esasmer-dou.github.io/cache-database/maven2`) without requiring GitHub Packages credentials.
- Updated version references across OpenRewrite migration recipes, starter docs, and runnable samples to `0.10.1`.

---

## [0.10.0] - 2026-08-13

Anonymous public Maven repository, batched SQL Server upserts, and compile-ready migration scaffolds ([EN Notes](docs/releases/v0.10.0.md) · [TR Notlar](tr/docs/releases/v0.10.0.md)).

### Added
- Token-free public Maven2 repository hosting BOM, binary, source, and Javadoc JARs with SHA-256 checksums.
- Compile-ready Migration Planner scaffolds emitting `@CacheProjectionRecord`, `@CacheProjectionDefinition`, and `PartitionedRelationBatchLoader`, plus `UUID` and `java.time` codecs.
- `cachedb-maven-plugin:certify` goal for verifying route coverage, parity, and memory budgets prior to production cutover.

### Changed
- Optimized SQL Server write-behind upserts to execute as a batched `UPDATE`, a single locked multi-row version check, and a batched `INSERT`.

---

## [0.9.0] - 2026-08-13

Compile-time parameter inference, direct `CursorPage<T>` repository methods, and typed route references ([EN Notes](docs/releases/v0.9.0.md) · [TR Notlar](tr/docs/releases/v0.9.0.md)).

### Added
- Generated `*CacheDbRoutes` companions exposing typed `RepositoryRouteRef` constants for warm plans, coverage checks, and integration tests.
- Direct `CursorPage<T>` return types on strict `HOT` and bounded `SOURCE` repository methods, plus `CursorPage.map(...)` and timeout-bounded `saveDurably` / `deleteDurably` / `updateHotDurably` helpers.
- Low-cardinality Actuator and Micrometer route-capacity gauges.

### Changed
- Annotation processor automatically infers unambiguous predicate, `WindowRequest`, limit, ID, and warm-target method parameters at compile time.

---

## [0.8.0] - 2026-08-12

Route-bound keyset cursors, `@CacheRepositoryDefaults`, and durable batch writer ([EN Notes](docs/releases/v0.8.0.md) · [TR Notlar](tr/docs/releases/v0.8.0.md)).

### Added
- Route-, scope-, and sort-bound keyset continuation cursors with `CursorPage<T>` transport records.
- `@CacheRepositoryDefaults` and readable `CacheMemoryBudget` constants for centralizing repository limits at compile time.
- Typed distributed job definitions with structured progress reporting and `CacheDurableBatchWriter` for backpressure-aware bulk imports.

---

## [0.7.1] - 2026-08-10

Maven plugin repository resolution fix for clean consumer environments ([EN Notes](docs/releases/v0.7.1.md) · [TR Notlar](tr/docs/releases/v0.7.1.md)).

### Fixed
- Added `<pluginRepositories>` configuration to sample POMs and onboarding guides so `cachedb-maven-plugin:doctor` resolves cleanly without a local source build.

---

## [0.7.0] - 2026-08-10

Declarative `@CacheRepository` interfaces, provider starters, BOM, and Maven doctor plugin ([EN Notes](docs/releases/v0.7.0.md) · [TR Notlar](tr/docs/releases/v0.7.0.md)).

### Added
- Compile-time generated `@CacheRepository` implementations covering `HOT` windows, bounded `SOURCE` queries, projections, keyset pagination, optimistic `updateHot`, and Redis ID allocation.
- Dedicated `cachedb-spring-boot-starter-postgres` and `cachedb-spring-boot-starter-mssql` starters, `cachedb-bom`, `cachedb-test`, `cachedb-maven-plugin:doctor`, and OpenRewrite migration recipes.

---

## [0.6.0] - 2026-08-01

Declarative `@CacheDomain`, generated relations & projections, write receipts, and distributed stream jobs ([EN Notes](docs/releases/v0.6.0.md) · [TR Notlar](tr/docs/releases/v0.6.0.md)).

### Added
- `@CacheDomain(spring = true)`, `@CacheRelation`, `@CachePartitionedIndex`, `@CacheProjectionRecord`, and `@CacheRoute` annotations for zero-reflection compile-time wiring.
- `WriteReceipt` and `WriteDependency` tracking to distinguish immediate Redis acceptance from asynchronous SQL durability.
- Failover-safe Redis Stream distributed jobs (`CacheDistributedJobHandler`) and Spring Boot Actuator health indicators for Redis, SQL, write-behind backlog, and dead-letter state.

---

## [0.5.0] - 2026-07-17

Scheduled multi-pod cache warming and incremental hot-set reconciliation ([EN Notes](docs/releases/v0.5.0.md) · [TR Notlar](tr/docs/releases/v0.5.0.md)).

### Added
- `@CacheScheduledWarm` supporting cron, fixed-delay, and fixed-rate warm schedules coordinated across pods via renewable Redis leases.
- Cursor-based active-set reconciliation that evicts expired or out-of-policy Redis entries without generating SQL deletes or write-behind mutations.

---

## [0.4.1] - 2026-07-15

Spring Boot auto-configuration backward-compatibility overload ([EN Notes](docs/releases/v0.4.1.md) · [TR Notlar](tr/docs/releases/v0.4.1.md)).

### Fixed
- Restored the pre-`0.4.0` `cacheDatabase(...)` auto-configuration factory method overload for seamless minor-version upgrades.

---

## [0.4.0] - 2026-07-15

Generated package-level `Scope`, YAML policy catalogs, and typed `ProjectionSchema` ([EN Notes](docs/releases/v0.4.0.md) · [TR Notlar](tr/docs/releases/v0.4.0.md)).

### Added
- Package-level `GeneratedCacheModule.Scope` with lazy, thread-safe entity scope initialization.
- YAML-configurable `CachePolicyCatalog`, unified `ProjectionSchema` codecs, and dry-run / projection-only / full warm modes.

### Fixed
- Replaced full startup Redis keyspace scans in admin telemetry with bounded incremental `SCAN` sampling.

---

## [0.3.2] - 2026-07-14

`BigDecimal` codec support and bounded relation/warm REST sample patterns ([EN Notes](docs/releases/v0.3.2.md) · [TR Notlar](tr/docs/releases/v0.3.2.md)).

### Added
- Exact `BigDecimal` serialization in generated entity codecs and JDBC write-behind binders.
- Batched `IN (...)` relation loading, asynchronous warm queues with HTTP `429` backpressure, and `202 Accepted` command patterns in the PostgreSQL and SQL Server samples.

---

## [0.3.1] - 2026-07-14

Idempotent stale-version handling in SQL write-behind flushers ([EN Notes](docs/releases/v0.3.1.md) · [TR Notlar](tr/docs/releases/v0.3.1.md)).

### Fixed
- Treated already persisted equal-or-newer SQL row versions as idempotent no-ops during `UPSERT` and `DELETE` flushing, eliminating spurious retries under concurrent SQL Server writes.

---

## [0.3.0] - 2026-07-14

Version-fenced hydration, bounded candidate materialization, and lease-guarded Redis Functions ([EN Notes](docs/releases/v0.3.0.md) · [TR Notlar](tr/docs/releases/v0.3.0.md)).

### Added
- Version-aware JDBC source loaders and atomic compare-and-set Redis hydration preventing stale warm or CDC events from overwriting newer cache state.
- Statement timeouts, candidate-set materialization caps (`maxMaterializedCandidateIds`), per-tenant admission serialization, and versioned, lease-protected Redis Function deployment.

---

## [0.2.0] - 2026-07-02

JDBC-backed warm plans, controlled read-through tuning, and Java 21 annotation processing ([EN Notes](docs/releases/v0.2.0.md) · [TR Notlar](tr/docs/releases/v0.2.0.md)).

### Added
- `registerJdbcBacked(...)`, `CacheWarmPlan`, and `ReadThroughConfig` for warming active routes from existing SQL tables.
- Java 21 source-level compatibility in the compile-time annotation processor.

### Fixed
- Preserved nullable SQL columns (such as soft-delete timestamps) in JDBC write-behind binders and prevented duplicate `ORDER BY` tie-breaker columns on SQL Server.

---

## [0.1.0] - 2026-06-14

First stable `0.1.0` framework release ([EN Notes](docs/releases/v0.1.0.md) · [TR Notlar](tr/docs/releases/v0.1.0.md)).

### Added
- Promoted core Redis-first entity repositories, compile-time code generation, Migration Planner workflows, multi-pod Redis lease coordination, and the PostgreSQL durable storage provider from public beta to `0.1.0`.

---

## [0.1.0-beta.4] - 2026-06-14

Storage-provider SPI and SQL Server (`MSSQL`) provider module ([EN Notes](docs/releases/v0.1.0-beta.4.md) · [TR Notlar](tr/docs/releases/v0.1.0-beta.4.md)).

### Added
- Shared `cachedb-storage-jdbc` SPI alongside dedicated `cachedb-storage-postgres` and `cachedb-storage-mssql` modules (`MssqlWriteBehindFlusher`, dialect, failure classifier, and outbox adapter).

---

## [0.1.0-beta.3] - 2026-06-04

Route contracts, payload-level tenant memory budgets, and PostgreSQL outbox polling ([EN Notes](docs/releases/v0.1.0-beta.3.md) · [TR Notlar](tr/docs/releases/v0.1.0-beta.3.md)).

### Added
- Strict route projection contracts, measured payload-byte tenant memory quotas, composite hot-data admission policies, warm checkpoint/resume, and `PostgresOutboxExternalChangeFeedAdapter`.

---

## [0.1.0-beta.2] - 2026-05-19

Interactive Migration Planner discovery, staging warm, and parity comparison ([EN Notes](docs/releases/v0.1.0-beta.2.md) · [TR Notlar](tr/docs/releases/v0.1.0-beta.2.md)).

### Added
- SQL schema discovery, entity/projection code-scaffold generation, dry-run and staging warm execution, side-by-side SQL-vs-CacheDB parity checks, and downloadable cutover readiness reports in Admin UI.

---

## [0.1.0-beta.1] - 2026-04-11

Initial public beta release ([EN Notes](docs/releases/v0.1.0-beta.1.md) · [TR Notlar](tr/docs/releases/v0.1.0-beta.1.md)).

### Added
- Core Redis-first read/write engine with asynchronous SQL write-behind, compile-time entity binding generation, ranked and summary projections, Spring Boot starter auto-configuration, and multi-instance Redis consumer coordination.
