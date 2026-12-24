# Changelog

All notable changes to **CacheDB** (`cache-database`) are documented here. Full per-release details live in [Release History](docs/release-history.md) ([Türkçe](tr/docs/surum-gecmisi.md)).

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/).

---

## [1.0.0] - 2026-12-24

Opens the SemVer `1.x` stability line and Feature & Performance Freeze, hardens the Redis Lua trailer protocol and modular core, adds contract-tested Grafana/Prometheus observability & sizing templates, and completes Maven Central Portal POM readiness. Drop-in compatible with `0.19.x`. ([EN](docs/releases/v1.0.0.md) · [TR](tr/docs/releases/v1.0.0.md))

- **Feature & Performance Freeze:** Freezes public APIs, generated contracts, binary codecs (`BINARY_V2`, `~SC3:`), and `cachedb_v019` Redis Functions (`libraryVersion=1.0.0`) for backward-compatible `1.x` evolution.
- **Hardened Lua Trailer & Modular Core:** Centralized `RedisUpsertTrailer` with 64-case String + Binary matrix tests; extracted `RedisVerifiedOwnersCache`, `RedisSingleFlightBoxes`, `RedisScoreRangePlanner` (fixing mixed range boundary inclusivity), and `RedisQueryScriptCatalog`; stabilized `Faz9RedisComparativeBenchmarkTest` JIT TLAB allocation check.
- **Observability & Capacity Pack:** Added importable Grafana dashboard, Prometheus alert rules, 1M–50M RAM sizing tables, zero-downtime schema-evolution checklists, and `ObservabilityArtifactsContractTest`.
- **Maven Central Readiness:** Added missing `<description>` metadata across all 23 publishable POMs, excluded internal test modules from Central uploads, added automated Maven Central readiness checks, and added EN/TR publishing guides.

---

## [0.19.14] - 2026-12-24

Replaces the Lua `and nil or` ternary trap in `cachedb-upsert-body.lua` with an explicit guard so live Redis hot-set writes always skip generation-marker parsing cleanly, and stabilizes CI benchmark jitter. Compatible with `0.19.x`. ([EN](docs/releases/v0.19.14.md) · [TR](tr/docs/releases/v0.19.14.md))

- **Redis Lua Hot-Set Fix:** Replaced the falsy `and nil or` expression in `cachedb-upsert-body.lua` with an explicit `if` guard so fused hot-set writes succeed reliably on live Redis across standard and multi-tenant entities.
- **CI Stability:** Relaxed shared-runner wall-clock jitter margin in `Faz6ComparativeBenchmarkTest` for 2-vCPU CI VMs.

---

## [0.19.13] - 2026-12-24

Fixes Redis Lua hot-set trailer parsing so fused hot-set writes never trigger false `CacheDB generation protocol invalid` errors on live Redis. Compatible with `0.19.x`. ([EN](docs/releases/v0.19.13.md) · [TR](tr/docs/releases/v0.19.13.md))

- **Redis Lua Hot-Set Fix:** Excluded `cachedb:hotset:v1` trailer positions (`trailerIndex + 7` for standard writes and `trailerIndex + 9` for tenant writes) from the generation-marker check in `cachedb-upsert-body.lua`, restoring live Redis compatibility for all in-Lua hot-set fused writes.

---

## [0.19.12] - 2026-12-24

Lower Redis/SQL round-trips, 1024-stripe near-cache, zero-RTT query short-circuits, striped crypto & transport pools, and 1-RTT SQL fences/flushes. Compatible with `0.19.x`. ([EN](docs/releases/v0.19.12.md) · [TR](tr/docs/releases/v0.19.12.md))

- **Redis, Queries & Near-Cache:** Hot-set Lua alignment & zero-leak `VerifiedOwners` (**0 B drift**), 0-RTT unsorted/impossible-range queries (**1–2 → 0 RTT**), 1-RTT composite payload Lua, 1024-stripe L1 (**-100%** false rejections, **0 B** lock-free `invalidateUtf8`), tenant quota **5 → 3 RTT**, sync projections **2+2P → 2 RTT**, and zero-future sync coalescing (**1.39M ops/s** 8T budget).
- **SQL Providers & Write-Fence:** 1-RTT warm-fence `PATCH`/mixed SQL across PG/MSSQL/Oracle, PK-ordered MSSQL staging, Oracle `BULK COLLECT+FORALL` (**256 → 3** switches), MSSQL dedicated warm pool **0 session RTTs** & interleaved `OPENJSON` (**64 → 2 RTT**), Postgres 1-RTT `UNNEST` up to 2,048 rows (**3 → 1 RTT**, rollback-safe temp tables), explicit `CHAR(64)` purge casts, tuple/envelope keyset seek, **0** warm `getMetaData()` calls, and **1-RTT** idle outbox peek (**-75%** SQL).
- **Core, Crypto & Spring:** Primitive `int[]` sort (**2.63× faster**, **-59% heap**), zero-Map `WindowCursor` (**-19.5% heap**), 16-stripe `JcaFieldEncryption` & zero-String tenant sessions (**1.30–3.53×**, **647K ops/s** 8T blind index), lock-free Spring Data fingerprint (**311K ops/s**), disconnected Spring Cache hint retention, precomputed AOP plans, and **0 live Redis calls** in Actuator/admin endpoints.

