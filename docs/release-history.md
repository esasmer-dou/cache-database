# Release History

English | [Türkçe](../tr/docs/surum-gecmisi.md) · [Changelog](../CHANGELOG.md) · [GitHub Releases](https://github.com/esasmer-dou/cache-database/releases)

All published CacheDB artifacts are available without authentication from the public Maven repository (`https://esasmer-dou.github.io/cache-database/maven2`) and on [GitHub Releases](https://github.com/esasmer-dou/cache-database/releases).

- **Java 21+ applications:** Use the **`1.x`** line (latest: **[1.0.0](releases/v1.0.0.md)**). See [Upgrading to 0.19](upgrading-to-0.19.md) for Java 17 -> 21 upgrades.
- **Java 17 applications:** Use **[0.18.1](releases/v0.18.1.md)** on the `0.18.x` line.

## Releases

| Version | Date | Java | Highlights |
| --- | --- | --- | --- |
| **[1.0.0](releases/v1.0.0.md)** | 2026-12-24 | 21+ | SemVer `1.x` & Feature/Perf Freeze, hardened Lua trailer matrix & modular Redis core, Grafana/Prometheus observability pack, Maven Central POM readiness |
| **[0.19.14](releases/v0.19.14.md)** | 2026-12-24 | 21+ | Fix Lua `and nil or` guard in `cachedb-upsert-body.lua` for live Redis hot-set writes and stabilize CI |
| **[0.19.13](releases/v0.19.13.md)** | 2026-12-24 | 21+ | Fix Redis Lua hot-set trailer parsing (`genMarker` collision with `cachedb:hotset:v1`) on live Redis |
| **[0.19.12](releases/v0.19.12.md)** | 2026-12-24 | 21+ | 1024-stripe L1, 0-RTT query/MSSQL warm paths, 1-RTT SQL fences/UNNEST/OPENJSON, 2.63× sort (-59% heap), 16-stripe crypto & budget |
| **[0.19.11](releases/v0.19.11.md)** | 2026-12-23 | 21+ | 0-RTT query/hot-set paths, 2-RTT projections, 64-bucket timing wheels, direct JSON (7.5× encode), -96% zlib alloc, -90% JDBC metadata |
| **[0.19.10](releases/v0.19.10.md)** | 2026-12-21 | 21+ | 2-RTT writes/pages, 5.3× Cluster scans, 1-RTT SQL writes/patches, `~SC3:` streams (-73%), lock-free Reactor (3.5×) & Spring Cache L1 (13.4×) |
| **[0.19.9](releases/v0.19.9.md)** | 2026-12-17 | 21+ | CLOCK off-heap L1, 1-RTT AND/OR & 44.7× top-K, zero-copy Lua batches, 1-RTT flush & Oracle/MSSQL, single-op Reactor |
| **[0.19.8](releases/v0.19.8.md)** | 2026-12-16 | 21+ | Direct off-heap L1 (2.1×), 2-RTT batch upserts, default compact streams (-59% RAM), 1-RTT SQL flushes, lock-free Spring (-71% heap) |
| **[0.19.7](releases/v0.19.7.md)** | 2026-12-14 | 21+ | Binary projections (6.7×, -87% heap), pooled crypto/compression, diff string indexes (-83%), 2× multi-tenant batching |
| **[0.19.6](releases/v0.19.6.md)** | 2026-12-13 | 21+ | Compact queues (-38–53% RAM), 1-RTT Cluster completion, score-bounded scans (-99%), batched async/page reads & SQL |
| **[0.19.5](releases/v0.19.5.md)** | 2026-12-12 | 21+ | Raw `byte[]` transport (+34–55% RPS), off-heap L1 (-99.5% heap), 1-RTT Lua tenant quota, adaptive write coalescer (-95.5% RTT) |
| **[0.19.4](releases/v0.19.4.md)** | 2026-11-28 | 21+ | Lock-free registry (31.6×), 3× denser L1, direct `ResultSet` hydration (+56%), request-scoped planner (-81% RTT), batched SQL |
| **[0.19.3](releases/v0.19.3.md)** | 2026-11-28 | 21+ | Custom Jedis subclass `EVALSHA` compatibility and `@CacheEncrypted` `~E1:` envelope preservation |
| **[0.19.2](releases/v0.19.2.md)** | 2026-11-28 | 21+ | Compact `BINARY_V2` codecs (-60–67% size, 7–8.8×), zero-alloc column switches, lock-free L1, pooled crypto/DEFLATE, `EVALSHA` |
| **[0.19.1](releases/v0.19.1.md)** | 2026-11-28 | 21+ | Oracle `NLSSORT=BINARY` pagination fix, OpenJ9/Semeru JDK 21 portability, and 3-provider `StockDashboard` samples |
| **[0.19.0](releases/v0.19.0.md)** | 2026-11-14 | 21+ | Java 21 & virtual threads, Async/Reactor, compile-time Spring Data & Cache, L1 tracking, coalescing, composite seek, encryption, retention & purge |
| **[0.18.1](releases/v0.18.1.md)** | 2026-10-27 | 17+ | Composite-index rollout guards, slot-grouped causal Cluster reads, lazy soft-TTL refresh pool, and JDBC regrouping telemetry |
| **[0.18.0](releases/v0.18.0.md)** | 2026-10-27 | 17+ | Bulk & soft-TTL L1 near cache, causal read tokens, declarative facets, scalar aggregations, composite exact indexes, and tenant batches |
| **[0.17.0](releases/v0.17.0.md)** | 2026-10-26 | 17+ | `@CacheDelta` numeric adjustments, `@CacheTenantId` isolation, `@CacheWatcher`, `@CacheSchemaVersion`, DEFLATE compression, and grouped JDBC `PATCH` |
| **[0.16.0](releases/v0.16.0.md)** | 2026-10-26 | 17+ | `@CachePatch` partial updates, `@CacheTransactional`, opt-in bounded L1 near cache, typed `Columns` metamodel, single-flight, and Micrometer |
| **[0.15.1](releases/v0.15.1.md)** | 2026-10-24 | 17+ | Database-aware column-count validation and chunked code generation up to 4,096 fields |
| **[0.15.0](releases/v0.15.0.md)** | 2026-10-24 | 17+ | Direct length-prefixed codecs, `@CacheSeek` pagination, `@CacheJobHandler`, SHA-256 content-reusing snapshots, and `CLIENT_ONLY` publishers |
| **[0.14.0](releases/v0.14.0.md)** | 2026-10-21 | 17+ | Typed `SnapshotRepository`, Jackson-free `@CacheJsonRecord`, `CLIENT_ONLY`/`WORKER_ONLY` roles, `cachedb_write_fence`, and in-memory test kit |
| **[0.13.0](releases/v0.13.0.md)** | 2026-10-14 | 17+ | Extended `@CacheSourceRecord`, indexed snapshot pagination, atomic `CacheWriteBatch`, pooled SQL sequences, and Redis Cluster adapters |
| **[0.12.0](releases/v0.12.0.md)** | 2026-09-11 | 17+ | Compile-time `@CacheSourceRecord` decoders, generated `SOURCE` constants, parameterized `SnapshotPredicate`, and `SnapshotRelation` builders |
| **[0.11.0](releases/v0.11.0.md)** | 2026-09-10 | 17+ | First-class Oracle Database provider (`ojdbc17`), declarative `SnapshotPlan` engine, `JdbcSchemaDialect`, and runnable Oracle sample |
| **[0.10.1](releases/v0.10.1.md)** | 2026-08-13 | 17+ | Token-free anonymous Maven repository alignment across standalone and embedded samples |
| **[0.10.0](releases/v0.10.0.md)** | 2026-08-13 | 17+ | Anonymous public Maven2 repo, batched MSSQL upserts, compile-ready migration scaffolds, `UUID`/`java.time` codecs, and `cachedb:certify` |
| **[0.9.0](releases/v0.9.0.md)** | 2026-08-13 | 17+ | Compile-time parameter inference, direct `CursorPage<T>` methods, `*CacheDbRoutes` constants, durability helpers, and capacity telemetry |
| **[0.8.0](releases/v0.8.0.md)** | 2026-08-12 | 17+ | Route-bound `CursorPage<T>` cursors, `@CacheRepositoryDefaults`, `CacheMemoryBudget`, typed jobs, and `CacheDurableBatchWriter` |
| **[0.7.1](releases/v0.7.1.md)** | 2026-08-10 | 17+ | Clean `<pluginRepositories>` resolution for `cachedb-maven-plugin:doctor` and published sample POMs |
| **[0.7.0](releases/v0.7.0.md)** | 2026-08-10 | 17+ | Declarative `@CacheRepository`, dedicated Postgres & MSSQL starters, `cachedb-bom`, `cachedb-test`, `cachedb-maven-plugin`, and OpenRewrite recipes |
| **[0.6.0](releases/v0.6.0.md)** | 2026-08-01 | 17+ | `@CacheDomain`, generated `@CacheRelation` & `@CacheProjectionRecord`, `WriteReceipt`, Redis Stream jobs, and Actuator health |
| **[0.5.0](releases/v0.5.0.md)** | 2026-07-17 | 17+ | `@CacheScheduledWarm` multi-pod lease-coordinated warming and incremental cursor-based hot-set reconciliation |
| **[0.4.1](releases/v0.4.1.md)** | 2026-07-15 | 17+ | Backward-compatible Spring Boot `cacheDatabase(...)` auto-configuration factory overload |
| **[0.4.0](releases/v0.4.0.md)** | 2026-07-15 | 17+ | Package-level `GeneratedCacheModule.Scope`, YAML `CachePolicyCatalog`, unified `ProjectionSchema`, and incremental Redis `SCAN` telemetry |
| **[0.3.2](releases/v0.3.2.md)** | 2026-07-14 | 17+ | `BigDecimal` entity & JDBC support, batched `IN` relation loading, bounded async warm queues, and `202 Accepted` sample flows |
| **[0.3.1](releases/v0.3.1.md)** | 2026-07-14 | 17+ | Idempotent handling of equal-or-newer persisted SQL versions during concurrent write-behind `UPSERT` and `DELETE` |
| **[0.3.0](releases/v0.3.0.md)** | 2026-07-14 | 17+ | Version-fenced JDBC hydration, candidate materialization caps, SQL timeouts, per-tenant admission, and lease-protected Redis Functions |
| **[0.2.0](releases/v0.2.0.md)** | 2026-07-02 | 17+ | `registerJdbcBacked(...)`, `CacheWarmPlan`, `ReadThroughConfig`, nullable write-behind fix, and Java 21 annotation-processor support |
| **[0.1.0](releases/v0.1.0.md)** | 2026-06-14 | 17+ | First stable release: Redis-first repositories, compile-time bindings, Migration Planner, multi-pod leases, and PostgreSQL/MSSQL |
| **[0.1.0-beta.4](releases/v0.1.0-beta.4.md)** | 2026-06-14 | 17+ | Shared JDBC storage SPI (`cachedb-storage-jdbc`) and Microsoft SQL Server (`cachedb-storage-mssql`) provider |
| **[0.1.0-beta.3](releases/v0.1.0-beta.3.md)** | 2026-06-04 | 17+ | Route projection contracts, payload-byte tenant quotas, composite hot policies, resumable warm, and PostgreSQL outbox adapter |
| **[0.1.0-beta.2](releases/v0.1.0-beta.2.md)** | 2026-05-19 | 17+ | Interactive Migration Planner: SQL discovery, code scaffolds, dry-run/staging warm, and SQL-vs-CacheDB parity reports |
| **[0.1.0-beta.1](releases/v0.1.0-beta.1.md)** | 2026-04-11 | 17+ | Initial public beta: Redis-first engine, async SQL write-behind, compile-time bindings, ranked projections, and Spring Boot starter |
