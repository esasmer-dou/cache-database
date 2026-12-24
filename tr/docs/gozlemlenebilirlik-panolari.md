# Gözlemlenebilirlik Panoları, Kapasite Planlama ve Kesintisiz Şema Geçişi

[English guide](../../docs/observability/README.md)

Bu paket, CacheDB'nin gerçek Micrometer metrikleriyle otomatik sözleşme testi (`ObservabilityArtifactsContractTest`) üzerinden doğrulanan üretime hazır gözlemlenebilirlik şablonlarını içerir:

- **Grafana panosu:** [grafana-cachedb-overview.json](../../docs/observability/grafana-cachedb-overview.json)
- **Prometheus alarm kuralları:** [prometheus-cachedb-alerts.yml](../../docs/observability/prometheus-cachedb-alerts.yml)

---

## 1. Hızlı Kurulum (2 Dakika)

### Spring Boot Actuator ayarları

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

### Grafana ve Prometheus'a aktarma

1. **Grafana:** **Dashboards -> Import -> Upload dashboard JSON file** ekranından `docs/observability/grafana-cachedb-overview.json` dosyasını seçin ve `Prometheus` veri kaynağını bağlayın.
2. **Prometheus / AlertManager:** `docs/observability/prometheus-cachedb-alerts.yml` dosyasını `prometheus.yml` içindeki `rule_files:` altına ekleyin (veya Kubernetes üzerinde `PrometheusRule` kaynağına aktarın).

### Doğrulanmış Metrik Özeti

| Prometheus Metriği | Micrometer Metriği | Amaç |
|---|---|---|
| `cachedb_operation_seconds_{count,sum,bucket}` | `cachedb.operation` | Katman (`L1`, `REDIS`, `SOURCE`) ve sonuç bazlı RPS ile p50/p95/p99 gecikme |
| `cachedb_redis_read_latency_seconds_{count,sum}` | `cachedb.redis.read.latency` | Ortalama Redis okuma süresi |
| `cachedb_redis_write_latency_seconds_{count,sum}` | `cachedb.redis.write.latency` | Ortalama Redis yazma / Lua fonksiyon süresi |
| `cachedb_sql_flush_latency_seconds_{count,sum}` | `cachedb.sql.flush.latency` | Ortalama SQL write-behind toplu aktarım süresi |
| `cachedb_writebehind_backlog` | `cachedb.writebehind.backlog` | Bekleyen write-behind kuyruk derinliği |
| `cachedb_writebehind_flushed_total` | `cachedb.writebehind.flushed` | SQL'e aktarılan toplam mutasyon |
| `cachedb_writebehind_deadletter_total` | `cachedb.writebehind.deadletter` | Dead-letter kuyruğuna düşen kayıtlar (0 kalmalıdır) |
| `cachedb_nearcache_ready`, `cachedb_nearcache_tracking_ready` | `cachedb.nearcache.*` | L1 önbellek geçersizleştirme ve RESP3 tracking sağlığı |
| `cachedb_redis_read_coalescing_*` | `cachedb.redis.read.coalescing.*` | Mikro-batch okuma birleştirme verimliliği |
| `cachedb_redis_memory_used_bytes` | `cachedb.redis.memory.used.bytes` | Redis bellek kullanımı ve tanımlı HOT bütçesi |
| `cachedb_projection_lag_milliseconds`, `cachedb_projection_pending` | `cachedb.projection.*` | Asenkron projeksiyon güncelliği |

---

## 2. Redis Bellek ve Write-Behind Kapasite Planlama Tablosu

Referans değerler **1 KB ham JSON varlığı** (`BINARY_V2` varsayılan kodlayıcı ile ~360 B, ~%64 boyut azaltımı), 2 ikincil indeks kolonu ve Redis anahtar + write-behind tamponu için %35 güvenlik payı esas alınarak hesaplanmıştır:

