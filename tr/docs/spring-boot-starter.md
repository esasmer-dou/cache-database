# Spring Boot Starter

English version: [../../docs/spring-boot-starter.md](../../docs/spring-boot-starter.md)

Çok tablodan hazırlanan, kimlikle okunan cevap katalogları için [Tanımla Çalışan Katalog Yenileme](snapshot-projectionlar.md) rehberine bakın. Bu geliştirme API'sinde zamanlama, geçici dosya ve sahiplik denetimli yayın framework'e aittir; uygulama planı ve ayarları tanımlar.

Bu proje iki farklı şekilde kullanılabilir:

- `cachedb-examples` içindeki standalone/demo çalışma biçimi
- başka bir Java uygulamasına kütüphane olarak gömülü kullanım

Bu doküman ikinci yolu anlatır. Odak noktası, CacheDB'yi mevcut Spring Boot
uygulamasına eklemek ve yönetim panelini aynı uygulama portu üzerinden
yayınlamaktır.

Production'da hangi kullanım yüzeyinin seçileceği için ayrıca
[Production Reçeteleri](./production-recipes.md) dokümanına bak.
Geleneksel ORM kullanımına karşı daha üst seviyede konumlandırma için ayrıca [CacheDB Bir ORM Alternatifi Olarak](./orm-alternative.md) dokümanına bak.
Mevcut SQL veritabanı + ORM geçişleri için ayrıca [Geçiş Planlayıcı](./migration-planner.md) dokümanına bak.
Planlayıcı, seçilen akış için Redis çalışma setini dry-run modunda
hesaplayabilir veya staging ortamında gerçekten önceden ısıtabilir. Ayrıca
bağlı kaynak veritabanı şemasını inceleyip kök/çocuk tablo adaylarını çıkarabilir,
binding'e hazır kod iskeleti üretebilir ve canlıya geçmeden önce kaynak veritabanı sonucuyla CacheDB sonucunu yan yana karşılaştırabilir.
Release hazırlığı ve production sınırları için ayrıca [Production GA Criteria](../../PRODUCTION_GA_CRITERIA.md) ve [Release Checklist](./release-checklist.md) dokümanlarına bak.

## Önerilen Production Başlangıcı

Çoğu ekip için önerilen varsayılan yol şu:

1. `CacheDatabase` bean'ini Spring Boot otomatik oluştursun.
2. Üretilmiş registrar'lar entity'leri otomatik kaydetsin.
3. Uygulama route'larını `@CacheRepository` arayüzlerinde tanımla.
4. Bu arayüzleri uygulama servislerine enjekte et.
5. Düşük seviyeli binding veya provider repository'lerini yalnızca framework ve operasyon altyapısında kullan.

Bu yol, başlangıç maliyetini düşük tutar ve CacheDB'nin birinci önceliği olan
düşük çalışma zamanı ek yükü hedefinden ödün vermez.

### Şema Sahipliği ve Başlangıç Sırası

DDL değişikliklerini tek bir bileşen yönetmelidir. Şemayı Spring SQL init,
Flyway veya Liquibase oluşturuyorsa CacheDB'yi `VALIDATE_ONLY` modunda tut.
Starter, `CacheDatabase` bean'ini uygulamanın veritabanı hazırlığı tamamlandıktan
sonra başlatır. Böylece şema doğrulaması ve worker'lar migration betikleriyle
yarışmaz.

```java
@Bean
CacheDatabaseConfigCustomizer schemaOwnership() {
    return (builder, properties) -> builder.schemaBootstrap(
            SchemaBootstrapConfig.builder()
                    .mode(SchemaBootstrapMode.VALIDATE_ONLY)
                    .autoApplyOnStart(true)
                    .build()
    );
}
```

`CREATE_IF_MISSING` modunu yalnızca DDL'in tek sahibi CacheDB ise kullan. Bu mod
çoğunlukla yerel geliştirme ortamına uygundur; başka bir şema yöneticisiyle aynı
anda çalıştırılmamalıdır.

### Deklaratif Uygulama Yüzeyi

Entity bazlı policy değerlerini yapılandırmada, uygulama davranışını ise
deklaratif repository arayüzlerinde tut:

```yaml
cachedb:
  registration:
    source: jdbc
    fail-on-unknown-entity: true
    entities:
      OrderEntity:
        hot-entity-limit: 100000
        page-size: 100
        entity-ttl-seconds: 0
        page-ttl-seconds: 60
        hot-policy:
          mode: TIME_WINDOW
          time-column: order_date
          hot-for-seconds: 7776000
```

Entity paketindeki `package-info.java` dosyasına şunu ekle:

```java
@com.reactor.cachedb.annotations.CacheDomain
package com.acme.orders.domain;
```

Entity processor paket registrar'ını üretir. Repository processor ise her
`@CacheRepository(springBean = true)` arayüzü için reflection kullanmayan bir
implementasyon ve Spring yapılandırması üretir. `springBean` varsayılan olarak
açıktır.

```java
@CacheRepository(entity = OrderEntity.class)
public interface OrderRepository extends CacheDbRepository<OrderEntity, Long> {

    @CacheLookup(idParameter = "orderId", relation = "lines",
            relationLimitParameter = "linePreview", maxRelationRows = 50)
    HotLookup<OrderEntity> detail(Long orderId, int linePreview);
}

@Service
public final class OrderService {
    private final OrderRepository orders;

    public OrderService(OrderRepository orders) {
        this.orders = orders;
    }
}
```

