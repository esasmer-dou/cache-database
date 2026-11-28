# CacheDB Interactive Operations & Load Demo

**Interactive traffic generator, Admin Console (`/cachedb-admin`), and SQL Migration Planner sandbox for CacheDB.**

English | [Türkçe](../tr/cachedb-examples/README.md)

> **Building a new application?** Start with the standalone [**PostgreSQL**](../sample-cache-database-postgresql/README.md), [**SQL Server**](../sample-cache-database-mssql/README.md), or [**Oracle**](../sample-cache-database-oracle/README.md) Spring Boot sample. Use this module when you want an interactive UI to explore traffic profiles, inspect operational guardrails, or rehearse the Migration Planner.

---

## Choose the Right Starting Point

| Goal | Recommended Entry Point |
| :--- | :--- |
| Build a Spring Boot + PostgreSQL service | [PostgreSQL Sample](../sample-cache-database-postgresql/README.md) |
| Build a Spring Boot + SQL Server service | [SQL Server Sample](../sample-cache-database-mssql/README.md) |
| Build a Spring Boot + Oracle service | [Oracle Sample](../sample-cache-database-oracle/README.md) |
| Explore `/cachedb-admin` under live simulated traffic | [Run the Load Demo](#quick-start-spring-boot-load-demo) below |
| Rehearse migrating an existing SQL schema | [Migration Planner Walkthrough](#migration-planner-walkthrough) below |

---

## Quick Start: Spring Boot Load Demo

Start the local Redis + PostgreSQL topology and the interactive Spring Boot demo application with one command from the repository root:

```powershell
./tools/ops/demo/run-spring-boot-load-demo.ps1
```

Once started, open in your browser:

- **Interactive Load Generator:** `http://127.0.0.1:8090/demo-load`
- **CacheDB Admin Dashboard:** `http://127.0.0.1:8090/cachedb-admin`
- **SQL Migration Planner:** `http://127.0.0.1:8090/cachedb-admin/migration-planner`

### Running a Load Session

The demo preconfigures a retail domain (`1,800` customers, `1,400` products, `4,500` carts, `3,600` orders, and `54,000` order lines — `65,300` rows in total):

1. Open `http://127.0.0.1:8090/demo-load` and click **Seed Demo Data**.
2. Start the **`LOW`** traffic profile and observe throughput, L1/Redis hit ratios, and write-behind flush latency in `/cachedb-admin`.
3. Step up to **`MEDIUM`**, and then **`HIGH`** (campaign-hour traffic spike) to watch automatic runtime profile transitions (`STANDARD` -> `BALANCED` -> `AGGRESSIVE`) and memory guardrails in action.

---

## Migration Planner Walkthrough

To practice migrating routes from an existing SQL database without writing code upfront:

1. Open `http://127.0.0.1:8090/cachedb-admin/migration-planner`.
2. Click **Create and seed the demo schema** to populate demo tables and SQL views.
3. Run **Schema Discovery** and select a suggested route (such as customer order timeline).
4. Generate the migration plan and optional Java `@CacheEntity` / `@CacheRepository` scaffold.
5. Run a **Dry-Run Warm** (leaves Redis untouched), followed by a **Staging Warm**.
6. Run **Side-by-Side Comparison** to verify that CacheDB matches SQL row membership and ordering, then download the cutover report.

---

## Standalone Java Mode (Without Spring Boot)

If you want to inspect pure `cachedb-starter` bootstrap outside Spring Boot:

```powershell
mvn -q -pl cachedb-examples -am exec:java `
  "-Dexec.mainClass=com.reactor.cachedb.examples.demo.DemoLoadMain" `
  "-Dcachedb.demo.redisUri=redis://default:welcome1@127.0.0.1:56379" `
  "-Dcachedb.demo.jdbcUrl=jdbc:postgresql://127.0.0.1:55432/postgres" `
  "-Dcachedb.demo.jdbcUser=postgres" `
  "-Dcachedb.demo.jdbcPassword=postgresql"
```

See [`DemoOrderReadModelPatterns.java`](src/main/java/com/cachedb/examples/demo/DemoOrderReadModelPatterns.java) for summary-first projection and bounded relation-preview patterns, and [Tuning Parameters](../docs/tuning-parameters.md) for all configuration properties.

---

## Troubleshooting

| Symptom | Action |
| :--- | :--- |
| Load profile reports missing data | Click **Seed Demo Data** first and wait for completion before starting `LOW` / `MEDIUM` / `HIGH`. |
| Migration Planner lists no route candidates | Click **Create and seed the demo schema**, then run discovery again. |
| Port `8090` is already in use | Stop any previous demo process or override the server port. |