---

## [0.19.11] - 2026-12-23

Zero-RTT hot-set & query warm-ups, 2-RTT projection bursts, 64-bucket timing wheels, faster JSON/compression/JDBC, and leak fixes. Compatible with `0.19.x`. ([EN](docs/releases/v0.19.11.md) · [TR](tr/docs/releases/v0.19.11.md))

- **Redis, Queries & Projections:** Zero-RTT warm-ups (**4–6 → 0 RTT**), in-Lua hot-set writes (**2 → 1 RTT**), batched projection refresh (**192 → 2 RTT**, binary keys **6.45× faster**, **-65% heap**), zero-alloc Cluster slot checks (**3.93× faster**, **-100% heap**), and zero-leak retention hashing.
- **Core, Async & Spring:** Padded 16-stripe metrics (**1.57× faster**), 64-bucket coalescer timing wheels, compiled filters (**3.64× faster**), zero-alloc Micrometer tags (**2.90×**, **-100% heap**), and dead-scope Spring Cache purge (**-100% leak**).
- **JSON, Compression & Crypto:** Direct JSON decode **2.79× faster** (**-93.4% heap**) & encode **7.53× faster** (**-87.4% heap**), single-pass framed compression (**-95.9% heap**), and `BatchSession` blind indexes (**1.44× faster**, **-75%** lookups).
- **SQL & Reliability:** Weak JDBC metadata cache (**-90%** `getMetaData` calls), 1-RTT Postgres `UNNEST` & Oracle shared tenant guard, cached outbox SQL, 1s cached `admin.metrics()`, and contention-safe dirty snapshot ticks.

---

## [0.19.10] - 2026-12-21

Lower Redis round-trips, 1-RTT SQL writes/patches, compact `~SC3:` streams, and lock-free runtime paths. Compatible with `0.19.x`. ([EN](docs/releases/v0.19.10.md) · [TR](tr/docs/releases/v0.19.10.md))

- **Redis & Cluster:** Default writes **3 → 2 RTT**, page writes **4 → 2 RTT**, single-slot scan **5.3× faster** (**-100% heap**), vectorized hydration (**-99.7%** Lua calls).
- **SQL (Oracle, Postgres, MSSQL):** Oracle temporal `JSON_TABLE` default (**-99.9%** binds), 1-RTT bulk `PATCH` on all three providers, lock-free driver/schema guards (**3×–6.8×**).
- **Streams & Snapshots:** Compact `~SC3:` streams (**-73.2%** wire vs legacy, **1.51× faster**), zero-alloc UTF-8 tracking (**-100% heap**), batched `SnapshotDelta` (**-99.8%** Lua calls).
- **Async, Spring & Codegen:** Reactor L1 **3.47× faster**, Spring Cache raw-key L1 **13.4× faster** (**-100% heap**), Spring Data FP **-61.6% heap**, AES-GCM `BatchSession` (**-75%** lookups), direct `QuerySpec` (**-60.7% heap**).

---

## [0.19.9] - 2026-12-17

Lower Redis RTTs, CLOCK off-heap eviction, 1-RTT Oracle/MSSQL bulk writes, and lighter Reactor/Spring/JSON paths. Compatible with `0.19.x`. ([EN](docs/releases/v0.19.9.md) · [TR](tr/docs/releases/v0.19.9.md))

- **Off-Heap & Quotas:** CLOCK second-chance L1 eviction, zero-alloc UTF-8 tracking (**2.0×–2.6×**, **-100% heap**), O(1) tenant quotas, 1-RTT page writes.
- **Queries & Sorting:** 1-RTT `AND`/`OR` index queries (**3 → 1 RTT**), **44.7× faster** top-K scoring (**-99.5% heap**), selective planner cache invalidation.
- **Lua, Streams & SQL:** Zero-copy Lua batches (**-99.6%** checks), 1-RTT flush completion, **3.1× faster** binary stream encoding, 1-RTT Oracle PL/SQL & typed MSSQL `OPENJSON`.
- **Reactor, Spring & Codecs:** Single-operator Reactor (**1.5×–2.3×**, **-38–45% heap**), lighter Spring Cache (**1.6×**, **-33% heap**), faster JSON/crypto/snapshots.