Üretilen varsayılan bean adı, repository adının küçük harfle başlayan biçimidir;
örneğin `orderRepository`. Farklı paketlerde aynı basit ada sahip repository'ler
varsa bean sahipliğini açıkça belirt:

```java
@CacheRepository(entity = SalesOrderEntity.class, springBeanName = "salesOrders")
public interface Orders extends CacheDbRepository<SalesOrderEntity, Long> {
}
```

Processor, aynı derlemede çakışan repository bean adlarını Spring başlangıcına
bırakmadan reddeder. Üretilen route kataloğu bean'leri ise her zaman paket adıyla
birlikte benzersiz ad kullanır.

Spring kaydı bilinçli olarak iki aşamalıdır. Önce tüm generated entity’ler kendi
policy değerleri ve JDBC kaynaklarıyla kaydedilir; ilişki ve sayfa yükleyicileri
ancak bütün alt repository’ler bilindikten sonra bağlanır. Böylece constructor
ile verilen relation loader üzerinden ana entity policy değerinin alt entity’ye
taşınması engellenir. `fail-on-unknown-entity=true`, hatalı policy anahtarını
varsayılan değere düşürmek yerine uygulama başlangıcında reddeder.

## En Hızlı Giriş Yolları

### Düz Java, düşük seviyeli başlangıç

```java
JedisPooled jedis = new JedisPooled("redis://127.0.0.1:6379");
DataSource dataSource = ...;

try (CacheDatabase cacheDatabase = CacheDatabase.bootstrap(jedis, dataSource)
        .production()
        .keyPrefix("app-cache")
        .register(com.reactor.cachedb.examples.entity.GeneratedCacheModule::registerJdbcBacked)
        .start()) {
    OrderRepository orders = new OrderRepositoryCacheDbImplementation(cacheDatabase);
}
```

Implementasyon adı derleme zamanında üretilir. Spring Boot kullanıcıları sınıfı
elle oluşturmak yerine arayüzü enjekte etmelidir. Bu düz Java örneğindeki paket
registrar'ı düşük seviyeli kayıt köprüsüdür.

Üretilen binding sınıfları artık daha düşük ceremony ile kullanılabilir:

```java
UserEntityCacheBinding.register(cacheDatabase);
OrderEntityCacheBinding.register(cacheDatabase);

EntityRepository<UserEntity, Long> users = UserEntityCacheBinding.repository(cacheDatabase);
List<UserEntity> activeUsers = users.query(
        QueryFilter.eq("status", "ACTIVE"),
        50,
        QuerySort.asc("username")
);
```

Standart relation loader tip güvenli ve sınırlı metadata'dan üretilir. Özel
page loader yine doğrudan entity üzerinde tanımlanabilir:

```java
@CacheEntity(
        table = "cachedb_example_users",
        redisNamespace = "users",
        pageLoader = UserPageLoader.class
)
public class UserEntity {
    @CacheRelation(
            target = OrderEntity.class,
            mappedBy = "userId",
            kind = CacheRelation.RelationKind.ONE_TO_MANY,
            maxRowsPerParent = 50,
            parentBatchSize = 32,
            orderBy = {"createdAt DESC", "orderId DESC"}
    )
    public List<OrderEntity> orders;
}
```

Bu tanımdan sonra generated binding, üretilen relation loader'ı ve özel page
loader'ı kendi bağlar:

```java
UserEntityCacheBinding.register(cacheDatabase);
```

Böylece uygulama kodunda relation loader oluşturma ve `new UserPageLoader()`
seremonisi ortadan kalkar. Yalnızca istisnai relation stratejilerinde
`@CacheEntity.relationLoader` kullan; repository bağımlılıklarını generated
binding constructor üzerinden verebilir.

Processor artık package seviyesinde toplu registrar da üretir:

```java
CacheDatabase cacheDatabase = CacheDatabase.bootstrap(jedis, dataSource)
        .production()
        .keyPrefix("app-cache")
        .register(com.reactor.cachedb.examples.entity.GeneratedCacheModule::registerJdbcBacked)
        .start();
```

Bu da çoğu uygulamada `ExampleBindings` benzeri elle yazılmış toplayıcı register sınıflarına olan ihtiyacı ortadan kaldırır.

Bu yol şu durumlarda uygundur:

- küçük bir API yüzeyi istiyorsan
- iyi varsayılanlarla hızlı başlamak istiyorsan
- sonra gerekirse tam config builder yoluna inmek istiyorsan

### Spring Boot, en az seremoni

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
      UserEntity:
        hot-entity-limit: 50000
        page-size: 100
        hot-policy:
          mode: COUNT_WINDOW