| Aktif Veri Boyutu | Önerilen Sıcak Pencere Stratejisi | Tahmini Redis RAM (`BINARY_V2` + 2 İndeks) | Pod Başına Önerilen L1 Bütçesi | Write-Behind Toplu Boyutu ve İşçi Sayısı |
|---|---|---:|---:|---|
| **1M kayıt** (%100 sıcak) | Tam sıcak veya 30 günlük pencere | **~0.9–1.2 GB** | 64–128 MB (10k–50k kayıt) | Batch 128–256, 1–2 işçi iş parçacığı |
| **10M kayıt** (%20 sıcak = 2M) | Sınırlı sıcak pencere (`hotEntityLimit` + TTL) | **~1.8–2.4 GB** | 128–256 MB (50k kayıt) | Batch 256, 2–4 işçi iş parçacığı |
| **10M kayıt** (%100 sıcak) | Redis Cluster (3–6 birincil shard) | **~9–12 GB** toplam (~2–4 GB/shard) | 256 MB (50k–100k kayıt) | Batch 256–512, 4 işçi iş parçacığı |
| **50M kayıt** (%10 sıcak = 5M) | Sınırlı sıcak pencere + projeksiyonlar | **~4.5–6.0 GB** (2–3 shard) | 256–512 MB (100k kayıt) | Batch 512, 4–8 işçi iş parçacığı |

### Hızlı Kapasite Formülü

```text
Redis RAM (bayt) ≈ SıcakKayıtSayısı × (BinaryV2Boyutu + 180 + 95 × İndeksliKolonSayısı) × 1.35
```

- Redis üzerinde her zaman `maxmemory` tanımlayın ve `cachedb.redis.guardrail.max-memory-ratio` (varsayılan `0.80`) korumasını aktif tutun.
- 10M üzeri tablolarda tüm geçmiş veriyi Redis'e almak yerine sınırlı `HOT` pencereleri ve `@CacheProjectionRecord` kullanın.

---

## 3. Kesintisiz Şema ve Kodlayıcı Geçiş Kontrol Listesi

CacheDB, Redis temizliği veya yazma kesintisi olmadan kademeli (rolling) güncelleme destekler:

1. **Yeni isteğe bağlı alan ekleme:**
   - Varlık üzerindeki `@CacheSchemaVersion` değerini artırın.
   - Kademeli geçiş sırasında eski podların yazdığı kayıtların yeni podlarca okunabilmesi için `CachePayloadUpcaster` (veya varsayılan alan değeri) tanımlayın.
   - Podları kademeli güncelleyin; Redis temizliği gerekmez.
2. **İletim biçimi geçişi (`JSON` <-> `BINARY_V2`):**
   - Üretilen kodlayıcılar okuma sırasında hem `JSON` hem `BINARY_V2` verilerini otomatik çözer.
   - `cachedb.codec.wire-format=BINARY_V2` ayarını tek bir kademeli dağıtımda açabilirsiniz.
3. **Redis Functions kütüphane yükseltmesi (`0.19.x` -> `1.0.0`):**
   - Kütüphane adı `cachedb_v019` olarak korunur, `libraryVersion` değeri `1.0.0` olur.
   - `autoLoadLibrary=true` ile ilk `1.0.0` podu kütüphaneyi yerinde (`FUNCTION LOAD REPLACE`) günceller; çalışan `0.19.14` podlarıyla uyumluluk bozulmaz.
   - Kısıtlı ACL ortamları için [Redis Functions Yükseltme Rehberi](redis-functions-upgrade.md) belgesine bakın.
4. **İkincil veya bileşik indeks değişikliği:**
   - Yeni `@CacheIndex` / bileşik indeks tanımıyla dağıtım yapın (CacheDB imza değişikliğini `PENDING_REBUILD` olarak güvenli biçimde algılar ve eksik sonuç dönmez).
   - Tüm yazıcı podlar yeni sürüme geçtikten sonra Admin API üzerinden `rebuildIndexes` çalıştırın.
