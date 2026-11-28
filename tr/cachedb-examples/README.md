# CacheDB Etkileşimli Operasyon ve Yük Demosu

**CacheDB için etkileşimli trafik üretici, Yönetim Paneli (`/cachedb-admin`) ve SQL Geçiş Planlayıcı (Migration Planner) deneme ortamı.**

[English](../../cachedb-examples/README.md) | Türkçe

> **Yeni bir uygulama mı geliştiriyorsunuz?** Doğrudan bağımsız [**PostgreSQL**](../../sample-cache-database-postgresql/README.tr.md), [**SQL Server**](../../sample-cache-database-mssql/README.tr.md) veya [**Oracle**](../../sample-cache-database-oracle/README.tr.md) Spring Boot örneklerinden başlayın. Trafik profillerini, bellek koruma sınırlarını (guardrail) ve Geçiş Planlayıcı ekranlarını tarayıcı üzerinden deneyimlemek istediğinizde bu modülü kullanın.

---

## Doğru Başlangıç Noktasını Seçin

| Amaç | Önerilen Başlangıç |
| :--- | :--- |
| Spring Boot + PostgreSQL servisi geliştirmek | [PostgreSQL Örneği](../../sample-cache-database-postgresql/README.tr.md) |
| Spring Boot + SQL Server servisi geliştirmek | [SQL Server Örneği](../../sample-cache-database-mssql/README.tr.md) |
| Spring Boot + Oracle servisi geliştirmek | [Oracle Örneği](../../sample-cache-database-oracle/README.tr.md) |
| Canlı simülasyon trafiği altında `/cachedb-admin` panelini incelemek | Aşağıdaki [Hızlı Başlangıç](#hızlı-başlangıç-spring-boot-yük-demosu) adımı |
| Mevcut bir SQL şemasından geçiş provası yapmak | Aşağıdaki [Geçiş Planlayıcı Akışı](#geçiş-planlayıcı-akışı) adımı |

---

## Hızlı Başlangıç: Spring Boot Yük Demosu

Proje kök dizininden tek komutla yerel Redis + PostgreSQL altyapısını ve etkileşimli Spring Boot demo uygulamasını başlatın:

```powershell
./tools/ops/demo/run-spring-boot-load-demo.ps1
```

Uygulama ayağa kalktığında tarayıcıdan açın:

- **Etkileşimli Yük Üretici:** `http://127.0.0.1:8090/demo-load`
- **CacheDB Yönetim Paneli:** `http://127.0.0.1:8090/cachedb-admin?lang=tr`
- **SQL Geçiş Planlayıcı:** `http://127.0.0.1:8090/cachedb-admin/migration-planner?lang=tr`

### Yük Senaryosunu Çalıştırma

Demo ortamı örnek bir e-ticaret veri seti (`1.800` müşteri, `1.400` ürün, `4.500` sepet, `3.600` sipariş ve `54.000` sipariş satırı — toplam `65.300` kayıt) içerir:

1. `http://127.0.0.1:8090/demo-load` ekranını açıp **Seed Demo Data** düğmesine tıklayın.
2. **`LOW`** trafik profilini başlatın ve `/cachedb-admin` ekranından anlık işlem hacmini, L1/Redis isabet oranlarını ve write-behind gecikmelerini izleyin.
3. Ardından **`MEDIUM`** ve **`HIGH`** (kampanya saati yoğunluğu) profillerine geçerek otomatik çalışma profili geçişlerini (`STANDARD` -> `BALANCED` -> `AGGRESSIVE`) ve bellek koruma sınırlarını gözlemleyin.

---

## Geçiş Planlayıcı Akışı

Mevcut bir SQL veritabanındaki sorgu yollarını kod yazmadan önce test etmek için:

1. `http://127.0.0.1:8090/cachedb-admin/migration-planner?lang=tr` ekranını açın.
2. **Demo şemayı kur ve seed et** düğmesiyle örnek tabloları ve SQL görünümlerini oluşturun.
3. **Şema Keşfi** çalıştırıp önerilen bir akışı (ör. müşteri sipariş zaman çizelgesi) seçin.
4. Geçiş planını ve isteğe bağlı Java `@CacheEntity` / `@CacheRepository` iskelet kodunu üretin.
5. Önce **Dry-Run Warm** (Redis verisini değiştirmez), ardından **Staging Warm** çalıştırın.
6. **Yan Yana Karşılaştırma** adımıyla CacheDB ve SQL sonuçlarının birebir eşleştiğini doğrulayıp geçiş raporunu indirin.

---

## Spring Boot Olmadan Çalıştırma (Standalone Java)

Saf `cachedb-starter` kurulumunu Spring Boot dışında denemek isterseniz:

```powershell
mvn -q -pl cachedb-examples -am exec:java `
  "-Dexec.mainClass=com.reactor.cachedb.examples.demo.DemoLoadMain" `
  "-Dcachedb.demo.redisUri=redis://default:welcome1@127.0.0.1:56379" `
  "-Dcachedb.demo.jdbcUrl=jdbc:postgresql://127.0.0.1:55432/postgres" `
  "-Dcachedb.demo.jdbcUser=postgres" `
  "-Dcachedb.demo.jdbcPassword=postgresql"
```

Özet-öncelikli projection ve sınırlı ilişki önizleme kalıpları için [`DemoOrderReadModelPatterns.java`](../../cachedb-examples/src/main/java/com/cachedb/examples/demo/DemoOrderReadModelPatterns.java) sınıfına, tüm ayarlar için [Tuning Parametreleri](../docs/tuning-parameters.md) rehberine göz atabilirsiniz.

---

## Sorun Giderme

| Belirti | Çözüm |
| :--- | :--- |
| Yük profili veri eksik uyarısı veriyor | Önce **Seed Demo Data** düğmesini çalıştırıp tamamlanmasını bekleyin. |
| Geçiş Planlayıcı aday akış listelemiyor | **Demo şemayı kur ve seed et** adımını çalıştırdıktan sonra şema keşfini tekrarlayın. |
| `8090` portu kullanımda | Önceki demo sürecini durdurun veya farklı bir uygulama portu tanımlayın. |