---

## [0.19.8] - 2026-12-16

Faster Redis reads/batch writes, default compact streams, faster SQL flushes, and lock-free Spring/Micrometer paths. Compatible with `0.19.x`. ([EN](docs/releases/v0.19.8.md) · [TR](tr/docs/releases/v0.19.8.md))

- **Reads & Streams:** Direct off-heap L1 decoding (**2.1×**, **-37% heap**), faster decimal codecs (**3.2×**), default compact streams (**-59%** RAM), 2-RTT batch upserts.
- **SQL Write-Behind:** **8.8× faster** cold partial updates, 1-RTT Oracle/MSSQL bulk writes, adaptive flushes up to 512 rows.
- **Spring, JSON & Crypto:** Spring Cache **-71% heap**, lock-free Micrometer metrics, **2.3× faster** cursors, **1.7× faster** JSON (**-68% heap**), lighter encryption/snapshots.

---

## [0.19.7] - 2026-12-14

Faster binary projections, encryption, and compression, diff-based string indexes, and concurrent multi-tenant batching. Compatible with `0.19.x`. ([EN](docs/releases/v0.19.7.md) · [TR](tr/docs/releases/v0.19.7.md))

- **Codecs & Crypto:** Compact binary projections (**6.7×**, **-87% heap**), pooled compression (**2.0×**, **-81% heap**), faster encryption (**3.1×**, **-83% heap**).
- **Indexes & L1:** Diff-based string indexes (**-83%** commands), concurrent multi-tenant batching (**2.0×**), 5–25 ms L1 invalidation.
- **Cluster, SQL & Metrics:** 1-RTT Cluster/durability batches, lower SQL round-trips, **1.7× faster** telemetry, **2.9× faster** numeric filtering.

---

## [0.19.6] - 2026-12-13

Smaller write-behind queues, 1-RTT Cluster completion, bounded range scans, and batched async/SQL reads. Compatible with `0.19.x`. ([EN](docs/releases/v0.19.6.md) · [TR](tr/docs/releases/v0.19.6.md))

- **Queues & Cluster:** Compact write-behind queues (**-38–53%** Redis RAM) and **128 → 1 RTT** Cluster batch completion.
- **Queries & Reads:** Async query stats, score-bounded range scans (**-99%** scanned), and batched async/page reads (**-96–99%** RTTs).
- **SQL & Warm-Up:** Faster Postgres/MSSQL/Oracle batches, 1-RTT multi-tenant checks, and streaming warm-up loads.

---

## [0.19.5] - 2026-12-12

Opt-in raw binary Redis transport, native off-heap L1 cache, 1-RTT tenant quotas, and adaptive write coalescing. Compatible with `0.19.x`. ([EN](docs/releases/v0.19.5.md) · [TR](tr/docs/releases/v0.19.5.md))

- **Binary Transport & Off-Heap L1:** Raw `byte[]` Redis transport (**-34–48%** heap, **+34–55%** RPS) and off-heap ring-slab L1 up to **2 GiB / 4M entries** (**-99.5%** Java heap).
- **Quotas & Write Coalescing:** 1-RTT atomic Lua tenant quotas (**-82.8%** RTT) and adaptive virtual-thread write coalescing (**-95.5%** TCP RTT, **+41.6%** RPS).
- **Streams & VT Pools:** Opt-in compact binary streams (**-55.6%** wire), zero-Map admission, **2.6×–2.95×** batch decode, and lock-free VT codec pools.

---

## [0.19.4] - 2026-11-28

Lock-free registry, 3× denser L1 cache, direct JDBC hydration, and batched query planning/SQL flushers. Compatible with `0.19.x`. ([EN](docs/releases/v0.19.4.md) · [TR](tr/docs/releases/v0.19.4.md))

- **Registry, L1 & Codecs:** Lock-free Copy-On-Write registry (**31.6×**, **-91% heap**), **3× denser** decoded-only L1, and zero-CAS binary codecs (**+18–21%**).
- **Query & SQL Batching:** Request-scoped planning cache (**-81%** RTTs), direct `ResultSet` decoding (**+56%**, **-76% heap**), and batched multi-tenant/SQL flushers (**-94%** SQL RTTs).
- **Spring, Spool & Fixes:** Lock-free Spring Cache L1, binary DEFLATE `SnapshotSpool` (**2×**, **-83% heap**), and null-field projection fix.