```

Bu ayarlarla şunlar hazır gelir:

- `CacheDatabase` bean'i oluşur
- foreground ve background Redis havuzları ayrılır
- yönetim paneli aynı porttan yayınlanır
- production odaklı write-behind ve guardrail varsayılanları gelir
- worker consumer adları için otomatik runtime `instanceId` çözülür
- cleanup/report/history benzeri tekil döngüler için Redis leader lease devreye girer

### Çok Pod'lu Kubernetes Varsayılanları

Spring Boot starter artık tipik çok pod senaryosunu varsayılan olarak daha güvenli kurar:

- write-behind, DLQ replay, projection refresh ve incident-delivery DLQ worker'ları ortak consumer group kullanmaya devam eder
- consumer name'lere otomatik olarak pod-unique `instanceId` soneki eklenir
- cleanup/report/history benzeri singleton döngüler Redis leader lease ile tek pod'da aktif tutulur

Varsayılan `instanceId` çözme sırası:

1. `cachedb.runtime.instance-id`
2. `CACHE_DB_INSTANCE_ID`
3. `HOSTNAME`
4. `POD_NAME`
5. `COMPUTERNAME`
6. üretilen UUID

Önerilen Kubernetes başlangıcı:

```yaml
cachedb:
  enabled: true
  profile: production
  redis:
    uri: redis://redis:6379
    background:
      enabled: true
  runtime:
    append-instance-id-to-consumer-names: true
    leader-lease-enabled: true
    leader-lease-segment: coordination:leader
```

`cachedb.runtime.instance-id` değerini ancak uygulama seviyesinde açık bir kimlik istediğin durumda ver. Kubernetes'te çoğu zaman varsayılan hostname/pod-name çözümü doğru seçimdir.

Aynı host üzerinde local multi-instance smoke koşarken bunun tersini yap: her
process için açık `cachedb.runtime.instance-id` ver ya da
[run-multi-instance-coordination-smoke.ps1](../../tools/ops/cluster/run-multi-instance-coordination-smoke.ps1)
script'ini kullan. Tek workstation genelde tek `HOSTNAME` paylaştığı için,
sadece hostname çözümüyle ilerlemek gerçek pod davranışında görmeyeceğin
consumer kimliği sorunlarını saklayabilir.

## Kullanım Modları

### 1. Düz Java kütüphanesi

Bu yol, `CacheDatabase` nesnesini kendin bootstrap etmek istediğinde uygundur.

Minimum parçalar:

- `cachedb-annotations`
- `cachedb-processor`
- `cachedb-starter`
- kendi `DataSource` tanımın
- kendi `JedisPooled` tanımın

### 2. Spring Boot starter

Bu yol, Spring Boot'un şu işleri üstlenmesini istediğinde uygundur:

- `CacheDatabase` bean'ini oluşturmak
- `JedisPooled` bean'ini config'ten kurmak
- mevcut Spring `DataSource` bean'ini kullanmak
- CacheDB yönetim panelini Spring Boot web sunucusunun aynı portundan yayınlamak
- yönetim paneli sayfasını Thymeleaf ile render etmek

Yönetim paneli varsayılan olarak şu taban yolundan açılır:

- `/cachedb-admin`
- `/cachedb-admin/migration-planner`

Yani ikinci bir public admin portu açılmaz. Uygulamanın host ve port'u neyse
yönetim paneli de aynı porttan servis edilir.

## Minimum Bağımlılıklar

### Hangi DataSource Bağımlılığını Eklemeliyim?

CacheDB Spring Boot starter, Spring JDBC veya JPA auto-configuration yerine
geçmez. Uygulamanın zaten sahip olduğu `DataSource` bean'ini kullanır.

| Uygulamada zaten ne var? | `spring-boot-starter-jdbc` eklenmeli mi? | Neden |
| --- | --- | --- |
| `spring-boot-starter-data-jpa` | Hayır | JPA zaten Spring `DataSource` yolunu oluşturur |
| `spring-boot-starter-jdbc` | Hayır | Gerekli `DataSource` yolu zaten vardır |
| Elle tanımlanmış `DataSource` bean'i | Hayır | CacheDB bu bean'i kullanabilir |
| JDBC/JPA/DataSource yok | Evet | Spring'in `DataSource` oluşturması için JDBC yolu gerekir |

Gerekli sözleşme basittir: CacheDB autoconfiguration çalıştığında uygulamada
kullanılabilir tek bir Spring `DataSource` olmalı ya da hangi `DataSource`'un
kullanılacağı açıkça seçilmelidir.

### Düz Java

```xml
<dependencies>
    <dependency>
        <groupId>com.reactor.cachedb</groupId>
        <artifactId>cachedb-annotations</artifactId>
        <version>${cachedb.version}</version>
    </dependency>
    <dependency>
        <groupId>com.reactor.cachedb</groupId>
        <artifactId>cachedb-starter</artifactId>
        <version>${cachedb.version}</version>
    </dependency>
    <dependency>
        <groupId>redis.clients</groupId>
        <artifactId>jedis</artifactId>
    </dependency>
    <dependency>
        <groupId>org.postgresql</groupId>
        <artifactId>postgresql</artifactId>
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
```

### Spring Boot

```xml
<dependencies>
    <dependency>
        <groupId>com.reactor.cachedb</groupId>
        <artifactId>cachedb-annotations</artifactId>
        <version>${cachedb.version}</version>
    </dependency>
    <dependency>
        <groupId>com.reactor.cachedb</groupId>
        <artifactId>cachedb-spring-boot-starter</artifactId>
        <version>${cachedb.version}</version>
    </dependency>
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
```

Notlar:

- `cachedb-spring-boot-starter`, JDBC starter yerine geçmez.
- Spring tarafında yine bir `DataSource` gerekir.
- Dependency örnekleri geriye dönük varsayılan olduğu için PostgreSQL'i gösterir.
  SQL Server için `cachedb-spring-boot-starter-mssql`, Oracle Database için
  `cachedb-spring-boot-starter-oracle` kullan ve uygun `cachedb.sql.provider`
  değerini seç.
- `JedisPooled` bean'i yoksa starter bunu `cachedb.redis.uri` değerinden oluşturur.
- Eski `cachedb.redis-uri` alias'i geriye uyumluluk için çalışmaya devam eder.
- `cachedb.profile` şu değerleri kabul eder: `default`, `development`, `production`, `benchmark`, `memory-constrained`, `minimal-overhead`.
- üretilmiş package registrar'ları `ServiceLoader` ile otomatik keşfedilir; normal Spring Boot yolunda entity binding'leri için elle `register(...)` çağrısı gerekmez
- tamamen manuel binding registration istiyorsan `cachedb.registration.enabled=false` kullanabilirsin
- `cachedb.registration.source=metadata-only` geriye uyumlu varsayılandır; read-through ve ön yükleme için sınırlı JDBC kaynak yükleyicilerini açmak istiyorsan `jdbc` değerini açıkça seç
- `cachedb.registration.entities.<EntityName>` her generated entity’yi ayrı ayarlar; `fail-on-unknown-entity=true` eski veya hatalı entity adlarını başlangıçta reddeder
- `cachedb.runtime.append-instance-id-to-consumer-names=true` çok pod'lu güvenli varsayılandır; consumer group'ları ortak bırakır ama consumer adlarını pod-unique yapar
- `cachedb.runtime.leader-lease-enabled=true` cleanup/report/history döngülerini Redis leader lease altına alır; böylece her pod aynı singleton işi koşmaz

### Spring Boot ile MSSQL

SQL Server kullanıyorsan normal Spring `DataSource` kurulumun kalır. Buna ek
olarak MSSQL provider modülünü ve Microsoft JDBC driver'ını eklersin:

```xml
<dependency>
    <groupId>com.reactor.cachedb</groupId>
    <artifactId>cachedb-storage-mssql</artifactId>
    <version>${cachedb.version}</version>
