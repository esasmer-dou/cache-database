# Production Olgunluğu

İngilizce sürüm: [../../PRODUCTION_GA_CRITERIA.md](../../PRODUCTION_GA_CRITERIA.md)

Bu belge, CacheDB için tek ve güncel olgunluk kaynağıdır. Diğer hazırlık
belgeleri bu sayfaya yönlendirir; ayrı bir durum veya eksik listesi tutmaz.

## Ürün Kararı

CacheDB; sınırları açıkça tanımlanmış rotalar için kararlı, production
ortamlarında kullanılabilecek Redis-first bir kalıcılık ve okuma modeli
framework'üdür. Şeffaf bir cache veya her Redis kaçırmasında SQL'e dönen genel
amaçlı bir katman değildir.

Framework sürümü ile uygulamanın canlıya geçişi iki ayrı karardır:

| Karar | Sorumlu | Gerekli sonuç |
| --- | --- | --- |
| Numaralandırılmış framework paketi yayımlamak | CacheDB bakım ekibi | Paketlenen çalışma zamanının mevcut doğruluk, sağlayıcı ve performans sonuçları incelenir; etiket/sürüm, belgeler ve paket sağlama toplamları doğrulanır. İstisnalar ve eksik topoloji kanıtı açıklanır. Bu sonuç tam GA onayı değildir. |
| Production GA sürümünü onaylamak | CacheDB bakım ekibi | Fiziksel Data Guard kanıtı dahil, aşağıdaki framework kontrollerinin tamamı aynı değişmez etiket üzerinde geçmelidir. |
| Bir uygulama rotasını CacheDB'ye geçirmek | Uygulama ekibi | Uygulamanın staging kanıtlarıyla `cachedb:certify` başarılı olmalıdır. |
| Yönetilen Redis veya SQL HA topolojisi için uygunluk iddiasında bulunmak | Uygulama ve platform ekipleri | Gerçek staging topolojisinde failover tetiklenmeli ve sonuç doğrulanmalıdır. |

Framework kontrollerinin geçmesi, herhangi bir uygulama için kendiliğinden rota,
kapasite, failover, canary veya geri dönüş kanıtı oluşturmaz.

## Numaralandırılmış Paketin Yayımlanması

Paket yayımında, paketlenen çalışma zamanı için önceden incelenmiş test sonuçları
kullanılır. Yalnızca yayın süreci veya belgeler değiştiğinde çalışma zamanı yeniden
derlenmez; geçmiş başarılı testler tekrarlanmaz. Etiket, POM sürümleri, paket listesi
ve SHA-256 sağlama toplamları doğrulanır. Paketlenen kodun commit'i ve kabul
sınırları açıkça belirtilir. Özel depoya kayıt aktarımı ve kanonik kayıt birleştirme,
numaralandırılmış bir paketi yayımlamanın ön koşulu değildir; isteğe bağlı tanılama
araçlarıdır. Başarısız tanılama kayıtları değiştirilmez; paket yayımı bu kayıtları
başarılı kabul sonucuna dönüştürmez. Aşağıdaki Production GA ve uygulamanın
canlıya geçiş kontrolleri ayrı kalır.

## Production GA Framework Kontrolleri

`1.0.0`, **Özellik ve Performans Dondurma** politikasıyla SemVer `1.x` hattını
başlatan numaralandırılmış bir framework paket sürümüdür (`1.0.x` genel API ve
iletim biçimini bozmadan yalnızca hata, kararlılık ve güvenlik düzeltmeleri
sunar). Sürüm notlarında ham T4 (`PASS_BY_ACCEPTANCE_EXCEPTION`) ve ayrı fiziksel
Data Guard / topoloji doğrulama sınırları açıkça belirtilir. Kararlı sürüm
numarası veya başarılı `FrameworkPackage` dağıtım kontrolü, tam GA onayı olarak
sunulamaz. Varsayılan hazırlık kapsamı `ProductionGA` olarak kalır; aynı commit
üzerindeki Data Guard workflow'u başarılı değilse bu kontrol başarısız olur.

