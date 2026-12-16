# Changelog

All notable user-facing changes to **CacheDB** are documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/). For per-release upgrade guidance and links to feature documentation, see [Release History](docs/release-history.md) ([Türkçe](tr/docs/surum-gecmisi.md)).

---

## [0.19.8] - 2026-12-16

End-to-end Redis read/write acceleration, compact default streams, SQL bulk flushes, lock-free Spring/Micrometer runtime, and zero-copy JSON/crypto/snapshot release on Java 21 ([EN Notes](docs/releases/v0.19.8.md) · [TR Notlar](tr/docs/releases/v0.19.8.md)).

### Added
- **Batched Redis upsert function (`entity_upsert_v019_batch`):** Collapses multi-entity Redis batch writes from **4 RTTs to 2 RTTs** alongside key-grouped secondary index updates (up to **9.5× fewer index commands** on 64-row batches).
- **Zero-copy JSON reader & direct snapshot JDBC decoder:** Generated `@CacheJsonRecord` codecs bypass Gson on both read and write (**1.70× faster**, **-68.1% heap**), and `@CacheSourceRecord` hydration decodes JDBC rows without per-row map wrappers (**-29.2% heap**, **1.16× faster**).

### Changed
- **Off-heap L1 & binary read path:** Direct off-heap L1 decoding runs **2.14× faster** (**-36.9% heap**), decimal binary codecs run **3.16× faster** (**-59.5% heap**), secondary index reads collapse `SCARD` + `SMEMBERS` into **1 RTT** with raw binary `MGET`, and hot-set touches are debounced.
- **Compact streams by default & O(1) coalescer:** Ordinal compact streams (`~SC2:`) become default (**-59.2% stream RAM** vs legacy hash, **-31.0% heap**, **1.35× faster**), and the write coalescer moves to an O(1) intrusive queue.
- **SQL bulk flushes & Cluster write-behind:** Cold-fence `PATCH` preloads collapse **16 SQL queries into 1** (**8.80× faster**), Oracle write fences use a **1-RTT** `VARCHAR2(4000)` bit-vector (**0 CLOBs**), SQL Server bulk writes use **1-RTT `OPENJSON`**, PostgreSQL uses binary typed arrays and cached `COPY` SQL, adaptive bursts unlock up to **512 rows**, and Cluster workers pipeline reads and mark durability in **1 RTT**.
- **Lock-free Spring Cache, Micrometer, async & jobs:** Zero-Jackson Spring Cache scalar codec (**-70.9% heap**) and trimmed Lua (**15–16 → 9–10 cmds**), lock-free `VarHandle` Micrometer scopes (**1.18× faster** at 8 threads), clean Virtual Thread async fast path (**-15.9% heap**, **1.12× faster**), single pooled cursor fingerprint reuse (**2.33× faster**, **-13.7% heap**), and pipelined distributed jobs (**13 → 4 RTTs**).
- **Crypto, compression & snapshot I/O:** Reusable zeroized AES-GCM buffers with LUT Base64Url (**-35.9% heap**, **2× → 1× encrypt** on atomic writes), zero-copy slice compression (**-92.8% heap**), 64 KiB buffered snapshot spools, and batched `HMGET`/`MGET` snapshot lookups.

### Upgrade Notes
- Drop-in upgrade from `0.19.0`–`0.19.7`; `libraryVersion` advances automatically to `"0.19.8"` without `FUNCTION FLUSH`.

---

## [0.19.7] - 2026-12-14

Zero-copy codecs, multi-tenant coalescing, index efficiency, lock-free telemetry/Spring Cache, and Cluster/SQL pipeline release on Java 21 ([EN Notes](docs/releases/v0.19.7.md) · [TR Notlar](tr/docs/releases/v0.19.7.md)).

### Added
- **Zero-copy typed projection codecs (`~B3:` / `0xCB 0x04`):** Generated `@CacheProjectionRecord` codecs skip string conversion and row-map allocation (**-32.9% payload size**, **-86.9% heap**, **6.7× faster**).
- **4-leader multi-tenant write coalescing & batched protected point reads:** Disjoint tenants execute up to **4 concurrent batches** (**2.02× wall-time gain**), and protected bulk lookups batch up to 64 IDs per Lua round-trip.

### Changed
- **Pooled compression, field crypto & compact write-behind:** Pooled raw binary DEFLATE (**-24.3% wire**, **-80.7% heap**, **2.0× faster**), pooled AES-GCM/HMAC crypto (**-82.5% heap**, **3.1× faster**), and zero-string-copy compact `_b` frames (**-49.2% heap**).
- **Zero-thrash indexes, off-heap ASCII lookups & instant L1 tracking:** Prefix/token diffing cuts update commands by **83.3%** (**2.15× faster**, **-56.4% heap**), ASCII off-heap L1 lookups allocate **0 key bytes (-31.1% total)**, page-cache RTTs drop **66.7%–98.5%**, and RESP3 L1 invalidation converges in **5–25 ms**.
- **Cluster write-behind & SQL provider pipelining:** Cluster durability batches **50 scripts into 1 (-98% RTTs)**, compaction enqueues pipeline **6 → 2 RTTs**, Cluster workers pipeline `HGETALL`/`XACK`/`XDEL` (**128 → 1 RTT**) and deduplicate dependency keys (**-90%**), Oracle fences drop **3 → 1 SQL RTT**, SQL Server `OPENJSON` collapses **1,045 plans into 1**, and PostgreSQL `COPY` caches temp tables per connection.
- **Lock-free telemetry, query engine & Spring Cache:** 8-thread latency recording (**1.73× faster**), zero-box numeric filtering (**2.9× faster**, **0 B/op**), cached cursor fingerprints (**26.2× faster**, **0 B/op**), zero-regex Spring Cache keys (**4.72× faster**, **0 B/op**) with pooled hashing (**1.37×**), 0 background threads for non-near Spring Caches, and zero-alloc empty tenant/MDC scopes.

