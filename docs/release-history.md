# Release History

English | [Türkçe](../tr/docs/surum-gecmisi.md) · [Changelog](../CHANGELOG.md) · [GitHub Releases](https://github.com/esasmer-dou/cache-database/releases)

All published CacheDB artifacts are available without authentication from the public Maven repository (`https://esasmer-dou.github.io/cache-database/maven2`) and as downloadable bundles on [GitHub Releases](https://github.com/esasmer-dou/cache-database/releases).

- **Java 21+ applications:** Use the **`0.19.x`** release line (latest: **[0.19.10](releases/v0.19.10.md)**). See [Upgrading to 0.19](upgrading-to-0.19.md).
- **Java 17 applications:** Use **[0.18.1](releases/v0.18.1.md)** on the `0.18.x` maintenance line.

## Releases

| Version | Date | Java | Highlights |
| --- | --- | --- | --- |
| **[0.19.10](releases/v0.19.10.md)** | 2026-12-21 | 21+ | 2-RTT default/page writes, Cluster pipelines & zero-alloc slot scans (5.3×), vectorized hydrators (-99.7% Lua calls), Oracle default temporal `JSON_TABLE` & 1-RTT SQL bulk `PATCH`, compact `~SC3:` streams (-73.2% wire), lock-free Async/Reactor (3.47×) & Spring Cache raw-key L1 (13.4×, -100% heap), striped VT pools, and direct codegen/JSON |
| **[0.19.9](releases/v0.19.9.md)** | 2026-12-17 | 21+ | CLOCK off-heap eviction & zero-alloc tracking (2.0–2.6×), 1-RTT indexed AND/OR queries & 44.7× top-K scoring, zero-copy Lua batches (-99.6% admission checks), 1-RTT write-behind completion & Oracle/SQL Server writes, single-operator Reactor (1.5–2.3×), and lighter Spring/JSON/encryption/snapshots |
| **[0.19.8](releases/v0.19.8.md)** | 2026-12-16 | 21+ | Faster off-heap L1 & binary reads (2.1–3.2×), 2-RTT batch upserts, default compact streams (-59% RAM), 1-RTT Oracle/SQL Server flushes, lock-free Spring/Micrometer runtime (-71% Spring Cache heap), and faster JSON/encryption/snapshots |
| **[0.19.7](releases/v0.19.7.md)** | 2026-12-14 | 21+ | Faster binary projections (6.7×, -87% heap), pooled compression/encryption, diff-based string indexes (-83% commands), concurrent multi-tenant batching (2.0×), 5–25 ms L1 sync, and batched Cluster/SQL flushes |
| **[0.19.6](releases/v0.19.6.md)** | 2026-12-13 | 21+ | Compact write-behind queues (-38–53% Redis RAM), 1-RTT Cluster batch completion, async query stats, score-bounded range scans (-99% scanned), batched async/page reads, and faster SQL/warm-up flushes |
| **[0.19.5](releases/v0.19.5.md)** | 2026-12-12 | 21+ | End-to-end raw `byte[]` binary Redis wire transport (-48% alloc, +34–55% RPS), zero-GC native off-heap ring-slab L1 tier (-99.5% heap, up to 2 GiB / 4M entries), 1-RTT atomic Lua tenant quota (-83% RTT), RocksDB-style adaptive write coalescer (-95.5% TCP RTTs), compact binary write-behind streams (-55.6% wire), zero-Map admission, O(N) batch decoder, and cache-line padded virtual-thread codec pools |
| **[0.19.4](releases/v0.19.4.md)** | 2026-11-28 | 21+ | Lock-free Copy-On-Write registry, direct JDBC `fromResultSet` hydration, 3× denser decoded-only L1 near cache, zero-CAS `BinaryPayloadCodec`, request-scoped query planning RTT cuts (-81%), batched multi-tenant purge guards & SQL flushers, pipelined write-behind acks, binary `SnapshotSpool`, and `ProjectionSchema` null-field fix |
| **[0.19.3](releases/v0.19.3.md)** | 2026-11-28 | 21+ | Custom `JedisPooled`/`JedisCluster` subclass `eval` interception compatibility with `EVALSHA` and single-pass `@CacheEncrypted` `~E1:` resident envelope preservation |
| **[0.19.2](releases/v0.19.2.md)** | 2026-11-28 | 21+ | Compact `BINARY_V2` wire codecs, zero-allocation column switches, lock-free L1 near cache & telemetry, pooled compression & single-pass `@CacheEncrypted` writes, lazy `Window<T>` cursors, Redis `EVALSHA` & pipelined backfills, and batched JDBC/PostgreSQL write fences |
| **[0.19.1](releases/v0.19.1.md)** | 2026-11-28 | 21+ | Oracle `NLSSORT=BINARY` keyset pagination fix under linguistic locales, multi-vendor JDK 21 JFR portability (HotSpot/OpenJ9), and three-provider `StockDashboard` read-model samples |
| **[0.19.0](releases/v0.19.0.md)** | 2026-11-14 | 21+ | Java 21 & virtual threads, async/Reactor APIs, compile-time Spring Data & Spring Cache, server-assisted L1 tracking, point-read coalescing, composite seek indexes, field encryption, retention, and tenant purge |
| **[0.18.1](releases/v0.18.1.md)** | 2026-10-27 | 17+ | Composite-index rebuild guards with single-column fallback, slot-grouped causal Cluster reads, lazy near-cache refresh lifecycle, and JDBC write-regrouping counters |
| **[0.18.0](releases/v0.18.0.md)** | 2026-10-27 | 17+ | Bulk & soft-TTL L1 near cache, causal entity read tokens, declarative facets, scalar aggregations, composite exact indexes, and tenant-scoped batch/window operations |
| **[0.17.0](releases/v0.17.0.md)** | 2026-10-26 | 17+ | `@CacheDelta` numeric adjustments, `@CacheTenantId` isolation, `@CacheWatcher` local listeners, `@CacheSchemaVersion` payload upcasting, DEFLATE compression, and grouped JDBC PATCH batching |
| **[0.16.0](releases/v0.16.0.md)** | 2026-10-26 | 17+ | `@CachePatch` partial updates, `@CacheTransactional` atomic units of work, opt-in bounded L1 near cache, typed `Columns` metamodel, single-flight cold loads, and Micrometer timers |
| **[0.15.1](releases/v0.15.1.md)** | 2026-10-24 | 17+ | Database-aware column-count validation (PostgreSQL, SQL Server, Oracle) and chunked code generation for wide entities up to 4,096 fields |
| **[0.15.0](releases/v0.15.0.md)** | 2026-10-24 | 17+ | Direct length-prefixed payload codecs, `@CacheSeek` keyset pagination, `@CacheJobHandler` method jobs, SHA-256 content-reusing snapshots, and automatic `CLIENT_ONLY` job publishers |
| **[0.14.0](releases/v0.14.0.md)** | 2026-10-21 | 17+ | Typed `SnapshotRepository`, Jackson-free `@CacheJsonRecord` codecs, `FULL`/`CLIENT_ONLY`/`WORKER_ONLY` runtime roles, durable SQL write fences (`cachedb_write_fence`), and in-memory test kit |
| **[0.13.0](releases/v0.13.0.md)** | 2026-10-14 | 17+ | Extended `@CacheSourceRecord` scalars, parameterized snapshot predicates, indexed snapshot pagination, `CacheWriteBatch` single-transaction flushes, pooled SQL sequences, and Redis Cluster adapters |
| **[0.12.0](releases/v0.12.0.md)** | 2026-09-11 | 17+ | Compile-time `@CacheSourceRecord` decoders, generated `SOURCE` bindings, parameterized `IN` filters, and directional `SnapshotRelation` builders |
| **[0.11.0](releases/v0.11.0.md)** | 2026-09-10 | 17+ | First-class Oracle Database provider & Spring Boot starter (`ojdbc17`), declarative `SnapshotPlan` catalog engine, provider-aware DDL dialects, and runnable Oracle sample |
| **[0.10.1](releases/v0.10.1.md)** | 2026-08-13 | 17+ | Token-free anonymous Maven repository alignment across standalone and embedded sample projects |
| **[0.10.0](releases/v0.10.0.md)** | 2026-08-13 | 17+ | Anonymous public Maven2 repository, batched SQL Server upserts, compile-ready Migration Planner projection scaffolds, UUID/`java.time` codecs, and `cachedb:certify` Maven goal |
| **[0.9.0](releases/v0.9.0.md)** | 2026-08-13 | 17+ | Compile-time parameter inference, direct `CursorPage<T>` repository methods, generated `*CacheDbRoutes` references, explicit durability helpers, and Actuator capacity metrics |
| **[0.8.0](releases/v0.8.0.md)** | 2026-08-12 | 17+ | Route-bound `CursorPage<T>` continuation cursors, `@CacheRepositoryDefaults`, `CacheMemoryBudget` constants, typed distributed jobs, and `CacheDurableBatchWriter` |
| **[0.7.1](releases/v0.7.1.md)** | 2026-08-10 | 17+ | Clean-runner `<pluginRepositories>` resolution for `cachedb-maven-plugin:doctor` and published sample POMs |
| **[0.7.0](releases/v0.7.0.md)** | 2026-08-10 | 17+ | Declarative `@CacheRepository` generation, dedicated PostgreSQL & SQL Server starters, `cachedb-bom`, `cachedb-test`, `cachedb-maven-plugin`, and OpenRewrite recipes |
| **[0.6.0](releases/v0.6.0.md)** | 2026-08-01 | 17+ | `@CacheDomain`, generated `@CacheRelation` & `@CacheProjectionRecord`, `WriteReceipt` durability tracking, Redis Stream failover jobs, and Actuator health indicators |
| **[0.5.0](releases/v0.5.0.md)** | 2026-07-17 | 17+ | `@CacheScheduledWarm` multi-pod lease-coordinated warming and incremental cursor-based hot-set reconciliation |
| **[0.4.1](releases/v0.4.1.md)** | 2026-07-15 | 17+ | Backward-compatible Spring Boot `cacheDatabase(...)` auto-configuration factory overload |
| **[0.4.0](releases/v0.4.0.md)** | 2026-07-15 | 17+ | Package-level `GeneratedCacheModule.Scope`, YAML `CachePolicyCatalog`, unified `ProjectionSchema`, and incremental Redis telemetry scans |
| **[0.3.2](releases/v0.3.2.md)** | 2026-07-14 | 17+ | `BigDecimal` entity & JDBC support, batched `IN` relation loading, bounded async warm queues, and `202 Accepted` REST sample flows |
| **[0.3.1](releases/v0.3.1.md)** | 2026-07-14 | 17+ | Idempotent handling of equal-or-newer persisted SQL versions during concurrent write-behind `UPSERT` and `DELETE` flushes |
| **[0.3.0](releases/v0.3.0.md)** | 2026-07-14 | 17+ | Version-aware JDBC hydration, candidate materialization limits, SQL timeouts, per-tenant admission serialization, and lease-protected Redis Function deployment |
| **[0.2.0](releases/v0.2.0.md)** | 2026-07-02 | 17+ | `registerJdbcBacked(...)`, `CacheWarmPlan`, `ReadThroughConfig`, nullable write-behind column fix, and Java 21 annotation-processor support |
| **[0.1.0](releases/v0.1.0.md)** | 2026-06-14 | 17+ | First stable `0.1.0` release: Redis-first entity repositories, compile-time bindings, Migration Planner, multi-pod coordination, and PostgreSQL provider |
| **[0.1.0-beta.4](releases/v0.1.0-beta.4.md)** | 2026-06-14 | 17+ | Shared JDBC storage SPI and dedicated PostgreSQL & SQL Server (`cachedb-storage-mssql`) provider modules |
| **[0.1.0-beta.3](releases/v0.1.0-beta.3.md)** | 2026-06-04 | 17+ | Route-level projection contracts, payload-byte tenant quotas, composite hot policies, warm checkpoint/resume, and PostgreSQL outbox adapter |
| **[0.1.0-beta.2](releases/v0.1.0-beta.2.md)** | 2026-05-19 | 17+ | Migration Planner schema discovery, code-scaffold generation, dry-run/staging warm, and side-by-side SQL-vs-CacheDB parity reports |
| **[0.1.0-beta.1](releases/v0.1.0-beta.1.md)** | 2026-04-11 | 17+ | Initial public beta: Redis-first read/write engine, async SQL write-behind, compile-time bindings, ranked projections, and Spring Boot starter |
