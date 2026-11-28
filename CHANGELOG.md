# Changelog

All notable changes to `cache-database` will be tracked here.

The format is intentionally simple and release-focused.

## 0.19.1 - 2026-11-28

Maintenance and hardening release on the Java 21 `0.19.x` line with matching binary, source and Javadoc JARs, POMs, checksums and a Maven distribution archive. `RedisFunctionsConfig` retains the `cachedb_v019` (`0.19.0`) Lua library version so rolling upgrades from `0.19.0` require no Function flush. Package availability remains separate from application-specific production cutover.

- Fixed Oracle string keyset pagination under linguistic client locales (such as `tr_TR` where `NLS_SORT=TURKISH` differs from `NLS_COMP=BINARY`) by applying `NLSSORT(..., 'NLS_SORT=BINARY')` across `InitialSqlCleanupPlan`, `JdbcPurgeScanJournal`, `JdbcPurgeFacadeJournal` and `JdbcTenantVersionAllocator`.
- Made virtual-thread pinning JFR test suites portable across OpenJ9/Semeru and HotSpot JDK 21 distributions via reflective `JfrPinningRecorder`, keeping `-Dcachedb.jfr.required=true` fail-closed on HotSpot.
- Added synchronized `StockDashboard` `CountFacetReadModel` sample routes, external integration suites and Postman collections across the PostgreSQL, SQL Server and Oracle standalone samples, plus opt-in local disposable container fixture support (`CACHEDB_ALLOW_LOCAL_DISPOSABLE_FIXTURES=true`).
- Restored automated `push`/`pull_request` CI triggers, `FrameworkPackage` runtime readiness enforcement, Cluster gate registration for `CacheInitialProfileSafetyRedisTest`, cross-platform local/WSL2 test runner (`tools/ci/run-full-tests.ps1`), and standard-runner diagnostic JMH smoke (`tools/ci/run-benchmark-smoke.ps1`).
- Aligned English and Turkish documentation maps, bilateral language links, `V019`..`V019_7` SQL protection migration ordering, `@CacheEncrypted` `|` delimiter rules, and Spring Cache `CachingConfigurer` boundaries.

See [0.19.1 release notes](docs/releases/v0.19.1.md), [upgrade/rollback](docs/upgrading-to-0.19.md),
[release checklist](docs/release-checklist.md) and [Türkçe sürüm notları](tr/docs/releases/v0.19.1.md).

## 0.19.0 - 2026-11-14

