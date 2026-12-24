# CacheDB Documentation Map

Turkish version: [tr/DOKUMAN_HARITASI.md](tr/DOKUMAN_HARITASI.md)

This page is the entry point for CacheDB documentation. It is organized by the
questions a new user or technical lead is likely to ask.

## 1.0.0 Release

`1.0.0` opens the SemVer `1.x` stability line on Java 21 with a Feature & Performance Freeze (`1.0.x` ships bug/reliability/security fixes only). Start with the [v1.0.0 Release Notes](docs/releases/v1.0.0.md), [Observability & Sizing Pack](docs/observability/README.md), [Maven Central Publishing Guide](docs/maven-central-publishing.md), and [Release History](docs/release-history.md).

## First-Time Reader Path

Read in this order:

1. [README](README.md)
2. Run the [PostgreSQL](sample-cache-database-postgresql/README.md), [SQL Server](sample-cache-database-mssql/README.md), or [Oracle](sample-cache-database-oracle/README.md) sample
3. [Getting Started](docs/getting-started.md)
4. [Declarative Repositories](docs/declarative-repositories.md)
5. [Concepts and Assumptions](docs/concepts-and-assumptions.md)
6. [Use Case Examples](docs/use-case-examples.md)
7. [Production Tuning Guide](docs/production-tuning-guide.md)

These seven documents should be enough for a new team to understand what CacheDB
is, how it is installed, how relation/projection decisions are made, and how
production tuning should be approached.

## Pick A Document By Question

For bulk L1 reads, soft TTL, causal tokens, facets and composite indexes, see
[Near Cache, Facets and Composite Indexes](docs/near-cache-facets-indexes.md).