---

## [0.19.3] - 2026-11-28

Maintenance release preserving custom Jedis `eval` interception with `EVALSHA` and literal `~E1:` headers on `@CacheEncrypted` payloads. ([EN](docs/releases/v0.19.3.md) · [TR](tr/docs/releases/v0.19.3.md))

- **Jedis Subclass Interception:** Restricts automatic `EVALSHA` dispatch to exact `JedisPooled`/`JedisCluster` instances so custom subclasses overriding `eval(...)` are never bypassed.
- **Encrypted Envelope Framing:** Keeps visible `~E1:<keyId>:` field headers on single-pass `@CacheEncrypted` Redis payloads for online key rotation and audits.

---

## [0.19.2] - 2026-11-28

Compact `BINARY_V2` wire codecs, zero-alloc column switches, lock-free L1/telemetry, pooled compression/crypto, and `EVALSHA` caching. ([EN](docs/releases/v0.19.2.md) · [TR](tr/docs/releases/v0.19.2.md))

- **`BINARY_V2` & Direct Columns:** Compact `~B2:` codecs cut payload size **60–67%**, heap **84–88%**, and run **7–8.8× faster** (transparent `V1` decode); compile-time `entityColumnValue` switches eliminate row `Map`s.
- **Lock-Free L1 & Pools:** Lock-free `ConcurrentHashMap` L1 + `LongAdder` telemetry, pooled DEFLATE compression, and single-pass AES-GCM encryption.
- **Redis & SQL RTTs:** `EVALSHA` script cache, pipelined `findByIds` L1 backfills, lazy Spring Data `Window` cursors, and single-CTE Postgres write fences.

---

## [0.19.1] - 2026-11-28

Maintenance release fixing Oracle linguistic-locale pagination, OpenJ9/Semeru JDK 21 JFR portability, and `StockDashboard` samples. ([EN](docs/releases/v0.19.1.md) · [TR](tr/docs/releases/v0.19.1.md))

- **Oracle Binary Pagination Fix:** Wraps string keyset `ORDER BY` clauses in `NLSSORT(..., 'NLS_SORT=BINARY')` so pagination stays accurate under locales like `tr_TR`.
- **Multi-Vendor JDK 21 & Samples:** Removes hard `jdk.jfr` compile coupling (OpenJ9/Semeru safe) and adds `StockDashboard` read-model samples across all three SQL providers.

---

## [0.19.0] - 2026-11-14

Java 21 LTS baseline with virtual threads, Async/Reactor APIs, compile-time Spring Data & Spring Cache, server-assisted L1 tracking, and field encryption. ([EN](docs/releases/v0.19.0.md) · [TR](tr/docs/releases/v0.19.0.md))

- **Java 21, Async & Reactor:** Virtual-thread executors, monitor-free I/O, bounded `CompletableFuture` APIs, and cold `Mono`/`Flux` adapters (`cachedb-reactor`).
- **Spring Data & Spring Cache:** Zero-proxy compile-time Spring Data repositories (`cachedb-spring-data`) and Redis/L1-backed `@Cacheable`/`@CachePut`/`@CacheEvict`.
- **Tracking, Coalescing & Seek:** RESP2 `CLIENT TRACKING` L1 invalidation, opt-in point-read coalescing, composite range/seek indexes, and `CountFacetReadModel`.
- **Security & Observability:** `@CacheEncrypted` field codecs, resident retention policies, tenant purge, and Micrometer/OpenTelemetry observation hooks.

---

## [0.18.1] - 2026-10-27

Java 17 maintenance release hardening composite-index migrations, Cluster causal bulk reads, and soft-TTL near-cache refreshes. ([EN](docs/releases/v0.18.1.md) · [TR](tr/docs/releases/v0.18.1.md))

- **Safe Composite-Index Rollouts:** Tracks index signatures and falls back to single-column indexes until `rebuildIndexes` finishes.
- **Cluster Causal Reads & Telemetry:** Groups causal bulk reads by Cluster hash slot and adds JDBC write-regrouping counters.
- **Bounded Soft-TTL Refresh:** Consolidates soft-TTL background refreshes into a lazy, deterministically closed per-runtime pool.

---

## [0.18.0] - 2026-10-27

Adds bulk & soft-TTL L1 near cache, causal read tokens, scalar aggregations, declarative facets, and composite exact indexes. ([EN](docs/releases/v0.18.0.md) · [TR](tr/docs/releases/v0.18.0.md))

