# CacheDB Stress, Resilience & Capacity Scenarios

**High-concurrency load generators, read-shape comparisons, restart/crash recovery simulations, and soak runners for CacheDB.**

English | [Türkçe](../tr/cachedb-production-tests/README.md)

> **Looking for application quick-starts?** See the [**CacheDB Root README**](../README.md) or the standalone [**PostgreSQL**](../sample-cache-database-postgresql/README.md), [**SQL Server**](../sample-cache-database-mssql/README.md), and [**Oracle**](../sample-cache-database-oracle/README.md) samples. This module contains opt-in stress, failover, and capacity simulation suites for benchmarking your own infrastructure.

---

## Scenario Overview

| Scenario Runner | What It Evaluates |
| :--- | :--- |
| **E-Commerce Baseline** | Mixed browse, product lookup, cart mutation, inventory reservation, and checkout traffic |
| **API & Read-Shape Comparison** | Object allocation and latency differences between summary projections, bounded previews, and full aggregates |
| **Scale Ladder & 50k TPS Spike** | Campaign/push traffic bursts, hot-SKU contention, and write-behind backpressure |
| **Restart, Crash & Fault Injection** | Process restarts, transient SQL outages, dead-letter queue (DLQ) replay, and tombstone safety |
| **Soak Runner** | Multi-hour memory envelope, backlog stability, and automatic guardrail profile transitions |

All scenario reports are written to `target/cachedb-prodtest-reports/` in Markdown and JSON formats, using temporary `cachedb_prodtest_*` tables.

---

## Running Scenarios Locally

Provide a disposable Redis instance and PostgreSQL database when running end-to-end stress scenarios:

### 1. Baseline E-Commerce Workload

```powershell
mvn -q -pl cachedb-production-tests -am exec:java `
  "-Dexec.mainClass=com.reactor.cachedb.prodtest.scenario.EcommerceProductionScenarioMain" `
  "-Dcachedb.prod.redis.uri=redis://default:welcome1@127.0.0.1:6379" `
  "-Dcachedb.prod.postgres.url=jdbc:postgresql://127.0.0.1:5432/postgres" `
  "-Dcachedb.prod.postgres.user=postgres" `
  "-Dcachedb.prod.postgres.password=postgresql"
```

### 2. Read-Shape & Repository Overhead Comparison (In-Memory)

Compare summary projections vs full entity hydration without external infrastructure:

```powershell
mvn -q -f cachedb-production-tests/pom.xml exec:java `
  "-Dexec.mainClass=com.reactor.cachedb.prodtest.scenario.ReadShapeBenchmarkMain"

mvn -q -f cachedb-production-tests/pom.xml exec:java `
  "-Dexec.mainClass=com.reactor.cachedb.prodtest.scenario.RepositoryRecipeBenchmarkMain"
```

### 3. Scale Ladder & Guardrail Profile Comparison

```powershell
mvn -q -pl cachedb-production-tests -am exec:java `
  "-Dexec.mainClass=com.reactor.cachedb.prodtest.scenario.ScaleLadderBenchmarkMain" `
  "-Dcachedb.prod.scaleLadder=0.10,0.25,0.50,1.0" `
  "-Dcachedb.prod.redis.uri=redis://default:welcome1@127.0.0.1:6379" `
  "-Dcachedb.prod.postgres.url=jdbc:postgresql://127.0.0.1:5432/postgres"
```

### 4. Restart, Crash Replay & Fault Injection

```powershell
mvn -q -pl cachedb-production-tests -am exec:java `
  "-Dexec.mainClass=com.reactor.cachedb.prodtest.scenario.RestartRecoverySuiteMain"

mvn -q -pl cachedb-production-tests -am exec:java `
  "-Dexec.mainClass=com.reactor.cachedb.prodtest.scenario.FaultInjectionMain"
```

---

## Entity Write Semantics Covered

| Entity | Write / Delete Mode | Purpose |
| :--- | :--- | :--- |
| `EcomCustomerEntity` | `LATEST_STATE` | Collapses rapid profile updates to the newest version |
| `EcomInventoryEntity` | `LATEST_STATE` | Coalesces hot-SKU stock updates under flash-sale contention |
| `EcomCartEntity` | `LATEST_STATE` | Treats shopping cart mutations as compact session state |
| `EcomOrderEntity` | `EXACT_SEQUENCE` | Preserves strict ordered transitions for financial order records |

For full runtime tuning options, see [Production Tuning Guide](../docs/production-tuning-guide.md) and [Tuning Parameters](../docs/tuning-parameters.md).