</dependency>
<dependency>
    <groupId>com.microsoft.sqlserver</groupId>
    <artifactId>mssql-jdbc</artifactId>
    <scope>runtime</scope>
</dependency>
```

Sonra provider seçimini açıkça yaparsın:

```yaml
spring:
  datasource:
    url: jdbc:sqlserver://sqlserver:1433;databaseName=app;encrypt=true;trustServerCertificate=false
    username: app
    password: app

cachedb:
  enabled: true
  profile: production
  sql:
    provider: mssql
    mssql:
      lock-timeout-millis: 5000
      query-timeout-seconds: 10
      transaction-isolation: serializable
      restore-lock-timeout-after-transaction: true
  redis:
    uri: redis://redis:6379
```

BEST: Yazma trafiği yüksek servislerde CacheDB write-behind için ayrı SQL Server
pool kullan ve bu pool'u cluster toplam worker concurrency'sine göre boyutlandır.
Uygulamanın ana SQL pool'unu paylaşıyorsan
`restore-lock-timeout-after-transaction=true` açık kalmalı; böylece CacheDB'nin
ayarladığı `LOCK_TIMEOUT` başka SQL koduna sızmaz.

### Spring Boot ile Oracle Database

Oracle provider starter, Oracle storage modülünü ve desteklenen `ojdbc17`
çalışma zamanı sürücüsünü birlikte getirir:

```xml
<dependency>
    <groupId>com.reactor.cachedb</groupId>
    <artifactId>cachedb-spring-boot-starter-oracle</artifactId>
</dependency>
```

```yaml
spring:
  datasource:
    url: jdbc:oracle:thin:@//oracle:1521/APP_SERVICE
    username: app
    password: ${DB_PASSWORD}

cachedb:
  enabled: true
  profile: production
  sql:
    provider: oracle
    oracle:
      query-timeout-seconds: 10
      transaction-isolation: read_committed
      duplicate-race-retries: 2
      empty-string-policy: reject
  redis:
    uri: redis://redis:6379
```

Oracle komutunda kimlik, Redis kabulünden önce bilinmelidir. Kalıcı yazma
sıralaması için sayısal sürüm kolonu gerekir. Oracle boş metni `NULL` olarak
sakladığı için varsayılan davranış boş metni reddeder. Değer, outbox, havuz ve
HA kanıt sözleşmesinin tamamı için [Oracle Provider](oracle-provider.md)
belgesini kullan.

## İlk Çalışan Düz Java Örneği

```java
JedisPooled jedis = new JedisPooled("redis://127.0.0.1:6379");
DataSource dataSource = ...;

CacheDatabase cacheDatabase = CacheDatabase.bootstrap(jedis, dataSource)
        .development()
        .keyPrefix("app-cache")
        .register(com.reactor.cachedb.examples.entity.GeneratedCacheModule::registerJdbcBacked)
        .start();