### Upgrade Notes
- Drop-in upgrade from `0.19.0`–`0.19.6`; `libraryVersion` stays `"0.19.6"` (no Redis Function reload needed from `0.19.6`).

---

## [0.19.6] - 2026-12-13

Round-trip, write-behind memory, query-engine, and SQL provider efficiency release on Java 21 ([EN Notes](docs/releases/v0.19.6.md) · [TR Notlar](tr/docs/releases/v0.19.6.md)).

### Added
- **End-to-end compact write-behind & batched Cluster compaction:** Compact `_b` FCALL framing (**-76% hash fields**, **-38% to -53% hash bytes**), cross-shard worker SQL batch merging, and 1-RTT batched compaction completion (**128 → 1 RTT**, **-99.2%**) on both Standalone and Redis Cluster.
- **Batched async bulk reads:** Collapses up to 128 async bulk misses into **1 round-trip and 1 virtual thread (-99.2%)**.

### Changed
- **Zero-write query planner & score-bounded ZSET scans:** Async debounced planner learning (**0 sync Redis writes**), score-bounded `ZRANGEBYSCORE` scans (**-99.3% elements scanned**), 1-MGET residual filter preload reuse, and strictly bounded planner caches.
- **SQL provider & warm-runner tuning:** 512-row PostgreSQL `UNNEST` with reusable temp tables and streaming `COPY`, HikariCP-safe SQL Server lock timeouts, fixed-SQL Oracle write fences, 1-RTT multi-tenant write authorization (**32 → 1 SQL RTT**), pooled protection hashing (**1.6× faster**, **-65.8% heap**), and cursor-streaming zero-Map PostgreSQL warm hydration.
- **Hot-set eviction, guardrails & L1 parity:** Pipelined eviction batches (**385 → 3 RTTs**, **-99.2%**), non-blocking foreground guardrails (**0 sync I/O**, **0 B/op**), fused page-cache reads (**52 → 2 RTTs**, **-96.2%**), 1-RTT bulk `MGET+PTTL`, binary/off-heap `findHotById`, and zero-waste single-flight reloads.

### Upgrade Notes
- Drop-in upgrade from `0.19.0`–`0.19.5`; `libraryVersion` advances automatically to `"0.19.6"` without `FUNCTION FLUSH`.

---

## [0.19.5] - 2026-12-12

Throughput, memory, and round-trip optimization release on Java 21 ([EN Notes](docs/releases/v0.19.5.md) · [TR Notlar](tr/docs/releases/v0.19.5.md)).

### Added
- **Raw `byte[]` binary Redis transport:** Opt-in binary reads/writes and pre-encoded binary keys (**-34% to -48% heap**, **+34% to +55% RPS**) with transparent decoding of existing `~B2:` and JSON payloads.
- **Off-heap L1 near-cache tier:** Opt-in native off-heap ring-slab cache scaling up to **2 GiB / 4M entries** (**-99.5% retained Java heap** for 60K entries) with full RESP3/PubSub invalidation.
- **Adaptive write micro-batcher:** Opt-in concurrent write coalescing for virtual threads (**-95.5% TCP RTTs**, **+41.6% write RPS**, **-26.2% avg latency**).
- **Compact binary write-behind streams & zero-Map admission:** Opt-in compact `_b` stream framing (**-55.6% size**, **-85.7% fields**) and zero-Map hot-policy checks.

### Changed
- **Single-RTT atomic Lua tenant quotas:** Cut bounded-tenant write round-trips by **82.8%** (`29 → 5 RTT/write`).
- **Virtual-thread codec pools & hot-path RTT cuts:** Lock-free virtual-thread scratch pools (**-51.8% `~B2:` alloc**), 1-RTT L1-miss `GET+PTTL` (**-50% RTT**), O(N) atomic batch decoding (**2.6×–2.95× faster**), and batched `reconcileHotSet` (**101 → 2 RTTs**, **-98%**).

### Upgrade Notes
- Drop-in upgrade from `0.19.0`–`0.19.4`; `libraryVersion` stays `"0.19.4"` (no Redis Function reload needed).

---

## [0.19.4] - 2026-11-28

Performance, memory, and round-trip optimization release on Java 21 ([EN Notes](docs/releases/v0.19.4.md) · [TR Notlar](tr/docs/releases/v0.19.4.md)).

### Added
- **Direct JDBC `ResultSet` hydration:** Compile-time indexed row decoding (**+56% faster**, **-76% heap/row**).
- **Query planning cache & single-RTT Lua helpers:** Cut combined index planning RTTs by **81%**.
- **Lock-free entity registry:** Copy-On-Write snapshot (**31.6× faster**, **-91% heap**).
- **Decoded-only L1 near cache:** **3× more immutable entries** in the same byte budget (**+22% throughput**).

### Changed
- **Faster codecs, SQL batching & Spring/Spool tuning:** Zero-CAS binary codecs (**+18–21% faster**), batched PostgreSQL/SQL Server/Oracle flushers & multi-tenant guards (**-94% SQL RTTs**), pipelined write-behind acks, lock-free Spring Cache L1, binary `SnapshotSpool` (**2× faster**, **-83% heap**), and redundant `count()` skips (**-50%**).

### Fixed
- Fixed null-field `BINARY_V2` projection decoding, write-behind compaction guard ordering, and SQL Server probe sizing.

### Upgrade Notes
- Drop-in upgrade from `0.19.0`–`0.19.3`; `libraryVersion` advances to `"0.19.4"` automatically without `FUNCTION FLUSH`.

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
