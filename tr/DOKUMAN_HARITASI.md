# CacheDB Türkçe Doküman Haritası

English version: [../DOCUMENTATION_MAP.md](../DOCUMENTATION_MAP.md)

Bu sayfa, Türkçe dokümanların giriş kapısıdır. Amaç dosya adlarını ezberletmek
değil, kullanıcının sorduğu soruya göre doğru belgeye hızlı gitmesini
sağlamaktır.

## 1.0.0 Sürümü

`1.0.0`, Java 21 üzerinde Özellik ve Performans Dondurma politikasıyla SemVer `1.x` kararlılık hattını başlatır (`1.0.x` yalnızca hata, kararlılık ve güvenlik düzeltmeleri içerir). [v1.0.0 Sürüm Notları](docs/releases/v1.0.0.md), [Gözlemlenebilirlik ve Kapasite Rehberi](docs/gozlemlenebilirlik-panolari.md), [Maven Central Yayımlama Rehberi](docs/maven-central-yayimlama.md) ve [Sürüm Geçmişi](docs/surum-gecmisi.md) ile başlayabilirsiniz.

## İlk Kez Gelen Kullanıcı

Toplu L1 okumaları, soft TTL, causal token, gruplama ve bileşik indeksler için
[Yakın Önbellek, Gruplanmış Toplamlar ve Bileşik İndeksler](docs/yakin-onbellek-facet-bilesik-indeksler.md)
rehberine bakabilirsiniz.

Sıra ile oku:

1. [README](README.md)
2. [PostgreSQL](../sample-cache-database-postgresql/README.tr.md), [SQL Server](../sample-cache-database-mssql/README.tr.md) veya [Oracle](../sample-cache-database-oracle/README.tr.md) örneğini çalıştır
3. [Başlangıç Rehberi](docs/getting-started.md)
4. [Deklaratif Repository Kullanımı](docs/deklaratif-repositoryler.md)
5. [Kavramlar ve Kabuller](docs/kavramlar-ve-kabuller.md)
6. [Kullanım Senaryosu Örnekleri](docs/use-case-examples.md)
7. [Production Tuning Rehberi](docs/production-tuning-rehberi.md)

Bu yedi belge, sıfırdan başlayan bir ekibin CacheDB'nin ne olduğunu, nasıl
kurulduğunu, relation/projection kararlarının nasıl verildiğini ve production
ayarlarının hangi mantıkla yapılacağını anlaması için yeterli olmalıdır.

## Soruya Göre Doküman Seçimi