- **Bulk & Soft-TTL L1:** Deduplicated bulk L1 misses, async `stale-while-revalidate` refreshes, and scan-resistant admission.
- **Causal Reads & Facets:** Minimum-version read-your-writes tokens, indexed `COUNT`/`SUM`/`MIN`/`MAX`/`AVG` (`BigDecimal`), and `@CacheFacet` counts.
- **Composite Indexes & Tenant Batches:** Compile-time multi-column equality indexes, tenant-verified atomic batches, and opt-in JDBC write compaction.

---

## [0.17.0] - 2026-10-26

Adds `@CacheDelta` numeric updates, `@CacheAggregate`, `@CacheTenantId` isolation, `@CacheWatcher`, `@CacheSchemaVersion`, and DEFLATE compression. ([EN](docs/releases/v0.17.0.md) · [TR](tr/docs/releases/v0.17.0.md))

- **Deltas & Aggregations:** Exact integer/`BigDecimal` `@CacheDelta` updates and indexed `@CacheAggregate` queries over hot Redis sets.
- **Tenants & Watchers:** `@CacheTenantId` + `CacheTenantContext` scope enforcement and non-blocking local `@CacheWatcher` predicate listeners.
- **Schema Upcasting, Compression & Batching:** `@CacheSchemaVersion` upcasters, opt-in DEFLATE payload compression, and grouped JDBC `PATCH` batching.

---

## [0.16.0] - 2026-10-26

Adds `@CachePatch` partial updates, `@CacheTransactional`, opt-in bounded L1 near cache, typed `Columns` metamodel, and Micrometer timers. ([EN](docs/releases/v0.16.0.md) · [TR](tr/docs/releases/v0.16.0.md))

- **Partial Updates & Transactions:** Compile-time `@CachePatch` delta SQL `UPDATE`s and `@CacheTransactional` atomic units of work with durability receipts.
- **Bounded L1 Near Cache:** Opt-in segmented L1 cache with TTL/entry/byte caps, pub/sub invalidation, and disconnect fallback.
- **Metamodel & Controls:** Generated `Columns` metamodel, single-flight cold loads, debounced touches, trace propagation, and Micrometer timers.

---

## [0.15.1] - 2026-10-24

Adds database-aware SQL column-count validation and raises wide-entity code generation up to `4,096` fields. ([EN](docs/releases/v0.15.1.md) · [TR](tr/docs/releases/v0.15.1.md))

- **Database Column Limits:** Validates table column counts against connected JDBC limits (Oracle `1,000`, MSSQL `1,024`, Postgres `1,600`).
- **Wide Entities (4,096 Fields):** Chunked generated codecs handle up to `4,096` fields cleanly without JVM bytecode limits, with faster single-query metadata inspection.

---

## [0.15.0] - 2026-10-24

Introduces direct length-prefixed codecs, `@CacheSeek` keyset pagination, `@CacheJobHandler`, and content-reusing snapshot refreshes. ([EN](docs/releases/v0.15.0.md) · [TR](tr/docs/releases/v0.15.0.md))

- **Direct Codecs & Diff Indexes:** Zero-intermediate-`Map` codecs with unchanged wire format, diff-only secondary index updates, and pipelined access touches.
- **`@CacheSeek` & `@CacheJobHandler`:** Compile-time multi-column keyset pagination and reflection-free distributed job method handlers.
- **Content-Reusing Snapshots & Workers:** SHA-256 snapshot payload reuse, coalesced Postgres `LATEST_STATE` upserts, and non-web `WORKER_ONLY` keep-alive.

---

## [0.14.0] - 2026-10-21

Adds typed `SnapshotRepository`, Jackson-free `@CacheJsonRecord` codecs, `CLIENT_ONLY`/`WORKER_ONLY` roles, `cachedb_write_fence`, and in-memory testing. ([EN](docs/releases/v0.14.0.md) · [TR](tr/docs/releases/v0.14.0.md))

- **Typed Snapshots & Jackson-Free JSON:** `SnapshotRepository` with partition revisions and opt-in zero-reflection `@CacheJsonRecord` (`cachedb-json`).
- **Roles & Durable Write Fences:** Split `CLIENT_ONLY`/`WORKER_ONLY` runtimes and SQL `cachedb_write_fence` preventing deleted-row resurrection across restarts.
- **Cluster Sharding & Test Kit:** Namespace-sharded Cluster streams, self-healing Redis Functions, and Docker-free `InMemoryCacheRepository`.

---

## [0.13.0] - 2026-10-14