| Kontrol | Zorunlu kanıt |
| --- | --- |
| Doğruluk ve uyumluluk | Tüm reactor testleri, public API karşılaştırması, generated code derlemesi, provider eşdeğerliği, eski yazma ve replay kontrolleri geçer. |
| Redis koordinasyonu | Çok podlu consumer kimliği, leader lease, pending claim, kesinti sonrası toparlanma, retry ve DLQ kanıtları geçer. |
| PostgreSQL provider | Write-behind, kaynak rotası, warm, outbox/checkpoint ve sample provider kontrolleri geçer. |
| SQL Server provider | Version korumalı batch yazma, throughput eşiği, yeniden başlatma ve bağlantı yenileme, lock sınıflandırması, outbox/checkpoint, migration ve çok podlu apply kontrolleri geçer. |
| Oracle provider | Sürüm kontrollü MERGE batch'i, eski sürüm ve eşzamanlı insert kontrolleri, sınırlı okuma grupları, gecikmeli ağ, throughput eşiği, yeniden başlatma ve bağlantı yenileme, outbox/checkpoint, migration ve çok pod sahiplik kontrolleri geçer. |
| Oracle topoloji toparlanması | Self-hosted fiziksel Data Guard hattı; redo uygulamayı, planlı switchover'ı, primary kaybını, eski bağlantının reddedilmesini, çok adresli Oracle JDBC servis tanımı üzerinden Hikari toparlanmasını, her geçişten sonra provider davranışını ve eski primary'nin boşluksuz standby olarak yeniden devreye alınmasını kanıtlar. Sonuç RAC, FAN/ONS, FCF, uygulamaya özel RTO/RPO veya sıfır veri kaybı sertifikası değildir. |
| Okuma performansı | Projection-first, partitioned relation top-N ve ranked-window benchmark eşikleri geçer. |
| Migration araçları | Şema keşfi derlenebilir projection record ve partitioned relation loader üretir; warm, veri eşitliği, bellek ve rapor testleri geçer. |
| Operasyon | Yönetim arayüzü isteğe bağlı açılır; metrikler, backlog, retry, DLQ, projection gecikmesi, bellek baskısı ve reconciliation durumu izlenebilir. |
| Dağıtım | Binary, source, Javadoc, POM, BOM, checksum ve release paketi değişmezdir; anonim Maven erişimi ile GitHub Release kontrolü geçer. |
| Dokümantasyon | İngilizce ve Türkçe başlangıç sayfaları, sürüm notları, örnekler ve bağlantı kontrolleri geçer. |

Bu kontroller `Framework Readiness`, `Production Evidence`, elle çalıştırılan
self-hosted `Oracle Data Guard Evidence`, `Public Maven Repository Publish` ve
`Production GA Release Readiness` workflow'larıyla uygulanır.

## Uygulama Production Sertifikası

Her uygulama `cachedb-certification` dizinini tutar ve şu komutu çalıştırır:

```bash
mvn verify -Pproduction-certification
```

Aşağıdaki alanlardan biri eksik veya tutarsızsa komut başarısız olur:

- ekran, API, batch, worker ve raporların tamamını kapsayan rota envanteri
- her rota için açık CacheDB kullanım şekli
- warm ve SQL kaynağı ile CacheDB sonucu arasındaki veri eşitliği kanıtı
- Redis bellek bütçesi kanıtı
- Redis ve seçilen SQL provider için failover kanıtı
- canary kanıtı
- denenmiş geri dönüş kanıtı
- çözümlenmemiş engel bulunmaması
- manifestteki rota sayısı ile CSV satır sayısının aynı olması

Kopyalanabilir dizin yapısı ve Maven ayarı için
[Production Sertifikası](production-sertifikasi.md) belgesini kullan.

## Altyapı Sınırları

Aşağıdakiler eksik framework özelliği değil, uygulamanın altyapı sorumluluğudur:

- CacheDB, temsilî bir yerel fiziksel Data Guard toparlanmasını kanıtlayabilir.
  Buna karşılık müşterinin yönetilen Redis failover'ını, SQL Server Always On
  veya PostgreSQL HA geçişini, Oracle RAC/Data Guard servis topolojisini,
  gateway politikasını, VPN hattını ya da Kubernetes topolojisini library
  reposundan sertifikalandıramaz.
- SQL'e CacheDB dışından yazılıyorsa outbox/CDC ya da ölçülmüş bir
  reconciliation rotası gerekir.
- Redis'in yazmayı kabul etmesi ile SQL kalıcılığının tamamlanması ayrı ve
  izlenebilir olaylardır.
- Arşiv, raporlama, dışa aktarma ve sınırsız geçmiş açık SQL rotalarında kalır.
- İş yükü, payload, ağ yolu veya kaynak limiti önemli ölçüde değişirse uygulama
  sertifikası yeniden çalıştırılır.

## Yayına Çıkma Kararı

**Production GA sürümü için GO:** bütün framework kontrolleri aynı etiket üzerinde
geçer; yayımlanan artifact'ler anonim olarak indirilebilir ve checksum değerleri
eşleşir.

**Uygulama geçişi için GO:** kararlı framework sürümü kullanılır,
`cachedb:certify` temsilî staging kanıtlarıyla geçer ve ekip oluşan raporu
onaylar.

**NO-GO:** zorunlu framework kontrolünün atlanması, eksik rota envanteri, eksik
kanıt dosyası, veri eşitsizliği, Redis bütçesinin aşılması, çözümlenmemiş engel,
başarısız failover veya denenmemiş geri dönüş.