```

Bu kurulum şu katmanları açmış olur:

- Redis merkezli repository/session çalışma zamanı
- write-behind worker'lar
- istenirse standalone yönetim paneli

Aşağıdaki durumlarda tam `CacheDatabaseConfig.builder()` yoluna inmek mantıklıdır:

- schema bootstrap davranışını değiştireceksen
- write-behind detaylarını el ile ayarlayacaksan
- guardrail ayarlarını özel yapacaksan
- page cache veya projection refresh davranışını ince ayarlayacaksan

## Deklaratif Sorgu ve Lookup Kullanımı

Sorgu şeklini servis koduna dağıtma. Filtre, sıralama, limit, Redis coverage ve
kaynak veritabanı sınırını repository arayüzünde tut:

```java
@CacheRepository(entity = OrderEntity.class)
public interface OrderRepository extends CacheDbRepository<OrderEntity, Long> {

    @HotRoute(value = "customer-order-timeline",
            population = HotRoute.Population.DECLARED_WARM,
            projection = OrderSummary.class,
            pageSize = 100, hotWindow = 1_000,
            memoryBudgetBytes = 16_777_216L,
            coverageScopeParameter = "customerId")
    @CacheRouteQuery(
            predicates = @CachePredicate(field = "customerId", parameter = "customerId"),
            orderBy = {
                    @CacheOrder(field = "orderDate", direction = CacheOrder.Direction.DESC),
                    @CacheOrder(field = "orderId", direction = CacheOrder.Direction.DESC)
            },
            windowParameter = "window"
    )
    HotWindow<OrderSummary> timeline(long customerId, WindowRequest window);

    @CacheLookup(idParameter = "orderId", relation = "lines",
            relationLimitParameter = "linePreview", maxRelationRows = 50)
    HotLookup<OrderEntity> detail(Long orderId, int linePreview);

    @WarmRoute(value = "warm-customer-order-timeline", from = "timeline",
            maxRows = 1_000, maxRowsParameter = "maxRows",
            coverageScopeParameter = "customerId", targetParameter = "target")
    CacheWarmPlan warmTimeline(long customerId, int maxRows, CacheWarmTarget target);
}
```

```java
List<OrderSummary> firstPage = orders.timeline(
        customerId,
        WindowRequest.first(24)
).completeItems();

OrderEntity detail = orders.detail(orderId, 8)
        .orElseThrow(status -> mapHotLookupFailure(orderId, status));
```

Processor; hatalı alan adlarını, uyumsuz parametreleri, kullanılmayan
argümanları, güvensiz pencereleri, yinelenen route adlarını ve geçersiz warm
sözleşmelerini derleme sırasında reddeder. İlişki yükü ağır ekranlarda önce
summary projection, ardından sınırlı ve açık detay lookup kullan. Redis'te veri
olmaması kalıcı 404 anlamına gelmez ve örtülü SQL fallback başlatmamalıdır.

`population`, yalnızca Redis'ten çalışan yolun temsil edici veri kümesine nasıl
ulaşacağını açıkça belirtir:

| Strateji | Kullanım durumu |
| --- | --- |
| `ON_DEMAND` | Trafik veya açık uygulama kodu sınırlı veri kümesini Redis'e alır |
| `DECLARED_WARM` | Uygulama başlamadan önce generated `@WarmRoute` bulunmalıdır |
| `WRITE_FED` | CacheDB komutları veya değişiklik akışı yolu sürekli güncel tutar |
| `EXTERNAL` | Doldurma ve coverage sorumluluğu izlenen harici bir süreçtedir |

Starter, coverage anahtarları çakışacağı için global hızlı erişim route adı
çakışmalarını reddeder. `/actuator/cachedb`, sınırlı generated route envanterini
ve `hotRoutePopulation` dağılımını yayımlar. Micrometer tarafında yalnızca dört
sabit strateji değeri taşıyan
`cachedb.routes.hot.population{strategy=...}` metriği bulunur. Testte sözleşmeyi
reflection kullanmadan doğrulayabilirsin:

```java
cacheDb.requireDeclaredWarmRoute("customer-order-timeline");
cacheDb.warmAndRequireCoverage(
        orders.warmTimeline(42L, 1_000, CacheWarmTarget.PROJECTIONS_ONLY),
        Duration.ofMinutes(5)
);
```

## Minimal Overhead Modu

CacheDB'yi gömülü kütüphane gibi kullanıyor ve yönetim paneli ya da yönetim
telemetrisine ihtiyacın yoksa, açık bir minimal-overhead profili kullanman daha
doğru olur.

Düz Java:

```java
CacheDatabaseConfig config = CacheDatabaseProfiles.minimalOverhead();

CacheDatabase cacheDatabase = new CacheDatabase(jedis, dataSource, config);
cacheDatabase.start();
```

Bu profil neleri kapatır:

- admin monitoring worker'ları
- monitoring history buffer'ları
- alert route history buffer'ları
- performance history buffer'ları
- incident delivery manager
- admin report worker
- standalone admin HTTP server

Çalışmaya devam edenler:

- Redis merkezli repository/session çalışma zamanı
- write-behind
- dead-letter recovery
- schema bootstrap/validation akışı

Semeru JDK 21 ile alınan odaklı benchmark sonucu:

- benchmark scripti: `tools/ops/benchmark/measure-admin-monitoring-overhead.ps1`
- `disabledThreadDelta=0`
- `enabledIncidentThreadDelta=1`
- `activeMinusNoopBytes=4259840`

Bu ölçüm tam uygulama benchmark'ı değildir. Yalnızca admin kapalıyken ek admin
thread açılmadığını ve aktif collector yolunun no-op yola göre daha fazla heap
tuttuğunu gösteren hedefli bir doğrulamadır.

## İlk Çalışan Spring Boot Örneği

```java
@SpringBootApplication
public class DemoApplication {
    public static void main(String[] args) {
        SpringApplication.run(DemoApplication.class, args);
    }
}
```

`application.yml`:

```yaml
server:
  port: 8080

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
  admin:
    enabled: true
    http-enabled: true
    base-path: /cachedb-admin
    dashboard-enabled: true
    title: Benim CacheDB Admin
    request-queue-capacity: 128
    background-worker-threads: 2
    background-queue-capacity: 32
    max-request-body-bytes: 1048576
    job-status-ttl-seconds: 86400
