# Observability Pack, Capacity Sizing & Schema Evolution

[Türkçe rehber](../../tr/docs/gozlemlenebilirlik-panolari.md)

This directory ships production-ready observability artifacts validated automatically against CacheDB's real Micrometer meters (`ObservabilityArtifactsContractTest`):

- **Grafana dashboard:** [grafana-cachedb-overview.json](grafana-cachedb-overview.json)
- **Prometheus alert rules:** [prometheus-cachedb-alerts.yml](prometheus-cachedb-alerts.yml)

---

## 1. Quick Setup (2 Minutes)

### Spring Boot Actuator configuration

```yaml
management:
  endpoints:
    web:
      exposure:
        include: health,info,prometheus,cachedb
  metrics:
    tags:
      application: ${spring.application.name}
    distribution:
      percentiles-histogram:
        cachedb.operation: true
      slo:
        cachedb.operation: 1ms,5ms,10ms,25ms,50ms,100ms,250ms
```

### Importing into Grafana & Prometheus

1. **Grafana:** Open **Dashboards -> Import -> Upload dashboard JSON file**, select `docs/observability/grafana-cachedb-overview.json`, and bind the `Prometheus` datasource variable.
2. **Prometheus / AlertManager:** Add `docs/observability/prometheus-cachedb-alerts.yml` under `rule_files:` in `prometheus.yml` (or copy the `groups:` block into a `PrometheusRule` CRD in Kubernetes).

### Verified Metric Catalog

| Prometheus Metric | Micrometer Meter | Purpose |
|---|---|---|
| `cachedb_operation_seconds_{count,sum,bucket}` | `cachedb.operation` | End-to-end RPS and latency by tier (`L1`, `REDIS`, `SOURCE`) and outcome |
| `cachedb_redis_read_latency_seconds_{count,sum}` | `cachedb.redis.read.latency` | Mean Redis read duration |
| `cachedb_redis_write_latency_seconds_{count,sum}` | `cachedb.redis.write.latency` | Mean Redis write / Lua function duration |
| `cachedb_sql_flush_latency_seconds_{count,sum}` | `cachedb.sql.flush.latency` | Mean RDBMS write-behind batch flush duration |
| `cachedb_writebehind_backlog` | `cachedb.writebehind.backlog` | Pending write-behind queue depth |
| `cachedb_writebehind_flushed_total` | `cachedb.writebehind.flushed` | Total SQL-flushed mutations |
| `cachedb_writebehind_deadletter_total` | `cachedb.writebehind.deadletter` | Dead-lettered mutations (must stay 0) |
| `cachedb_nearcache_ready`, `cachedb_nearcache_tracking_ready` | `cachedb.nearcache.*` | L1 invalidation & RESP3 tracking health |
| `cachedb_redis_read_coalescing_*` | `cachedb.redis.read.coalescing.*` | Micro-batch read coalescing efficiency |
| `cachedb_redis_memory_used_bytes` | `cachedb.redis.memory.used.bytes` | Observed Redis memory vs declared HOT budget |
| `cachedb_projection_lag_milliseconds`, `cachedb_projection_pending` | `cachedb.projection.*` | Async projection freshness |

---

## 2. Redis Memory & Write-Behind Capacity Sizing

Sizing reference assuming **1 KB raw JSON entity** (~360 B encoded with CacheDB's default `BINARY_V2` wire codec, ~64% payload reduction), 2 secondary indexed columns, and 30% headroom for Redis key overhead + write-behind compaction buffer:

| Active Dataset Size | Recommended Hot-Window Strategy | Estimated Redis RAM (`BINARY_V2` + 2 Indexes) | Suggested L1 Near-Cache Budget / Pod | Write-Behind Flush Batch & Workers |
|---|---|---:|---:|---|
| **1M rows** (100% hot) | Full hot or 30-day rolling window | **~0.9–1.2 GB** | 64–128 MB (10k–50k entries) | Batch 128–256, 1–2 worker threads |
| **10M rows** (20% hot = 2M) | Bounded hot window (`hotEntityLimit` + TTL) | **~1.8–2.4 GB** | 128–256 MB (50k entries) | Batch 256, 2–4 worker threads |
| **10M rows** (100% hot) | Redis Cluster (3–6 primary shards) | **~9–12 GB** total (~2–4 GB/shard) | 256 MB (50k–100k entries) | Batch 256–512, 4 worker threads |
| **50M rows** (10% hot = 5M) | Bounded hot window + projections | **~4.5–6.0 GB** (2–3 shards) | 256–512 MB (100k entries) | Batch 512, 4–8 worker threads |

### Quick Sizing Formula

```text
Redis RAM (bytes) ≈ HotEntities × (BinaryV2PayloadBytes + 180 + 95 × IndexedColumns) × 1.35
```

- Always set `maxmemory` on Redis and configure `cachedb.redis.guardrail.max-memory-ratio` (default `0.80`) so CacheDB sheds optional index/warm traffic cleanly before Redis OOMs.
- For large tables (>10M rows), prefer bounded `HOT` windows (`hotPolicy` + `@CacheProjectionRecord`) over caching the entire historical archive in Redis.

---

## 3. Zero-Downtime Schema & Codec Evolution Checklist

CacheDB supports rolling upgrades across application pods without flushing Redis or halting writes:

1. **Additive field changes (new optional column/field):**
   - Bump `@CacheSchemaVersion` on the entity.
   - Register a `CachePayloadUpcaster` (or default value in the generated codec) so new pods seamlessly read V1/V(n-1) cached payloads written by older pods during rolling deployment.
   - Deploy pods in rolling order; no Redis flush is required.
2. **Changing wire format (`JSON` <-> `BINARY_V2`):**
   - Generated codecs automatically decode both `JSON` and `BINARY_V2` payloads on read regardless of the configured write format.
   - Flip `cachedb.codec.wire-format=BINARY_V2` in a single rolling deploy; existing JSON keys migrate lazily on write/TTL expiry.
3. **Redis Functions library upgrade (`0.19.x` -> `1.0.0`):**
   - Library name stays `cachedb_v019` while `libraryVersion` advances to `1.0.0`.
   - With `autoLoadLibrary=true`, the first `1.0.0` pod upgrades the library in place (`FUNCTION LOAD REPLACE`) with zero signature/argument break against running `0.19.14` pods.
   - See [Redis Functions Upgrade](../redis-functions-upgrade.md) for pre-load / strict-ACL procedures.
4. **Adding or modifying secondary/composite indexes:**
   - Deploy code with the new `@CacheIndex` / composite index definition (CacheDB detects signature changes safely as `PENDING_REBUILD` and falls back cleanly without serving partial data).
   - Once all writer pods run the new version, trigger `rebuildIndexes` via the Admin API or scheduled maintenance window.