Expands `@CacheSourceRecord` types, indexed snapshot pagination, atomic `CacheWriteBatch` SQL flushes, pooled sequences, and Redis Cluster adapters. ([EN](docs/releases/v0.13.0.md) · [TR](tr/docs/releases/v0.13.0.md))

- **Snapshot Types & Pagination:** Added `OffsetDateTime`/`LocalTime`/`BigInteger`/`enum` decoding, parameterized predicates, and indexed `CursorPage` snapshot pagination.
- **Atomic Batches & Outbox:** Single-transaction `CacheWriteBatch` SQL flushes across Postgres/MSSQL/Oracle and partitioned outbox consumers.
- **Sequences & Redis Cluster:** Pooled SQL sequence allocators and first-class Redis Cluster client adapters with same-slot atomic scopes.

---

## [0.12.0] - 2026-09-11

Adds compile-time `@CacheSourceRecord` decoders, generated `SOURCE` descriptors, parameterized `SnapshotPredicate`, and `SnapshotRelation` builders. ([EN](docs/releases/v0.12.0.md) · [TR](tr/docs/releases/v0.12.0.md))

- **`@CacheSourceRecord` & `SOURCE`:** Compile-time SQL row decoders directly into Java records with zero `RowMapper` boilerplate.
- **Predicates & Relations:** Bound `EQ`/`AND`/`OR`/`IN` `SnapshotPredicate` filters and directional `SnapshotRelation` builders across all three SQL providers.

---

## [0.11.0] - 2026-09-10

Adds first-class Oracle Database (`19c+`) support, the declarative `SnapshotPlan` catalog engine, and provider-aware `JdbcSchemaDialect`. ([EN](docs/releases/v0.11.0.md) · [TR](tr/docs/releases/v0.11.0.md))

- **Oracle Provider:** Added `cachedb-storage-oracle` & `cachedb-spring-boot-starter-oracle` (`ojdbc17`) with version-guarded `MERGE`, outbox checkpoints, and a runnable Oracle sample.
- **Declarative `SnapshotPlan`:** Scheduled/manual catalog refreshes with disk spooling, renewable Redis leases, and atomic generation cutover.
- **Schema Dialects & Fail-Fast:** Unified `JdbcSchemaDialect` across Postgres/MSSQL/Oracle/H2 with fail-fast DDL mismatch startup checks.

---

## [0.10.1] - 2026-08-13

Distribution patch aligning all embedded and standalone sample projects on the token-free public Maven repository. ([EN](docs/releases/v0.10.1.md) · [TR](tr/docs/releases/v0.10.1.md))

- **Anonymous Maven Alignment:** Updated PostgreSQL and SQL Server sample POMs and guides to resolve `0.10.1` from `https://esasmer-dou.github.io/cache-database/maven2` without a GitHub token.

---

## [0.10.0] - 2026-08-13

Launches the token-free public Maven repository, batched SQL Server upserts, compile-ready migration scaffolds, and `cachedb:certify`. ([EN](docs/releases/v0.10.0.md) · [TR](tr/docs/releases/v0.10.0.md))

- **Public Maven2 Repository:** Published BOM, binary, sources, Javadoc, and SHA-256 checksums to `https://esasmer-dou.github.io/cache-database/maven2`.
- **Batched MSSQL & Scaffolds:** Batched SQL Server `UPDATE`/probe/`INSERT` flushes and compile-ready Migration Planner projection scaffolds.
- **Scalar Codecs & `cachedb:certify`:** Built-in `UUID`/`java.time` codecs and Maven verification goal `cachedb:certify`.

---

## [0.9.0] - 2026-08-13

Adds compile-time parameter inference, direct `CursorPage<T>` methods, generated `*CacheDbRoutes` constants, and single-write durability helpers. ([EN](docs/releases/v0.9.0.md) · [TR](tr/docs/releases/v0.9.0.md))

- **Parameter Inference & `CursorPage<T>`:** Infers repository method parameters by name at compile time and supports returning `CursorPage<T>` directly.
- **Route Constants & Durability Helpers:** Generates immutable `*CacheDbRoutes` constants and adds `saveDurably`/`deleteDurably`/`updateHotDurably` plus low-cardinality capacity telemetry.

---

## [0.8.0] - 2026-08-12

Adds route-bound `CursorPage<T>` continuation cursors, `@CacheRepositoryDefaults`, `CacheMemoryBudget`, and `CacheDurableBatchWriter`. ([EN](docs/releases/v0.8.0.md) · [TR](tr/docs/releases/v0.8.0.md))