```

Bu kurulumla:

- Spring Boot uygulaman aynı `server.port` üzerinde çalışmaya devam eder
- CacheDB yönetim paneli aynı porttan yayınlanır; çünkü `http-enabled` açıkça verilmiştir
- dış yönetim paneli URL'i şu olur:
  - `http://127.0.0.1:8080/cachedb-admin`

Üretim erişim kuralı:

- `/cachedb-admin/**` yollarını gateway veya operasyon ağı arkasında tut
- platform standardın buysa TLS'i gateway veya reverse proxy üzerinde sonlandır
- gateway authentication kullan veya CacheDB token auth için `cachedb.admin.auth-enabled=true` tanımla
- warm ve karşılaştırma worker sayısını bu işler için ayrılan SQL connection pool kapasitesinin altında tut
- istek ve arka plan kuyruklarını sınırlı tut; aşırı yük, JVM belleğini büyütmek yerine açık hata üretmelidir
- iş durumu Redis'te saklanır; ayarlanan süre dolana kadar başka bir pod da sonucu okuyabilir

## Üretim İçin Varsayılan Redis Topolojisi

Spring Boot starter artık ayrılmış Redis havuzlarını varsayılan üretim
reçetesi olarak kabul eder.

Varsayılan davranış:

- repository veri yolu `cachedb.redis.pool.*` havuzunu kullanır
- worker/admin/telemetry arka plan yolu `cachedb.redis.background.pool.*` havuzunu kullanır
- background Redis URI ayarlanmazsa foreground URI kullanılır

Varsayılan havuz boyutları:

- foreground: `maxTotal=64`, `maxIdle=16`, `minIdle=4`
- background: `maxTotal=24`, `maxIdle=8`, `minIdle=2`
- foreground timeout'ları: `connection=2000ms`, `read=5000ms`, `blockingRead=15000ms`
- background timeout'ları: `connection=2000ms`, `read=10000ms`, `blockingRead=30000ms`

Varsayılan yapılandırma:

```yaml
cachedb:
  redis:
    uri: redis://127.0.0.1:6379
    pool:
      max-total: 64
      max-idle: 16
      min-idle: 4
    background:
      enabled: true
      uri: redis://127.0.0.1:6379
      pool:
        max-total: 24
        max-idle: 8
        min-idle: 2
```

Neden önemli:

- repository okumaları write-behind/recovery/admin trafiğiyle aynı havuzda birikmez
- karışık yük altında p95 okuma gecikmesi daha stabil olur
- foreground SLA ile background bakım trafiği daha temiz ayrışır
- worker stream read komutları foreground ile aynı kısa read timeout'u kullanmaz; bu da blocking Redis komutlarında sahte `SocketTimeoutException: Read timed out` gürültüsünü azaltır

Eski tek-pool davranışını istiyorsan:

```yaml
cachedb:
  redis:
    background:
      enabled: false
```

Eğer kendi foreground `JedisPooled` bean'ini veriyorsan ve ayrılmış havuz yapısı
da istiyorsan, ek olarak `cacheDbBackgroundJedisPooled` adlı bean'i de expose et.

## Çok Pod'lu Deklaratif Periyodik Warm

SQL'deki sınırlı bir route sabit gecikme, sabit aralık veya cron ile düzenli
olarak Redis'e alınacaksa `@CacheScheduledWarm` kullanılır. Aynı metot her
pod'da kaydedilir; Redis lease sayesinde cluster genelinde yalnızca bir pod JDBC
loader'ı çalıştırır. Lease sahibi çalışma boyunca heartbeat gönderir. Diğer
pod'lar sınırlı süre bekler ve tamamlanan işi ikinci kez çalıştırmaz.

```java
@CacheScheduledWarm(
        name = "active-order-window",
        fixedDelayString = "${app.warm.orders.fixed-delay:PT15M}",
        lockAtMostForString = "PT2M",
        lockWaitTimeoutString = "PT20S",
        minimumIntervalString = "PT15M",
        reconcileHotSet = true
)
public CacheWarmPlan activeOrders() {
    long cutoff = Instant.now().minus(Duration.ofDays(90)).getEpochSecond();
    return domain.orders().warmPlan(
            "active-order-window",
            domain.orders().queries().activeOrderWindowQuery(cutoff, 1000),
            1000
    );
}
```

Metot parametre almaz ve sınırlı bir `CacheWarmPlan` döndürür. Reconciliation,
artık aktif veri policy'sine uymayan entity ve projection verisini yalnızca
Redis'ten kaldırır; SQL kaydını silmez veya değiştirmez. Scheduled warm,
doğrudan SQL yazıları için sıfır gecikmeli CDC değildir. Ayrıntılı sözleşme ve
kapasite hesabı için [Periyodik Warm ve Aktif Veri Seti
Uzlaştırması](periodik-warm.md) belgesini oku.