| Soru | Doküman |
| --- | --- |
| CacheDB nedir, ne değildir? | [README](README.md) |
| 0.19.0 ve Java 21 sürümüne güvenli biçimde nasıl geçerim? | [CacheDB 0.19.0'a Geçiş](docs/upgrading-to-0.19.md) ve [v0.19.0 Sürüm Notları](docs/releases/v0.19.0.md) |
| Sanal thread'ler ve taşıyıcı sabitleme (pinning) korumaları nasıl çalışır? | [Java 21 ve Sanal Thread Hazırlığı](docs/sanal-thread-hazirligi.md) |
| Eşzamanlı Redis tekil okuma kaçırmalarını nasıl birleştiririm? | [Sınırlandırılmış Redis Tekil Okumaları](docs/redis-read-coalescing.md) ve [Tekil Okuma Yapılandırması](docs/redis-tekil-okuma-yapilandirmasi.md) |
| Sunucu destekli L1 izleme ve geçersizleştirmeyi nasıl ayarlarım? | [Sunucu Destekli Yakın Önbellek Geçersizleştirmesi](docs/sunucu-destekli-gecersizlestirme.md) ve [İzleme Yapılandırması](docs/yakin-onbellek-izleme-yapilandirmasi.md) |
| Sınırlı asenkron veya Reactor API'lerini nasıl kullanırım? | [Sınırlı Asenkron ve Reactor API'leri](docs/asenkron-reactor.md), [Redis Yerel Asenkron Okumaları](docs/redis-native-async.md) ve [Üretilen Repository ile Asenkron Erişim](docs/generated-repository-async.md) |
| Kiracılı COUNT/FACET sorguları ve açık özet modelleri nasıl çalışır? | [Redis Aggregate ve Facet İşlemleri](docs/redis-aggregation.md) ve [COUNT/FACET Okuma Modeli](docs/count-facet-read-model.md) |
| Micrometer veya OpenTelemetry gözlemlerini nasıl bağlarım? | [Önbellek Gözlemleri ve İzleme](docs/cache-gozlemlenebilirlik.md) ve [Grafana/Prometheus Panoları ve Kapasite Rehberi](docs/gozlemlenebilirlik-panolari.md) |
| Redis JMH performans ölçümleri ve kabul eşikleri nasıl değerlendirilir? | [Redis Performans Ölçümleri](docs/performans-olcumleri.md) |
| Bileşik sıralama/aralık indeksleri ve yeniden kurma çitleri nasıl çalışır? | [Bileşik Aralık İndeksleri](docs/bilesik-aralik-indeksleri.md) ve [Bağımsız Redis İndeks Anlık Görünümleri](docs/redis-standalone-index-snapshots.md) |
| Derleme zamanı Spring Data repository'lerine nasıl geçerim? | [Spring Data Geçiş Rehberi](docs/spring-data-migration.md) ve [Deklaratif Veri Kontrolleri](docs/deklaratif-veri-kontrolleri.md) |
| Eşzamanlı Spring Cache bağdaştırıcısını nasıl kullanırım? | [Spring Cache Bağdaştırıcısı](docs/spring-cache.md) |
| Alan şifreleme, anahtar rotasyonu ve yerleşik yeniden şifreleme nasıl çalışır? | [Sınırlı Alan Şifreleme](docs/alan-sifreleme.md), [Üretilen Şifreli Codec ve Yazma Kuyruğu](docs/sifreli-codec-kuyruk.md), [Şifreli Depolama Sınırları](docs/sifreli-depolama.md) ve [Redis'te Sınırlı Yeniden Şifreleme](docs/redis-yeniden-sifreleme.md) |
| Saklama süresi ve varlık kapsamlı tenant veri temizleme nasıl çalışır? | [Sınırlı Saklama Süresi](docs/retention.md), [Entity Kapsamında Tenant Veri Koruma](docs/tenant-veri-koruma.md) ve [Kaynaktan İlk Doldurma](docs/initial-source-bootstrap.md) |
| Redis Function kitaplıkları kesintisiz yan yana nasıl güncellenir? | [Redis Functions Geçişi](docs/redis-functions-upgrade.md) ve [Aktif Veri Performans Kontrolleri](docs/aktif-veri-performans-kontrolleri.md) |
| Çalışan REST API örneği nerede? | [PostgreSQL](../sample-cache-database-postgresql/README.tr.md), [SQL Server](../sample-cache-database-mssql/README.tr.md) veya [Oracle](../sample-cache-database-oracle/README.tr.md) |
| Yeni projeye nasıl eklerim? | [Başlangıç Rehberi](docs/getting-started.md) |
| Hızlı erişim, SQL, warm ve command route'larını nasıl tanımlarım? | [Deklaratif Repository Kullanımı](docs/deklaratif-repositoryler.md) |
| Sürüm geçmişi ve gerçek yayım sınırı nerede? | [Sürüm Geçmişi](docs/surum-gecmisi.md) |
| Geniş entity'ler ve SQL kolon sınırları nasıl denetlenir? | [Kolon ve Alan Sınırları](docs/sema-kolon-sinirlari.md) |
| Kaynak ve ilişki tanımları nasıl sadeleşir? | [Kaynak başvurusu](docs/snapshot-kaynak-basvurusu.md) |
| 0.14.0 ile tipli snapshot, istemci/worker ayrımı ve altyapısız test nasıl kullanılır? | [Tipli Snapshot, Çalışma Rolleri ve Tüketici Testleri](docs/tipli-snapshot-roller-testler.md) |
| Spring Boot'ta JDBC dependency gerekiyor mu? | [Spring Boot Starter](docs/spring-boot-starter.md) |
| Entity, relation, projection, route contract ne demek? | [Kavramlar ve Kabuller](docs/kavramlar-ve-kabuller.md) |
| Insert, read, update, delete nasıl yapılır? | [Kullanım Senaryosu Örnekleri](docs/use-case-examples.md) |
| Customer-order, invoice-payment, stock, ticket gibi modeller nasıl kurulur? | [Kullanım Senaryosu Örnekleri](docs/use-case-examples.md) |
| Çok ilişkili ekranı nasıl hızlandırırım? | [Production Reçeteleri](docs/production-recipes.md) |
| Redis memory nasıl sınırlandırılır? | [Production Tuning Rehberi](docs/production-tuning-rehberi.md) |
| Aktif veri setini çok pod'lu ortamda periyodik olarak nasıl yeniler ve temizlerim? | [Periyodik Warm ve Aktif Veri Seti Uzlaştırması](docs/periodik-warm.md) |
| Tüm config property'leri nerede? | [Tuning Parametreleri](docs/tuning-parameters.md) |
| Mevcut SQL veritabanı + ORM uygulamasını nasıl taşırım? | [Geçiş Planlayıcı](docs/migration-planner.md) |
| Kaynak veritabanı CacheDB dışında değişirse Redis'i nasıl güncel tutarım? | [Outbox ve CDC Apply Runner](docs/outbox-cdc-apply-runner.md) |
| CacheDB MSSQL veya başka SQL veritabanını destekleyebilir mi? | [Veritabanı Sağlayıcı SPI](docs/veritabani-provider-spi.md) |
| Oracle Database'i güvenli biçimde nasıl kullanırım? | [Oracle Provider](docs/oracle-provider.md) |
| Oracle Data Guard rol geçişinden sonra toparlanmayı nasıl kanıtlarım? | [Oracle Provider: Yerel fiziksel Data Guard hattı](docs/oracle-provider.md#yerel-fiziksel-data-guard-hattı) |
| Production'a çıkmadan önce hangi kanıtlar gerekir? | [Production Olgunluğu](docs/production-olgunlugu.md) |
| Uygulama geçişe hazır olduğunu nasıl kanıtlar? | [Production Sertifikası](docs/production-sertifikasi.md) |
| Kararlı release ile uygulamaya özgü production sınırı nasıl ayrılır? | [Production Olgunluğu](docs/production-olgunlugu.md) ve [Stable Release Launch Kit](docs/stable-release-launch-kit.md) |
| GA release çıkabilir mi, nasıl karar verilir? | [Production GA Release Runbook](docs/production-ga-release-runbook.md) |
| Release nasıl kesilir? | [Release Akışı](docs/release-flow.md) |
| Maven Central yayını için ne eksik? | [Maven Central Yayımlama Rehberi](docs/maven-central-yayimlama.md) ve [Maven Central Publish Checklist](docs/maven-central-publish-checklist.md) |

## Kullanıcı Tipine Göre Rota

### Uygulama Geliştiricisi

Önce şunları oku:

- [Başlangıç Rehberi](docs/getting-started.md)
- [PostgreSQL](../sample-cache-database-postgresql/README.tr.md), [SQL Server](../sample-cache-database-mssql/README.tr.md) veya [Oracle](../sample-cache-database-oracle/README.tr.md) örneği
- [Kullanım Senaryosu Örnekleri](docs/use-case-examples.md)
- [Spring Boot Starter](docs/spring-boot-starter.md)

Hedef: entity yazmak, repository kullanmak, relation ve projection farkını
anlamak.

### Takım Lideri veya Mimar

Önce şunları oku:

- [Kavramlar ve Kabuller](docs/kavramlar-ve-kabuller.md)
- [ORM Alternatifi Rehberi](docs/orm-alternative.md)
- [Production Reçeteleri](docs/production-recipes.md)
- [Production Tuning Rehberi](docs/production-tuning-rehberi.md)

Hedef: CacheDB'nin hangi route'lara uygun olduğunu, nerede projection şart
olduğunu ve production risklerini görmek.

### Platform veya SRE Ekibi

Önce şunları oku:

- [Tuning Parametreleri](docs/tuning-parameters.md)
- [Production Olgunluğu](docs/production-olgunlugu.md)
- [Production Sertifikası](docs/production-sertifikasi.md)
- [Production Kanıt Rehberi](docs/production-test-report.md)

Hedef: Redis, kalıcı SQL provider, worker, leader lease, failover, CI evidence
ve operasyonel gözlemlenebilirlik sınırlarını anlamak.

0.14.0 worker geçişinde SQL migration'ını uygulamadan önce
[Kalıcı Yazma Sürüm Koruması](docs/kalici-yazma-surumleri.md) rehberini okuyun.

### Mevcut ORM'den Geçecek Ekip

Önce şunları oku:

- [Geçiş Planlayıcı](docs/migration-planner.md)
- [Outbox ve CDC Apply Runner](docs/outbox-cdc-apply-runner.md)
- [Kullanım Senaryosu Örnekleri](docs/use-case-examples.md)
- [Production Reçeteleri](docs/production-recipes.md)
- [Production Tuning Rehberi](docs/production-tuning-rehberi.md)

Hedef: kaynak veritabanı şemasını keşfetmek, hot route seçmek, Redis warm planı
oluşturmak, kaynak veritabanı baseline'ı ile CacheDB sonucunu karşılaştırmak ve cutover
kararını kanıtla vermek.

## Dokümanların Rolü

| Doküman | Rolü |
| --- | --- |
| [README](README.md) | Ürünün kısa konumlandırması ve ana karar kapısı |
| [Başlangıç Rehberi](docs/getting-started.md) | Sıfırdan çalışan ilk kullanım |
| [Deklaratif Repository Kullanımı](docs/deklaratif-repositoryler.md) | Önerilen repository-first API, route sözleşmeleri, warm, command, test ve geçiş adımları |
| [Kavramlar ve Kabuller](docs/kavramlar-ve-kabuller.md) | Arka plandaki tanımlar, kabuller ve tasarım sınırları |
| [Kullanım Senaryosu Örnekleri](docs/use-case-examples.md) | Gerçek hayat entity, query, update, delete, projection ve dashboard örnekleri |
| [Production Tuning Rehberi](docs/production-tuning-rehberi.md) | Redis memory, hot policy, route contract, write-behind ve Kubernetes tuning kararları |
| [Tuning Parametreleri](docs/tuning-parameters.md) | Property referansı ve varsayılan değerler |
| [Geçiş Planlayıcı](docs/migration-planner.md) | Mevcut SQL veritabanı sistemlerinden geçiş akışı |
| [Outbox ve CDC Apply Runner](docs/outbox-cdc-apply-runner.md) | Dış veritabanı değişiklikleri, outbox/CDC event'leri ve cache-only apply davranışı |
| [Periyodik Warm ve Aktif Veri Seti Uzlaştırması](docs/periodik-warm.md) | Deklaratif periyodik warm, Redis lease, sınırlı bekleme ve artımlı cache temizliği |
| [Veritabanı Sağlayıcı SPI](docs/veritabani-provider-spi.md) | PostgreSQL, MSSQL ve Oracle Database için storage provider sınırı |
| [Oracle Provider](docs/oracle-provider.md) | Oracle bağımlılık, değer, yazma, outbox, tuning ve kanıt sözleşmesi |
| [Production Reçeteleri](docs/production-recipes.md) | Production kullanım desenleri, BEST/ACCEPTABLE/ANTI-PATTERN ayrımı |
| [Mimari](docs/architecture.md) | İç mimari, veri akışı, registry, relation loading ve açık tasarım kararları |
| [Production Kanıt Rehberi](docs/production-test-report.md) | Tekrarlanabilir test hatları, rapor konumları ve kanıt sınırları |
| [Production Olgunluğu](docs/production-olgunlugu.md) | Tek güncel olgunluk ve yayına çıkma sözleşmesi |
| [Production Sertifikası](docs/production-sertifikasi.md) | Uygulamanın rota, veri eşitliği, bellek, failover, canary ve geri dönüş kontrolü |
| [Production GA Release Runbook](docs/production-ga-release-runbook.md) | Stabil GA release için sert go/no-go akışı |
| [CacheDB 0.19.0'a Geçiş](docs/upgrading-to-0.19.md) | Java 21 geçişi, isteğe bağlı özellik denetimi, SQL koruma DDL sırası (`V019`..`V019_7`) ve geri dönüş sınırları |
| [Java 21 ve Sanal Thread Hazırlığı](docs/sanal-thread-hazirligi.md) | Yaşam döngüsü yönetilen sanal thread'ler, monitörsüz sıcak yollar ve JFR sabitleme doğrulaması |
| [Sınırlandırılmış Redis Tekil Okumaları](docs/redis-read-coalescing.md) | İsteğe bağlı tekil okuma birleştirme, bellek ayırmaları ve gecikme dengeleri |
| [Redis Tekil Okuma Yapılandırması](docs/redis-tekil-okuma-yapilandirmasi.md) | Tekil okuma birleştirme ve uçuş içi sınırlar için çalışma zamanı ve Spring ayarları |
| [Sunucu Destekli Yakın Önbellek Geçersizleştirmesi](docs/sunucu-destekli-gecersizlestirme.md) | Redis `CLIENT TRACKING` L1 geçersizleştirme, Cluster hazırlığı ve karışık sürüm yayın güvenliği |
| [Yakın Önbellek İzleme Yapılandırması](docs/yakin-onbellek-izleme-yapilandirmasi.md) | L1 izleme modları ve ACL gereksinimleri için yapılandırma referansı |
| [Sınırlı Asenkron ve Reactor API'leri](docs/asenkron-reactor.md) | Asenkron repository sözleşmeleri, eşzamanlılık kapıları, bağlam aktarımı ve isteğe bağlı `cachedb-reactor` |
| [Redis Yerel Asenkron Okumaları](docs/redis-native-async.md) | Ek iş parçacığı aktarımsız yerel asenkron tekil ve pencereli toplu okuma yürütmesi |
| [Üretilen Repository ile Asenkron Erişim](docs/generated-repository-async.md) | Derleme zamanında üretilen `*Async` metotları, iptal ve hata sözleşmeleri |
| [Redis Aggregate ve Facet İşlemleri](docs/redis-aggregation.md) | Kiracı yalıtımlı `COUNT` ve `FACET` Lua yürütmesi, sahiplik denetimleri ve Cluster geri dönüşü |
| [COUNT/FACET Okuma Modeli](docs/count-facet-read-model.md) | Kira ile yenilenen, `MISSING`/`FRESH`/`STALE` durumlu açık toplam/grup okuma modelleri |
| [Önbellek Gözlemleri ve İzleme](docs/cache-gozlemlenebilirlik.md) | Bağımlılıksız gözlem kancaları ve isteğe bağlı Micrometer/OpenTelemetry entegrasyonu |
| [Redis Performans Ölçümleri](docs/performans-olcumleri.md) | Eşlenmiş JMH ölçüm yöntemi, aday oranları, ham T4 istisnası ve duman testi aracı |
| [Bileşik Aralık İndeksleri](docs/bilesik-aralik-indeksleri.md) | Sıralı bileşik indeksler, Long53 skor koruması, kilitli yeniden kurma ve kesin artık değerlendirme |
| [Bağımsız Redis İndeks Anlık Görünümleri](docs/redis-standalone-index-snapshots.md) | Standalone indeks anlık görüntü tutarlılığı ve pipeline sözleşmeleri |
| [Spring Data Geçiş Rehberi](docs/spring-data-migration.md) | İsteğe bağlı derleme zamanı Spring Data CRUD, türetilmiş sorgular, kapasite sınırları ve toplu silme |
| [Deklaratif Veri Kontrolleri](docs/deklaratif-veri-kontrolleri.md) | Rota düzeyinde deklaratif veri kontrolleri, sorgu kapasitesi ve kabul çitleri |
| [Aktif Veri Performans Kontrolleri](docs/aktif-veri-performans-kontrolleri.md) | Aktif küme korkulukları, sıcak kayıt sınırları ve çalışma zamanı profilleri |
| [Sınırlı Çalışma İşlemleri](docs/sinirli-calisma-islemleri.md) | Toplu L1, soft-TTL yenileme, nedensel belirteçler ve JDBC gruplama sınırları |
| [Redis Functions Geçişi](docs/redis-functions-upgrade.md) | Yan yana sürümlenen Redis Function kitaplıkları (`cachedb_v019`) ve kesintisiz geçiş kuralları |
| [Spring Cache Bağdaştırıcısı](docs/spring-cache.md) | Sıfır RTT L1 ve nesil çitiyle isteğe bağlı eşzamanlı `@Cacheable`/`@CachePut`/`@CacheEvict` |
| [Sınırlı Alan Şifreleme](docs/alan-sifreleme.md) | JCA `AES/GCM` `@CacheEncrypted` zarfları, AAD çerçevesi (`|` kısıtı) ve kör indeksler |
| [Üretilen Şifreli Codec ve Yazma Kuyruğu](docs/sifreli-codec-kuyruk.md) | Derleme zamanı şifreli codec'ler, `REDIS_ONLY` / `REDIS_AND_SOURCE` ve kuyruk/DLQ güvenliği |
| [Şifreli Depolama Sınırları](docs/sifreli-depolama.md) | Redis, SQL, yedekler, replikalar ve günlükler genelinde kriptografik kapsam sınırları |
| [Redis'te Sınırlı Yeniden Şifreleme](docs/redis-yeniden-sifreleme.md) | Anahtar rotasyonu ve yerleşik Redis kayıtlarının sınırlı çevrimiçi yeniden şifrelenmesi |
| [Sınırlı Saklama Süresi](docs/retention.md) | Yerleşik küme TTL/yaş saklama taramaları (`EVICT_CACHE` ve `DELETE`) |
| [Entity Kapsamında Tenant Veri Koruma](docs/tenant-veri-koruma.md) | Kaldığı yerden süren `purgeTenant`, kalıcı guard'lar, `reenableEmptyTenant` ve SQL `V019`..`V019_7` |
| [Kaynaktan İlk Doldurma](docs/initial-source-bootstrap.md) | Korumalı standalone ad alanları için sınırlı ilk doldurma (`CacheInitialNamespace`) |
| [Kaynaktan İlk Önbellek Yüklemesi](docs/kaynaktan-ilk-onbellek.md) | Kaynaktan ilk önbellek hazırlığı ve doğrulama adımları |
| [Mevcut Kimlikler İçin Sahiplik Hazırlığı](docs/source-owner-onboarding.md) | Korumalı kabul açılmadan önce yönetsel sahiplik envanteri hazırlığı |
| [Tenant Nesli Çalışma Sözleşmeleri](docs/tenant-generation-runtime.md) | Nesil dönemleri, eski olay reddi ve kalıcı üst sınır değişmezleri |
| [Kiracı Yazma Yaşam Döngüsü](docs/tenant-producer-lifecycle.md) | Yazıcı kaydı, kira yenileme ve kapanış drenaj kuralları |
| [Tenant Koruma Bileşenleri](docs/tenant-protection-components.md) | Guard'lar, günlük tabloları, katılımcılar ve sınırlı yeni kimlik/sürüm tahsis ediciler |
| [Kiracı Okumalarında Kuşak Çiti](docs/kiraci-okuma-citi.md) | Silme ve ilk doldurma geçişlerinde dağıtık L1/okuma/doldurma yolu çitlemesi |
| [Açık Kiracı Çalışma Zamanı Kaydı](docs/kiraci-runtime-katilimi.md) | Çoklu çalışma zamanı listesi kaydı ve kapsam doğrulaması |
| [Tanımla Çalışan Katalog Yenileme](docs/snapshot-projectionlar.md) | Deklaratif `SnapshotPlan` yenileme, spooling, kira ve atomik katalog yayını |
| [Snapshot Kaynakları ve İlişkiler](docs/snapshot-kaynak-basvurusu.md) | Tipli `@CacheSourceRecord` bağlamaları, `SnapshotPredicate` ve `SnapshotRelation` |
| [Tipli Snapshot, Çalışma Rolleri ve Tüketici Testleri](docs/tipli-snapshot-roller-testler.md) | `SnapshotRepository`, `CLIENT_ONLY`/`WORKER_ONLY` rolleri ve `InMemoryCacheRepository` |
| [Yakın Önbellek, Gruplanmış Toplamlar ve Bileşik İndeksler](docs/yakin-onbellek-facet-bilesik-indeksler.md) | Toplu L1, soft-TTL, nedensel okumalar, gruplanmış toplamlar ve bileşik indeks özeti |
| [Kalıcı Yazma Sürüm Koruması](docs/kalici-yazma-surumleri.md) | Worker yeniden başlatmalarında korunan kalıcı SQL entity/tombstone sürüm çitleri |
| [Kolon ve Alan Sınırları](docs/sema-kolon-sinirlari.md) | Sağlayıcıya duyarlı tanımlayıcı, parametre ve kolon genişliği doğrulaması |
| [Sürüm Geçmişi](docs/surum-gecmisi.md) | Sürüm zaman çizelgesi ve yayım durumu özeti |
| [v0.19.6 Sürüm Notları](docs/releases/v0.19.6.md) | Kompakt write-behind FCALL, toplu Cluster tamamlama, yazmasız sorgu planlayıcı, skor sınırlı ZSET taraması, SQL sağlayıcı/warm iyileştirmeleri, toplu asenkron okumalar ve bloklamasız korumalar |
| [v0.19.5 Sürüm Notları](docs/releases/v0.19.5.md) | Ham `byte[]` ikili Redis aktarımı, sıfır-GC off-heap halka-slab L1 katmanı, tek-RTT atomik Lua kiracı kotası, adaptif yazma birleştirici, kompakt ikili write-behind stream'leri ve sanal thread tampon havuzları |
| [v0.19.4 Sürüm Notları](docs/releases/v0.19.4.md) | Kilitsiz registry, doğrudan JDBC `ResultSet` okuması, decoded-only L1 yakın önbellek, sıfır-CAS ikili codec'ler, sorgu RTT azaltımı, toplu SQL/kiracı guard'ları ve ikili `SnapshotSpool` |
| [v0.19.3 Sürüm Notları](docs/releases/v0.19.3.md) | Özel Jedis alt sınıf `eval` sarmalayıcıları için `EVALSHA` uyumu ve tek geçişli `@CacheEncrypted` `~E1:` zarf başlığı korunumu |
| [v0.19.2 Sürüm Notları](docs/releases/v0.19.2.md) | Kompakt `BINARY_V2` ikili codec'ler, kilitsiz L1 yakın önbellek ve telemetri, havuzlu sıkıştırma ve şifreleme, tembel keyset imleçleri ve toplu Redis/JDBC G/Ç |
| [v0.19.1 Sürüm Notları](docs/releases/v0.19.1.md) | Oracle `NLSSORT=BINARY` keyset sayfalama düzeltmesi, OpenJ9/HotSpot JFR taşınabilirliği, üç sağlayıcıda `StockDashboard` örnekleri ve CI/dokümantasyon sertleştirmesi |
| [v0.19.0 Sürüm Notları](docs/releases/v0.19.0.md) | Java 21 tabanı, sanal thread'ler, okuma birleştirme, L1 izleme, asenkron/Reactor, Spring Data/Cache, şifreleme, saklama süresi ve kiracı temizleme |
| [v0.18.1 Sürüm Notları](docs/releases/v0.18.1.md) | Bileşik şema korumaları, slota göre nedensel okuma, yenileme havuzları ve Java 17 bakım tabanı |
| [v0.18.0 Sürüm Notları](docs/releases/v0.18.0.md) | Toplu L1, soft-TTL yenileme, nedensel belirteçler, kiracılı batch, gruplamalar ve bileşik indeksler |
| [v0.17.0 Sürüm Notları](docs/releases/v0.17.0.md) | Jackson'sız üretilen JSON codec'ler, katı soğuk/sıcak gecikme kapıları ve yansımasız serileştirme |
| [v0.16.0 Sürüm Notları](docs/releases/v0.16.0.md) | Kiracı yalıtımı, şema yükseltme, içerik sıkıştırma ve izleyiciler |
| [v0.15.1 Sürüm Notları](docs/releases/v0.15.1.md) | Snapshot imleç yalıtımı ve sağlayıcı paketleme düzeltmeleri |
| [v0.15.0 Sürüm Notları](docs/releases/v0.15.0.md) | Sayısal deltalar, koşullu güncellemeler ve aktif küme operasyonel kontrolleri |
| [v0.14.0 Sürüm Notları](docs/releases/v0.14.0.md) | Tipli snapshot'lar, istemci/worker çalışma rolleri, kalıcı yazma çitleri ve bellek içi test kiti |
| [v0.13.0 Sürüm Notları](docs/releases/v0.13.0.md) | Genişletilmiş kaynak tipleri, snapshot sayfalama, bölümlü outbox, atomik yazma grupları, havuzlu SQL sequence ve Redis Cluster bağdaştırıcıları |
| [v0.12.0 Sürüm Notları](docs/releases/v0.12.0.md) | Derleme zamanı `@CacheSourceRecord` çözücüleri ve parametreli snapshot koşulları |
| [v0.11.0 Sürüm Notları](docs/releases/v0.11.0.md) | Eşit seviyede Oracle desteği, sağlayıcıya özel şema DDL'i, canlı kanıtlar ve çalıştırılabilir Oracle örneği |
| [v0.10.1 Sürüm Notları](docs/releases/v0.10.1.md) | Örnek projelerde anonim bağımlılık eşitliği ve kanıt eksikliğinde derlemeyi durduran uygulama sertifikası |
| [v0.10.0 Sürüm Notları](docs/releases/v0.10.0.md) | Derlenebilir migration projection'ları, toplu SQL Server yazmaları, uygulama sertifikası ve anonim Maven dağıtımı |
| [v0.9.0 Sürüm Notları](docs/releases/v0.9.0.md) | Derleme zamanı çıkarımı, doğrudan cursor sayfaları, tipli route referansları, route kapasite kanıtı ve açık kalıcılık yardımcıları |
| [v0.8.0 Sürüm Notları](docs/releases/v0.8.0.md) | Sözleşmeye bağlı cursor, repository varsayılanı, tipli warm/işler, kalıcı batch ve provider eşdeğerliği |
| [v0.7.1 Sürüm Notları](docs/releases/v0.7.1.md) | Temiz runner'da Maven plugin çözümleme ve değişmez sample tüketimi |
| [v0.7.0 Sürüm Notları](docs/releases/v0.7.0.md) | Deklaratif repository'ler, açık route kapsamı, güvenli güncelleme, derleme zamanında periyodik warm, test araçları ve provider eşdeğerliği |
| [v0.6.0 Sürüm Notları](docs/releases/v0.6.0.md) | Deklaratif domain, üretilen relation/projection/route yüzeyleri, dayanıklı işler ve yükseltme notları |
| [v0.5.0 Sürüm Notları](docs/releases/v0.5.0.md) | Periyodik warm, uzlaştırma, doğrulama kanıtları ve production sınırları |
| [Stable Release Launch Kit](docs/stable-release-launch-kit.md) | GitHub açıklaması, release mesajı ve stable release konumlandırması |
| [Public Beta Launch Kit](docs/public-beta-launch-kit.md) | Geçmiş public beta release konumlandırması |
| [Release Checklist](docs/release-checklist.md) | Release öncesi kontrol listesi |

## Türkçe Yazım Kuralı

Türkçe dokümanlarda doğal Türkçe kullanılmalıdır. İngilizce metinlerin bire bir
çevirisi kabul edilmez.

Kural:

- `ı`, `İ`, `ğ`, `ş`, `ö`, `ü`, `ç` karakterleri doğru kullanılmalıdır.
- Teknik terimler gereksiz çevrilmemelidir: `projection`, `route contract`,
  `write-behind`, `hot set`, `warm`, `cutover` gibi terimler korunabilir.
- Açıklama cümleleri Türkçe düşünce akışına uygun yazılmalıdır.
- Kod, property ve sınıf adları çevrilmemelidir.
- Yeni doküman eklendiğinde mümkünse hem İngilizce hem Türkçe karşılığı
  planlanmalıdır; Türkçe tarafı eksik bırakılmamalıdır.

Kalite kontrolü:

```powershell
pwsh tools\ci\check-tr-docs.ps1
```
