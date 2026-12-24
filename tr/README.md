# CacheDB

**Java 21 ve Spring Boot için derleme zamanında üretilen, Redis öncelikli aktif veri kalıcılığı ve okuma modeli (read-model) çatısı — PostgreSQL, SQL Server ve Oracle Database desteğiyle.**

[English](../README.md) | Türkçe

[![Son Sürüm](https://img.shields.io/github/v/release/esasmer-dou/cache-database?display_name=tag&sort=semver)](https://github.com/esasmer-dou/cache-database/releases/latest)
[![CI](https://github.com/esasmer-dou/cache-database/actions/workflows/ci-unit-and-contracts.yml/badge.svg?branch=main)](https://github.com/esasmer-dou/cache-database/actions/workflows/ci-unit-and-contracts.yml)
[![Java 21+](https://img.shields.io/badge/Java-21%2B-ed8b00.svg)](https://openjdk.org/projects/jdk/21/)
[![Lisans: MIT](https://img.shields.io/badge/Lisans-MIT-0b7285.svg)](../LICENSE)

[Neden CacheDB?](#neden-cachedb) · [5 Dakikada Kurulum](#5-dakikada-spring-boot-kurulumu) · [Temel Kavramlar](#temel-kavramlar) · [Öne Çıkan Özellikler](#öne-çıkan-özellikler) · [Çalışan Örnekler](#çalışan-örnek-uygulamalar) · [Dokümantasyon](#dokümantasyon)

---

## Neden CacheDB?

Yüksek trafikli servislerde ilişkisel veritabanının önüne dağınık `@Cacheable` anotasyonları veya elle yazılmış Redis anahtarları koymak bir süre sonra bellek taşmalarına, SQL-önbellek tutarsızlıklarına ve N+1 ilişki darboğazlarına yol açar.

**CacheDB**, **ORM kolaylığını derleme zamanında doğrulanan net çalışma sınırlarıyla** birleştirir:

- **Sıcak operasyonel okumalar doğrudan Redis'ten döner** — milisaniye altı tekil okumalar, ekran odaklı projection modelleri, sıralı zaman çizelgeleri ve bileşik imleç (keyset cursor) sorguları.
- **SQL kalıcı doğruluk kaynağı olarak kalır** — değişiklikler sürüm korumalı asenkron write-behind ile **PostgreSQL**, **SQL Server** veya **Oracle Database**'e yazılır; arşiv ve geçmiş sorguları açık SQL yollarını (`@SourceRoute`) kullanır.
- **Çalışma zamanında sıfır reflection** — `cachedb-processor` derleme sırasında entity, sorgu, projection ve limitleri doğrular; tip güvenli Spring bean'lerini ve Jackson'sız JSON codec'lerini üretir.
- **Öngörülebilir bellek ve gecikme** — aktif veri pencereleri (hot policy), ilişki sınırları, veri boyutu bütçeleri ve tenant kotaları Redis belleğini tasarım aşamasında koruma altına alır.

```mermaid
flowchart LR
    App["Spring Boot / Java 21 Servisi"] --> Repo["@CacheRepository (Derleme Zamanında Üretilen)"]
    Repo -->|Sıcak Okuma ve Projection| Redis["Redis 8 / Cluster + İsteğe Bağlı L1"]
    Repo -->|Kabul Edilen Yazmalar| Stream["Sürüm Korumalı Write-Behind"]
    Stream -->|Toplu Kalıcı Yazım| SQL[("PostgreSQL / SQL Server / Oracle")]
    Repo -->|Açık @SourceRoute| SQL
```

> **Ne zaman kullanılmalı:** Aktif verinin Redis'ten düşük gecikmeyle sunulup kalıcı geçmişin SQL'de tutulduğu yüksek hacimli operasyonel API'ler, e-ticaret vitrinleri, sipariş/müşteri zaman çizelgeleri, stok/katalog okuma modelleri ve çok kiracılı (multi-tenant) SaaS servisleri.
>
> **Ne zaman kullanılmamalı:** CacheDB, rastgele dinamik SQL join'lerini şeffaf biçimde önbelleğe alan bir ara katman **değildir**. Redis'te bulunmayan bir kayıt otomatik SQL taraması başlatmaz; soğuk geçmiş açıkça `@SourceRoute` ile okunur.

---

## 5 Dakikada Spring Boot Kurulumu

CacheDB **1.0.0**, **Java 21+** gerektirir (Java 17 üzerinde kalan projeler `0.18.1` bakım sürümünü kullanabilir). Paketler doğrudan herkese açık Maven deposundan indirilir; **GitHub token'ı, ek `settings.xml` ayarı veya kaynak kod derlemesi gerekmez.**

### 1. Maven Bağımlılıklarını Ekleyin (`pom.xml`)

`cachedb-bom` içe aktarın, veritabanı sağlayıcı starter'ınızı seçin ve `cachedb-processor` tanımlayın:

```xml
<properties>
    <cachedb.version>1.0.0</cachedb.version>
</properties>

<dependencyManagement>
    <dependencies>
        <dependency>
            <groupId>com.reactor.cachedb</groupId>
            <artifactId>cachedb-bom</artifactId>
            <version>${cachedb.version}</version>
            <type>pom</type>
            <scope>import</scope>
        </dependency>
    </dependencies>
</dependencyManagement>

<dependencies>
    <!-- Yalnızca BİR SQL sağlayıcı starter'ı seçin: postgres, mssql veya oracle -->
    <dependency>
        <groupId>com.reactor.cachedb</groupId>
        <artifactId>cachedb-spring-boot-starter-postgres</artifactId>
    </dependency>
    <dependency>
        <groupId>com.reactor.cachedb</groupId>
        <artifactId>cachedb-annotations</artifactId>
    </dependency>

    <!-- İsteğe bağlı: Yönetim Paneli ve Geçiş Planlayıcı Arayüzü -->
    <dependency>
        <groupId>com.reactor.cachedb</groupId>
        <artifactId>cachedb-spring-boot-starter-admin</artifactId>
    </dependency>

    <!-- Uygulamanızda henüz bir Spring DataSource yoksa ekleyin -->
    <dependency>
        <groupId>org.springframework.boot</groupId>
        <artifactId>spring-boot-starter-jdbc</artifactId>
    </dependency>
    <dependency>
        <groupId>org.postgresql</groupId>
        <artifactId>postgresql</artifactId>
        <scope>runtime</scope>
    </dependency>
</dependencies>

<build>
    <plugins>
        <plugin>
            <artifactId>maven-compiler-plugin</artifactId>
            <configuration>
                <annotationProcessorPaths>
                    <path>
                        <groupId>com.reactor.cachedb</groupId>
                        <artifactId>cachedb-processor</artifactId>
                        <version>${cachedb.version}</version>
                    </path>
                </annotationProcessorPaths>
            </configuration>
        </plugin>
    </plugins>
</build>

<repositories>
    <repository>
        <id>cachedb-public</id>
        <url>https://esasmer-dou.github.io/cache-database/maven2</url>
    </repository>
</repositories>
```

| SQL Veritabanı | Starter Paketi | JDBC Sürücüsü |
| :--- | :--- | :--- |
| **PostgreSQL** | `cachedb-spring-boot-starter-postgres` | `org.postgresql:postgresql` |
| **SQL Server** | `cachedb-spring-boot-starter-mssql` | `com.microsoft.sqlserver:mssql-jdbc` |
| **Oracle Database** | `cachedb-spring-boot-starter-oracle` | `com.oracle.database.jdbc:ojdbc17` (geçişli gelir) |

### 2. `application.yml` Yapılandırması

```yaml
spring:
  datasource:
    url: jdbc:postgresql://127.0.0.1:5432/app
    username: app
    password: app

cachedb:
  enabled: true
  profile: production
  redis:
    uri: redis://127.0.0.1:6379
  registration:
    source: jdbc
    fail-on-unknown-entity: true
    entities:
      CustomerEntity:
        hot-entity-limit: 50000
        page-size: 100
        hot-policy:
          mode: STATE_WINDOW
          state-column: status
          state-values: [ACTIVE]
```

### 3. Entity Tanımlayın

Kalıcı alanlar açık anotasyonlarla işaretlenir; üretilen codec'lerin reflection kullanmadan erişebilmesi için alanlar `private` veya `final` olmamalıdır:

```java
@CacheEntity(table = "customers", redisNamespace = "customers")
public class CustomerEntity {
    @CacheId(column = "customer_id")
    public Long customerId;

    @CacheColumn("tax_number")
    public String taxNumber;

    @CacheColumn("customer_type")
    public String customerType;

    @CacheColumn("status")
    public String status;

    public CustomerEntity() {}
}
```

### 4. Repository Tanımlayın ve Kullanın

`cachedb-processor` sorgu alanlarını, filtreleri ve limitleri derleme anında denetler ve Spring bean'ini otomatik üretir:

```java
@CacheRepository(entity = CustomerEntity.class)
public interface CustomerRepository extends CacheDbRepository<CustomerEntity, Long> {

    @CacheLookup(idParameter = "customerId")
    HotLookup<CustomerEntity> detail(Long customerId);

    @SourceRoute(value = "customer-archive", maxRows = 100, timeoutSeconds = 10)
    @CacheRouteQuery(
            predicates = @CachePredicate(field = "customerType"),
            orderBy = @CacheOrder(field = "customerId", direction = CacheOrder.Direction.DESC)
    )
    List<CustomerEntity> archiveByType(String customerType, int limit);
}
```

Üretilen `CustomerRepository` arayüzünü doğrudan servisinize enjekte edin:

```java
@Service
public class CustomerService {
    private final CustomerRepository customers;

    public CustomerService(CustomerRepository customers) {
        this.customers = customers;
    }

    public WriteReceipt<CustomerEntity, Long> register(CustomerEntity customer) {
        // Aktif veri politikasına uygunsa Redis'e yazar ve kalıcı SQL yazım kuyruğuna ekler
        return customers.save(customer);
    }

    public CustomerEntity getActive(long id) {
        // Milisaniye altı Redis okuması; örtük SQL taraması başlatmaz
        return customers.detail(id).orElseThrow(status ->
                new ResponseStatusException(HttpStatus.NOT_FOUND, "Müşteri aktif sette değil: " + status));
    }
}
```

---

## Temel Kavramlar

| Kavram | CacheDB'deki Karşılığı |
| :--- | :--- |
| **Hot Policy (Aktif Veri Politikası)** | Hangi kayıtların Redis'te tutulacağını belirler (`COUNT_WINDOW` son $N$ kayıt, `TIME_WINDOW` son $X$ gün, `STATE_WINDOW` `ACTIVE`/`OPEN` gibi durumlar veya `COMPOSITE` birleşimler). |
| **Projection (`@CacheProjectionRecord`)** | Liste, zaman çizelgesi ve sıralı top-$N$ panolar için tüm entity ağacını yüklemek yerine Redis'te tutulan küçük Java `record` okuma modelleri. |
| **Sınırlı İlişkiler (`@CacheRelation`)** | Detay ekranlarında açıkça ve üst sınırla yüklenen alt kayıt önizlemeleri (ör. müşterinin son 20 siparişi). Görünmez lazy-loading veya N+1 sürprizi yoktur. |
| **Warm ve Periyodik Uzlaştırma** | `@WarmRoute` ve `@CacheScheduledWarm`; dry-run önizlemesi, dağıtık Redis lider kilidi ve kaldığı yerden devam eden (checkpoint) işlerle SQL verisini Redis'e hazırlar. |
| **Soğuk / Arşiv Yolları (`@SourceRoute`)** | Aktif Redis penceresi dışındaki geçmiş veriler, raporlar ve dışa aktarımlar için satır ve zaman aşımı sınırlı açık SQL sorguları. |

---

## Öne Çıkan Özellikler

- **Derleme Zamanı Repository ve Codec Üretimi:** `@CacheRepository`, `@HotRoute`, `@WarmRoute`, `@SourceRoute` ve sıfır reflection'lı akış (streaming) JSON codec'leri.
- **L1 Yakın Önbellek ve Okuma Birleştirme (Read Coalescing):** Sunucu destekli Redis geçersizleştirme (invalidation) ile çalışan uygulama içi L1 önbellek, soft-TTL arka plan yenilemesi ve yoğun tekil anahtarlar için isteğe bağlı single-flight okuma birleştirme.
- **Bileşik İndeksler ve İmleçli Sayfalama:** Tam 64-bit `Long` + sözlüksel (lexical) bileşik indeksler, keyset seek sayfalama ve hazır pano sayaçları için `CountFacetReadModel`.
- **Java 21 Sanal İş Parçacıkları, Asenkron ve Reactor:** Carrier-pinning oluşturmayan sanal iş parçacığı (virtual thread) yürütmesi, `AsyncEntityRepository` (`CompletableFuture`) ve isteğe bağlı `cachedb-reactor` (`Mono`/`Flux`) adaptörleri.
- **Spring Ekosistemi Uyumu:** `cachedb-spring-data` ile derleme zamanı Spring Data (`Repository` / `CrudRepository` / `Page` / `Slice` / `Window`) ve senkron Spring `@Cacheable` / `@CachePut` / `@CacheEvict` desteği.
- **Çok Kiracılı Yönetim ve Veri Koruma:** `@CacheTenantId` izolasyonu, tenant kotaları, AES-GCM alan şifreleme (`@CacheEncrypted`), `@CacheRetention` saklama politikaları ve entity kapsamlı tenant silme (purge).
- **Yönetim Paneli, Geçiş Planlayıcı ve Gözlemlenebilirlik:** `/cachedb-admin` yönetim ekranı (canlı ortamda iç ağ veya gateway arkasında konumlandırılmalıdır), SQL-CacheDB yan yana Geçiş Planlayıcı, `cachedb:doctor` derleme denetçisi ve Micrometer / OpenTelemetry metrik-izleme desteği.

---

## Çalışan Örnek Uygulamalar

Docker Compose, veri hazırlama (seed/warm), projection, stok panosu ve hazır Postman koleksiyonlarıyla tam kapsamlı Spring Boot REST API örneklerini hemen çalıştırabilirsiniz:

| Örnek Proje | Veritabanı ve Port | İçerik |
| :--- | :--- | :--- |
| [**PostgreSQL Örneği**](../sample-cache-database-postgresql/README.tr.md) | PostgreSQL 16 (`:8091`) | E-ticaret ve operasyon API'si, projection, katalog snapshot, Spring Data, Spring Cache, asenkron/Reactor ve Postman koleksiyonları |
| [**SQL Server Örneği**](../sample-cache-database-mssql/README.tr.md) | SQL Server 2022 (`:8092`) | SQL Server kilit/izolasyon ayarlarıyla uyarlanmış birebir aynı iş alanı ve REST API sözleşmesi |
| [**Oracle Örneği**](../sample-cache-database-oracle/README.tr.md) | Oracle Database 23ai (`:8093`) | Oracle sequence, zaman aşımı ve JDBC ayarlarıyla uyarlanmış birebir aynı iş alanı ve REST API sözleşmesi |
| [**Operasyon ve Yük Demosu**](cachedb-examples/README.md) | PostgreSQL + Yük Arayüzü (`:8090`) | Etkileşimli trafik üretici (`LOW` / `MEDIUM` / `HIGH`), canlı `/cachedb-admin` ekranı ve Geçiş Planlayıcı provası |

### On Dakikalık Öğrenme Akışı

1. Yukarıdaki örneklerden birini `docker compose up -d` ve `SPRING_PROFILES_ACTIVE=demo mvn spring-boot:run` ile başlatın.
2. `POST /api/demo/seed` çağrısıyla örnek müşteri, ürün ve sipariş verilerini oluşturun.
3. `GET /api/orders/archive?customerId=1&limit=10` ile sınırlı SQL arşiv yolunu gözlemleyin.
4. `POST /api/warm/orders/customer/1?limit=100&projectionOnly=true` ile müşteri sipariş projection'ını Redis'e ısıtın.
5. `GET /api/customers/1/orders?limit=10` ile sıcak Redis imleçli sayfasını okuyun ve `/cachedb-admin` ekranından canlı metrikleri inceleyin.

---

## Dokümantasyon

Tam dizin: [**Doküman Haritası**](DOKUMAN_HARITASI.md)

| Konu | Rehber |
| :--- | :--- |
| **Başlangıç ve Mimari** | [Başlangıç Rehberi](docs/getting-started.md) · [Kavramlar ve Kabuller](docs/kavramlar-ve-kabuller.md) · [ORM Alternatifi Rehberi](docs/orm-alternative.md) · [Mimari](docs/architecture.md) |
| **Repository ve Okuma Modelleri** | [Deklaratif Repository Kullanımı](docs/deklaratif-repositoryler.md) · [Snapshot Projection'lar](docs/snapshot-projectionlar.md) · [Periyodik Warm](docs/periodik-warm.md) · [Kullanım Senaryosu Örnekleri](docs/use-case-examples.md) |
| **Performans ve İndeksleme** | [Yakın Önbellek, Facet ve İndeksler](docs/yakin-onbellek-facet-bilesik-indeksler.md) · [Bileşik Aralık İndeksleri](docs/bilesik-aralik-indeksleri.md) · [COUNT/FACET Okuma Modeli](docs/count-facet-read-model.md) · [Redis Okuma Birleştirme](docs/redis-read-coalescing.md) |
| **Spring, Asenkron ve Güvenlik** | [Spring Boot Starter](docs/spring-boot-starter.md) · [Spring Data](docs/spring-data-migration.md) · [Spring Cache](docs/spring-cache.md) · [Asenkron ve Reactor](docs/asenkron-reactor.md) · [Tenant Veri Koruma](docs/tenant-veri-koruma.md) |
| **Geçiş ve Operasyon** | [Geçiş Planlayıcı](docs/migration-planner.md) · [Production Tuning Rehberi](docs/production-tuning-rehberi.md) · [Tuning Parametreleri](docs/tuning-parameters.md) · [Production Sertifikası](docs/production-sertifikasi.md) · [Gözlemlenebilirlik ve Grafana/Prometheus Paketi](docs/gozlemlenebilirlik-panolari.md) |
| **Sağlayıcılar ve Sürümler** | [Veritabanı Sağlayıcı SPI](docs/veritabani-provider-spi.md) · [Oracle Provider](docs/oracle-provider.md) · [Maven Central Yayımlama](docs/maven-central-yayimlama.md) · [v1.0.0 Sürüm Notları](docs/releases/v1.0.0.md) · [Sürüm Geçmişi](docs/surum-gecmisi.md) |

---

## Topluluk ve Lisans

- [Değişiklik Günlüğü](../CHANGELOG.md) · [İndirmeler ve Sürümler](https://github.com/esasmer-dou/cache-database/releases)
- [Katkıda Bulunma](../CONTRIBUTING.md) · [Davranış Kuralları](../CODE_OF_CONDUCT.md)
- [Güvenlik Politikası](../SECURITY.md) · [Destek](../SUPPORT.md)
- [MIT Lisansı](../LICENSE) ile lisanslanmıştır.