## Spring Boot İçinde Minimal Overhead

Spring entegrasyonu kalsın ama yönetim paneli ve admin monitoring ek yükü
olmasın istiyorsan:

```yaml
cachedb:
  enabled: true
  redis:
    uri: redis://127.0.0.1:6379
  admin:
    enabled: false
```

Bu durumda:

- CacheDB runtime çalışmaya devam eder
- Spring Boot `/cachedb-admin/*` yollarını yayınlamaz
- `CacheDatabase` içinde admin monitoring kapatılır
- performance collection no-op collector yoluna geçer
- admin tarafı history ve delivery worker'ları başlamaz

## Starter Neleri Oluşturur

Eksikse starter şu bean ve bileşenleri oluşturur:

- `JedisPooled`
- `CacheDatabaseConfig`
- `CacheDatabase`
- `cachedb.scheduled-warm.enabled=true` ise `CacheScheduledWarmRegistry`, scheduler ve Redis lease coordinator
- `cachedb.admin.http-enabled=true` ise Spring Boot servlet konteyneri içinde aynı porttan çalışan native CacheDB admin API servlet'i
- `cachedb.admin.http-enabled=true` ise aynı base path altında Thymeleaf ile render edilen yönetim paneli sayfası

Bu tasarım sayesinde yönetim paneli aynı porttan gelir ve Spring Boot modunda
ikinci bir dahili HTTP sunucusu açılmaz.

## Yönetim Panelinin Spring Boot Portundan Yayınlanması

Davranış:

- dış kullanıcı Boot uygulamasının base path'i altından yönetim paneline erişir
- yönetim paneli içindeki API çağrıları da bu base path'e göre çalışır
- admin yolları Spring Boot servlet konteyneri içinde doğrudan dispatch edilir
- base path'in kökü ve `/dashboard` sayfası Thymeleaf ile render edilir
- `/dashboard-v3` eski bookmark'lar için legacy redirect olarak kalır
- `/api/*` aynı portta native admin servlet tarafından servis edilir

Admin HTTP açıkça etkinleştirildiğinde dış URL'ler:

- yönetim paneli: `/cachedb-admin`
- health JSON: `/cachedb-admin/api/health`
- metrics JSON: `/cachedb-admin/api/metrics`

## Spring Boot İçinde CacheDatabaseConfig Özelleştirme

Bir bean ekleyebilirsin:

```java
@Bean
CacheDatabaseConfigCustomizer cacheDatabaseConfigCustomizer() {
    return (builder, properties) -> builder
            .relations(RelationConfig.builder()
                    .batchSize(1000)
                    .maxFetchDepth(2)
                    .failOnMissingPreloader(true)
                    .build())
            .writeBehind(WriteBehindConfig.builder()
                    .workerThreads(4)
                    .batchSize(250)
                    .build());
}
```

Bu yol, Boot autoconfiguration'ı korurken config'i ihtiyaca göre
sertleştirmek için kullanılır.

Projection refresh örneği:

```java
@Bean
CacheDatabaseConfigCustomizer cacheDatabaseProjectionCustomizer() {
    return (builder, properties) -> builder
            .projectionRefresh(ProjectionRefreshConfig.builder()
                    .enabled(true)
                    .streamKey("cachedb:stream:projection-refresh")
                    .consumerGroup("cachedb-projection-refresh")
                    .batchSize(250)
                    .claimIdleMillis(45_000)
                    .build());
}
```

Bu yol, durable Redis Stream tabanlı projection refresh davranışını sadece `-Dcachedb.config.projectionRefresh.*` flag'lerine bağlı kalmadan Spring Boot içinden kurmak istediğinde kullanılır.

Operasyonel yüzeyler:

- `GET /cachedb-admin/api/projection-refresh`
- `GET /cachedb-admin/api/projection-refresh/failed?limit=20`
- `POST /cachedb-admin/api/projection-refresh/replay?entryId=<dead-letter-entry-id>`

Birlikte gelen araçlar:

- [list-projection-refresh-failures.ps1](../../tools/ops/projection/list-projection-refresh-failures.ps1)
- [replay-projection-refresh-failure.ps1](../../tools/ops/projection/replay-projection-refresh-failure.ps1)

## Production Read Deseni

İlişki yükü yüksek ekranlarda büyük eager graph yüklemek yerine
`özet sorgu + açık detay okuması` desenini tercih et.

Doğru desen:

1. siparişleri `orderLines` yüklemeden özet olarak sorgula
2. listeyi özet alanlarla render et
3. detay gerekince ayrıca yükle
4. önizleme ilişkisini repository'deki `@CacheLookup` sözleşmesiyle sınırla

Örnek:

```java
List<OrderSummary> summaries = orders.customerTimeline(
        customerId,
        WindowRequest.first(24)
).items();

OrderEntity detail = orders.detail(orderId, 12)
        .orElseThrow(status -> mapHotLookupFailure(orderId, status));

SourceWindow<OrderLineSummary> nextPage = orderLines.archive(
        orderId,
        WindowRequest.after(cursor, 50)
);
```

Sınırlı preload örneği:

```java
OrderEntity order = orders.detail(orderId, 8)
        .orElseThrow(status -> mapHotLookupFailure(orderId, status));
```