| Question | Document |
| --- | --- |
| What is CacheDB, and what is it not? | [README](README.md) |
| How do I upgrade safely to 0.19.0 and Java 21? | [Upgrading to CacheDB 0.19.0](docs/upgrading-to-0.19.md) and [v0.19.0 Release Notes](docs/releases/v0.19.0.md) |
| How do virtual threads and carrier-pinning safeguards work? | [Java 21 and Virtual-Thread Readiness](docs/virtual-thread-readiness.md) |
| How do I coalesce concurrent Redis point misses safely? | [Bounded Redis Point Reads](docs/redis-read-coalescing.md) and [Point-Read Configuration](docs/redis-point-read-configuration.md) |
| How do I configure server-assisted L1 tracking and invalidation? | [Server-Assisted Near-Cache Invalidation](docs/server-assisted-invalidation.md) and [Tracking Configuration](docs/near-cache-tracking-configuration.md) |
| How do I use bounded async or Reactor APIs? | [Bounded Async and Reactor APIs](docs/async-reactor.md), [Redis Native Async Reads](docs/redis-native-async.md), and [Generated Repository Async Access](docs/generated-repository-async.md) |
| How do tenant COUNT/FACET queries and explicit read models work? | [Redis Aggregation and Facets](docs/redis-aggregation.md) and [COUNT/FACET Read Models](docs/count-facet-read-model.md) |
| How do I wire Micrometer or OpenTelemetry observations? | [Cache Observations and Tracing](docs/cache-observation.md) and [Grafana/Prometheus Pack & Capacity Sizing](docs/observability/README.md) |
| How are Redis JMH benchmarks and acceptance thresholds evaluated? | [Redis Performance Benchmarks](docs/performance-benchmarks.md) |
| How do composite sort/range/seek indexes and rebuild fences work? | [Composite Range Indexes](docs/composite-range-indexes.md) and [Standalone Index Snapshots](docs/redis-standalone-index-snapshots.md) |
| How do I migrate or use compile-time Spring Data repositories? | [Spring Data Migration](docs/spring-data-migration.md) and [Declarative Data Controls](docs/declarative-data-controls.md) |
| How do I use the synchronous Spring Cache adapter? | [Spring Cache Adapter](docs/spring-cache.md) |
| How do field encryption, key rotation, and resident re-encryption work? | [Bounded Field Encryption](docs/field-encryption.md), [Encrypted Codecs](docs/encrypted-codecs.md), [Encrypted Storage](docs/encrypted-storage.md), and [Redis Re-encryption](docs/redis-reencryption.md) |
| How do resident retention and entity-scoped tenant purge work? | [Bounded Retention](docs/retention.md), [Entity-Scoped Tenant Data Protection](docs/tenant-data-protection.md), and [Initial Source Bootstrap](docs/initial-source-bootstrap.md) |
| How are Redis Functions upgraded side-by-side without downtime? | [Redis Functions Upgrade](docs/redis-functions-upgrade.md) and [Hot-Path Controls](docs/hot-path-controls.md) |
| How do I run a complete REST API sample? | [PostgreSQL](sample-cache-database-postgresql/README.md), [SQL Server](sample-cache-database-mssql/README.md), or [Oracle](sample-cache-database-oracle/README.md) |
| How do I add it to a new project? | [Getting Started](docs/getting-started.md) |
| How do I declare hot, source, warm, and command routes? | [Declarative Repositories](docs/declarative-repositories.md) |
| Where are release history and publication boundaries? | [Release History](docs/release-history.md) |
| How are wide entities and SQL column limits checked? | [Database-Aware Column Limits](docs/schema-column-limits.md) |
| How do I simplify snapshot sources and relationships? | [Source reference](docs/snapshot-source-reference.md) |
| How do I use typed snapshots, client/worker roles and infrastructure-free tests in 0.14.0? | [Typed Snapshots, Runtime Roles and Consumer Tests](docs/typed-snapshots-runtime-testing.md) |
| Do I need the Spring Boot JDBC starter? | [Spring Boot Starter](docs/spring-boot-starter.md) |
| What are entity, relation, projection, and route contract? | [Concepts and Assumptions](docs/concepts-and-assumptions.md) |
| How do insert, read, update, and delete work? | [Use Case Examples](docs/use-case-examples.md) |
| How do I model customer-order, invoice-payment, stock, or ticket cases? | [Use Case Examples](docs/use-case-examples.md) |
| How do I speed up relation-heavy screens? | [Production Recipes](docs/production-recipes.md) |
| How do I control Redis memory? | [Production Tuning Guide](docs/production-tuning-guide.md) |
| How do I refresh and reconcile a hot set periodically across multiple pods? | [Scheduled Warm and Hot-Set Reconciliation](docs/scheduled-warm.md) |
| Where are all config properties? | [Tuning Parameters](docs/tuning-parameters.md) |
| How do I migrate an existing SQL database + ORM app? | [Migration Planner](docs/migration-planner.md) |
| How do I keep Redis fresh when the source database changes outside CacheDB? | [Outbox and CDC Apply Runner](docs/outbox-cdc-apply-runner.md) |
| Can CacheDB support MSSQL or another SQL database? | [Database Provider SPI Direction](docs/database-provider-spi.md) |
| How do I use Oracle Database safely? | [Oracle Provider](docs/oracle-provider.md) |
| How do I prove Oracle Data Guard role-transition recovery? | [Oracle Provider: Local physical Data Guard lane](docs/oracle-provider.md#local-physical-data-guard-lane) |
| What must be proven before production? | [Production Readiness Contract](PRODUCTION_GA_CRITERIA.md) |
| How does an application prove cutover readiness? | [Production Certification](docs/production-certification.md) |
| Stable release or application-specific production boundary? | [Production Readiness Contract](PRODUCTION_GA_CRITERIA.md) and [Stable Release Launch Kit](docs/stable-release-launch-kit.md) |
| How do I decide whether a GA release can ship? | [Production GA Release Runbook](docs/production-ga-release-runbook.md) |
| How do I cut a release? | [Release Flow](docs/release-flow.md) |
| What is missing for Maven Central? | [Maven Central Publishing Guide](docs/maven-central-publishing.md) and [Maven Central Publish Checklist](docs/maven-central-publish-checklist.md) |

## By Reader Type

### Application Developer

Start with:

- [Getting Started](docs/getting-started.md)
- [PostgreSQL](sample-cache-database-postgresql/README.md), [SQL Server](sample-cache-database-mssql/README.md), or [Oracle](sample-cache-database-oracle/README.md) sample
- [Use Case Examples](docs/use-case-examples.md)
- [Spring Boot Starter](docs/spring-boot-starter.md)

Goal: write entities, use repositories, and understand relation vs projection.

### Technical Lead Or Architect

Start with:

- [Concepts and Assumptions](docs/concepts-and-assumptions.md)
- [ORM Alternative Guide](docs/orm-alternative.md)
- [Production Recipes](docs/production-recipes.md)
- [Production Tuning Guide](docs/production-tuning-guide.md)

Goal: decide which routes fit CacheDB, where projection is mandatory, and what
the production risks are.

### Platform Or SRE Team

Start with:

- [Tuning Parameters](docs/tuning-parameters.md)
- [Production Readiness Contract](PRODUCTION_GA_CRITERIA.md)
- [Production Certification](docs/production-certification.md)
- [Production Evidence Guide](docs/production-test-report.md)

Goal: understand Redis, durable SQL providers, workers, leader lease, failover,
CI evidence, and observability boundaries.

For a 0.14.0 worker upgrade, read [Durable Write Fences](docs/durable-write-fences.md)
before deploying the SQL migration.

### Team Migrating From An Existing ORM

Start with:

- [Migration Planner](docs/migration-planner.md)
- [Outbox and CDC Apply Runner](docs/outbox-cdc-apply-runner.md)
- [Use Case Examples](docs/use-case-examples.md)
- [Production Recipes](docs/production-recipes.md)
- [Production Tuning Guide](docs/production-tuning-guide.md)

Goal: discover source-database schema, choose hot routes, produce Redis warm
plans, compare against the source-database baseline, and make cutover decisions
with evidence.

## Document Roles

| Document | Role |
| --- | --- |
| [README](README.md) | Product positioning and first decision gate |
| [Getting Started](docs/getting-started.md) | First working setup |
| [Declarative Repositories](docs/declarative-repositories.md) | Preferred repository-first API, route contracts, warm, commands, tests, and migration |
| [Concepts and Assumptions](docs/concepts-and-assumptions.md) | Definitions, assumptions, and design boundaries |
| [Use Case Examples](docs/use-case-examples.md) | Real entity, query, update, delete, projection, and dashboard examples |
| [Production Tuning Guide](docs/production-tuning-guide.md) | Redis memory, hot policy, route contract, write-behind, Kubernetes tuning |
| [Tuning Parameters](docs/tuning-parameters.md) | Property reference and defaults |
| [Migration Planner](docs/migration-planner.md) | Migration flow from existing SQL database systems |
| [Outbox and CDC Apply Runner](docs/outbox-cdc-apply-runner.md) | External database changes, outbox/CDC events, cache-only apply behavior |
| [Scheduled Warm and Hot-Set Reconciliation](docs/scheduled-warm.md) | Declarative periodic warm, Redis lease, bounded waiting, and incremental cache cleanup |
| [Database Provider SPI](docs/database-provider-spi.md) | Storage provider boundary for PostgreSQL, MSSQL, and Oracle Database |
| [Oracle Provider](docs/oracle-provider.md) | Oracle dependency, value, write, outbox, tuning, and evidence contract |
| [Production Recipes](docs/production-recipes.md) | BEST/ACCEPTABLE/ANTI-PATTERN production usage patterns |
| [Architecture](docs/architecture.md) | Internal architecture, data flow, registry, relation loading |
| [Production Evidence Guide](docs/production-test-report.md) | Reproducible test lanes, report locations, and evidence boundaries |
| [Production Readiness Contract](PRODUCTION_GA_CRITERIA.md) | Single current maturity and go/no-go contract |
| [Production Certification](docs/production-certification.md) | Consumer application route, parity, memory, failover, canary, and rollback gate |
| [Production GA Release Runbook](docs/production-ga-release-runbook.md) | Hard go/no-go flow for stable GA releases |
| [Upgrading to CacheDB 0.19.0](docs/upgrading-to-0.19.md) | Java 21 migration, opt-in feature review, SQL protection DDL (`V019`..`V019_7`), and rollback boundaries |
| [Java 21 and Virtual-Thread Readiness](docs/virtual-thread-readiness.md) | Lifecycle-owned virtual threads, monitor-free hot paths, and JFR carrier-pinning verification |
| [Bounded Redis Point Reads](docs/redis-read-coalescing.md) | Opt-in point-read miss coalescing, memory reservations, and latency trade-offs |
| [Redis Point-Read Configuration](docs/redis-point-read-configuration.md) | Runtime and Spring properties for point-read coalescing and in-flight limits |
| [Server-Assisted Near-Cache Invalidation](docs/server-assisted-invalidation.md) | Redis `CLIENT TRACKING` L1 invalidation, Cluster readiness, and mixed-fleet publication safety |
| [Near-Cache Tracking Configuration](docs/near-cache-tracking-configuration.md) | Configuration properties and ACL requirements for L1 tracking modes |
| [Bounded Async and Reactor APIs](docs/async-reactor.md) | Async repository contracts, concurrency gates, context propagation, and optional `cachedb-reactor` |
| [Redis Native Async Reads](docs/redis-native-async.md) | Non-offloaded native async point and windowed bulk read execution |
| [Generated Repository Async Access](docs/generated-repository-async.md) | Compile-time generated `*Async` methods and error/cancellation contracts |
| [Redis Aggregation and Facets](docs/redis-aggregation.md) | Tenant-isolated `COUNT` and `FACET` Lua execution, ownership checks, and Cluster fallback |
| [COUNT/FACET Read Models](docs/count-facet-read-model.md) | Explicit lease-refreshed aggregate/facet read models with `MISSING`/`FRESH`/`STALE` states |
| [Cache Observations and Tracing](docs/cache-observation.md) | Zero-dependency observation hooks plus optional Micrometer/OpenTelemetry integration |
| [Redis Performance Benchmarks](docs/performance-benchmarks.md) | Paired JMH benchmark methodology, candidate ratios, raw T4 exception, and smoke tooling |
| [Composite Range Indexes](docs/composite-range-indexes.md) | Sorted composite indexes, Long53 score guards, fenced rebuilds, and exact residual evaluation |
| [Standalone Redis Index Snapshots](docs/redis-standalone-index-snapshots.md) | Standalone index snapshot consistency and pipeline contracts |
| [Spring Data Migration](docs/spring-data-migration.md) | Optional compile-time Spring Data CRUD, derived queries, capacity bounds, and bulk delete |
| [Declarative Data Controls](docs/declarative-data-controls.md) | Route-level declarative data controls, query capacity, and admission fences |
| [Hot-Path Controls](docs/hot-path-controls.md) | Active-set guardrails, hot-entity limits, and runtime profile behavior |
| [Bounded Runtime Operations](docs/bounded-runtime-operations.md) | Operational limits for bulk L1, soft-TTL refresh, causal tokens, and JDBC regrouping |
| [Redis Functions Upgrade](docs/redis-functions-upgrade.md) | Side-by-side versioned Redis Function libraries (`cachedb_v019`) and rolling upgrade rules |
| [Spring Cache Adapter](docs/spring-cache.md) | Opt-in synchronous `@Cacheable`/`@CachePut`/`@CacheEvict` with zero-RTT L1 and generation fencing |
| [Bounded Field Encryption](docs/field-encryption.md) | JCA `AES/GCM` `@CacheEncrypted` envelopes, AAD framing (`|` exclusion), and blind indexes |
| [Generated Encrypted Codecs and Queued Writes](docs/encrypted-codecs.md) | Compile-time encrypted codecs, `REDIS_ONLY` vs `REDIS_AND_SOURCE`, and stream/DLQ safety |
| [Encrypted Storage Boundaries](docs/encrypted-storage.md) | Cryptographic scope boundaries across Redis, SQL, backups, replicas, and logs |
| [Bounded Redis Resident Re-encryption](docs/redis-reencryption.md) | Key rotation and bounded online re-encryption of resident Redis payloads |
| [Bounded Retention](docs/retention.md) | Resident-set TTL/age retention sweeps (`EVICT_CACHE` vs `DELETE`) |
| [Entity-Scoped Tenant Data Protection](docs/tenant-data-protection.md) | Restartable `purgeTenant`, durable guards, `reenableEmptyTenant`, and SQL `V019`..`V019_7` |
| [Initial Source Bootstrap](docs/initial-source-bootstrap.md) | Bounded first-time population (`CacheInitialNamespace`) for protected standalone namespaces |
| [Existing-Identity Ownership Preparation](docs/source-owner-onboarding.md) | Administrative ownership inventory preparation before opening protected admission |
| [Tenant Generation Runtime Contracts](docs/tenant-generation-runtime.md) | Generation epochs, replay rejection, and durable highwater invariants |
| [Tenant Producer Lifecycle](docs/tenant-producer-lifecycle.md) | Producer registration, lease renewal, and fence drain semantics |
| [Tenant Protection Components](docs/tenant-protection-components.md) | Guards, journals, participants, and bounded fresh identity/version allocators |
| [Tenant Read Fencing](docs/tenant-read-fencing.md) | Distributed L1/read/fill route fencing during purge and bootstrap transitions |
| [Explicit Tenant Runtime Enrollment](docs/tenant-runtime-enrollment.md) | Multi-runtime roster registration and coverage verification |
| [Declarative Snapshot Projections](docs/snapshot-projections.md) | Declarative `SnapshotPlan` refresh, spooling, leases, and atomic catalog publication |
| [Snapshot Sources and Relationships](docs/snapshot-source-reference.md) | Typed `@CacheSourceRecord` bindings, `SnapshotPredicate`, and `SnapshotRelation` |
| [Typed Snapshots, Runtime Roles and Consumer Tests](docs/typed-snapshots-runtime-testing.md) | `SnapshotRepository`, `CLIENT_ONLY`/`WORKER_ONLY`, and `InMemoryCacheRepository` |
| [Near Cache, Facets and Composite Indexes](docs/near-cache-facets-indexes.md) | Bulk L1, soft-TTL, causal reads, grouped facets, and composite index overview |
| [Durable Write Fences](docs/durable-write-fences.md) | Persistent SQL entity/tombstone version fences across worker restarts |
| [Database-Aware Column Limits](docs/schema-column-limits.md) | Provider-aware identifier, parameter, and column width validation |
| [Release History](docs/release-history.md) | Version timeline and publication status summary |
| [v0.19.6 Release Notes](docs/releases/v0.19.6.md) | Compact write-behind FCALLs, batched Cluster compaction, zero-write query planner, score-bounded ZSET scans, SQL provider/warm tuning, batched async bulk reads, and pipelined evictions |
| [v0.19.5 Release Notes](docs/releases/v0.19.5.md) | Raw `byte[]` binary Redis wire transport, zero-GC native off-heap ring-slab L1 tier, single-RTT atomic Lua tenant quota, adaptive write coalescer, compact binary write-behind streams, and virtual-thread codec scratch pools |
| [v0.19.4 Release Notes](docs/releases/v0.19.4.md) | Lock-free registry, direct JDBC `ResultSet` hydration, decoded-only L1 near cache, zero-CAS binary codecs, query planning RTT cuts, batched SQL/tenant guards, and binary `SnapshotSpool` |
| [v0.19.3 Release Notes](docs/releases/v0.19.3.md) | Custom Jedis subclass `eval` compatibility with `EVALSHA` and single-pass `@CacheEncrypted` `~E1:` resident envelope preservation |
| [v0.19.2 Release Notes](docs/releases/v0.19.2.md) | Compact `BINARY_V2` wire codecs, lock-free L1 near cache & telemetry, pooled compression & encryption, lazy keyset cursors, and batched Redis/JDBC I/O |
| [v0.19.1 Release Notes](docs/releases/v0.19.1.md) | Oracle `NLSSORT=BINARY` keyset pagination fix, OpenJ9/HotSpot JFR portability, three-provider `StockDashboard` samples, and CI/documentation hardening |
| [v0.19.0 Release Notes](docs/releases/v0.19.0.md) | Java 21 baseline, virtual threads, coalescing, L1 tracking, async/Reactor, Spring Data/Cache, encryption, retention, and tenant purge |
| [v0.18.1 Release Notes](docs/releases/v0.18.1.md) | Composite schema guards, per-slot causal reads, runtime refresh pools, and Java 17 maintenance baseline |
| [v0.18.0 Release Notes](docs/releases/v0.18.0.md) | Bulk L1, soft-TTL refresh, causal tokens, tenant batches, facets, and composite indexes |
| [v0.17.0 Release Notes](docs/releases/v0.17.0.md) | Jackson-free generated JSON codecs, strict cold/warm latency gates, and zero-reflection payloads |
| [v0.16.0 Release Notes](docs/releases/v0.16.0.md) | Tenant isolation, schema upcasting, payload compression, and watcher enhancements |
| [v0.15.1 Release Notes](docs/releases/v0.15.1.md) | Patch hardening for snapshot cursor isolation and provider packaging |
| [v0.15.0 Release Notes](docs/releases/v0.15.0.md) | Numeric deltas, conditional mutations, and active-set operational controls |
| [v0.14.0 Release Notes](docs/releases/v0.14.0.md) | Typed snapshots, client/worker runtime roles, durable write fences, and in-memory test kit |
| [v0.13.0 Release Notes](docs/releases/v0.13.0.md) | Extended scalar source types, snapshot pagination, partitioned outbox, atomic write batches, pooled SQL sequences, and Redis Cluster adapters |
| [v0.12.0 Release Notes](docs/releases/v0.12.0.md) | Compile-time `@CacheSourceRecord` decoders and parameterized snapshot predicates |
| [v0.11.0 Release Notes](docs/releases/v0.11.0.md) | First-class Oracle provider, provider-aware schema DDL, live evidence, and runnable Oracle sample |
| [v0.10.1 Release Notes](docs/releases/v0.10.1.md) | Anonymous sample dependency parity and fail-closed consumer certification |
| [v0.10.0 Release Notes](docs/releases/v0.10.0.md) | Compile-ready migration projections, SQL Server batched writes, application certification, and anonymous Maven distribution |
| [v0.9.0 Release Notes](docs/releases/v0.9.0.md) | Compile-time inference, direct cursor pages, typed route references, route capacity evidence, and explicit durability helpers |
| [v0.8.0 Release Notes](docs/releases/v0.8.0.md) | Contract-bound cursors, repository defaults, typed warm/jobs, durable batches, and provider-equivalent samples |
| [v0.7.1 Release Notes](docs/releases/v0.7.1.md) | Clean-runner Maven plugin resolution and immutable sample consumption |
| [v0.7.0 Release Notes](docs/releases/v0.7.0.md) | Declarative repositories, explicit route coverage, safe updates, compile-time scheduled warm, test tooling, and provider-equivalent samples |
| [v0.6.0 Release Notes](docs/releases/v0.6.0.md) | Declarative domain, generated relations/projections/routes, durable jobs, and upgrade notes |
| [v0.5.0 Release Notes](docs/releases/v0.5.0.md) | Scheduled warm, reconciliation, validation evidence, and production boundaries |
| [Stable Release Launch Kit](docs/stable-release-launch-kit.md) | GitHub description, release message, stable release positioning |
| [Public Beta Launch Kit](docs/public-beta-launch-kit.md) | Historical public beta release positioning |
| [Release Checklist](docs/release-checklist.md) | Release readiness checklist |

## Documentation Quality Rule

Documentation should be treated as part of the product.

Rules:

- Avoid marketing claims that are not supported by evidence.
- Keep public docs aligned with actual implemented behavior.
- Explain production constraints directly.
- Keep code examples compile-oriented and consistent with annotation rules.
- Keep English and Turkish documentation aligned in structure and meaning.
- Do not add future roadmap promises to user-facing docs unless explicitly
  marked as non-GA or planned work.
