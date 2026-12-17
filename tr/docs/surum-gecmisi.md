# Sürüm Geçmişi

[English](../../docs/release-history.md) | Türkçe · [Değişiklik Günlüğü](../../CHANGELOG.md) · [GitHub Sürümleri](https://github.com/esasmer-dou/cache-database/releases)

Yayımlanan tüm CacheDB paketlerine kimlik doğrulaması gerektirmeyen genel Maven deposundan (`https://esasmer-dou.github.io/cache-database/maven2`) ve [GitHub Sürümleri](https://github.com/esasmer-dou/cache-database/releases) sayfasındaki dağıtım arşivlerinden ulaşabilirsiniz.

- **Java 21+ uygulamaları:** **`0.19.x`** sürüm hattını kullanın (güncel sürüm: **[0.19.9](releases/v0.19.9.md)**). Ayrıntılar için [0.19 Geçiş Rehberi](upgrading-to-0.19.md) sayfasına bakın.
- **Java 17 uygulamaları:** `0.18.x` bakım hattındaki **[0.18.1](releases/v0.18.1.md)** sürümünü kullanın.

## Sürümler

| Sürüm | Tarih | Java | Öne Çıkanlar |
| --- | --- | --- | --- |
| **[0.19.9](releases/v0.19.9.md)** | 2026-12-17 | 21+ | CLOCK off-heap tahliyesi ve tahsissiz izleme (2,0–2,6×), tek-RTT indeksli AND/OR sorguları ve 44,7× top-K sıralama, sıfır-kopya Lua toplu yazma (-%99,6 kabul), tek-RTT write-behind tamamlama ve Oracle/SQL Server yazımları, tek operatörlü Reactor (1,5–2,3×) ve daha hafif Spring/JSON/şifreleme/snapshot |
| **[0.19.8](releases/v0.19.8.md)** | 2026-12-16 | 21+ | Daha hızlı off-heap L1 ve ikili okumalar (2,1–3,2×), 2-RTT toplu yazma, varsayılan kompakt stream (-%59 RAM), tek-RTT Oracle/SQL Server yazımları, kilitsiz Spring/Micrometer (-%71 Spring Cache heap) ve daha hızlı JSON/şifreleme/snapshot |
| **[0.19.7](releases/v0.19.7.md)** | 2026-12-14 | 21+ | Daha hızlı ikili projection'lar (6,7×, -%87 heap), havuzlu sıkıştırma/şifreleme, fark tabanlı metin indeksleri (-%83 komut), eşzamanlı çok kiracılı yazma (2,0×), 5–25 ms L1 eşitleme ve toplu Cluster/SQL yazımları |
| **[0.19.6](releases/v0.19.6.md)** | 2026-12-13 | 21+ | Kompakt write-behind kuyrukları (-%38–53 Redis RAM), tek-RTT Cluster toplu tamamlama, asenkron sorgu istatistiği, sınırlı aralık taraması (-%99 öğe), toplu asenkron/sayfa okumaları ve hızlı SQL/warm-up |
| **[0.19.5](releases/v0.19.5.md)** | 2026-12-12 | 21+ | Uçtan uca ham `byte[]` ikili Redis aktarımı (-%48 tahsis, +%34–55 RPS), sıfır-GC off-heap halka-slab L1 katmanı (-%99,5 Heap, 2 GiB / 4M kayıt), tek-RTT atomik Lua kiracı kotası (-%83 RTT), adaptif yazma mikro-toplulaştırıcı (-%95,5 TCP RTT), kompakt ikili write-behind stream (-%55,6 boyut), haritasız kabul, O(N) batch çözücü ve sanal thread tampon havuzları |
| **[0.19.4](releases/v0.19.4.md)** | 2026-11-28 | 21+ | Kilitsiz Copy-On-Write registry, doğrudan JDBC `fromResultSet` okuması, 3× daha yoğun decoded-only L1 yakın önbellek, sıfır-CAS `BinaryPayloadCodec`, sorgu kapsamlı indeks planlama (-%81 RTT), toplu çok-kiracılı guard ve SQL yazıcıları, pipeline write-behind onayları, ikili `SnapshotSpool` ve `ProjectionSchema` null-alan düzeltmesi |
| **[0.19.3](releases/v0.19.3.md)** | 2026-11-28 | 21+ | Özel `JedisPooled`/`JedisCluster` alt sınıf `eval` sarmalayıcıları için `EVALSHA` uyumu ve tek geçişli `@CacheEncrypted` `~E1:` zarf başlığı korunumu |
| **[0.19.2](releases/v0.19.2.md)** | 2026-11-28 | 21+ | Kompakt `BINARY_V2` ikili codec'ler, sıfır tahsisli kolon erişimi, kilitsiz L1 yakın önbellek ve telemetri, havuzlu sıkıştırma ve tek geçişli `@CacheEncrypted` yazmaları, tembel `Window<T>` imleçleri, Redis `EVALSHA`/pipeline ve toplu JDBC/PostgreSQL yazma çitleri |
| **[0.19.1](releases/v0.19.1.md)** | 2026-11-28 | 21+ | Dilsel yerel ayarlarda Oracle `NLSSORT=BINARY` keyset sayfalama düzeltmesi, çoklu JDK 21 JFR taşınabilirliği (HotSpot/OpenJ9) ve üç sağlayıcıda `StockDashboard` okuma modeli örnekleri |
| **[0.19.0](releases/v0.19.0.md)** | 2026-11-14 | 21+ | Java 21 ve sanal thread'ler, asenkron/Reactor API'leri, derleme zamanı Spring Data ve Spring Cache, sunucu destekli L1 izleme, tekil okuma birleştirme, bileşik seek indeksleri, alan şifreleme, saklama süresi ve kiracı temizleme |
| **[0.18.1](releases/v0.18.1.md)** | 2026-10-27 | 17+ | Tek kolon geri dönüşlü bileşik indeks yeniden kurulum koruması, slota göre gruplanmış nedensel Cluster okumaları, tembel L1 yenileme yaşam döngüsü ve JDBC yazma gruplama sayaçları |
| **[0.18.0](releases/v0.18.0.md)** | 2026-10-27 | 17+ | Toplu ve soft-TTL destekli L1 yakın önbellek, nedensel okuma belirteçleri, deklaratif gruplamalar (facet), skaler toplamlar, bileşik tam eşleşme indeksleri ve kiracı kapsamlı toplu işlemler |
| **[0.17.0](releases/v0.17.0.md)** | 2026-10-26 | 17+ | `@CacheDelta` sayısal güncellemeler, `@CacheTenantId` kiracı yalıtımı, `@CacheWatcher` yerel dinleyiciler, `@CacheSchemaVersion` veri biçimi yükseltme, DEFLATE sıkıştırma ve gruplanmış JDBC PATCH yazmaları |
| **[0.16.0](releases/v0.16.0.md)** | 2026-10-26 | 17+ | `@CachePatch` kısmi güncellemeler, `@CacheTransactional` atomik işlem birimleri, sınırlı L1 yakın önbellek, tipli `Columns` üst verisi, single-flight soğuk okumalar ve Micrometer zamanlayıcıları |
| **[0.15.1](releases/v0.15.1.md)** | 2026-10-24 | 17+ | Veritabanına duyarlı kolon sayısı doğrulaması (PostgreSQL, SQL Server, Oracle) ve 4.096 alana kadar parçalı geniş entity kod üretimi |
| **[0.15.0](releases/v0.15.0.md)** | 2026-10-24 | 17+ | Doğrudan uzunluk önekli codec'ler, `@CacheSeek` keyset sayfalama, `@CacheJobHandler` metot tabanlı işler, SHA-256 içerik yeniden kullanan snapshot'lar ve otomatik `CLIENT_ONLY` iş yayımlayıcıları |
| **[0.14.0](releases/v0.14.0.md)** | 2026-10-21 | 17+ | Tipli `SnapshotRepository`, Jackson bağımsız `@CacheJsonRecord` codec'leri, `FULL`/`CLIENT_ONLY`/`WORKER_ONLY` çalışma rolleri, kalıcı SQL yazma çitleri (`cachedb_write_fence`) ve bellek içi test kiti |
| **[0.13.0](releases/v0.13.0.md)** | 2026-10-14 | 17+ | Genişletilmiş `@CacheSourceRecord` skaler tipleri, parametreli snapshot koşulları, indeksli snapshot sayfalama, `CacheWriteBatch` tek-transaction yazmaları, havuzlu SQL sequence ve Redis Cluster bağdaştırıcıları |
| **[0.12.0](releases/v0.12.0.md)** | 2026-09-11 | 17+ | Derleme zamanı `@CacheSourceRecord` çözücüleri, üretilen `SOURCE` sabitleri, parametreli `IN` filtreleri ve yönlü `SnapshotRelation` yardımcıları |
| **[0.11.0](releases/v0.11.0.md)** | 2026-09-10 | 17+ | Birinci sınıf Oracle Database sağlayıcısı ve Spring Boot starter'ı (`ojdbc17`), deklaratif `SnapshotPlan` katalog motoru, sağlayıcıya duyarlı DDL lehçeleri ve çalışan Oracle örnek projesi |
| **[0.10.1](releases/v0.10.1.md)** | 2026-08-13 | 17+ | Bağımsız ve gömülü örnek projelerde kimlik doğrulamasız genel Maven deposu hizalaması |
| **[0.10.0](releases/v0.10.0.md)** | 2026-08-13 | 17+ | Kimlik doğrulamasız genel Maven2 deposu, toplu SQL Server upsert yazmaları, derlenebilir Geçiş Planlayıcı projection şablonları, UUID/`java.time` codec'leri ve `cachedb:certify` Maven hedefi |
| **[0.9.0](releases/v0.9.0.md)** | 2026-08-13 | 17+ | Derleme zamanı parametre çıkarımı, doğrudan `CursorPage<T>` döndüren repository metotları, üretilen `*CacheDbRoutes` referansları, açık kalıcılık yardımcıları ve Actuator kapasite metrikleri |
| **[0.8.0](releases/v0.8.0.md)** | 2026-08-12 | 17+ | Rotaya bağlı `CursorPage<T>` devam imleçleri, `@CacheRepositoryDefaults`, `CacheMemoryBudget` sabitleri, tipli dağıtık işler ve `CacheDurableBatchWriter` |
| **[0.7.1](releases/v0.7.1.md)** | 2026-08-10 | 17+ | Temiz derleme ortamlarında `cachedb-maven-plugin:doctor` için `<pluginRepositories>` çözümleme düzeltmesi |
| **[0.7.0](releases/v0.7.0.md)** | 2026-08-10 | 17+ | Deklaratif `@CacheRepository` kod üretimi, ayrı PostgreSQL ve SQL Server starter'ları, `cachedb-bom`, `cachedb-test`, `cachedb-maven-plugin` ve OpenRewrite tarifleri |
| **[0.6.0](releases/v0.6.0.md)** | 2026-08-01 | 17+ | `@CacheDomain`, üretilen `@CacheRelation` ve `@CacheProjectionRecord`, `WriteReceipt` kalıcılık takibi, Redis Stream devralmalı dağıtık işler ve Actuator sağlık göstergeleri |
| **[0.5.0](releases/v0.5.0.md)** | 2026-07-17 | 17+ | `@CacheScheduledWarm` ile çoklu pod kira koordinasyonlu periyodik ısıtma ve imleç tabanlı aktif küme uzlaştırması |
| **[0.4.1](releases/v0.4.1.md)** | 2026-07-15 | 17+ | Geriye dönük uyumlu Spring Boot `cacheDatabase(...)` otomatik yapılandırma aşırı yüklemesi |
| **[0.4.0](releases/v0.4.0.md)** | 2026-07-15 | 17+ | Paket düzeyinde `GeneratedCacheModule.Scope`, YAML tabanlı `CachePolicyCatalog`, birleşik `ProjectionSchema` ve artımlı Redis telemetri taramaları |
| **[0.3.2](releases/v0.3.2.md)** | 2026-07-14 | 17+ | `BigDecimal` entity ve JDBC desteği, toplu `IN` ilişki yükleme, sınırlı asenkron ısıtma kuyrukları ve `202 Accepted` REST örnek akışları |
| **[0.3.1](releases/v0.3.1.md)** | 2026-07-14 | 17+ | Eşzamanlı write-behind `UPSERT` ve `DELETE` işlemlerinde eşit veya daha yeni SQL sürümlerinin idempotent işlenmesi |
| **[0.3.0](releases/v0.3.0.md)** | 2026-07-14 | 17+ | Sürüm korumalı JDBC önbellek doldurma, aday kümesi sınırları, SQL zaman aşımları, kiracı bazlı kabul sıralaması ve kira korumalı Redis Function dağıtımı |
| **[0.2.0](releases/v0.2.0.md)** | 2026-07-02 | 17+ | `registerJdbcBacked(...)`, `CacheWarmPlan`, `ReadThroughConfig`, nullable write-behind kolon düzeltmesi ve Java 21 annotation processor desteği |
| **[0.1.0](releases/v0.1.0.md)** | 2026-06-14 | 17+ | İlk kararlı `0.1.0` sürümü: Redis öncelikli entity repository'leri, derleme zamanı bağlamaları, Geçiş Planlayıcı, çoklu pod koordinasyonu ve PostgreSQL sağlayıcısı |
| **[0.1.0-beta.4](releases/v0.1.0-beta.4.md)** | 2026-06-14 | 17+ | Ortak JDBC depolama SPI katmanı ve ayrı PostgreSQL ile SQL Server (`cachedb-storage-mssql`) sağlayıcı modülleri |
| **[0.1.0-beta.3](releases/v0.1.0-beta.3.md)** | 2026-06-04 | 17+ | Rota düzeyinde projection sözleşmeleri, payload bayt bazlı kiracı kotaları, bileşik aktif veri politikaları, ısıtma kaldığı yerden devam desteği ve PostgreSQL outbox bağdaştırıcısı |
| **[0.1.0-beta.2](releases/v0.1.0-beta.2.md)** | 2026-05-19 | 17+ | Geçiş Planlayıcı şema keşfi, kod şablonu üretimi, dry-run/staging ısıtma ve yan yana SQL–CacheDB eşlik raporları |
| **[0.1.0-beta.1](releases/v0.1.0-beta.1.md)** | 2026-04-11 | 17+ | İlk açık beta: Redis öncelikli okuma/yazma motoru, asenkron SQL write-behind, derleme zamanı bağlamaları, sıralı projection'lar ve Spring Boot starter |