Projection'a özel index ve refresh:

- her projection kendi Redis namespace'i ve query index seti ile çalışır
- projection cache ısındığında okuma tarafı temel entity payload'ını decode etmek zorunda kalmaz
- `EntityProjection.asyncRefresh()` projection bakımını foreground write path dışına iter
- async refresh artık Redis Stream tabanlı durable worker ile çalışır
- refresh event'leri process restart sonrasında kaybolmaz; Redis consumer group üzerinden birden fazla uygulama node'u tarafından işlenebilir
- model tasarım gereği hala eventual consistency tabanlıdır
- ama henüz poison queue, replay tooling veya ayrık admin telemetrisi olan tam bir projection platformu değildir
- `@CacheProjectionRecord`, generated projection eşlemesini tanımlar; `factoryMethod` reflection olmadan hesaplanan alanları destekler
- `@HotRoute`, projection ile sayfa, Redis penceresi, coverage ve bellek sınırını aynı uygulama metodunda birleştirir
- `@WarmRoute`, sorguyu tekrar yazmak yerine aynı route sözleşmesini kullanır
- `@CacheLookup`, sınırlı önizleme ve detay ilişkilerini tanımlar
- `@CacheCommand`; acknowledgement, durability timeout, batch sınırı ve idempotency davranışını açık hale getirir
- eski statik entity query/fetch helper'ları uyumluluk için korunur; yeni uygulamalar için önerilen yüzey değildir

Örnek:

```java
public static final EntityProjection<DemoOrderEntity, OrderSummaryReadModel, Long> ORDER_SUMMARY_PROJECTION =
        EntityProjection.of(
                "order-summary",
                codec,
                OrderSummaryReadModel::id,
                List.of("id", "customer_id", "status", "line_item_count", "total_amount"),
                projection -> Map.of(
                        "id", projection.id(),
                        "customer_id", projection.customerId(),
                        "status", projection.status(),
                        "line_item_count", projection.lineItemCount(),
                        "total_amount", projection.totalAmount()
                ),
                order -> new OrderSummaryReadModel(...)
        ).asyncRefresh();
```

Referans örnek:

- [DemoOrderReadModelPatterns.java](../../cachedb-examples/src/main/java/com/cachedb/examples/demo/DemoOrderReadModelPatterns.java)

Production tarafında neden önemli:

- Redis key/value okuma hızlı olsa bile ilişki yükü yüksek sorgu yine aday filtreleme, decode, sort ve nesne grafiği oluşturma maliyeti öder
- pahalı kısım genellikle tek bir `GET` değil, ne kadar büyük veri grafiği yüklediğindir
- daha küçük özet sorguları p95'i gerçek düşük gecikmeli repository yoluna daha yakın tutar

Projection refresh tuning ayarları `cachedb.config.projectionRefresh.*` altındadır.

En kritik varsayılanlar:

- `enabled=true`
- `streamKey=cachedb:stream:projection-refresh`
- `consumerGroup=cachedb-projection-refresh`
- `batchSize=100`
- `recoverPendingEntries=true`
- `claimIdleMillis=30000`

Tam tablo için:

- [tuning-parameters.md](./tuning-parameters.md)

## Önerilen Sonraki Adım

Starter'ı bağladıktan sonra tipik sonraki adımlar şunlardır:

- entity ve relation loader'larını kaydetmek
- pahalı liste akışları için page loader tanımlamak
- admin explain ekranı ile fetch planlarını doğrulamak
- `/cachedb-admin` üzerinden yönetim paneli erişimini kontrol etmek

## Tanım Odaklı Dağıtık İşler

Üretici ile bütün Kubernetes pod'larının aynı route ve payload tipini kullanması
için `CacheDistributedJobHandler.Typed<A>` kullan. Handler içinde route metnini
birden fazla yerde tekrar etme.

```java
@Component
final class CatalogWarmHandler
        implements CacheDistributedJobHandler.Typed<CatalogWarmCommand> {

    static final CacheDistributedJobDefinition<CatalogWarmCommand> DEFINITION =
            CacheDistributedJobDefinition.of("catalog.warm", CatalogWarmCommand.class);

    @Override
    public CacheDistributedJobDefinition<CatalogWarmCommand> definition() {
        return DEFINITION;
    }

    @Override
    public Object execute(CatalogWarmCommand command, CacheDistributedJobContext context) {
        context.checkpoint(CacheDistributedJobProgress.phase("WARMING", context.attempt())
                .withAttribute("route", command.route()));
        // Tek seferde sınırlı ve yeniden başlatılabilir bir iş parçası çalıştır.
        return result;
    }
}
```

İşi aynı tanımla gönder:

```java
jobs.submit(CatalogWarmHandler.DEFINITION, new CatalogWarmCommand("products"));
```

`CacheDistributedJobProgress`; checkpoint serialize edilmeden önce aşama,
yüzde, mesaj, attribute sayısı ve boyutunu sınırlar. Geriye uyumluluk için
serbest checkpoint nesnesi kabul edilir; production için önerilen yol tipli
progress modelidir. Her pod aynı handler kümesini kaydetmelidir. Checkpoint,
işin kaldığı yerden sürmesini sağlar; idempotent olmayan bir işi kendiliğinden
güvenli hâle getirmez.
