# Sürüm Geçmişi

[English](../../docs/release-history.md) | Türkçe · [Değişiklik Günlüğü](../../CHANGELOG.md) · [GitHub Sürümleri](https://github.com/esasmer-dou/cache-database/releases)

Yayımlanan tüm CacheDB paketlerine kimlik doğrulaması olmadan herkese açık Maven deposundan (`https://esasmer-dou.github.io/cache-database/maven2`) ve [GitHub Sürümleri](https://github.com/esasmer-dou/cache-database/releases) sayfasından ulaşabilirsiniz.

- **Java 21+ uygulamaları:** **`1.x`** hattını kullanın (güncel: **[1.0.0](releases/v1.0.0.md)**). Java 17 -> 21 geçişi için bkz. [0.19 Geçiş Rehberi](upgrading-to-0.19.md).
- **Java 17 uygulamaları:** `0.18.x` hattındaki **[0.18.1](releases/v0.18.1.md)** sürümünü kullanın.

## Sürümler

| Sürüm | Tarih | Java | Öne Çıkanlar |
| --- | --- | --- | --- |
| **[1.0.0](releases/v1.0.0.md)** | 2026-12-24 | 21+ | SemVer `1.x` ve Özellik/Performans Dondurma, sertleştirilmiş Lua protokolü ve modüler Redis çekirdeği, Grafana/Prometheus paketi, Maven Central POM hazırlığı |
| **[0.19.14](releases/v0.19.14.md)** | 2026-12-24 | 21+ | Canlı Redis sıcak-küme yazımları için Lua `and nil or` düzeltmesi ve CI kararlılığı |
| **[0.19.13](releases/v0.19.13.md)** | 2026-12-24 | 21+ | Canlı Redis'te sıcak-küme Lua ek ayrıştırma düzeltmesi (`cachedb:hotset:v1` / `genMarker` çakışması) |
| **[0.19.12](releases/v0.19.12.md)** | 2026-12-24 | 21+ | 1024-şeritli L1, 0-RTT sorgu/MSSQL oturumu, 1-RTT SQL fence/UNNEST/OPENJSON, 2,63× sıralama (-%59 heap), 16-şeritli kripto ve bütçe |
| **[0.19.11](releases/v0.19.11.md)** | 2026-12-23 | 21+ | 0-RTT sorgu/sıcak-küme, 2-RTT projection, 64-kovalı zaman çarkı, doğrudan JSON (7,5× yazma), -%96 sıkıştırma, -%90 JDBC üst-veri |
| **[0.19.10](releases/v0.19.10.md)** | 2026-12-21 | 21+ | 2-RTT yazma/sayfa, 5,3× Cluster tarama, 1-RTT SQL yazma/PATCH, `~SC3:` stream (-%73), kilitsiz Reactor (3,5×) ve Spring Cache L1 (13,4×) |
| **[0.19.9](releases/v0.19.9.md)** | 2026-12-17 | 21+ | CLOCK off-heap L1, 1-RTT AND/OR ve 44,7× top-K, sıfır-kopya Lua, 1-RTT flush ve Oracle/MSSQL, tek operatörlü Reactor |
| **[0.19.8](releases/v0.19.8.md)** | 2026-12-16 | 21+ | Doğrudan off-heap L1 (2,1×), 2-RTT toplu yazma, varsayılan kompakt stream (-%59 RAM), 1-RTT SQL yazımı, kilitsiz Spring (-%71 heap) |
| **[0.19.7](releases/v0.19.7.md)** | 2026-12-14 | 21+ | İkili projection (6,7×, -%87 heap), havuzlu şifreleme/sıkıştırma, fark metin indeksi (-%83), 2× çok kiracılı yığınlama |
| **[0.19.6](releases/v0.19.6.md)** | 2026-12-13 | 21+ | Kompakt kuyruk (-%38–53 RAM), 1-RTT Cluster tamamlama, sınırlı aralık tarama (-%99), toplu async/sayfa ve SQL |
| **[0.19.5](releases/v0.19.5.md)** | 2026-12-12 | 21+ | Ham `byte[]` aktarım (+%34–55 RPS), off-heap L1 (-%99,5 heap), 1-RTT Lua kiracı kotası, yazma birleştirici (-%95,5 RTT) |
| **[0.19.4](releases/v0.19.4.md)** | 2026-11-28 | 21+ | Kilitsiz kayıt defteri (31,6×), 3× yoğun L1, doğrudan `ResultSet` (+%56), istek planlayıcı (-%81 RTT), toplu SQL |
| **[0.19.3](releases/v0.19.3.md)** | 2026-11-28 | 21+ | Özel Jedis alt sınıf `EVALSHA` uyumluluğu ve `@CacheEncrypted` `~E1:` başlık koruması |
| **[0.19.2](releases/v0.19.2.md)** | 2026-11-28 | 21+ | Kompakt `BINARY_V2` (-%60–67 boyut, 7–8,8×), tahsissiz kolon switch, kilitsiz L1, havuzlu kripto/DEFLATE, `EVALSHA` |
| **[0.19.1](releases/v0.19.1.md)** | 2026-11-28 | 21+ | Oracle `NLSSORT=BINARY` sayfalama düzeltmesi, OpenJ9/Semeru JDK 21 uyumluluğu ve 3 sağlayıcılı `StockDashboard` örnekleri |
| **[0.19.0](releases/v0.19.0.md)** | 2026-11-14 | 21+ | Java 21 ve sanal thread'ler, Async/Reactor, derleme-zamanı Spring Data/Cache, L1 izleme, birleştirme, bileşik seek, şifreleme, retention ve purge |
| **[0.18.1](releases/v0.18.1.md)** | 2026-10-27 | 17+ | Bileşik indeks geçiş koruması, slot gruplu nedensel Cluster okuması, tembel soft-TTL havuzu ve JDBC yeniden gruplama sayaçları |
| **[0.18.0](releases/v0.18.0.md)** | 2026-10-27 | 17+ | Toplu ve soft-TTL L1 önbellek, nedensel okuma belirteci, facet, skaler agregasyon, bileşik kesin indeks ve kiracı yığınları |
| **[0.17.0](releases/v0.17.0.md)** | 2026-10-26 | 17+ | `@CacheDelta` sayısal artış/azalış, `@CacheTenantId` yalıtımı, `@CacheWatcher`, `@CacheSchemaVersion`, DEFLATE sıkıştırma ve gruplu JDBC `PATCH` |
| **[0.16.0](releases/v0.16.0.md)** | 2026-10-26 | 17+ | `@CachePatch` kısmi güncelleme, `@CacheTransactional`, sınırlı L1 önbellek, tipli `Columns` metamodeli, single-flight ve Micrometer |
| **[0.15.1](releases/v0.15.1.md)** | 2026-10-24 | 17+ | Veritabanı duyarlı kolon sınırı doğrulaması ve 4.096 alana kadar parçalı kod üretimi |
| **[0.15.0](releases/v0.15.0.md)** | 2026-10-24 | 17+ | Doğrudan uzunluk-önekli codec, `@CacheSeek`, `@CacheJobHandler`, SHA-256 içerik tekrarlı snapshot ve `CLIENT_ONLY` iş yayıncıları |
| **[0.14.0](releases/v0.14.0.md)** | 2026-10-21 | 17+ | Tipli `SnapshotRepository`, Jackson'sız `@CacheJsonRecord`, `CLIENT_ONLY`/`WORKER_ONLY`, `cachedb_write_fence` ve bellek içi test kiti |
| **[0.13.0](releases/v0.13.0.md)** | 2026-10-14 | 17+ | Genişletilmiş `@CacheSourceRecord`, indeksli snapshot sayfalama, atomik `CacheWriteBatch`, havuzlu SQL sekansları ve Redis Cluster |
| **[0.12.0](releases/v0.12.0.md)** | 2026-09-11 | 17+ | Derleme-zamanı `@CacheSourceRecord` çözücüsü, üretilen `SOURCE` sabitleri, parametreli `SnapshotPredicate` ve `SnapshotRelation` |
| **[0.11.0](releases/v0.11.0.md)** | 2026-09-10 | 17+ | Birinci sınıf Oracle Database sağlayıcısı (`ojdbc17`), bildirimsel `SnapshotPlan` motoru, `JdbcSchemaDialect` ve Oracle örneği |
| **[0.10.1](releases/v0.10.1.md)** | 2026-08-13 | 17+ | Bağımsız ve gömülü örneklerde token'sız anonim Maven deposu eşitlemesi |
| **[0.10.0](releases/v0.10.0.md)** | 2026-08-13 | 17+ | Anonim Maven2 deposu, toplu MSSQL yazımları, derlemeye hazır geçiş iskeletleri, `UUID`/`java.time` codec'leri ve `cachedb:certify` |
| **[0.9.0](releases/v0.9.0.md)** | 2026-08-13 | 17+ | Derleme-zamanı parametre çıkarımı, doğrudan `CursorPage<T>`, `*CacheDbRoutes` sabitleri, kalıcılık yardımcıları ve kapasite telemetrisi |
| **[0.8.0](releases/v0.8.0.md)** | 2026-08-12 | 17+ | Rotaya bağlı `CursorPage<T>` imleçleri, `@CacheRepositoryDefaults`, `CacheMemoryBudget`, tipli işler ve `CacheDurableBatchWriter` |
| **[0.7.1](releases/v0.7.1.md)** | 2026-08-10 | 17+ | `cachedb-maven-plugin:doctor` ve yayımlanan örnek POM'lar için temiz `<pluginRepositories>` çözümü |
| **[0.7.0](releases/v0.7.0.md)** | 2026-08-10 | 17+ | Bildirimsel `@CacheRepository`, ayrı Postgres/MSSQL starter'ları, `cachedb-bom`, `cachedb-test`, `cachedb-maven-plugin` ve OpenRewrite |
| **[0.6.0](releases/v0.6.0.md)** | 2026-08-01 | 17+ | `@CacheDomain`, üretilen `@CacheRelation` ve `@CacheProjectionRecord`, `WriteReceipt`, Redis Stream işleri ve Actuator sağlığı |
| **[0.5.0](releases/v0.5.0.md)** | 2026-07-17 | 17+ | Çoklu pod kilitli `@CacheScheduledWarm` ve imleç tabanlı artımlı sıcak küme eşitleme |
| **[0.4.1](releases/v0.4.1.md)** | 2026-07-15 | 17+ | Geriye uyumlu Spring Boot `cacheDatabase(...)` otomatik yapılandırma fabrika metodu |
| **[0.4.0](releases/v0.4.0.md)** | 2026-07-15 | 17+ | Paket düzeyi `GeneratedCacheModule.Scope`, YAML `CachePolicyCatalog`, `ProjectionSchema` ve artımlı `SCAN` telemetrisi |
| **[0.3.2](releases/v0.3.2.md)** | 2026-07-14 | 17+ | `BigDecimal` entity/JDBC desteği, toplu `IN` ilişki yükleme, sınırlı asenkron warm ve `202 Accepted` örnek akışları |
| **[0.3.1](releases/v0.3.1.md)** | 2026-07-14 | 17+ | Eşzamanlı write-behind `UPSERT` ve `DELETE` sırasında eşit/yeni SQL sürümlerinde idempotent tamamlama |
| **[0.3.0](releases/v0.3.0.md)** | 2026-07-14 | 17+ | Sürüm korumalı JDBC hydration, aday sınırları, SQL zaman aşımı, kiracı kabul sırası ve kilit korumalı Redis Functions |
| **[0.2.0](releases/v0.2.0.md)** | 2026-07-02 | 17+ | `registerJdbcBacked(...)`, `CacheWarmPlan`, `ReadThroughConfig`, boş kolon düzeltmesi ve Java 21 işlemci desteği |
| **[0.1.0](releases/v0.1.0.md)** | 2026-06-14 | 17+ | İlk kararlı sürüm: Redis öncelikli depolar, derleme-zamanı bağlayıcılar, Migration Planner, çoklu pod kilidi ve PostgreSQL/MSSQL |
| **[0.1.0-beta.4](releases/v0.1.0-beta.4.md)** | 2026-06-14 | 17+ | Ortak JDBC depolama SPI (`cachedb-storage-jdbc`) ve Microsoft SQL Server (`cachedb-storage-mssql`) sağlayıcısı |
| **[0.1.0-beta.3](releases/v0.1.0-beta.3.md)** | 2026-06-04 | 17+ | Rota projection sözleşmeleri, bayt kiracı kotaları, bileşik sıcak politikalar, devamlı warm ve PostgreSQL outbox |
| **[0.1.0-beta.2](releases/v0.1.0-beta.2.md)** | 2026-05-19 | 17+ | Etkileşimli Migration Planner: SQL keşfi, kod iskeleti, dry-run/staging warm ve SQL-CacheDB parite raporları |
| **[0.1.0-beta.1](releases/v0.1.0-beta.1.md)** | 2026-04-11 | 17+ | İlk açık beta: Redis öncelikli motor, asenkron SQL write-behind, derleme-zamanı bağlayıcılar, sıralı projection ve Spring Boot starter |