Published framework release with binary, source and Javadoc JARs, POMs, checksums
and a Maven distribution archive. Matching artifacts are available through the
public Maven repository and GitHub Packages; see the [release page](https://github.com/esasmer-dou/cache-database/releases/tag/v0.19.0).
Package publication is not application-specific production cutover approval.
The mandatory 2x `rawT4target` was waived by explicit acceptance exception;
it is not a measured 2x improvement. Correctness and isolation contracts remain unchanged.

- **BREAKING:** minimum runtime/compiler target Java 21; source builds require Maven 3.9+. Java 17 applications remain on 0.18.x. Historical artifacts and Java requirements are unchanged.
- Lifecycle-owned virtual-thread execution and blocking-monitor hardening, with finite concurrency and shutdown contracts.
- Opt-in bounded Redis point-read merging; default false, with bounded async FIFO admission even when merging is disabled.
- Server-assisted L1 tracking, readiness/closure safety and mixed-fleet legacy-publication controls.
- Bounded async repository APIs and optional Reactor adapters with explicit caller-context propagation.
- Tenant-aware aggregate/facet Lua paths retaining owner/tombstone/null checks and bounded topology fallback.
- Separate tenant-isolated COUNT/FACET read models with explicit refresh leases, retained snapshots and MISSING/FRESH/STALE states; no implicit SQL fallback or universal speedup claim.
- Dependency-free observations and optional Micrometer/OTel integration with low-cardinality privacy boundaries.
- Artifact-bound paired benchmark/regression tooling with explicit workload and topology limits, not universal performance claims.
- Composite sort/range/seek indexes with guarded rebuild and exact typed fallback for unsafe score domains.
- Optional compile-time Spring Data CRUD, derived queries and bounded complete-selection/bulk-delete semantics.
- Explicit field encryption, resident-set retention and entity-scoped tenant-generation/purge contracts; existing-data onboarding requires application-specific qualification.
- Opt-in synchronous Spring Cache method-value support; asynchronous/reactive annotation results remain unsupported.
- Empty full snapshots initialize owner-checked generation metadata so later content-reuse refreshes can insert, delete or perform a no-op without treating the generation as missing; empty staging avoids an unnecessary Redis pipeline.

See [release contracts](docs/releases/v0.19.0.md), [upgrade/rollback](docs/upgrading-to-0.19.md),
[release checklist](docs/release-checklist.md) and [Türkçe sürüm notları](tr/docs/releases/v0.19.0.md).

## 0.18.1

- Composite-index signatures disable incomplete fast paths until rebuild; existing single-column queries remain available. Index maintenance exposes pending namespaces.
- Causal bulk reads group by Redis Cluster slot; split triples verify versions before reading payloads. Bounded Runnable/Callable/Supplier wrappers capture and restore requirements.
- Soft-TTL refresh executors and reservations belong to one coordinator, start lazily and close with bounded cancellation/termination waiting.
- Independent JDBC regrouping exposes planning counters and bounded first-use logs. Opt-in and same-key order contracts remain unchanged.
- Source/test directories use the established `com/cachedb` layout without changing Java package names or removing tests.
- The full-environment CI gate rejects missing, failed and entirely skipped required suites, including live near-cache methods.
- Tenant aggregate/facet Lua optimization: **Deferred to 0.19.0**. Existing bounded pipelines remain unchanged.
- See [0.18.1 preparation and verification](docs/releases/v0.18.1.md). Existing 0.18.0 release assets remain immutable.

## 0.18.0 - 2026-10-27

- Bulk L1 reads fetch only unique misses while preserving result order and duplicates; soft TTL and sampled frequency protection are optional bounded controls.
- Causal entity tokens require minimum Redis versions and never silently return older SQL data on an unavailable causal payload.
- Indexed scalar aggregation, declarative facets and generated composite exact indexes retain decimal precision and explicit candidate/byte/group limits.
- Tenant-aware atomic batches preflight ownership before mutation; partition and projection windows filter ownership before pagination.
- Mixed JDBC write compaction requires an explicit independent-schema contract; default ordering and same-key causal barriers are preserved.
- See [configuration and upgrade limits](docs/near-cache-facets-indexes.md) and [acceptance status](docs/releases/v0.18.0.md).

## 0.17.0 - 2026-10-26

- Grouped JDBC PATCH batching, bounded Redis predicate resolution and access-ordered L1 with immutable record reuse.
- Declarative numeric deltas, active-set aggregates, explicit tenant scopes and bounded local predicate watchers.
- Optional schema upcasting and threshold compression through the registered entity codec boundary.
- Opt-in snapshot spool compression preserves published JSON, digests and logical byte budgets. Partitioned outbox polling tolerates bounded pre-delivery connection saturation without replaying uncertain delivered work.
- See the [release contracts](docs/releases/v0.17.0.md) for verified tests, topology, consistency, resource and rollout limits.

## 0.16.0 - 2026-10-26

- Added bounded source single-flight, debounced access tracking, sparse index
  metadata, typed columns, and generated direct residual access.
- Added fenced partial updates, post-durability snapshot dirtying, immediate
  local durability signals, explicit/declarative atomic units of work, bounded
  trace propagation, Micrometer timers, and opt-in bounded L1 caching.
- Preserved old constructors and payload contracts; PATCH requires coordinated
  worker upgrades. See the release notes for consistency and transaction limits.

## 0.15.1 - 2026-10-24

### Added

- database-aware table column validation using bounded JDBC capabilities, with Oracle 1000, SQL Server 1024 and PostgreSQL 1600 fallbacks
- a 4096-field payload/projection/index/export ceiling, with chunked generation for wide mutable entities and an explicit JVM record-constructor diagnostic
- early schema/migration/write-shape rejection, including version/deleted columns and oversized single-row statement parameter counts
- bounded, single-call column discovery per table and English/Turkish column-limit guidance

### Compatibility

- Existing payload format and public APIs are retained. Regenerate bindings and upgrade all readers before producing payloads above the published 0.15.0 ceiling.
- Database row-width limits and driver-specific capabilities still apply. Oracle extended mode is never enabled or inferred automatically.

See [upgrade contracts](docs/releases/v0.15.1.md).

## 0.15.0 - 2026-10-24

### Added

- bounded direct entity/projection payload codecs and shared generated metadata maps
- batched hot-set access recording and diff-aware index mutation planning
- snapshot scope/binding shortcuts and generated JSON codec provider resolution
- streaming spool digests and verified reuse without rereading unchanged payloads
- shared JDBC transaction safety and coalesced PostgreSQL conditional write fences
- publisher-only CLIENT_ONLY job auto-configuration and lazy worker/scheduler pools
- compile-time keyset seek declarations and direct method-level job adapters
- inclusive snapshot score ranges and bounded recoverable dirty-root claims
- separated admin inspectors and bounded export collection
- provider-neutral sample scenarios, stock-range/dirty-root REST contracts and EN/TR examples
- isolated Kubernetes source-sync and validation recipes, without Docker-in-Docker
- checksum-verified release artifact promotion to public Maven and GitHub Packages without rebuilding tested JARs

### Fixed

- non-web sample worker processes now explicitly stay alive; a resource-level regression test guards all three provider profiles

See [upgrade contracts](docs/releases/v0.15.0.md).

## 0.14.0 - 2026-10-21

### Added

- typed snapshot lookups with freshness/availability states and bounded, single-generation multi-root reads
- opt-in `@CacheJsonRecord` generated JSON codecs and `cachedb-json` streaming support for Jackson-free typed snapshot preparation/reads, retaining configured Jackson APIs
- partition-local cursor revisions and explicit row-local streaming snapshot preparation
- namespace-sharded Redis Cluster streams and one-retry recovery for missing Redis Functions
- infrastructure-free repository fixtures and generated repositories accepting CacheSession
- lower-allocation fixture sorting and repeatable unit/JMH latency checks that distinguish first use from warmed execution
- bounded direct token output for generated JSON codecs, retaining custom Gson writers and legacy Jackson mappings
- single-buffer UTF-8 output without per-encoder charset setup, verified against JDK bytes including split and malformed surrogate input
- reusable no-op encoder checkpoints without lambda-metafactory bootstrap; artifact-backed cold probes retain JAR hashes and every measured sample
- fail-fast rejection of null entity serialization in test fixtures, before mutation or batch deletion
- CI cold/repeated latency gates with stale-result invalidation and complete sample retention
- bounded single-write/batch durability waiting and configurable client/worker runtime roles
- reusable spool JSON encoding, lower-allocation JDBC rows and virtual-thread-friendly allocation locks
- English and Turkish usage, deployment and compatibility guidance
- release sample exports that respect Git ignore rules and exclude local memory/environment files
- durable SQL version/tombstone fencing across PostgreSQL, SQL Server and Oracle, preventing stale UPSERT resurrection after physical DELETE

### Compatibility

- Existing 0.13.0 public constructors and methods remain available; Java 17 bytecode is retained.
- FULL remains the default role; CLIENT_ONLY requires separate, identically registered workers.
- Namespace-sharded Cluster keys and tagged snapshot prefixes require a coordinated rewarm migration.
- SQL workers require the separate `cachedb_write_fence` metadata migration and a drained upgrade; do not mix unfenced old workers with upgraded workers. See [durable write fences](docs/durable-write-fences.md).
- Streaming preparation is opt-in and does not change existing whole-catalog mapping semantics.
- See [the release notes](docs/releases/v0.14.0.md) for upgrade and evidence boundaries.

## 0.13.0 - 2026-10-14

### Added

- generated decoding for additional scalar types and typed Long/UUID snapshot relations
- bound comparison, range, null and literal-list snapshot predicates
- bounded, indexed snapshot pagination, selected-root refresh and immutable payload reuse
- partitioned outbox consumption with independent checkpoints and per-entity ordering
- atomic Redis write envelopes and one-transaction SQL flushing across supported providers
- pooled allocation of actual SQL sequence values and explicit same-slot Redis Cluster adapters
- English and Turkish API examples, limits and upgrade guidance

### Compatibility

- Existing public constructors and methods remain available; regenerate source bindings.
- Primitive boolean SQL NULL now fails. Use Boolean for nullable columns.
- A zero hotEntityLimit disables admission; use -1 for unbounded count. The default stays 1,000.
- Snapshot and queue records gain components. Review consumer serialization and record patterns.
- Redis batch acceptance is not SQL commit; prepare a separate snapshot namespace before upgrading storage.
- All reactor modules and runnable samples use 0.13.0 without SNAPSHOT.
- Package publication is distinct from production certification; see the release notes for evidence boundaries.

## 0.12.0 - 2026-09-11

### Added

- generated entity SOURCE mappings and @CacheSourceRecord constructor decoders
- parameterized equality, AND/OR and nested IN source selections without Java ID-list round trips
- explicit directional SnapshotRelation sources, sorted lists, membership lookups
  and per-root DTO distribution with defined null, duplicate and empty-input semantics
- compiler diagnostics and PostgreSQL, SQL Server, Oracle and H2 coverage for the new source path
- English and Turkish source/relationship reference with compatibility and migration checks

### Compatibility

- Existing source factories and constructors remain supported. Recompile entity sources
  to obtain SOURCE constants; align the BOM and annotation processor at 0.12.0.
- Publication format, leases, preparation budgets, write-behind and read semantics
  are unchanged. Business eligibility remains explicit application code.

## 0.11.0 - 2026-09-10

### Added

- declarative SnapshotPlan sources, business mapping and scheduled/manual refresh;
  framework-owned spooling, bounded batches, renewable leases and atomic catalog publication
- transaction-consistent snapshot sources for PostgreSQL, SQL Server and Oracle,
  pooled connection state restoration and three-provider integration evidence

- first-class Oracle Database storage and Spring Boot starter modules using
  Oracle JDBC Thin and `ojdbc17`
- version-guarded Oracle batch `MERGE`, guarded delete, duplicate-race recovery,
  outbox checkpointing, multi-pod apply coordination, and provider controls for
  timeouts, isolation, retries, and empty strings
- Oracle migration discovery, bounded warm, parity comparison, Redis memory
  estimation, high-latency and restart evidence, and throughput regression gate
- self-hosted Oracle 19c physical Data Guard evidence with real redo apply,
  broker switchover, forced primary loss, multi-address service-name pool
  recovery, and provider verification after both transitions, followed by
  former-primary reinstatement and final no-gap/zero-lag readiness checks
- a complete Java 21 Oracle REST sample with Docker Compose, Oracle DDL, seed and
  warm routes, Postman collection, and English/Turkish guidance
- provider-contributed JDBC schema dialects for PostgreSQL, SQL Server, Oracle,
  and H2 test environments

### Changed

- bounded JDBC reads resolve the database product explicitly and use
  provider-specific paging, parameter binding, and safe `IN` chunk sizes
- schema create, validation, and migration use provider-specific SQL types,
  identifier casing, and `ALTER TABLE` syntax
- configured schema bootstrap now fails application startup when validation or
  creation reports an issue instead of continuing with a hidden schema error
- release packaging, public Maven repository checks, API compatibility gates,
  readiness workflows, documentation, and sample parity checks cover all three
  providers

### Fixed

- Oracle delayed-network tests now derive the proxy target from the configured
  Easy Connect URL instead of assuming the single-instance test port and service
- migration warm SQL no longer sends a trailing statement terminator through
  Oracle JDBC `PreparedStatement`

### Compatibility

- PostgreSQL and SQL Server APIs remain source compatible
- the new `JdbcStorageProvider.schemaDialect()` method has a default
  implementation for existing third-party providers
- applications that relied on ignored automatic schema-bootstrap failures must
  fix the schema or disable automatic bootstrap explicitly

## 0.10.1 - 2026-08-13

### Fixed

- embedded and standalone sample workflows now use the same anonymous Maven
  repository contract without redundant GitHub Packages permissions or
  credentials
- sample CI verifies that production certification fails closed when route
  coverage and evidence manifests are absent
- public Maven deployment uses the Node 24 generation of the official GitHub
  Pages actions
- current-version documentation, OpenRewrite targets, release packaging, and
  runnable samples consistently reference the immutable `0.10.1` artifacts

### Compatibility

- no runtime or generated public API changed from `0.10.0`
- `0.10.0` remains immutable; `0.10.1` is the distribution and sample-contract
  correction

## 0.10.0 - 2026-08-13

### Added

- compile-ready migration projection records with generated registration hooks,
  selectable direct-column payloads, and partitioned relation loaders
- entity and projection codec support for UUID plus common SQL date/time types
- the `cachedb:certify` Maven gate for commit-bound route, parity, memory,
  failover, canary, and rollback evidence
- an anonymous, immutable Maven2 repository publishing POM, BOM, binary,
  source, Javadoc, SHA-1, and SHA-256 files
- a live SQL Server write-throughput report and regression threshold

### Changed

- SQL Server same-shape upserts use batch update, one locked multi-row version
  probe, and batch insert instead of a per-row update/insert decision loop
- production maturity and go/no-go rules are maintained in one authoritative
  contract; old verdict pages no longer carry independent status claims
- public and sample dependency setup defaults to the anonymous Maven repository;
  GitHub Packages is an optional compatibility mirror
- route coverage evidence must identify the exact application commit,
  environment, owner, timestamp, status, and measured summary

### Compatibility

- runtime and generated API changes are additive
- direct-column migration mappings are generated automatically; computed
  business fields remain explicit because database metadata cannot safely infer
  business transformations
- PostgreSQL and SQL Server remain first-class providers with separate dialect,
  lock, timeout, restart, and performance evidence

## 0.9.0 - 2026-08-13

### Added

- generated `RepositoryRouteRef` companions that carry compile-time route
  identity into warm, coverage, and integration-test APIs without reflection
- cursor continuation helpers that preserve the validated request limit and an
  allocation-bounded `CursorPage.map` operation
- explicit timeout-bounded `saveDurably`, `saveAfterDurably`,
  `deleteDurably`, and `updateHotDurably` single-command helpers
- aggregate HOT route capacity evidence for Actuator, startup logs, and
  bounded-cardinality Micrometer gauges

### Changed

- the annotation processor infers unambiguous predicate, window, limit, lookup,
  warm-target, and warm-row-limit parameter roles while rejecting ambiguity
- strict HOT and bounded SOURCE repository methods may return `CursorPage<T>`
  directly; generated code retains coverage and cursor completion checks
- scoped HOT routes must constrain the same entity field with one `EQ`
  predicate in every query group
- PostgreSQL and MSSQL samples use the shorter generated API, typed route
  references, and immutable `0.9.0` GitHub Packages dependencies

### Compatibility

- the public API delta from `0.8.0` is additive; existing explicit annotation
  attributes and `HotWindow<T>`/`SourceWindow<T>` return types remain valid
- `CursorPage<T>` retains its two-field transport shape: `items` and
  `nextCursor`
- HOT routes remain Redis-only, SOURCE routes remain explicit bounded SQL
  operations, and normal writes remain Redis-first with asynchronous SQL
  durability

### Validation

- the full Maven reactor completed with 318 tests, 0 failures, 0 errors, and 12
  existing environment/profile skips
- PostgreSQL 16 and SQL Server 2022 sample integration profiles passed with
  Redis 8.2.1 through Testcontainers
- public API, reflection-free principles, provider parity, declarative sample,
  README, Turkish documentation, Markdown link, Postman, and package gates pass

## 0.8.0 - 2026-08-12

### Added

- contract-bound keyset cursors and `CursorPage<T>` responses that preserve
  route, scope, sort, and continuation state across HTTP boundaries
- compile-time `@CacheRepositoryDefaults`, named `CacheMemoryBudget` constants,
  typed repository capabilities, route population metadata, and indexed route
  inventory
- definition-first distributed jobs with bounded structured progress and a
  framework-owned durable batch writer with explicit receipt backpressure
- one dry-run, apply, and coverage evidence journey for warm integration tests

### Changed

- generated repository validation now requires explicit disjunction intent and
  resolves repository defaults at compile time with method-level override
  priority
- warm execution uses typed targets, modes, summaries, and commands instead of
  duplicate entity/projection orchestration paths
- PostgreSQL and MSSQL samples use declarative Bean Validation, `CursorPage`,
  typed jobs, readable memory budgets, and the same provider-neutral
  application contract
- Spring Boot diagnostics expose bounded route inventory, capabilities, warm
  state, and job progress without introducing high-cardinality metric tags

### Compatibility

- the public API change is additive; compatibility overloads remain for the
  existing cursor, warm, checkpoint, and distributed-job contracts
- hot routes remain Redis-only and source routes remain explicit, bounded SQL
  operations; no hidden SQL fallback or runtime reflection was introduced

### Validation

- the full Maven reactor, PostgreSQL integration sample, and SQL Server
  integration sample pass with no failures or errors
- public API compatibility, reflection-free principles, provider parity,
  declarative sample boundaries, README, Turkish documentation, Markdown link,
  Postman, release artifact, and whitespace gates pass

## 0.7.1 - 2026-08-10

### Fixed

- consumer POMs now declare the GitHub Packages URL under both
  `repositories` and `pluginRepositories`, allowing
  `cachedb-maven-plugin:doctor` to resolve on a clean Maven runner
- PostgreSQL and MSSQL sample quick starts consume the immutable remote package
  instead of instructing release users to install framework sources locally
- release packaging retains all 16 public binary/source/javadoc artifacts, BOM,
  and module POM files

### Validation

- the failure was reproduced on clean GitHub-hosted sample consumer runners;
  `0.7.1` requires those same remote-package workflows to pass before tagging

## 0.7.0 - 2026-08-10

### Added

- compile-time generated `@CacheRepository` implementations with typed hot, source, warm, query, projection, command, keyset-window, generated-ID, and optimistic-write contracts
- explicit PostgreSQL and MSSQL Spring Boot provider starters, a CacheDB BOM, test kit, Maven doctor plugin, migration recipes, and an optional admin starter
- route coverage, bounded warm verification, source-SQL validation and timeouts, provider identity metrics, and Redis-backed ID and coverage services
- complete hot-window extraction, safe optimistic hot updates, generic repository fragments, and reflection-free generated scheduled-warm adapters

### Changed

- application-facing samples now use repository interfaces instead of generated binding internals
- PostgreSQL-specific runtime classes live in the PostgreSQL provider while deprecated forwarding APIs preserve the previous public signatures
- the public API baseline now covers provider starters, the admin starter, test support, and build tooling
- English and Turkish README surfaces now use a progressive onboarding flow with provider-explicit setup, runnable sample journeys, Redis-versus-SQL contracts, code walkthroughs, tuning decisions, production checklists, and troubleshooting
- generated repositories reuse route metadata, avoid stream allocation in bulk writes, and expose simpler first-page route signatures while preserving keyset pagination

### Compatibility

- compared with the committed `0.6.0` API baseline, 507 signature lines were added and no published method or constructor was removed
- `QueryFilter.in(String, List<Object>)`, the legacy PostgreSQL bootstrap helper, and the previous PostgreSQL class names remain available as deprecated forwarding APIs
- OpenRewrite migration recipes move PostgreSQL users to the explicit provider starter and provider-owned package names

### Validation

- the clean full 20-project reactor produced 283 tests with no failures or errors and 3 explicitly topology-gated skips; dedicated Redis and MSSQL evidence lanes cover those infrastructure-specific contracts
- live Redis 8 plus PostgreSQL, live Redis 8 plus SQL Server, MSSQL pre/post-restart, and listener backend-switch lanes passed
- both standalone sample repositories passed 8 unit tests and 1 live provider integration test against the locally installed framework artifacts
- public API, release artifact, benchmark threshold, documentation link, Turkish documentation, provider parity, 59-request Postman flow, and whitespace gates passed
- README onboarding contracts are enforced in CI, including sample provider starter, demo profile, active/source route, warm, tuning, and production-safety coverage
- framework-principle and sample-architecture gates reject runtime reflection, missing generated metadata reuse, internal API leakage, and checked-in generated sources

## 0.6.0 - 2026-08-01

### Added

- package-level `@CacheDomain` generation for a single declarative application scope and optional Spring configuration
- generated bounded relation loaders, partitioned sorted indexes, projection records, and strict route-level warm contracts
- write receipts, optimistic version checks, durable write dependencies, and SQL durability tracking
- typed Redis Stream jobs with consumer-group failover, abandoned-work claiming, bounded retries, and result/status limits
- Spring Boot Actuator health evidence for Redis, durable SQL, write-behind backlog, dead letters, and recovery state
- layered PostgreSQL and MSSQL sample application services, declarative read models, and distributed warm/seed handlers

### Changed

- generated bindings now own standard relation construction instead of requiring handwritten N+1-prone loaders
- sample controllers delegate to focused application services and use generated projections and relation surfaces
- Redis Function deployment version is `0.4.0` because the write protocol now carries expected-version and dependency metadata
- provider parity checks cover the expanded declarative sample contract

### Fixed

- generated child relation repositories retain the child entity policy instead of inheriting the parent policy
- multi-pod sample jobs no longer depend on node-local Java closures for work that must survive pod loss
- health reporting distinguishes current backlog saturation from historical worker attention signals

### Validation

- full 13-module reactor, integration suite, production suite, public API compatibility, and documentation checks passed locally
- PostgreSQL and MSSQL samples passed unit and live provider integration tests against Redis 8 and their selected SQL provider
- release artifacts include binary, source, and javadoc jars for all public CacheDB modules

## 0.5.0 - 2026-07-17

### Added

- declarative `@CacheScheduledWarm` methods for cron, fixed-delay, and fixed-rate warm plans
- Redis lease ownership, heartbeat renewal, bounded waiter behavior, and cluster-wide successful-cycle deduplication for multi-pod deployments
- incremental cursor-based hot-set reconciliation that physically removes rows and projections rejected by the current active-data policy
- pod-local scheduled-warm telemetry for execution, skip, failure, cursor, full-cycle, missing-payload, and invalid-payload state
- PostgreSQL and MSSQL sample periodic-warm plans plus `/api/warm/schedules` operational endpoints

### Changed

- production coordination evidence now verifies scheduled-warm lease and heartbeat behavior alongside existing multi-instance workers
- stable release bundles now include the Spring Boot, scheduled-warm, and tuning guides in English and Turkish
- public API baseline includes the additive scheduled-warm and reconciliation surfaces

### Fixed

- invalid Redis entity payloads no longer block reconciliation cursor progress
- a failed lease owner does not commit a successful warm marker; another pod can retry the cycle
- reconciliation removes cache state without creating SQL mutations, tombstones, or write-behind commands

### Validation

- full 13-module reactor: 250 tests, 0 failures, 0 errors, and 12 environment-gated skips; the two Redis-gated coordination tests passed in a dedicated live Redis run, while the remaining 10 tests require the live SQL Server profile
- PostgreSQL and MSSQL samples: 8 tests each, including real Redis 8.2.1 and provider Testcontainers integration
- multi-instance production evidence, public API compatibility, Turkish documentation quality, Postman JSON, and release-package checks passed

## 0.4.1 - 2026-07-15

### Fixed

- restored the pre-0.4.0 Spring auto-configuration `cacheDatabase(...)` factory signature as a delegating compatibility overload
- refreshed the committed public API baseline only after proving that the 0.4.x API delta is additive and removes no prior signature

### Validation

- public API comparison reports 66 additive signature lines and zero removed signature lines
- Spring Boot starter and all upstream modules pass after the compatibility overload is restored

## 0.4.0 - 2026-07-15

### Added

- package-level `GeneratedCacheModule.Scope` as the single typed application surface for entity CRUD, named queries, fetch presets, projections, commands, deletes, and warm plans
- declarative per-entity `CachePolicyCatalog` configuration with composite hot policies, customizers, and unknown-entity validation
- `ProjectionSchema` and typed projection rows/codecs so one schema defines Redis serialization and indexed columns
- explicit dry-run, projection-only, and full warm execution helpers

### Changed

- generated package scopes create entity scopes lazily and safely reuse them across concurrent application requests
- generated JDBC registration runs in two phases so every entity keeps its own policy before relation and page loaders are connected
- PostgreSQL and MSSQL samples use one generated domain bean instead of manual repository and policy factories
- sample cache policies are configured in YAML and the JDBC registration source is selected explicitly
- planner key telemetry uses bounded incremental Redis scans instead of full keyspace scans during startup and health sampling
- Spring Boot keeps `metadata-only` as the backward-compatible registration default; JDBC read-through and warm loading require an explicit `source: jdbc`

### Fixed

- package-level generated modules no longer initialize unrelated repositories when a consumer uses only one entity surface
- repository benchmark adapters can use partial/focused sessions without failing on unrelated generated entities
- monitoring history startup no longer blocks on repeated full Redis keyspace scans
- relation loader construction no longer leaks a parent entity policy into a child repository

### Validation

- full 13-module CacheDB reactor passed on Java 21
- 83 integration tests passed against isolated Redis 8 and PostgreSQL, with two explicitly profile-gated MSSQL tests skipped
- all 27 production benchmark, recovery, coordination, fault-injection, and certification tests passed
- PostgreSQL and MSSQL samples passed unit tests plus live provider integration tests against Redis 8 and their selected SQL provider

## 0.3.2 - 2026-07-14

### Added

- `BigDecimal` support in generated entity codecs and JDBC write conversion
- production-contract PostgreSQL and MSSQL samples with entity-specific hot policies, bounded relation batching, asynchronous warm jobs, and strict route limits
- real Redis 8 plus PostgreSQL/SQL Server provider integration tests for the sample command, readiness, warm, foreign-key, and delete contracts
- CI parity gate that prevents provider-neutral sample Java code from drifting between PostgreSQL and MSSQL variants

### Changed

- sample command endpoints return `202 Accepted` and distinguish Redis command acceptance from SQL durability
- child writes use one indexed durable-parent check and return retryable `409` instead of polling request threads
- sample money fields use exact SQL decimal types and `BigDecimal`; archive pagination uses a stable date-and-id cursor
- load tests wait for asynchronous warm jobs to complete before measuring active routes

### Fixed

- relation preview loaders no longer issue one query per parent
- warm jobs can no longer consume unbounded HTTP worker time or queue capacity
- sample delete no longer implies unsafe aggregate cascade behavior
- sample documentation and Postman flows now match the runtime write, warm, cursor, and projection contracts

### Validation

- full CacheDB reactor tests pass on Java 21
- PostgreSQL sample passes unit tests and real Redis/PostgreSQL integration tests
- MSSQL sample passes unit tests and real Redis/SQL Server integration tests

## 0.3.1 - 2026-07-14

### Fixed

- version-guarded SQL flushers now treat an already persisted equal or newer
  version as a durable idempotent/stale no-op instead of a write failure
- MSSQL concurrent same-id upserts and high-volume stale batches no longer
  create poison/retry work when the database already contains newer state
- zero-row outcomes still fail when the durable database state is older than
  the incoming command or otherwise does not satisfy the requested operation

### Validation

- local Docker Redis outage/recovery evidence passed
- live SQL Server provider evidence passed before and after container restart
- PostgreSQL and MSSQL sample consumer builds pull the published package through
  GitHub Packages on clean GitHub runners

## 0.3.0 - 2026-07-14

### Added

- version-aware JDBC source loaders and atomic Redis hydration for warm, read-through, and external-change paths
- bounded query candidate materialization, JDBC read/write timeouts, bounded admin queues, and cross-pod Redis job status
- explicit stale-write and Redis backpressure failure categories
- focused Docker integration coverage for stale hydration, tenant admission races, function deployment, and admin body limits

### Changed

- durable compaction state and entity version fences no longer expire; the durable compaction stream is not trimmed before acknowledgement
- prefix and token indexes are opt-in; broad indexed and degraded-scan candidate sets fail before large JVM materialization
- tenant row and payload admission is serialized per tenant across pods, while cache contention does not reject the durable business write
- repository graphs and owned Redis clients are reused and closed deterministically
- Redis Function deployment is lease-protected, versioned, and rejects same-version source drift or downgrade
- public API additions are backward-compatible: previous config, registry, Redis function, and repository signatures remain as delegating overloads

### Fixed

- stale warm or CDC events cannot overwrite newer Redis state or resurrect a newer tombstone
- zero-row SQL outcomes are no longer acknowledged as successful without checking the persisted version
- partial page/index payload loss no longer returns incomplete query results silently
- rejected admin jobs no longer remain indefinitely visible as queued
- concurrent tenant admission can no longer re-add an entity after its reservation was evicted

## 0.1.0 - 2026-06-14

### Release Status

- first non-beta CacheDB framework release
- core Redis-first data-layer model and default PostgreSQL provider path are
  positioned as stable with explicit production boundaries
- MSSQL remains an explicitly selected beta provider, not a GA provider claim

### Added

- stable release notes at `docs/releases/v0.1.0.md`
- stable release launch kit in English and Turkish
- GitHub Release artifact packaging with non-beta `github-release` label

### Changed

- root and module Maven versions moved from `0.1.0-beta.4` to `0.1.0`
- main onboarding docs now use stable version examples
- release guidance now treats GitHub Release artifact as the selected official
  distribution channel for `v0.1.0`

### Notes

- consuming applications still need route inventory, warm-up, side-by-side
  comparison, Redis memory budget, rollback planning, and environment-specific
  HA evidence before production cutover

## 0.1.0-beta.4 - 2026-06-14

### Added

- explicit storage-provider SPI with shared JDBC support plus PostgreSQL and MSSQL provider modules
- `cachedb-storage-mssql` beta provider with `MssqlWriteBehindFlusher`, `MssqlDatabaseDialect`, `MssqlFailureClassifier`, and `MssqlOutboxExternalChangeFeedAdapter`
- live MSSQL provider evidence lane covering write-behind, outbox checkpointing, migration SQL smoke, multi-pod apply-runner locking, and SQL Server restart/reconnect behavior
- release bundle support for `cachedb-storage-jdbc` and `cachedb-storage-mssql` artifacts

### Changed

- documentation now describes CacheDB as Redis-first with a selected durable SQL provider instead of PostgreSQL-only
- public beta release guidance now positions PostgreSQL as the default provider and MSSQL as an explicit beta provider
- publish tooling defaults to `main` instead of creating a `codex/*` release branch
- root Maven description now uses provider-neutral durable SQL wording

### Fixed

- package generation no longer omits the JDBC/MSSQL storage artifacts needed by MSSQL beta users
- remaining PostgreSQL-only wording in English and Turkish user documentation was replaced with provider-aware language

## 0.1.0-beta.3 - 2026-06-04

### Added

- production scenario certification lane for strict projection contracts, tenant quota, payload-level memory accounting, and PostgreSQL outbox polling
- concrete `PostgresOutboxExternalChangeFeedAdapter` with checkpointed polling for outbox/CDC migration paths
- route-level cache contracts with tenant quota context for production hot routes
- composite hot policy model for count, time, state, and custom predicate admission rules
- migration warm checkpoint/resume support and Redis memory calibration output
- cache admission telemetry surfaced through storage performance snapshots

### Changed

- tenant memory budget now counts measured Redis entity payload bytes instead of only tenant tracking keys
- production evidence workflow now runs against explicit Redis/PostgreSQL service containers
- read-shape benchmark gates now keep structural materialization checks authoritative and avoid failing on unstable microbenchmark fastest-shape noise
- English and Turkish production recipes now document route contracts, payload-level tenant budget, and concrete outbox adapter usage

### Fixed

- tenant quota accounting no longer double-counts repeated writes of the same entity
- warm batch hydration now carries tenant columns and payload estimates into admission tracking
- release bundle script now copies release notes for the selected version instead of a hard-coded beta note

## 0.1.0-beta.2 - 2026-05-19

### Added

- migration planner schema discovery for PostgreSQL tables, primary keys, foreign keys, sort candidates, and route suggestions
- migration planner scaffold generation for `@CacheEntity`, relation loader, projection support, and generated binding usage
- dry-run and staging warm execution for selected Redis hot windows
- side-by-side PostgreSQL vs CacheDB comparison with parity, latency, route-label, and readiness assessment
- downloadable migration report content with cutover action plan, blockers, rollback notes, and coverage guidance
- admin UI category map with simpler navigation for health, operations, migrations, projections, runtime, and evidence
- richer English and Turkish onboarding docs with use-case driven setup guidance

### Changed

- migration planner UX now favors discovery-first route selection and clearer step-by-step execution
- relation-heavy and global sorted guidance now points users toward projection/read-model and ranked projection paths earlier
- demo documentation now describes exact button order for load testing, demo schema bootstrap, warm, compare, and report download
- Spring Boot starter docs now clarify when `spring-boot-starter-jdbc` is required and when an existing JPA `DataSource` is enough

### Fixed

- migration comparison can use registered projection routes instead of falling back to full entity routes for projection-required shapes
- migration warm and comparison paths surface clearer errors when selected entities are not registered
- Turkish docs were cleaned across the main onboarding path for clearer wording and correct Turkish characters

## 0.1.0-beta.1 - 2026-04-11

### Added

- official production evidence workflow and coordination evidence lane
- compile-time generated domain-module ergonomics and zero-glue starter registration
- ranked projection benchmark and multi-instance coordination smoke evidence
- public-beta repo hygiene package, release checklist, and community templates

### Changed

- relation-heavy read recipes now favor summary/detail and ranked projection paths
- Kubernetes-style runtime coordination now uses instance-aware consumer names and leader leases for singleton-style loops

### Notes

- `cache-database` is currently positioned for public beta, not GA
- projection/read-model discipline remains part of the intended production design