- **Contract-Bound Cursors:** `CursorPage<T>` binds continuation tokens to route, scope, and sort order so cross-route cursor reuse is rejected.
- **Defaults, Inventory & Batch Writer:** Adds `@CacheRepositoryDefaults`, `CacheMemoryBudget`, reflection-free route inventory, typed distributed job progress, and `CacheDurableBatchWriter`.

---

## [0.7.1] - 2026-08-10

Build patch enabling clean remote resolution of `cachedb-maven-plugin:doctor` in consumer and sample POMs. ([EN](docs/releases/v0.7.1.md) · [TR](tr/docs/releases/v0.7.1.md))

- **Plugin Repository Resolution:** Added `<pluginRepositories>` alongside `<repositories>` in samples and guides so `0.7.1` builds without a local framework install.

---

## [0.7.0] - 2026-08-10

Introduces declarative `@CacheRepository` generation, dedicated Postgres/MSSQL starters, `cachedb-bom`, `cachedb-test`, and `cachedb-maven-plugin`. ([EN](docs/releases/v0.7.0.md) · [TR](tr/docs/releases/v0.7.0.md))

- **Declarative `@CacheRepository`:** Compile-time `HOT`/`SOURCE` routes, verified `HotWindow` coverage, optimistic `updateHot`, and reflection-free `@CacheScheduledWarm`.
- **Modular Packaging & Tooling:** Published `cachedb-bom`, dedicated Postgres/MSSQL/Admin starters, `cachedb-test`, `cachedb-maven-plugin:doctor`, and OpenRewrite recipes.

---

## [0.6.0] - 2026-08-01

Adds `@CacheDomain`, generated `@CacheRelation` & `@CacheProjectionRecord`, `WriteReceipt` durability tracking, Redis Stream jobs, and Actuator health. ([EN](docs/releases/v0.6.0.md) · [TR](tr/docs/releases/v0.6.0.md))

- **Declarative Domain & Projections:** Added `@CacheDomain`, `@CacheRelation`, `@CachePartitionedIndex`, `@CacheProjectionRecord`, and `@CacheRoute`.
- **Durability, Jobs & Health:** Added `WriteReceipt` / `WriteDependency` tracking, failover-safe Redis Stream `CacheDistributedJobHandler`, and Actuator health indicators.

---

## [0.5.0] - 2026-07-17

Adds multi-pod lease-coordinated `@CacheScheduledWarm` jobs and incremental cursor-based hot-set reconciliation. ([EN](docs/releases/v0.5.0.md) · [TR](tr/docs/releases/v0.5.0.md))

- **Coordinated `@CacheScheduledWarm`:** Runs cron/fixed-delay warm plans under a heartbeat-renewed Redis leader lease with follower waiter bounds and failover.
- **Hot-Set Reconciliation:** Incrementally evicts stale Redis entities/indexes via cursor scans without emitting SQL deletes, with full telemetry counters.

---

## [0.4.1] - 2026-07-15

Compatibility patch restoring the pre-`0.4.0` Spring Boot auto-configuration `cacheDatabase(...)` factory overload. ([EN](docs/releases/v0.4.1.md) · [TR](tr/docs/releases/v0.4.1.md))

- **API Compatibility:** Restored the delegating `cacheDatabase(...)` auto-configuration factory method so `0.3.x` callers upgrade cleanly.

---

## [0.4.0] - 2026-07-15

Introduces package-level `GeneratedCacheModule.Scope`, YAML `CachePolicyCatalog`, unified `ProjectionSchema`, and incremental admin `SCAN` telemetry. ([EN](docs/releases/v0.4.0.md) · [TR](tr/docs/releases/v0.4.0.md))

- **Domain Scope & Policies:** Package-level `GeneratedCacheModule.Scope` facade, YAML-validated `CachePolicyCatalog`, and unified `ProjectionSchema`.
- **Warm & Telemetry:** Typed dry-run/projection/full warm modes, two-phase JDBC registration, and incremental `SCAN` admin keyspace telemetry.

---

## [0.3.2] - 2026-07-14

Adds exact `BigDecimal` codec/JDBC write-behind support and batched relation + async warm REST sample patterns. ([EN](docs/releases/v0.3.2.md) · [TR](tr/docs/releases/v0.3.2.md))

- **Exact `BigDecimal`:** Preserves arbitrary-precision decimals across generated entity codecs and JDBC write-behind binders.
- **Sample Hardening:** Added batched `IN (...)` child loaders, bounded async warm queues (`429` backpressure), and `202 Accepted` write flows.

---

## [0.3.1] - 2026-07-14

Makes stale out-of-order SQL write-behind `UPSERT`/`DELETE` commands idempotent no-ops when SQL already holds an equal or newer version. ([EN](docs/releases/v0.3.1.md) · [TR](tr/docs/releases/v0.3.1.md))

- **Idempotent Stale Writes:** Treats `currentVersion >= incomingVersion` `UPSERT`s and newer/missing `DELETE`s as durably satisfied, eliminating unnecessary retry/DLQ pressure on Postgres and MSSQL.

---

## [0.3.0] - 2026-07-14

Hardens Redis hydration, query candidate bounds, per-tenant admission serialization, and lease-protected Redis Function loading. ([EN](docs/releases/v0.3.0.md) · [TR](tr/docs/releases/v0.3.0.md))

- **Version-Fenced Hydration & Guardrails:** Atomic CAS hydration prevents stale overwrites; adds `maxMaterializedCandidateIds`, JDBC timeouts, and opt-in prefix/token indexes.
- **Tenant Serialization & Redis Functions:** Serializes multi-pod tenant quota checks and adds semantic versioning, SHA-256 hashing, and lease-protected Lua deployment.

---

## [0.2.0] - 2026-07-02

Adds `registerJdbcBacked(...)`, `CacheWarmPlan`, `ReadThroughConfig`, Java 21 annotation processing, and nullable JDBC binder fixes. ([EN](docs/releases/v0.2.0.md) · [TR](tr/docs/releases/v0.2.0.md))

- **JDBC Warm & Read-Through:** Registers SQL-backed bindings via `registerJdbcBacked(...)`, warms windows with `CacheWarmPlan`, and bounds cold SQL loads with `ReadThroughConfig`.
- **Java 21 Processor & Fixes:** Supports Java 21 annotation processing, fixes nullable write-behind column NPEs, and deduplicates SQL Server `ORDER BY` tie-breakers.

---

## [0.1.0] - 2026-06-14

First stable release promoting the Redis-first engine, compile-time codegen, Migration Planner, and PostgreSQL/SQL Server providers out of beta. ([EN](docs/releases/v0.1.0.md) · [TR](tr/docs/releases/v0.1.0.md))

- **Core Engine & Codegen:** Bounded Redis-first reads, version-fenced async SQL write-behind, zero-reflection compile-time bindings, and ranked projections.
- **Migration Planner & Providers:** Interactive SQL discovery/scaffolds/parity checks, multi-pod leader leases, default PostgreSQL, and explicit `cachedb-storage-mssql`.

---

## [0.1.0-beta.4] - 2026-06-14

Introduces the shared JDBC storage provider SPI (`cachedb-storage-jdbc`) and Microsoft SQL Server (`cachedb-storage-mssql`). ([EN](docs/releases/v0.1.0-beta.4.md) · [TR](tr/docs/releases/v0.1.0-beta.4.md))

- **Shared JDBC SPI & MSSQL:** Extracted provider-neutral dialect/write-behind/outbox SPI and added `cachedb-storage-mssql` with version-guarded writes and multi-pod checkpoints.

---

## [0.1.0-beta.3] - 2026-06-04

Adds route-level projection contracts, payload-byte tenant quotas, composite hot policies, and PostgreSQL outbox ingestion. ([EN](docs/releases/v0.1.0-beta.3.md) · [TR](tr/docs/releases/v0.1.0-beta.3.md))

- **Route Contracts & Quotas:** Enforces projection-only routes, combines count/time/state hot policies, and tracks serialized per-tenant payload bytes.
- **Outbox & Resumable Warm:** Added `PostgresOutboxExternalChangeFeedAdapter` and checkpointed resumable warm plans.

---

## [0.1.0-beta.2] - 2026-05-19

Introduces the interactive Admin UI **Migration Planner** for schema discovery, scaffolding, staging warm, and SQL parity reports. ([EN](docs/releases/v0.1.0-beta.2.md) · [TR](tr/docs/releases/v0.1.0-beta.2.md))

- **Migration Planner:** Inspects SQL tables/keys, generates starter `@CacheEntity`/projection scaffolds, runs dry-run/staging warms, and compares SQL vs. CacheDB parity.

---

## [0.1.0-beta.1] - 2026-04-11

Initial public beta introducing the Redis-first Java data engine, async SQL write-behind, compile-time bindings, and ranked projections. ([EN](docs/releases/v0.1.0-beta.1.md) · [TR](tr/docs/releases/v0.1.0-beta.1.md))

- **Initial Beta:** Redis-first reads, async PostgreSQL write-behind, compile-time entity/projection code generation, Spring Boot starter, and multi-pod leader leases.

---
