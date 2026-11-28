# Tuning Parametreleri

English version: [../../docs/tuning-parameters.md](../../docs/tuning-parameters.md)

Bu doküman, kod değiştirmeden ayarlanabilen runtime parametrelerini toplar.
Karar verme rehberi arıyorsan önce [Production Tuning Rehberi](production-tuning-rehberi.md)
sayfasını oku; bu sayfa daha çok property referansı olarak kullanılmalıdır.

İki katman vardır:

- Redis, varsayılan PostgreSQL istemcisi ve provider'a özel SQL istemcileri için
  connection/bootstrap tuning ayarları
- write-behind, guardrail, admin, index, schema bootstrap ve cache davranışı için `CacheDatabaseConfig` override'ları

Bir property set edilmezse, aşağıdaki tabloda yazan varsayılan değer kullanılır.

## Prefix Modeli

Global core override:

- `cachedb.config.*`

Kapsam bazlı core override:

- `cachedb.demo.config.*`
- `cachedb.admin.config.*`

Kapsam bazlı bağlantı tuning:

- `cachedb.demo.redis.*`
- `cachedb.demo.postgres.*`
- `cachedb.admin.redis.*`
- `cachedb.admin.postgres.*`

Örnek:

```powershell
-Dcachedb.config.writeBehind.workerThreads=8
-Dcachedb.config.redisGuardrail.usedMemoryWarnBytes=2147483648
-Dcachedb.demo.redis.pool.maxTotal=96
-Dcachedb.demo.postgres.connectTimeoutSeconds=15
```

## Redis Client Tuning

| Property | Varsayılan | Ne işe yarar |
| --- | --- | --- |
| `<scope>.redis.uri` | runtime'a göre | Redis hedef URI'si. |
| `<scope>.redis.pool.maxTotal` | `64` | Havuzdaki maksimum Redis bağlantısı. |
| `<scope>.redis.pool.maxIdle` | `16` | Hazır tutulacak maksimum idle Redis bağlantısı. |
| `<scope>.redis.pool.minIdle` | `4` | Hazır tutulacak minimum idle Redis bağlantısı. |
| `<scope>.redis.pool.maxWaitMillis` | `5000` | Havuz doluyken çağrının ne kadar bekleyeceği. |
| `<scope>.redis.pool.blockWhenExhausted` | `true` | Havuz doluyken hemen hata vermek yerine beklemeyi açıp kapatır. |
| `<scope>.redis.pool.testOnBorrow` | `false` | Havuzdan alınan bağlantıyı validate eder. |
| `<scope>.redis.pool.testWhileIdle` | `false` | Idle bağlantıları bakım döngüsünde validate eder. Varsayılan olarak kapalı tutulur; arka planda `PING` maliyeti ve timeout gürültüsü üretmemesi için kapalıdır. |
| `<scope>.redis.pool.timeBetweenEvictionRunsMillis` | `30000` | Idle connection bakım periyodu. |
| `<scope>.redis.pool.minEvictableIdleTimeMillis` | `60000` | Idle bağlantının ne kadar sonra atılabileceği. |
| `<scope>.redis.pool.numTestsPerEvictionRun` | `3` | Her bakım döngüsünde test edilen idle bağlantı sayısı. |
| `<scope>.redis.pool.connectionTimeoutMillis` | `2000` | Yeni Redis soketleri için connect timeout. |
| `<scope>.redis.pool.readTimeoutMillis` | `5000` | Normal Redis komutları için read timeout. |
| `<scope>.redis.pool.blockingReadTimeoutMillis` | `15000` | Stream read gibi blocking Redis komutları için read timeout. Worker block timeout değerinin üstünde tutulmalıdır; aksi halde sahte `Read timed out` görülebilir. |

## Spring Boot Starter Redis Topolojisi

Bu property'ler özellikle `cachedb-spring-boot-starter` için geçerlidir.

| Property | Varsayılan | Ne işe yarar |
| --- | --- | --- |
| `cachedb.profile` | `default` | Starter profil kısayolu. `default`, `development`, `production`, `benchmark`, `memory-constrained` ve `minimal-overhead` değerlerini destekler. |
| `cachedb.redis.uri` | `redis://127.0.0.1:6379` | Starter içindeki foreground repository Redis URI'si. |
| `cachedb.redis-uri` | `redis://127.0.0.1:6379` | `cachedb.redis.uri` için geriye uyumlu eski alias. |
| `cachedb.redis.pool.maxTotal` | `64` | Foreground repository havuzunun maksimum boyutu. |
| `cachedb.redis.pool.maxIdle` | `16` | Foreground repository havuzunun maksimum idle boyutu. |
| `cachedb.redis.pool.minIdle` | `4` | Foreground repository havuzunun minimum idle boyutu. |
| `cachedb.redis.pool.maxWaitMillis` | `5000` | Foreground repository havuzunda maksimum bekleme süresi. |
| `cachedb.redis.pool.blockWhenExhausted` | `true` | Foreground havuz doluyken bekleme davranışını açıp kapatır. |
| `cachedb.redis.pool.testOnBorrow` | `false` | Foreground bağlantıları borrow anında validate eder. |
| `cachedb.redis.pool.testWhileIdle` | `false` | Foreground idle bağlantıları bakım döngüsünde validate eder. Varsayılan olarak kapalıdır; repository yoluna idle-validation `PING` gürültüsü bindirmemek için kapalı tutulur. |
| `cachedb.redis.pool.timeBetweenEvictionRunsMillis` | `30000` | Foreground idle-eviction bakım periyodu. |
| `cachedb.redis.pool.minEvictableIdleTimeMillis` | `60000` | Foreground idle bağlantıların atılma eşiği. |
| `cachedb.redis.pool.numTestsPerEvictionRun` | `3` | Foreground bakım döngüsünde test edilen idle bağlantı sayısı. |
| `cachedb.redis.pool.connectionTimeoutMillis` | `2000` | Foreground Redis connect timeout. |
| `cachedb.redis.pool.readTimeoutMillis` | `5000` | Foreground Redis normal komut read timeout'u. |
| `cachedb.redis.pool.blockingReadTimeoutMillis` | `15000` | Foreground Redis blocking komut read timeout'u. |
| `cachedb.redis.background.enabled` | `true` | Background worker/admin havuzunu açar veya kapatır. |
| `cachedb.redis.background.uri` | `cachedb.redis.uri` fallback'i | Background worker/admin Redis URI'si. |
| `cachedb.redis.background.pool.maxTotal` | `24` | Background worker/admin havuzunun maksimum boyutu. |
| `cachedb.redis.background.pool.maxIdle` | `8` | Background worker/admin havuzunun maksimum idle boyutu. |
| `cachedb.redis.background.pool.minIdle` | `2` | Background worker/admin havuzunun minimum idle boyutu. |
| `cachedb.redis.background.pool.maxWaitMillis` | `5000` | Background havuzunda maksimum bekleme süresi. |
| `cachedb.redis.background.pool.blockWhenExhausted` | `true` | Background havuz doluyken bekleme davranışını açıp kapatır. |
| `cachedb.redis.background.pool.testOnBorrow` | `false` | Background bağlantıları borrow anında validate eder. |
| `cachedb.redis.background.pool.testWhileIdle` | `false` | Background idle bağlantıları bakım döngüsünde validate eder. Varsayılan olarak kapalı; worker/admin havuzları periyodik validation yerine reconnect ile toparlansın diye. |
| `cachedb.redis.background.pool.timeBetweenEvictionRunsMillis` | `30000` | Background idle-eviction bakım periyodu. |
| `cachedb.redis.background.pool.minEvictableIdleTimeMillis` | `60000` | Background idle bağlantıların atılma eşiği. |
| `cachedb.redis.background.pool.numTestsPerEvictionRun` | `3` | Background bakım döngüsünde test edilen idle bağlantı sayısı. |
| `cachedb.redis.background.pool.connectionTimeoutMillis` | `2000` | Background Redis connect timeout. |
| `cachedb.redis.background.pool.readTimeoutMillis` | `10000` | Background Redis normal komut read timeout'u. |
| `cachedb.redis.background.pool.blockingReadTimeoutMillis` | `30000` | Background Redis blocking stream ve recovery komutları için read timeout. |

## Runtime Coordination

Bu property'ler çok pod'lu ortamda worker kimliğini ve singleton operasyonel döngüleri ayarlar.

### Core Override'lar

| Property | Varsayılan | Ne işe yarar |
| --- | --- | --- |
| `cachedb.config.runtimeCoordination.instanceId` | boş | Açık runtime instance id. Boş bırakılırsa CacheDB bunu environment'tan çözer ve gerekirse UUID üretir. |
| `cachedb.config.runtimeCoordination.appendInstanceIdToConsumerNames` | `true` | Çözulen instance id'yi worker consumer name prefix'lerine ekler. Kubernetes'te ortak consumer group kullanımında açık tutulmalıdır. |
| `cachedb.config.runtimeCoordination.leaderLeaseEnabled` | `true` | Cleanup/report/history benzeri singleton loop'lar için Redis leader lease'i açar. |
| `cachedb.config.runtimeCoordination.leaderLeaseSegment` | `coordination:leader` | Ana key prefix altında leader lease key'leri için kullanılan Redis segment'i. |
| `cachedb.config.runtimeCoordination.leaderLeaseTtlMillis` | `15000` | Singleton operasyonel loop'lar için Redis lease TTL süresi. |
| `cachedb.config.runtimeCoordination.leaderLeaseRenewIntervalMillis` | `5000` | Lider pod'un lease'i ne sıklıkta yenileyeceği. |

### Spring Boot Starter Kısayolları

| Property | Varsayılan | Ne işe yarar |
| --- | --- | --- |
| `cachedb.runtime.instance-id` | boş | Runtime instance id için starter dostu alias. |
| `cachedb.runtime.append-instance-id-to-consumer-names` | `true` | Pod-unique consumer adları için starter dostu bayrak. |
| `cachedb.runtime.leader-lease-enabled` | `true` | Singleton ops döngüleri için Redis leader lease'i açan starter dostu bayrak. |
| `cachedb.runtime.leader-lease-segment` | `coordination:leader` | Leader lease key'leri için starter dostu Redis segment'i. |
| `cachedb.runtime.leader-lease-ttl-millis` | `15000` | Leader lease TTL süresi. |
| `cachedb.runtime.leader-lease-renew-interval-millis` | `5000` | Leader lease yenileme aralığı. |

Operasyonel notlar:

- consumer group'lar pod'lar arasında ortak kalır; sadece consumer adları pod-unique olur
- otomatik instance id çözme sırası `cachedb.runtime.instance-id`, `CACHE_DB_INSTANCE_ID`, `HOSTNAME`, `POD_NAME`, `COMPUTERNAME`, sonra üretilen UUID şeklindedir
- leader lease bugün cleanup/report/history benzeri döngüleri kapsar; ana consumer-group worker'lar bu yolla singleton yapılmaz
- tek Redis hâlâ koordinasyon katmanının merkezi bağımlılığıdır; production'da durable/HA Redis kullan
- worker thread sayısını pod bazlı değil, cluster toplamı olarak düşün
- aynı host üzerinde local smoke koşarken açık `cachedb.runtime.instance-id` değerleri ver ya da `tools/ops/cluster/run-multi-instance-coordination-smoke.ps1` script'ini kullan; çünkü `HOSTNAME` genelde tüm local process'lerde ortaktır

### Periyodik Warm Koordinasyonu

| Property | Varsayılan | Ne işe yarar |
| --- | --- | --- |
| `cachedb.scheduled-warm.enabled` | `true` | Annotation registrar, sınırlı scheduler, Redis coordinator ve pod'a özel durum registry'sini oluşturur. Process içindeki tüm `@CacheScheduledWarm` metotlarını kapatmak için `false` kullan. |
| `cachedb.scheduled-warm.scheduler-pool-size` | `2` | Scheduled warm işleri ve sınırlı lease beklemeleri için kullanılacak thread sayısıdır. Warm işlerine ayrılan SQL connection sayısından büyük olmamalıdır. |
| `cachedb.scheduled-warm.heartbeat-threads` | `1` | Lease yenilemek için ayrılmış thread sayısıdır. Yalnızca birden fazla warm işi aynı anda çalışabiliyorsa artırılmalıdır. |
| `cachedb.scheduled-warm.thread-name-prefix` | `cachedb-scheduled-warm-` | Log ve thread dump içinde scheduler thread'lerini ayırt etmeyi sağlayan prefix'tir. |
| `cachedb.scheduled-warm.lock-key-segment` | `coordination:scheduled-warm` | CacheDB ana key prefix'i altındaki Redis koordinasyon segment'idir. Değişiklik yeni bir lock alanı oluşturur; tüm pod'larda birlikte uygulanmalıdır. |
| `cachedb.scheduled-warm.shutdown-await-millis` | `10000` | Scheduler ve heartbeat executor için düzgün kapanışta beklenecek süredir. Kubernetes `terminationGracePeriodSeconds`, bu değerden ve uygulamanın kalan kapanış süresinden uzun olmalıdır. |

İş bazlı zamanlama, lease, çalışma modu ve reconciliation sınırları
`@CacheScheduledWarm` üzerinde tanımlanır. Ayrıntılar için [Periyodik Warm ve
Aktif Veri Seti Uzlaştırması](periodik-warm.md) belgesini oku. Bu scheduler CDC
yerine geçmez.

## PostgreSQL Client Tuning

| Property | Varsayılan | Ne işe yarar |
| --- | --- | --- |
| `<scope>.postgres.jdbcUrl` | runtime'a göre | PostgreSQL JDBC URL'i. |
| `<scope>.postgres.user` | runtime'a göre | Veritabanı kullanıcısı. |
| `<scope>.postgres.password` | runtime'a göre | Veritabanı şifresi. |
| `<scope>.postgres.connectTimeoutSeconds` | `30` | PostgreSQL connect timeout. |
| `<scope>.postgres.socketTimeoutSeconds` | `300` | PostgreSQL socket read timeout. |
| `<scope>.postgres.tcpKeepAlive` | `true` | PostgreSQL bağlantılarında TCP keepalive açar. |
| `<scope>.postgres.rewriteBatchedInserts` | `true` | JDBC'nin batch insert'leri daha hızlı multi-value insert'e dönüştürmesini sağlar. |
| `<scope>.postgres.prepareThreshold` | `5` | Server-prepared statement moduna geçiş eşiği. |
| `<scope>.postgres.defaultRowFetchSize` | `0` | Varsayılan row fetch size. `0` driver default davranışını korur. |
| `<scope>.postgres.applicationName` | `cache-database` | PostgreSQL oturumundaki application name. |
| `<scope>.postgres.additionalParameters` | boş | `key=value;key=value` formatında ek JDBC query parametreleri. |

## MSSQL Provider Tuning

Spring Boot starter'da varsayılan provider PostgreSQL'dir. Uygulama
`cachedb-storage-mssql` modülünü ve Microsoft JDBC driver'ını ekliyorsa MSSQL
seçimi açık yapılmalıdır: `cachedb.sql.provider=mssql`.

| Property | Varsayılan | Ne işe yarar |
| --- | --- | --- |
| `cachedb.sql.provider` | `postgres` | Starter'ın hangi kalıcı SQL provider'ını bağlayacağını belirler. Desteklenen değerler: `postgres`, `mssql`, `custom`. |
| `cachedb.sql.mssql.lock-timeout-millis` | `5000` | MSSQL write-behind flusher'ın uyguladığı SQL Server `LOCK_TIMEOUT` değeri. `-1` sonsuza kadar bekler; düşük gecikme hedefleyen production route'larında kullanılmamalıdır. |
| `cachedb.sql.mssql.query-timeout-seconds` | `10` | MSSQL session, update, existence, insert ve delete statement'larına uygulanan JDBC query timeout süresi. |
| `cachedb.sql.mssql.transaction-isolation` | `serializable` | MSSQL write transaction isolation seviyesi. Desteklenen değerler: `read_committed`, `repeatable_read`, `serializable`. Route bazlı ölçüm kanıtın yoksa `serializable` bırak. |
| `cachedb.sql.mssql.restore-lock-timeout-after-transaction` | `true` | Her transaction sonunda connection'ın önceki `LOCK_TIMEOUT` değerini geri yükler. Uygulamayla paylaşılan havuzlarda açık kalmalı; yalnızca CacheDB write-behind için ayrılmış `DataSource` kullanıyorsan kapatılmalıdır. |

Düz Java kullananlar aynı davranışı `MssqlWriteBehindOptions` ile kurar:

```java
MssqlWriteBehindOptions options = MssqlWriteBehindOptions.dedicatedWorkerPoolDefaults()
        .toBuilder()
        .lockTimeoutMillis(5_000)
        .queryTimeoutSeconds(10)
        .build();

CacheDatabase cacheDatabase = CacheDatabase.bootstrap(jedis, mssqlDataSource)
        .writeBehindFlusherFactory(MssqlWriteBehindFlusher.factory(options))
        .start();
```

BEST: Yazma trafiği yüksek servislerde CacheDB write-behind için ayrı SQL Server
connection pool kullan, pool boyutunu cluster toplam worker concurrency'sine göre
ayarla ve lock-timeout restore davranışını yalnızca bu ayrılmış havuzda kapat.

ANTI-PATTERN: Aynı SQL Server pool'unu iş sorgularıyla paylaşmak, restore
davranışını kapatmak ve CacheDB'nin değiştirdiği `LOCK_TIMEOUT` değerinin başka
uygulama koduna sızmasına izin vermek.

`cachedb.sql.provider=custom` fail-fast modudur. Bunu ancak
`CacheDatabaseConfigCustomizer` veya açık `CacheDatabaseConfig` üzerinden
`writeBehindFlusherFactory` veriyorsan kullan. Aksi halde sistem sessizce
PostgreSQL'e dönmez; startup sırasında açık hata verir.

## Core Runtime Tuning

### Write-Behind

| Property | Varsayılan | Ne işe yarar |
| --- | --- | --- |
| `cachedb.config.writeBehind.enabled` | `true` | Write-behind hattını açar/kapatır. |
| `cachedb.config.writeBehind.workerThreads` | `max(1, cpu/2)` | Write-behind worker sayısı. |
| `cachedb.config.writeBehind.batchSize` | `128` | Stream'den çekilen temel batch boyu. Eş zamanlı yazma trafiğinde drain hızını artırmak için hafif yükseltilmiştir. |
| `cachedb.config.writeBehind.dedicatedWriteConsumerGroupEnabled` | `true` | Ayrık compaction consumer group kullanır. |
| `cachedb.config.writeBehind.durableCompactionEnabled` | `true` | Redis tarafında durable compaction state tutar. |
| `cachedb.config.writeBehind.batchFlushEnabled` | `true` | Batch flush davranışını açar. |
| `cachedb.config.writeBehind.tableAwareBatchingEnabled` | `true` | Flush gruplarını tablo/entity tipine göre ayırır. |
| `cachedb.config.writeBehind.flushGroupParallelism` | `4` | Paralel flush grup sayısı. PostgreSQL flush overlap'ini arttırır. |
| `cachedb.config.writeBehind.flushPipelineDepth` | `4` | Aynı anda ilerleyen flush dalga derinliği. Backlog altında worker'in daha dolu çalışmasını sağlar. |
| `cachedb.config.writeBehind.coalescingEnabled` | `true` | Geçersizleşmiş yazıları tek son state'e indirger. |
| `cachedb.config.writeBehind.maxFlushBatchSize` | `128` | Tek flush batch'indeki maksimum satır. |
| `cachedb.config.writeBehind.batchStaleCheckEnabled` | `true` | PostgreSQL flush öncesi stale batch kayıtlarını eler. |
| `cachedb.config.writeBehind.adaptiveBacklogHighWatermark` | `250` | Yüksek backlog profiline geçiş eşiği. |
| `cachedb.config.writeBehind.adaptiveBacklogCriticalWatermark` | `750` | Kritik backlog profiline geçiş eşiği. Worker'in süren baskıda daha erken büyümesi için düşürülmüştür. |
| `cachedb.config.writeBehind.adaptiveHighFlushBatchSize` | `256` | Yüksek backlog altındaki flush batch boyu. |
| `cachedb.config.writeBehind.adaptiveCriticalFlushBatchSize` | `512` | Kritik backlog altındaki flush batch boyu. |
| `cachedb.config.writeBehind.postgresMultiRowFlushEnabled` | `true` | Multi-row PostgreSQL upsert/delete yolunu açar. |
| `cachedb.config.writeBehind.postgresMultiRowStatementRowLimit` | `64` | Üretilen multi-row statement başına satır limiti. |
| `cachedb.config.writeBehind.postgresCopyBulkLoadEnabled` | `true` | PostgreSQL `COPY` yolunu açar. |
| `cachedb.config.writeBehind.postgresCopyThreshold` | `128` | `COPY` yoluna geçiş minimum satır sayısı. |
| `cachedb.config.writeBehind.statementTimeoutSeconds` | `30` | Write-behind statement'ları ve version fence yavaş yol kontrolleri için JDBC zaman aşımıdır. |
| `cachedb.config.writeBehind.blockTimeoutMillis` | `2000` | Redis stream block timeout. |
| `cachedb.config.writeBehind.idleSleepMillis` | `250` | Worker idle sleep süresi. |
| `cachedb.config.writeBehind.maxFlushRetries` | `3` | Genel flush retry sayısı. |
| `cachedb.config.writeBehind.retryBackoffMillis` | `1000` | Retry arasındaki bekleme. |
| `cachedb.config.writeBehind.streamKey` | `cachedb:stream:write-behind` | Temel write-behind stream key'i. |
| `cachedb.config.writeBehind.consumerGroup` | `cachedb-write-behind` | Temel consumer group. |
| `cachedb.config.writeBehind.consumerNamePrefix` | `cachedb-worker` | Temel consumer name prefix. |
| `cachedb.config.writeBehind.compactionStreamKey` | `cachedb:stream:write-behind:compaction` | Compaction stream key'i. |
| `cachedb.config.writeBehind.compactionConsumerGroup` | `cachedb-write-behind-compaction` | Compaction consumer group. |
| `cachedb.config.writeBehind.compactionConsumerNamePrefix` | `cachedb-compaction-worker` | Compaction consumer name prefix. |
| `cachedb.config.writeBehind.compactionShardCount` | `4` | Compaction shard sayısı. Eş zamanlı yazmalarda durable compaction stream hot-spot'unu azaltır. |
| `cachedb.config.writeBehind.autoCreateConsumerGroup` | `true` | Redis consumer group'ları otomatik oluşturur. |
| `cachedb.config.writeBehind.shutdownAwaitMillis` | `10000` | Graceful shutdown bekleme süresi. |
| `cachedb.config.writeBehind.daemonThreads` | `true` | Worker thread'lerini daemon olarak çalıştırır. |
| `cachedb.config.writeBehind.recoverPendingEntries` | `true` | Startup'ta orphaned pending entry'leri claim eder. |
| `cachedb.config.writeBehind.claimIdleMillis` | `5000` | Claim için idle eşiği. |
| `cachedb.config.writeBehind.claimBatchSize` | `100` | Her döngüde claim edilen entry sayısı. |
| `cachedb.config.writeBehind.deadLetterMaxLength` | `10000` | Write-behind DLQ stream trim hedefi. |
| `cachedb.config.writeBehind.deadLetterStreamKey` | `cachedb:stream:write-behind:dlq` | Write-behind DLQ stream key'i. |
| `cachedb.config.writeBehind.compactionMaxLength` | `0` | `0` kalmalıdır. Onaylanmamış dayanıklı compaction kayıtları otomatik olarak silinemez. |
| `cachedb.config.writeBehind.retryOverrides` | boş | Entity bazlı retry override. Format aşağıda. |
| `cachedb.config.writeBehind.entityFlushPolicies` | boş | Entity bazlı kalıcı SQL flush policy. Biçimi aşağıdadır. |

### Resource Limits ve Default Cache Policy

| Property | Varsayılan | Ne işe yarar |
| --- | --- | --- |
| `cachedb.config.resourceLimits.maxRegisteredEntities` | `1000` | Tek `CacheDatabase` içinde kaydedilebilecek maksimum entity sayısı. |
| `cachedb.config.resourceLimits.maxColumnsPerOperation` | `256` | Tek mutation içinde takip edilen maksimum kolon sayısı. |
| `cachedb.config.resourceLimits.defaultCachePolicy.hotEntityLimit` | `1000` | Varsayılan hot entity bütçesi. |
| `cachedb.config.resourceLimits.defaultCachePolicy.pageSize` | `100` | Varsayılan page cache boyu. |
| `cachedb.config.resourceLimits.defaultCachePolicy.lruEvictionEnabled` | `true` | LRU benzeri eviction davranışını açar. |
| `cachedb.config.resourceLimits.defaultCachePolicy.entityTtlSeconds` | `0` | Entity TTL. `0` TTL yok demektir. |
| `cachedb.config.resourceLimits.defaultCachePolicy.pageTtlSeconds` | `60` | Page cache TTL süresi. |
| `cachedb.config.resourceLimits.defaultCachePolicy.hotPolicy.mode` | `COUNT_WINDOW` | Entity'nin Redis'e kabul kuralını belirler: `COUNT_WINDOW`, `TIME_WINDOW`, `STATE_WINDOW`, `COMPOSITE` veya `CUSTOM_PREDICATE`. |
| `cachedb.config.resourceLimits.defaultCachePolicy.hotPolicy.timeColumn` | boş | `TIME_WINDOW` için kullanılan iş tarihi kolonu. Örnek: `order_date`. |
| `cachedb.config.resourceLimits.defaultCachePolicy.hotPolicy.hotForSeconds` | `0` | `TIME_WINDOW` için Redis'e kabul edilen iş zamanı aralığı. `7776000`, 90 gün anlamına gelir. |
| `cachedb.config.resourceLimits.defaultCachePolicy.hotPolicy.stateColumn` | boş | `STATE_WINDOW` için kullanılan durum kolonu. Örnek: `status`. |
| `cachedb.config.resourceLimits.defaultCachePolicy.hotPolicy.stateValues` | boş | `STATE_WINDOW` için Redis'e kabul edilen durumlar. Örnek: `OPEN,PENDING`. |
| `cachedb.config.resourceLimits.defaultCachePolicy.hotPolicy.compositeOperator` | `ALL` | `COMPOSITE` alt kurallarının nasıl değerlendirileceğini belirler. `ALL`, tüm alt kurallar uymalı demektir; `ANY`, bir alt kuralın uymasını yeterli görür. |
| `cachedb.config.resourceLimits.defaultCachePolicy.hotPolicy.children` | boş | `COMPOSITE` için noktalı virgülle ayrılmış alt kurallar. Örnek: `TIME_WINDOW:order_date:7776000;STATE_WINDOW:status:OPEN\|PENDING`. |
| `cachedb.config.resourceLimits.defaultCachePolicy.hotPolicy.admitOnWrite` | `true` | Kurala uyan yazmaların entity cache'e girmesine izin verir. |
| `cachedb.config.resourceLimits.defaultCachePolicy.hotPolicy.admitOnRead` | `true` | Read-through veya hydrate ile gelen satırların entity cache'e girmesine izin verir. Eski arşiv okumaları Redis'i kirletmesin istiyorsan `false` kullan. |
| `cachedb.config.resourceLimits.defaultCachePolicy.hotPolicy.admitOnWarm` | `true` | Staging/backfill warm satırlarının entity cache'e girmesine izin verir. |
| `cachedb.config.resourceLimits.defaultCachePolicy.hotPolicy.evictWhenRejected` | `true` | Satır artık hot policy'ye uymuyorsa mevcut cached entity ve index kaydını temizler. |

`entityTtlSeconds` iş zamanı penceresi değildir. 90 günlük TTL, "bu kayıt Redis'e yazıldıktan 90 gün sonra expire olsun" demektir; "`order_date` son 90 gün içindeyse Redis'te kalsın" demek değildir. Hot set iş kolonuyla tanımlanıyorsa `TIME_WINDOW` kullan.

"Son 90 günlük order kayıtları Redis'te tutulsun, eski arşiv okumaları Redis'i kirletmesin" örneği:

```properties
cachedb.config.resourceLimits.defaultCachePolicy.hotEntityLimit=100000
cachedb.config.resourceLimits.defaultCachePolicy.hotPolicy.mode=TIME_WINDOW
cachedb.config.resourceLimits.defaultCachePolicy.hotPolicy.timeColumn=order_date
cachedb.config.resourceLimits.defaultCachePolicy.hotPolicy.hotForSeconds=7776000
cachedb.config.resourceLimits.defaultCachePolicy.hotPolicy.admitOnRead=false
cachedb.config.resourceLimits.defaultCachePolicy.hotPolicy.evictWhenRejected=true
```

"Son 90 gün içinde ve hâlâ açık/bekleyen order kayıtları Redis'te tutulsun" örneği:

```properties
cachedb.config.resourceLimits.defaultCachePolicy.hotEntityLimit=100000
cachedb.config.resourceLimits.defaultCachePolicy.hotPolicy.mode=COMPOSITE
cachedb.config.resourceLimits.defaultCachePolicy.hotPolicy.compositeOperator=ALL
cachedb.config.resourceLimits.defaultCachePolicy.hotPolicy.children=TIME_WINDOW:order_date:7776000;STATE_WINDOW:status:OPEN|PENDING
cachedb.config.resourceLimits.defaultCachePolicy.hotPolicy.admitOnRead=false
cachedb.config.resourceLimits.defaultCachePolicy.hotPolicy.evictWhenRejected=true
```

Composite alt kurallar yalnızca yerel ve deterministik kontroller için
tasarlanmıştır. Tenant veya VIP gibi kurallar time/state ile ifade
edilemiyorsa kayıtlı Java predicate kullan.

### Keyspace, Functions, Relations, Page Cache

| Property | Varsayılan | Ne işe yarar |
| --- | --- | --- |
| `cachedb.config.keyspace.keyPrefix` | `cachedb` | Global Redis key prefix. |
| `cachedb.config.keyspace.entitySegment` | `entity` | Entity key segment'i. |
| `cachedb.config.keyspace.pageSegment` | `page` | Page cache segment'i. |
| `cachedb.config.keyspace.versionSegment` | `version` | Version key segment'i. |
| `cachedb.config.keyspace.tombstoneSegment` | `tombstone` | Tombstone segment'i. |
| `cachedb.config.keyspace.hotSetSegment` | `hotset` | Hot-set segment'i. |
| `cachedb.config.keyspace.indexSegment` | `index` | Query index segment'i. |
| `cachedb.config.keyspace.compactionSegment` | `compaction` | Compaction segment'i. |
| `cachedb.config.redisFunctions.enabled` | `true` | Redis Functions yolunu açar. |
| `cachedb.config.redisFunctions.autoLoadLibrary` | `true` | Startup'ta Redis Function library yükler. |
| `cachedb.config.redisFunctions.replaceLibraryOnLoad` | `true` | Yükleme sırasında mevcut library'yi değiştirir. |
| `cachedb.config.redisFunctions.strictLoading` | `true` | Function loading temiz tamamlanamazsa fail-fast davranır. |
| `cachedb.config.redisFunctions.libraryName` | `cachedb` | Redis Function library adı. |
| `cachedb.config.redisFunctions.upsertFunctionName` | `entity_upsert` | Upsert function giriş noktası. |
| `cachedb.config.redisFunctions.deleteFunctionName` | `entity_delete` | Delete function giriş noktası. |
| `cachedb.config.redisFunctions.compactionCompleteFunctionName` | `compaction_complete` | Compaction-complete function giriş noktası. |
| `cachedb.config.redisFunctions.templateResourcePath` | `/functions/cachedb-functions.lua` | Function kaynak template yolu. |
| `cachedb.config.redisFunctions.sourceOverride` | boş | Library için tam kaynak override'i. |
| `cachedb.config.redisFunctions.libraryVersion` | `0.4.0` | Semantik dağıtım sürümüdür. Paket içindeki Function kaynağıyla aynı tutulmalıdır; yazma sözleşmesi değiştiği için `0.6.0` sürümünde varsayılan değer yükseltilmiştir. |
| `cachedb.config.relations.batchSize` | `250` | Varsayılan relation batch boyu. |
| `cachedb.config.relations.maxFetchDepth` | `3` | Maksimum relation fetch derinliği. |
| `cachedb.config.relations.failOnMissingPreloader` | `false` | Eksik relation preloader durumunda fail davranışını belirler. |
| `cachedb.config.pageCache.readThroughEnabled` | `true` | Page-cache read-through davranışını açar. |
| `cachedb.config.pageCache.failOnMissingPageLoader` | `false` | Read-through için page loader yoksa fail olup olmayacağını belirler. |
| `cachedb.config.pageCache.evictionBatchSize` | `100` | Page-cache eviction batch boyu. |

### Veritabanından Okuyarak Tamamlama

| Ayar | Varsayılan | Ne işe yarar |
| --- | --- | --- |
| `cachedb.config.readThrough.mode` | `REDIS_ONLY` | Yalnızca Redis, tekil kayıt, sorgu veya tam SQL fallback davranışını seçer. Fallback yalnızca sınırları belirlenmiş route'larda açılmalıdır. |
| `cachedb.config.readThrough.failOnMissingLoader` | `false` | Fallback açık olduğu hâlde kaynak loader yoksa isteği açık hatayla durdurur. |
| `cachedb.config.readThrough.hydrateLoadedEntities` | `true` | SQL'den gelen sürümlü kayıtları cache policy izin veriyorsa Redis'e alır. Sürüm taşımayan özel loader sonuçları döndürülür ancak Redis'e yazılmaz. |
| `cachedb.config.readThrough.maxQueryLoadRows` | `500` | Tek SQL sorgu loader çağrısından kabul edilen en yüksek satır sayısıdır. |
| `cachedb.config.readThrough.queryTimeoutSeconds` | `30` | SQL fallback statement'ları için JDBC zaman aşımıdır. |

### Okuma Şekli Guardrail'ları

Bu ayarlar Redis'i yanlışlıkla geniş okuma yüküyle doldurmayı engeller. Varsayılan kural sıkıdır: full entity okumalarda page/result boyutu, Redis penceresinin içine headroom bırakarak sığmalıdır. Büyük liste ekranları full entity hydration yerine projection veya okuma modeli penceresi kullanmalıdır.

| Property | Varsayılan | Ne işe yarar |
| --- | --- | --- |
| `cachedb.config.readShapeGuardrail.enabled` | `true` | Okuma şekli güvenlik kontrollerini açar. |
| `cachedb.config.readShapeGuardrail.rejectPageRequestOverLimit` | `true` | Güvenli entity page limitinden büyük `PageWindow` isteklerini reddeder. |
| `cachedb.config.readShapeGuardrail.rejectLoadedPageOverLimit` | `true` | Güvenli page limitinden fazla satır döndüren read-through loader'ları reddeder. |
| `cachedb.config.readShapeGuardrail.skipLoadedPageCacheOverLimit` | `true` | Fazla büyük read-through sonucunun Redis page cache'e yazılmasını engeller. |
| `cachedb.config.readShapeGuardrail.rejectEntityQueryOverLimit` | `true` | Geniş full-entity `query(...)` limitlerini reddeder. |
| `cachedb.config.readShapeGuardrail.rejectProjectionQueryOverLimit` | `true` | Ayarlı projection penceresinden büyük projection sorgularını reddeder. |
| `cachedb.config.readShapeGuardrail.hotSetHeadroom` | `1` | Tek page/result isteğinin `hotEntityLimit` altında kalması için Redis penceresinde bırakılan boşluktur. |
| `cachedb.config.readShapeGuardrail.maxPageRequestSize` | `0` | Açık page request üst sınırı. `0`, değeri `pageSize` ve `hotEntityLimit - hotSetHeadroom` üzerinden türetir. |
| `cachedb.config.readShapeGuardrail.maxLoadedPageSize` | `0` | Açık read-through loaded page üst sınırı. `0`, güvenli page request limitini kullanır. |
| `cachedb.config.readShapeGuardrail.maxEntityQueryLimit` | `0` | Açık full-entity query üst sınırı. `0`, değeri `pageSize` ve `hotEntityLimit - hotSetHeadroom` üzerinden türetir. |
| `cachedb.config.readShapeGuardrail.maxProjectionQueryLimit` | `1000` | Projection/okuma modeli sorgu penceresi üst sınırı. Müşteri sipariş özetleri gibi sınırlı Redis pencerelerinde kullanılır. |

### Query Index

| Property | Varsayılan | Ne işe yarar |
| --- | --- | --- |
| `cachedb.config.queryIndex.exactIndexEnabled` | `true` | Exact-match index'lerini açar. |
| `cachedb.config.queryIndex.rangeIndexEnabled` | `true` | Range index'lerini açar. |
| `cachedb.config.queryIndex.prefixIndexEnabled` | `false` | Prefix indekslerini açar. Değer uzunluğu yazma maliyetini büyüttüğü için yalnızca ölçülmüş route'larda etkinleştirilmelidir. |
| `cachedb.config.queryIndex.textIndexEnabled` | `false` | Token indekslerini açar. Genel tam metin araması için arama motoru kullanılmalıdır. |
| `cachedb.config.queryIndex.plannerStatisticsEnabled` | `true` | Planner statistics toplamayı açar. |
| `cachedb.config.queryIndex.plannerStatisticsPersisted` | `true` | Planner statistics'i Redis'te kalıcı tutar. |
| `cachedb.config.queryIndex.plannerStatisticsTtlMillis` | `60000` | Planner statistics TTL süresi. |
| `cachedb.config.queryIndex.plannerStatisticsSampleSize` | `32` | Planner statistics sample boyu. |
| `cachedb.config.queryIndex.learnedStatisticsEnabled` | `true` | Learned planner weighting'i açar. |
| `cachedb.config.queryIndex.learnedStatisticsWeight` | `0.35` | Learned statistics ağırlığı. |
| `cachedb.config.queryIndex.cacheWarmingEnabled` | `true` | Index ve planner warming davranışını açar. |
| `cachedb.config.queryIndex.rangeHistogramBuckets` | `8` | Range histogram bucket sayısı. |
| `cachedb.config.queryIndex.prefixMaxLength` | `12` | İndekslenen en uzun prefix değeridir. |
| `cachedb.config.queryIndex.textTokenMinLength` | `2` | İndekslenen en kısa token uzunluğudur. |
| `cachedb.config.queryIndex.textTokenMaxLength` | `32` | İndekslenen en uzun token uzunluğudur. |
| `cachedb.config.queryIndex.textMaxTokensPerValue` | `16` | Alan başı maksimum token sayısı. |
| `cachedb.config.queryIndex.maxMaterializedCandidateIds` | `10000` | Geniş bir sorgunun daha büyük bir aday kümesini JVM belleğine almadan önce açık hatayla durmasını sağlar. Bu değeri ölçmeden büyütmek yerine projection veya daha seçici filtre kullan. |

### Projection Refresh

Bu property'ler `EntityProjection.asyncRefresh()` tarafında kullanılan durable Redis Stream tabanlı projection refresh worker'ini ayarlar.

| Property | Varsayılan | Ne işe yarar |
| --- | --- | --- |
| `cachedb.config.projectionRefresh.enabled` | `true` | Projection refresh stream ve worker hattını açar/kapatır. |
| `cachedb.config.projectionRefresh.streamKey` | `cachedb:stream:projection-refresh` | Projection refresh event'lerinin yazıldığı Redis stream key'i. |
| `cachedb.config.projectionRefresh.consumerGroup` | `cachedb-projection-refresh` | Projection refresh worker'larının kullandığı Redis consumer group. |
| `cachedb.config.projectionRefresh.consumerNamePrefix` | `projection-refresh` | Worker consumer name'leri üretilirken kullanılan prefix. |
| `cachedb.config.projectionRefresh.batchSize` | `100` | Tek worker batch'indeki maksimum refresh event sayısı. |
| `cachedb.config.projectionRefresh.blockTimeoutMillis` | `1000` | Redis stream blocking read timeout süresi. |
| `cachedb.config.projectionRefresh.idleSleepMillis` | `250` | Refresh işi yokken worker sleep süresi. |
| `cachedb.config.projectionRefresh.autoCreateConsumerGroup` | `true` | Consumer group yoksa otomatik oluşturur. |
| `cachedb.config.projectionRefresh.recoverPendingEntries` | `true` | Stale pending projection event'lerini recover etmeye çalışır. |
| `cachedb.config.projectionRefresh.claimIdleMillis` | `30000` | Pending projection event'inin claim edilmesi için idle eşiği. |
| `cachedb.config.projectionRefresh.claimBatchSize` | `100` | Tek turda claim edilen maksimum pending projection event sayısı. |
| `cachedb.config.projectionRefresh.maxStreamLength` | `100000` | Projection refresh stream için yaklaşık trim hedefi. |
| `cachedb.config.projectionRefresh.deadLetterEnabled` | `true` | Projection refresh poison/dead-letter stream hattını açar/kapatır. |
| `cachedb.config.projectionRefresh.deadLetterStreamKey` | `cachedb:stream:projection-refresh-dlq` | Poison projection refresh event'lerinin yazıldığı Redis stream key'i. |
| `cachedb.config.projectionRefresh.deadLetterMaxLength` | `25000` | Projection refresh dead-letter stream için yaklaşık trim hedefi. |
| `cachedb.config.projectionRefresh.maxAttempts` | `3` | Bir projection refresh event'i dead-letter'a düşmeden önce denenebilecek maksimum işleme sayısı. |
| `cachedb.config.projectionRefresh.deadLetterWarnThreshold` | `1` | Admin incidents/services tarafında projection refresh dead-letter backlog için warning eşiği. |
| `cachedb.config.projectionRefresh.deadLetterCriticalThreshold` | `25` | Admin incidents/services tarafında projection refresh dead-letter backlog için critical eşiği. |
| `cachedb.config.projectionRefresh.shutdownAwaitMillis` | `5000` | Projection refresh worker graceful shutdown bekleme süresi. |
| `cachedb.config.projectionRefresh.daemonThreads` | `true` | Projection refresh worker'i daemon thread olarak çalıştırır. |

Operasyonel notlar:

- async projection refresh artık Redis Stream seviyesinde durable'dir
- refresh event'leri process restart sonrasında kaybolmaz ve birden fazla uygulama node'u tarafından tüketilebilir
- model tasarım gereği hala eventual consistency tabanlıdır
- poison projection refresh event'leri ayrık bir Redis Stream dead-letter queue'ya taşınır
- replay işlemi admin API ve birlikte gelen ops script'leri üzerinden yapılabilir
- poison kayıt yönetimi, replay, gecikme ve hata telemetrisi bulunur; production route'ları kendi gecikme ve dead-letter eşiklerini ayrıca alarm üretir hâle getirmelidir
- runtime coordination suffix açıkken projection refresh consumer adları varsayılan olarak pod-unique olur

### Redis Guardrails

| Property | Varsayılan | Ne işe yarar |
| --- | --- | --- |
| `cachedb.config.redisGuardrail.enabled` | `true` | Redis guardrail davranışını açar. |
| `cachedb.config.redisGuardrail.producerBackpressureEnabled` | `true` | Producer'ların pressure altında yavaşlamasını sağlar. |
| `cachedb.config.redisGuardrail.usedMemoryWarnBytes` | `0` | Redis memory warning eşiği. `0` devre dışı demektir. |
| `cachedb.config.redisGuardrail.usedMemoryCriticalBytes` | `0` | Redis memory critical eşiği. `0` devre dışı demektir. |
| `cachedb.config.redisGuardrail.usedMemoryWarnMaxmemoryPercent` | `80` | Redis `maxmemory` değerinin yüzdesi olarak warning eşiği. Redis `maxmemory` ayarlıysa çalışır. |
| `cachedb.config.redisGuardrail.usedMemoryCriticalMaxmemoryPercent` | `90` | Redis `maxmemory` değerinin yüzdesi olarak critical eşiği. Critical pressure durumunda aşağıdaki shedding ayarlarına göre cache/index yazımları kesilir. |
| `cachedb.config.redisGuardrail.expectedMaxmemoryPolicy` | `noeviction` | CacheDB'ye ayrılmış Redis için beklenen `maxmemory-policy` değeri. |
| `cachedb.config.redisGuardrail.warnOnUnexpectedMaxmemoryPolicy` | `true` | Redis'teki gerçek `maxmemory-policy` beklenen değerden farklıysa guardrail pressure seviyesini `WARN` yapar. |
| `cachedb.config.redisGuardrail.warnOnMissingMaxmemory` | `false` | Redis `maxmemory` ayarlı değilse guardrail pressure seviyesini `WARN` yapar. Redis belleği production'da sınırlı olmak zorundaysa açılmalıdır. |
| `cachedb.config.redisGuardrail.writeBehindBacklogWarnThreshold` | `250` | Write-behind backlog warning eşiği. |
| `cachedb.config.redisGuardrail.writeBehindBacklogCriticalThreshold` | `750` | Write-behind backlog critical eşiği. |
| `cachedb.config.redisGuardrail.compactionPendingWarnThreshold` | `1000` | Compaction pending warning eşiği. |
| `cachedb.config.redisGuardrail.compactionPendingCriticalThreshold` | `5000` | Compaction pending critical eşiği. |
| `cachedb.config.redisGuardrail.writeBehindBacklogHardLimit` | `0` | Write-behind hard cap. `0` kapalı. |
| `cachedb.config.redisGuardrail.compactionPendingHardLimit` | `0` | Compaction pending hard cap. `0` kapalı. |
| `cachedb.config.redisGuardrail.compactionPayloadHardLimit` | `0` | Compaction payload hard cap. `0` kapalı. |
| `cachedb.config.redisGuardrail.rejectWritesOnHardLimit` | `false` | Hard limitte sadece degrade etmek yerine yazıyı reddeder. |
| `cachedb.config.redisGuardrail.shedPageCacheWritesOnHardLimit` | `true` | Hard limitte page-cache write'i keser. |
| `cachedb.config.redisGuardrail.shedReadThroughCacheOnHardLimit` | `true` | Hard limitte read-through cache fill'i keser. |
| `cachedb.config.redisGuardrail.shedHotSetTrackingOnHardLimit` | `true` | Hard limitte hot-set tracking'i keser. |
| `cachedb.config.redisGuardrail.shedQueryIndexWritesOnHardLimit` | `true` | Hard limitte query-index write'i keser. |
| `cachedb.config.redisGuardrail.shedQueryIndexReadsOnHardLimit` | `true` | Hard limitte query-index read'i keser. |
| `cachedb.config.redisGuardrail.shedPlannerLearningOnHardLimit` | `true` | Hard limitte planner learning'i keser. |
| `cachedb.config.redisGuardrail.highSleepMillis` | `2` | Warning/high pressure altında producer sleep süresi. |
| `cachedb.config.redisGuardrail.criticalSleepMillis` | `5` | Critical pressure altında producer sleep süresi. |
| `cachedb.config.redisGuardrail.sampleIntervalMillis` | `500` | Guardrail sample periyodu. |
| `cachedb.config.redisGuardrail.automaticRuntimeProfileSwitchingEnabled` | `true` | Otomatik runtime profile switching'i açar. |
| `cachedb.config.redisGuardrail.warnSamplesToBalanced` | `3` | `STANDARD -> BALANCED` için gereken sample sayısı. |
| `cachedb.config.redisGuardrail.criticalSamplesToAggressive` | `2` | `AGGRESSIVE` profile geçiş sample sayısı. |
| `cachedb.config.redisGuardrail.warnSamplesToDeescalateAggressive` | `4` | `AGGRESSIVE -> BALANCED` için gereken sample sayısı. |
| `cachedb.config.redisGuardrail.normalSamplesToStandard` | `5` | `STANDARD` profile dönüş sample sayısı. |
| `cachedb.config.redisGuardrail.compactionPayloadTtlSeconds` | `0` | `0` kalmalıdır; SQL'e yazılmamış bir payload'ın süresinin dolması veri kaybına yol açabilir. |
| `cachedb.config.redisGuardrail.compactionPendingTtlSeconds` | `0` | `0` kalmalıdır; pending kayıt yalnızca başarılı flush sonrasında kaldırılır. |
| `cachedb.config.redisGuardrail.versionKeyTtlSeconds` | `0` | `0` kalmalıdır; version fence süresinin dolması eski verinin yeni veriyi ezmesine izin verebilir. |
| `cachedb.config.redisGuardrail.tombstoneTtlSeconds` | `86400` | Tombstone TTL süresi. |
| `cachedb.config.redisGuardrail.autoRecoverDegradedIndexesEnabled` | `true` | Pressure düştugunde degraded index'leri otomatik rebuild eder. |
| `cachedb.config.redisGuardrail.degradedIndexRebuildCooldownMillis` | `30000` | Yeni rebuild denemesi için cooldown. |
| `cachedb.config.redisGuardrail.entityPolicies` | boş | Namespace bazlı hard-limit shedding policy. Format aşağıda. |
| `cachedb.config.redisGuardrail.queryPolicies` | boş | Query-class bazlı shedding policy. Format aşağıda. |

### Dead-Letter Recovery

| Property | Varsayılan | Ne işe yarar |
| --- | --- | --- |
| `cachedb.config.deadLetterRecovery.enabled` | `true` | DLQ recovery worker'i açar. |
| `cachedb.config.deadLetterRecovery.workerThreads` | `1` | DLQ worker sayısı. |
| `cachedb.config.deadLetterRecovery.blockTimeoutMillis` | `2000` | DLQ stream block timeout. |
| `cachedb.config.deadLetterRecovery.idleSleepMillis` | `250` | DLQ worker idle sleep. |
| `cachedb.config.deadLetterRecovery.consumerGroup` | `cachedb-write-behind-dlq` | DLQ consumer group. |
| `cachedb.config.deadLetterRecovery.consumerNamePrefix` | `cachedb-dlq-worker` | DLQ consumer name prefix. |
| `cachedb.config.deadLetterRecovery.autoCreateConsumerGroup` | `true` | DLQ consumer group otomatik oluşturur. |
| `cachedb.config.deadLetterRecovery.shutdownAwaitMillis` | `10000` | DLQ worker graceful shutdown süresi. |
| `cachedb.config.deadLetterRecovery.daemonThreads` | `true` | DLQ worker thread'lerini daemon çalıştırır. |
| `cachedb.config.deadLetterRecovery.claimIdleMillis` | `5000` | Claim için pending idle eşiği. |
| `cachedb.config.deadLetterRecovery.claimBatchSize` | `100` | Bir döngüde claim edilen DLQ entry sayısı. |
| `cachedb.config.deadLetterRecovery.maxReplayRetries` | `3` | DLQ replay retry sayısı. |
| `cachedb.config.deadLetterRecovery.replayBackoffMillis` | `1000` | DLQ replay backoff süresi. |
| `cachedb.config.deadLetterRecovery.reconciliationStreamKey` | `cachedb:stream:write-behind:reconciliation` | Reconciliation stream key. |
| `cachedb.config.deadLetterRecovery.archiveResolvedEntries` | `true` | Çözülmüş entry'leri archive eder. |
| `cachedb.config.deadLetterRecovery.archiveStreamKey` | `cachedb:stream:write-behind:archive` | Archive stream key. |
| `cachedb.config.deadLetterRecovery.cleanupEnabled` | `true` | Retention cleanup davranışını açar. |
| `cachedb.config.deadLetterRecovery.cleanupIntervalMillis` | `60000` | Cleanup periyodu. |
| `cachedb.config.deadLetterRecovery.cleanupBatchSize` | `250` | Cleanup batch boyu. |
| `cachedb.config.deadLetterRecovery.cleanupEnabled` | `true` | Retention cleanup loop'unu açar. Çok pod'lu modda bu loop artık leader lease altında çalışır; cleanup işi aynı anda sadece tek node tarafından yapılır. |
| `cachedb.config.deadLetterRecovery.deadLetterRetentionMillis` | `0` | DLQ retention. `0` sonsuz tutar. |
| `cachedb.config.deadLetterRecovery.reconciliationRetentionMillis` | `604800000` | Reconciliation retention süresi. |
| `cachedb.config.deadLetterRecovery.archiveRetentionMillis` | `2592000000` | Archive retention süresi. |
| `cachedb.config.deadLetterRecovery.deadLetterMaxLength` | `10000` | DLQ stream max length. |
| `cachedb.config.deadLetterRecovery.reconciliationMaxLength` | `10000` | Reconciliation stream max length. |
| `cachedb.config.deadLetterRecovery.archiveMaxLength` | `10000` | Archive stream max length. |
| `cachedb.config.deadLetterRecovery.retryOverrides` | boş | Entity bazlı replay retry override. Format aşağıda. |

### Admin Monitoring, Reporting, HTTP ve Schema Bootstrap

| Property | Varsayılan | Ne işe yarar |
| --- | --- | --- |
| `cachedb.config.adminMonitoring.writeBehindWarnThreshold` | `250` | Write-behind backlog warning incident eşiği. Kısa süreli burst'lerde gereksiz DEGRADED sinyali üretmemesi için varsayılan Redis guardrail warning seviyesiyle hizalıdır. |
| `cachedb.config.adminMonitoring.writeBehindCriticalThreshold` | `750` | Write-behind backlog critical incident eşiği. Varsayılan Redis guardrail critical seviyesiyle hizalıdır. |
| `cachedb.config.adminMonitoring.deadLetterWarnThreshold` | `10` | DLQ boyu warning eşiği. |
| `cachedb.config.adminMonitoring.deadLetterCriticalThreshold` | `100` | DLQ boyu critical eşiği. |
| `cachedb.config.adminMonitoring.recoveryFailedWarnThreshold` | `10` | Recovery fail warning eşiği. |
| `cachedb.config.adminMonitoring.recoveryFailedCriticalThreshold` | `100` | Recovery fail critical eşiği. |
| `cachedb.config.adminMonitoring.recentErrorWindowMillis` | `60000` | Recent worker error incident penceresi. |
| `cachedb.config.adminMonitoring.historySampleIntervalMillis` | `5000` | Server-side monitoring sample periyodu. |
| `cachedb.config.adminMonitoring.historyMinSampleIntervalMillis` | `1000` | Override sonrası history sample periyodu için alt sınır. |
| `cachedb.config.adminMonitoring.historyMaxSamples` | `720` | Redis monitoring-history stream'inde tutulacak maksimum sample sayısı. |
| `cachedb.config.adminMonitoring.historyMinSamples` | `32` | Monitoring-history retention'i için alt sample sınırı. |
| `cachedb.config.adminMonitoring.alertRouteHistoryMinSamples` | `64` | Alert-route history buffer'i için alt sample sınırı. |
| `cachedb.config.adminMonitoring.alertRouteHistorySampleMultiplier` | `4` | Alert-route history buffer boyutunu monitoring history'ye göre büyüten çarpandır. |
| `cachedb.config.adminMonitoring.telemetryTtlSeconds` | `86400` | Redis tabanlı admin telemetry key'leri için varsayılan TTL. Kullanıcı override etmezse telemetry 1 gün içinde silinir. |
| `cachedb.config.adminMonitoring.monitoringHistoryStreamKey` | `cachedb:stream:admin:monitoring-history` | Monitoring history sample'ları için Redis stream key'i. |
| `cachedb.config.adminMonitoring.alertRouteHistoryStreamKey` | `cachedb:stream:admin:alert-route-history` | Alert route history sample'ları için Redis stream key'i. |
| `cachedb.config.adminMonitoring.performanceHistoryStreamKey` | `cachedb:stream:admin:performance-history` | Performance history sample'ları için Redis stream key'i. |
| `cachedb.config.adminMonitoring.performanceSnapshotKey` | `cachedb:hash:admin:performance` | Güncel storage-performance snapshot'i ve scenario breakdown'ları için Redis hash key'i. |
| `cachedb.config.adminMonitoring.incidentTtlSeconds` | `86400` | Incident stream entry'leri ve cooldown key'leri için TTL. |
| `cachedb.config.adminMonitoring.incidentStreamKey` | `cachedb:stream:admin:incidents` | Incident stream key'i. |
| `cachedb.config.adminMonitoring.incidentMaxLength` | `2000` | Incident stream trim hedefi. |
| `cachedb.config.adminMonitoring.incidentCooldownMillis` | `30000` | Aynı incident'in tekrar emit edilmesi için cooldown. |
| `cachedb.config.adminMonitoring.incidentDeliveryQueueFloor` | `64` | Incident delivery worker'ları için bellek içi kuyruk alt sınırı. |
| `cachedb.config.adminMonitoring.incidentDeliveryPollTimeoutMillis` | `500` | Incident delivery kuyrugu boşken worker poll bekleme süresi. |
| `cachedb.config.adminMonitoring.incidentWebhook.*` | kod default'ları | Webhook incident delivery tuning'i. |
| `cachedb.config.adminMonitoring.incidentQueue.*` | kod default'ları | Redis queue incident delivery tuning'i. |
| `cachedb.config.adminMonitoring.incidentEmail.*` | kod default'ları | SMTP incident delivery tuning'i. |
| `cachedb.config.adminMonitoring.incidentDeliveryDlq.*` | kod default'ları | Incident-delivery DLQ ve replay tuning'i. |
| `cachedb.config.adminReportJob.enabled` | `false` | Admin report job'unu açar. |
| `cachedb.config.adminReportJob.intervalMillis` | `300000` | Report job periyodu. |
| `cachedb.config.adminReportJob.outputDirectory` | `build/reports/cachedb-admin` | Report output dizini. |
| `cachedb.config.adminReportJob.format` | `JSON` | Report export format'i. |
| `cachedb.config.adminReportJob.queryLimit` | `500` | Her report bölümü için maksimum kayit. |
| `cachedb.config.adminReportJob.writeDeadLetters` | `true` | Dead-letter export'unu dahil eder. |
| `cachedb.config.adminReportJob.writeReconciliation` | `true` | Reconciliation export'unu dahil eder. |
| `cachedb.config.adminReportJob.writeArchive` | `true` | Archive export'unu dahil eder. |
| `cachedb.config.adminReportJob.writeIncidents` | `true` | Incident export'unu dahil eder. |
| `cachedb.config.adminReportJob.writeDiagnostics` | `true` | Diagnostics export'unu dahil eder. |
| `cachedb.config.adminReportJob.includeTimestampInFileName` | `true` | Report dosya adına timestamp ekler. |
| `cachedb.config.adminReportJob.maxRetainedFilesPerReport` | `10` | Report tipi başına maksimum saklanan dosya. |
| `cachedb.config.adminReportJob.fileRetentionMillis` | `604800000` | Admin report retention süresi. |
| `cachedb.config.adminReportJob.persistDiagnostics` | `true` | Diagnostics'i Redis stream'e kalıcı yazar. |
| `cachedb.config.adminReportJob.diagnosticsStreamKey` | `cachedb:stream:admin:diagnostics` | Diagnostics stream key'i. |
| `cachedb.config.adminReportJob.diagnosticsMaxLength` | `2000` | Diagnostics stream trim hedefi. |
| `cachedb.config.adminReportJob.diagnosticsTtlSeconds` | `86400` | Diagnostics stream entry'leri için TTL. |
| `cachedb.config.adminHttp.enabled` | `false` | Admin HTTP server'i açar. |
| `cachedb.config.adminHttp.host` | `127.0.0.1` | Admin HTTP bind host. |
| `cachedb.config.adminHttp.port` | `0` | Admin HTTP portu. `0` ise çağırıcı explicit set eder. |
| `cachedb.config.adminHttp.backlog` | `64` | HTTP socket backlog. |
| `cachedb.config.adminHttp.workerThreads` | `2` | HTTP worker thread sayısı. |
| `cachedb.config.adminHttp.dashboardEnabled` | `true` | HTML dashboard'u servis eder. |
| `cachedb.config.adminHttp.corsEnabled` | `false` | Permissive CORS header'larini açar. |
| `cachedb.config.adminHttp.dashboardTitle` | `CacheDB Admin` | Dashboard başlık metni. |
| `cachedb.config.adminHttp.authEnabled` | `false` | Native admin HTTP isteklerinde admin token zorunlu olur. |
| `cachedb.config.adminHttp.authToken` | boş | Auth açıkken kullanılan admin token. |
| `cachedb.config.adminHttp.authHeaderName` | `Authorization` | Admin token'ın okunacağı header. `Authorization: Bearer <token>` desteklenir. |
| `cachedb.config.adminHttp.requestQueueCapacity` | `128` | Native yönetim HTTP istekleri için sınırlı kuyruktur. Aşırı yükte sınırsız bellek tüketmek yerine istek reddedilir. |
| `cachedb.config.adminHttp.backgroundWorkerThreads` | `2` | Warm ve karşılaştırma işlerini çalıştıran worker sayısıdır. Ayrılmış SQL pool kapasitesinden küçük tutulmalıdır. |
| `cachedb.config.adminHttp.backgroundQueueCapacity` | `32` | Warm ve karşılaştırma işleri için sınırlı kuyruktur. Kuyruk dolduğunda açık hata döner. |
| `cachedb.config.adminHttp.maxRequestBodyBytes` | `1048576` | Yönetim API'sinin kabul ettiği en büyük istek gövdesidir. Native HTTP ve Spring servlet yollarında uygulanır. |
| `cachedb.config.adminHttp.jobStatusTtlSeconds` | `86400` | Podlar arasında görülebilen warm ve karşılaştırma iş durumlarının Redis'te saklanma süresidir. |
| `cachedb.config.schemaBootstrap.mode` | `DISABLED` | Schema bootstrap modu. |
| `cachedb.config.schemaBootstrap.autoApplyOnStart` | `false` | Startup'ta schema bootstrap uygular. |
| `cachedb.config.schemaBootstrap.includeVersionColumn` | `true` | Üretilen DDL'e version kolonu ekler. |
| `cachedb.config.schemaBootstrap.includeDeletedColumn` | `true` | Üretilen DDL'e deleted kolonu ekler. |
| `cachedb.config.schemaBootstrap.schemaName` | boş | Schema destekleyen provider'lar için hedef SQL schema adı; starter'da varsayılan yol PostgreSQL'dir. |

## Yapısal Override Formatları

`retryOverrides`:

```text
entityName,operationType,maxRetries,backoffMillis|entityName,*,maxRetries,backoffMillis
```

`entityFlushPolicies`:

```text
entityName,operationType,stateCompactionEnabled,preferCopy,preferMultiRow,maxBatchSize,statementRowLimit,copyThreshold,persistenceSemantics
```

`redisGuardrail.entityPolicies`:

```text
namespace,shedPageCacheWrites,shedReadThroughCache,shedHotSetTracking,shedQueryIndexWrites,shedQueryIndexReads,shedPlannerLearning,autoRebuildIndexes
```

`redisGuardrail.queryPolicies`:

```text
namespace,queryClass,shedReads,shedLearning
```

`incidentEmail.toAddresses` ve `incidentEmail.pinnedServerCertificateSha256`:

```text
value1,value2,value3
```

`postgres.additionalParameters`:

```text
key=value;key=value
```

## Diğer Tuning Alanları Nerede

- Benchmark ve certification'a özel yük parametreleri [cachedb-production-tests/README.md](../cachedb-production-tests/README.md) içinde kalmaya devam eder.
- Demo'ya özel URL, port ve yük profili ayarları [cachedb-examples/README.md](../cachedb-examples/README.md) içinde ayrıca listelenir.

## Demo Runtime Tuning

Bu property'ler basit load demo davranışını kod değiştirmeden ayarlamak için kullanılır.

| Property | Default | Ne işe yarar |
| --- | --- | --- |
| `cachedb.demo.cache.hotEntityLimit` | `100` | Demo entity hot-set limiti. |
| `cachedb.demo.cache.pageSize` | `20` | Demo repository page boyutu. |
| `cachedb.demo.cache.entityTtlSeconds` | `600` | Demo entity TTL süresi. |
| `cachedb.demo.cache.pageTtlSeconds` | `120` | Demo page TTL süresi. |
| `cachedb.demo.bindHost` | `0.0.0.0` | Demo ve admin HTTP bind host'u. |
| `cachedb.demo.publicHost` | `127.0.0.1` | Demo/admin URL'lerinde gösterilen public host. |
| `cachedb.demo.admin.port` | `8080` | Demo main içindeki admin dashboard portu. |
| `cachedb.demo.admin.workerThreads` | `2` | Demo main içindeki admin HTTP worker thread sayısı. |
| `cachedb.demo.ui.port` | `8090` | Demo load UI portu. |
| `cachedb.demo.keyPrefix` | `cachedb-demo` | Demo namespace için Redis key prefix'i. |
| `cachedb.demo.functionPrefix` | `demo_<uuid>` | Demo process için Redis Function library/function isim prefix'i. |
| `cachedb.demo.seed.customers` | `48` | Seed edilecek demo customer sayısı. |
| `cachedb.demo.seed.products` | `36` | Seed edilecek demo product sayısı. |
| `cachedb.demo.seed.carts` | `32` | Seed edilecek demo cart sayısı. |
| `cachedb.demo.seed.orders` | `32` | Seed edilecek demo order sayısı. |
| `cachedb.demo.view.pageSize` | `12` | Demo tablolarinda gösterilen satır sayısı. |
| `cachedb.demo.view.countPageSize` | `500` | Demo ekranındaki sayaçlar için repository'den çekilen page boyutu. |
| `cachedb.demo.view.readerPageSize` | `10` | Reader thread'lerinin paging read işlerinde kullandığı page boyutu. |
| `cachedb.demo.view.readerPageWindowVariants` | `3` | Reader thread'lerinin döndüğü page window sayısı. |
| `cachedb.demo.stop.awaitTerminationMillis` | `5000` | Demo worker'larının düzgün kapanması için beklenen süre. |
| `cachedb.demo.error.backoffMillis` | `50` | Demo worker hatasından sonra beklenen geri çekilme süresi. |
| `cachedb.demo.ui.workerThreads` | `2` | Demo UI HTTP worker thread sayısı. |
| `cachedb.demo.ui.autoRefreshMillis` | `3000` | Demo UI tarayıcı auto-refresh aralığı. `0` olursa timer bazlı refresh kapanir. |
| `cachedb.demo.load.low.readers` | `4` | LOW profilindeki reader thread sayısı. |
| `cachedb.demo.load.low.writers` | `2` | LOW profilindeki writer thread sayısı. |
| `cachedb.demo.load.low.readerPauseMillis` | `18` | LOW profilindeki reader cycle bekleme süresi. |
| `cachedb.demo.load.low.writerPauseMillis` | `28` | LOW profilindeki writer cycle bekleme süresi. |
| `cachedb.demo.load.medium.readers` | `8` | MEDIUM profilindeki reader thread sayısı. |
| `cachedb.demo.load.medium.writers` | `4` | MEDIUM profilindeki writer thread sayısı. |
| `cachedb.demo.load.medium.readerPauseMillis` | `8` | MEDIUM profilindeki reader cycle bekleme süresi. |
| `cachedb.demo.load.medium.writerPauseMillis` | `14` | MEDIUM profilindeki writer cycle bekleme süresi. |
| `cachedb.demo.load.high.readers` | `16` | HIGH profilindeki reader thread sayısı. |
| `cachedb.demo.load.high.writers` | `8` | HIGH profilindeki writer thread sayısı. |
| `cachedb.demo.load.high.readerPauseMillis` | `2` | HIGH profilindeki reader cycle bekleme süresi. |
| `cachedb.demo.load.high.writerPauseMillis` | `5` | HIGH profilindeki writer cycle bekleme süresi. |

## Admin Dashboard UI Tuning

Bu property'ler yerleşik HTTP dashboard metinlerini ve stilini Java koduna girmeden ayarlamak için kullanılır.

Admin dashboard ayrıca aktif effective tuning değerlerini şu yüzeylerden gösterir:

- `/api/tuning`
- `/api/tuning/export?format=json|markdown`
- `/api/tuning/flags`
- `/dashboard` içindeki `Current Effective Tuning` bölümü

Bu görünüm iki kaynağı birleştirir:

- aktif `CacheDatabaseConfig` üzerinden türetilen effective core değerler
- `cachedb.` ile başlayan explicit JVM/system-property override'ları

| Property | Default | Ne işe yarar |
| --- | --- | --- |
| `cachedb.admin.ui.bootstrapCssUrl` | Bootstrap 5.3.3 CDN URL'i | Admin dashboard'un kullandığı CSS URL'i. |
| `cachedb.admin.ui.themeCss` | yerleşik dashboard CSS'i | Admin dashboard sayfasına inject edilen tam CSS bloğu. |
| `cachedb.admin.ui.navbarSubtitle` | `Simple HTTP admin dashboard with Bootstrap + AJAX` | Üst navbar'da gösterilen alt başlık. |
| `cachedb.admin.ui.loadingText` | `Loading…` | AJAX bölümleri dolmadan önce gösterilen placeholder metin. |
| `cachedb.admin.ui.resetToolsTitle` | `Admin Reset Tools` | Reset tools kartı başlığı. |
| `cachedb.admin.ui.resetTelemetryLabel` | `Reset Telemetry History` | Telemetry reset buton/bölüm etiketi. |
| `cachedb.admin.ui.resetTelemetryDescription` | yerleşik reset açıklaması | Reset tools kartında gösterilen özet metin. |
| `cachedb.admin.ui.resetTelemetryExplainTitle` | `Reset Telemetry History ne yapar?` | Inline reset açıklaması başlığı. |
| `cachedb.admin.ui.resetTelemetryExplainBody` | yerleşik reset açıklaması | Live refresh kartı altındaki açıklama metni. |
| `cachedb.admin.ui.liveRefreshTitle` | `Live Refresh` | Refresh kontrol kartı başlığı. |
| `cachedb.admin.ui.refreshNowLabel` | `Refresh Now` | Manuel refresh butonu etiketi. |
| `cachedb.admin.ui.toggleRefreshLabel` | `Pause` | Pause/resume butonu etiketi. |
| `cachedb.admin.ui.refreshOptions` | `0:Paused,5000:5 seconds,10000:10 seconds,30000:30 seconds,60000:60 seconds` | Refresh dropdown seçenekleri `millis:label` formatında. |
| `cachedb.admin.ui.defaultRefreshMillis` | `5000` | Varsayılan seçili auto-refresh aralığı. |
| `cachedb.admin.ui.autoRefreshLabel` | `Auto Refresh` | Auto-refresh dropdown'u üstündeki etiket. |
| `cachedb.admin.ui.lastUpdatedLabel` | `Last Updated` | Last-updated alanının üstündeki etiket. |
| `cachedb.admin.ui.lastUpdatedNever` | `never` | İlk AJAX refresh öncesi gösterilen placeholder. |
| `cachedb.admin.ui.resetTelemetryNotRunYet` | `No telemetry reset has been run yet.` | İlk telemetry reset öncesi gösterilen durum metni. |
| `cachedb.admin.ui.resetTelemetryInProgress` | `Resetting admin telemetry...` | Telemetry reset çalışırken gösterilen durum metni. |
| `cachedb.admin.ui.resetTelemetryResultPrefix` | `Cleared: diagnostics ` | Başarılı reset özetinin başlangıç metni. |
| `cachedb.admin.ui.resetTelemetryIncidentsSegment` | `, incidents ` | Temizlenen incident sayısı parçası. |
| `cachedb.admin.ui.resetTelemetryHistorySegment` | `, history ` | Temizlenen monitoring-history sayısı parçası. |
| `cachedb.admin.ui.resetTelemetryRouteHistorySegment` | `, route history ` | Temizlenen alert-route-history sayısı parçası. |
| `cachedb.admin.ui.resetTelemetryErrorPrefix` | `Reset failed: ` | Telemetry reset hata mesajı prefix'i. |
| `cachedb.admin.ui.resumeLabel` | `Resume` | Auto-refresh toggle butonunun resume etiketi. |
| `cachedb.admin.ui.pauseLabel` | `Pause` | Auto-refresh toggle butonunun pause etiketi. |
| `cachedb.admin.ui.howToReadTitle` | `How To Read This Dashboard` | Dashboard nasıl okunur bölümü başlığı. |
| `cachedb.admin.ui.howToRead.step1Title` | `1. First look` | İlk operator yönlendirme adımı başlığı. |
| `cachedb.admin.ui.howToRead.step1Body` | yerleşik yardım metni | İlk operator yönlendirme adımı açıklaması. |
| `cachedb.admin.ui.howToRead.step2Title` | `2. Where is the problem?` | İkinci operator yönlendirme adımı başlığı. |
| `cachedb.admin.ui.howToRead.step2Body` | yerleşik yardım metni | İkinci operator yönlendirme adımı açıklaması. |
| `cachedb.admin.ui.howToRead.step3Title` | `3. What should I do next?` | Üçüncü operator yönlendirme adımı başlığı. |
| `cachedb.admin.ui.howToRead.step3Body` | yerleşik yardım metni | Üçüncü operator yönlendirme adımı açıklaması. |
| `cachedb.admin.ui.sectionGuideTitle` | `Section Guide` | Bölüm rehberi başlığı. |
| `cachedb.admin.ui.sectionGuide.liveTrendsTitle` | `Live Trends` | Bölüm rehberindeki live-trends başlığı. |
| `cachedb.admin.ui.sectionGuide.liveTrendsBody` | yerleşik guide metni | Bölüm rehberindeki live-trends açıklaması. |
| `cachedb.admin.ui.sectionGuide.triageTitle` | `Triage` | Bölüm rehberindeki triage başlığı. |
| `cachedb.admin.ui.sectionGuide.triageBody` | yerleşik guide metni | Bölüm rehberindeki triage açıklaması. |
| `cachedb.admin.ui.sectionGuide.topSignalsTitle` | `Top Failing Signals` | Bölüm rehberindeki top-signals başlığı. |
| `cachedb.admin.ui.sectionGuide.topSignalsBody` | yerleşik guide metni | Bölüm rehberindeki top-signals açıklaması. |
| `cachedb.admin.ui.sectionGuide.routingTitle` | `Alert Routing / Runbooks` | Bölüm rehberindeki routing/runbooks başlığı. |
| `cachedb.admin.ui.sectionGuide.routingBody` | yerleşik guide metni | Bölüm rehberindeki routing/runbooks açıklaması. |
| `cachedb.admin.ui.liveTrendsTitle` | `Live Trends` | Live trend bölümü başlığı. |
| `cachedb.admin.ui.liveTrends.backlogLabel` | `Write-behind backlog` | Backlog sparkline üstündeki etiket. |
| `cachedb.admin.ui.liveTrends.redisMemoryLabel` | `Redis memory` | Memory sparkline üstündeki etiket. |
| `cachedb.admin.ui.liveTrends.deadLetterLabel` | `Dead-letter backlog` | DLQ sparkline üstündeki etiket. |
| `cachedb.admin.ui.alertRouteTrendsTitle` | `Alert Route Trends` | Alert-route trend bölümü başlığı. |
| `cachedb.admin.ui.alertRouteTrends.deliveredLabel` | `Channel delivered count` | Route-delivered trend grafiği üstündeki etiket. |
| `cachedb.admin.ui.alertRouteTrends.failedLabel` | `Channel failed count` | Route-failed trend grafiği üstündeki etiket. |
| `cachedb.admin.ui.incidentSeverityTrendsTitle` | `Incident Severity Trends` | Incident severity trend bölümü başlığı. |
| `cachedb.admin.ui.topFailingSignalsTitle` | `Top Failing Signals` | Top failing signals bölümü başlığı. |
| `cachedb.admin.ui.failingSignals.activeRecentPrefix` | `active ` | Active failing-signal sayısı ön eki. |
| `cachedb.admin.ui.failingSignals.activeRecentSeparator` | ` / recent ` | Active ve recent sayıları arasındaki ayırıcı. |
| `cachedb.admin.ui.failingSignals.lastSeenPrefix` | `last seen ` | Failing-signal son görülme zamanı ön eki. |
| `cachedb.admin.ui.triageTitle` | `Triage` | Triage kartı başlığı. |
| `cachedb.admin.ui.triage.primaryBottleneckPrefix` | `Primary bottleneck: ` | Mevcut darboğaz değerinden önce gösterilen prefix. |
| `cachedb.admin.ui.serviceStatusTitle` | `Service Status` | Service-status kartı başlığı. |
| `cachedb.admin.ui.healthTitle` | `Health` | Health kartı başlığı. |
| `cachedb.admin.ui.incidentsTitle` | `Incidents` | Incidents kartı başlığı. |
| `cachedb.admin.ui.deploymentTitle` | `Deployment` | Deployment bölümü başlığı. |
| `cachedb.admin.ui.schemaStatusTitle` | `Schema Status` | Schema-status bölümü başlığı. |
| `cachedb.admin.ui.schemaHistoryTitle` | `Schema History` | Schema-history bölümü başlığı. |
| `cachedb.admin.ui.starterProfilesTitle` | `Starter Profiles` | Starter-profiles bölümü başlığı. |
| `cachedb.admin.ui.apiRegistryTitle` | `API Registry` | API-registry bölümü başlığı. |
| `cachedb.admin.ui.currentEffectiveTuningTitle` | `Current Effective Tuning` | Effective-tuning bölümü başlığı. |
| `cachedb.admin.ui.tuning.capturedAtLabel` | `Captured at` | Tuning snapshot zamanı üstündeki etiket. |
| `cachedb.admin.ui.tuning.overrideCountLabel` | `Explicit overrides` | Explicit override sayısı üstündeki etiket. |
| `cachedb.admin.ui.tuning.entryCountLabel` | `Visible entries` | Gösterilen tuning satırı sayısı üstündeki etiket. |
| `cachedb.admin.ui.tuning.exportJsonLabel` | `Export JSON` | JSON tuning export buton etiketi. |
| `cachedb.admin.ui.tuning.exportMarkdownLabel` | `Export Markdown` | Markdown tuning export buton etiketi. |
| `cachedb.admin.ui.tuning.copyFlagsLabel` | `Copy Startup Flags` | Effective tuning'i `-D...` flag olarak kopyalama buton etiketi. |
| `cachedb.admin.ui.tuning.exportStatusIdle` | `Choose an export action.` | Tuning export alanı için ilk yardım metni. |
| `cachedb.admin.ui.tuning.exportLoading` | `Loading export...` | Export yüklenirken gösterilen durum metni. |
| `cachedb.admin.ui.tuning.exportJsonSuccess` | `JSON export loaded below.` | JSON export yüklendikten sonra gösterilen durum metni. |
| `cachedb.admin.ui.tuning.exportMarkdownSuccess` | `Markdown export loaded below.` | Markdown export yüklendikten sonra gösterilen durum metni. |
| `cachedb.admin.ui.tuning.copyFlagsSuccess` | `Startup flags copied to clipboard.` | Startup flag'lar panoya kopyalandıktan sonra gösterilen durum metni. |
| `cachedb.admin.ui.tuning.exportErrorPrefix` | `Export failed: ` | Tuning export hata prefix'i. |
| `cachedb.admin.ui.certificationTitle` | `Certification` | Certification bölümü başlığı. |
| `cachedb.admin.ui.alertRoutingTitle` | `Alert Routing` | Alert-routing bölümü başlığı. |
| `cachedb.admin.ui.runbooksTitle` | `Runbooks` | Runbooks bölümü başlığı. |
| `cachedb.admin.ui.alertRouteHistoryTitle` | `Alert Route History` | Alert-route history bölümü başlığı. |
| `cachedb.admin.ui.schemaDdlTitle` | `Schema DDL` | Schema DDL bölümü başlığı. |
| `cachedb.admin.ui.runtimeProfileChurnTitle` | `Runtime Profile Churn` | Runtime profile churn bölümü başlığı. |
| `cachedb.admin.ui.explainTitle` | `Explain` | Explain bölümü başlığı. |
| `cachedb.admin.ui.explain.entityLabel` | `Entity` | Explain entity alanı etiketi. |
| `cachedb.admin.ui.explain.filterLabel` | `Filter` | Explain filter alanı etiketi. |
| `cachedb.admin.ui.explain.sortLabel` | `Sort` | Explain sort alanı etiketi. |
| `cachedb.admin.ui.explain.limitLabel` | `Limit` | Explain limit alanı etiketi. |
| `cachedb.admin.ui.explain.includeLabel` | `Include` | Explain include alanı etiketi. |
| `cachedb.admin.ui.runExplainLabel` | `Run Explain` | Explain aksiyon butonu etiketi. |
| `cachedb.admin.ui.metric.writeBehindTitle` | `Write-behind` | En üstteki write-behind metrik kart etiketi. |
| `cachedb.admin.ui.metric.deadLetterTitle` | `Dead-letter` | En üstteki DLQ metrik kart etiketi. |
| `cachedb.admin.ui.metric.diagnosticsTitle` | `Diagnostics` | En üstteki diagnostics metrik kart etiketi. |
| `cachedb.admin.ui.metric.incidentsTitle` | `Incidents` | En üstteki incident metrik kart etiketi. |
| `cachedb.admin.ui.metric.learnedStatsTitle` | `Learned Stats` | En üstteki learned-stats metrik kart etiketi. |
| `cachedb.admin.ui.metric.redisMemoryTitle` | `Redis Memory` | En üstteki Redis memory metrik kart etiketi. |
| `cachedb.admin.ui.metric.compactionPendingTitle` | `Compaction Pending` | En üstteki compaction-pending metrik kart etiketi. |
| `cachedb.admin.ui.metric.runtimeProfileTitle` | `Runtime Profile` | En üstteki runtime-profile metrik kart etiketi. |
| `cachedb.admin.ui.metric.alertDeliveredTitle` | `Alert Delivered` | En üstteki delivered alert metrik kart etiketi. |
| `cachedb.admin.ui.metric.alertFailedTitle` | `Alert Failed` | En üstteki failed alert metrik kart etiketi. |
| `cachedb.admin.ui.metric.alertDroppedTitle` | `Alert Dropped` | En üstteki dropped alert metrik kart etiketi. |
| `cachedb.admin.ui.metric.criticalSignalsTitle` | `Critical Signals` | En üstteki critical-signal metrik kart etiketi. |
| `cachedb.admin.ui.metric.warningSignalsTitle` | `Warning Signals` | En üstteki warning-signal metrik kart etiketi. |
| `cachedb.admin.ui.empty.highSignalFailures` | `No high-signal failures detected.` | Top-failing-signals bölümü boşken gösterilen metin. |
| `cachedb.admin.ui.empty.triageEvidence` | `No triage evidence` | Triage evidence tablosu boşken gösterilen metin. |
| `cachedb.admin.ui.empty.services` | `No services` | Service status boşken gösterilen metin. |
| `cachedb.admin.ui.empty.activeIssues` | `No active issues` | Health issue listesi boşken gösterilen metin. |
| `cachedb.admin.ui.empty.activeIncidents` | `No active incidents` | Incident listesi boşken gösterilen metin. |
| `cachedb.admin.ui.empty.profileSwitches` | `No profile switches` | Runtime-profile churn boşken gösterilen metin. |
| `cachedb.admin.ui.empty.deploymentData` | `No deployment data` | Deployment satırları boşken gösterilen metin. |
| `cachedb.admin.ui.empty.schemaData` | `No schema data` | Schema status boşken gösterilen metin. |
| `cachedb.admin.ui.empty.migrationHistory` | `No migration history` | Schema history boşken gösterilen metin. |
| `cachedb.admin.ui.empty.starterProfiles` | `No starter profiles` | Starter profiles boşken gösterilen metin. |
| `cachedb.admin.ui.empty.registeredEntities` | `No registered entities` | Registry boşken gösterilen metin. |
| `cachedb.admin.ui.empty.tuning` | `No tuning data` | Effective-tuning tablosu boşken gösterilen metin. |
| `cachedb.admin.ui.empty.certificationReports` | `No certification reports` | Certification artifact bölümü boşken gösterilen metin. |
| `cachedb.admin.ui.empty.alertRoutes` | `No alert routes` | Alert routing boşken gösterilen metin. |
| `cachedb.admin.ui.empty.routeHistory` | `No route history` | Alert-route history boşken gösterilen metin. |
| `cachedb.admin.ui.empty.runbooks` | `No runbooks` | Runbooks boşken gösterilen metin. |
| `cachedb.admin.ui.deployment.autoApplyLabel` | `auto-apply` | Schema auto-apply açıkken deployment satır etiketi. |
| `cachedb.admin.ui.deployment.manualLabel` | `manual` | Schema apply manuelken deployment satır etiketi. |
| `cachedb.admin.ui.deployment.writeBehindOnLabel` | `write-behind on` | Write-behind açıkken deployment satır etiketi. |
| `cachedb.admin.ui.deployment.writeBehindOffLabel` | `write-behind off` | Write-behind kapalıyken deployment satır etiketi. |
| `cachedb.admin.ui.deployment.workersSuffix` | ` workers` | Write-behind worker sayısına eklenen sonek. |
| `cachedb.admin.ui.deployment.durableCompactionLabel` | `durable compaction` | Durable compaction açıkken deployment satır etiketi. |
| `cachedb.admin.ui.deployment.noCompactionLabel` | `no compaction` | Durable compaction kapalıyken deployment satır etiketi. |
| `cachedb.admin.ui.deployment.activeStreamsSuffix` | ` active streams` | Active stream sayısına eklenen sonek. |
| `cachedb.admin.ui.deployment.guardrailsOnLabel` | `guardrails on` | Guardrails açıkken deployment satır etiketi. |
| `cachedb.admin.ui.deployment.guardrailsOffLabel` | `guardrails off` | Guardrails kapalıyken deployment satır etiketi. |
| `cachedb.admin.ui.deployment.autoProfileSwitchLabel` | `auto profile switch` | Otomatik profile switching açıkken deployment satır etiketi. |
| `cachedb.admin.ui.deployment.manualProfileLabel` | `manual profile` | Otomatik profile switching kapalıyken deployment satır etiketi. |
| `cachedb.admin.ui.deployment.keyPrefixLabel` | `key prefix` | Aktif key prefix satır etiketi. |
| `cachedb.admin.ui.schema.migrationStepsLabel` | `migration steps` | Schema-status içindeki migration-steps etiketi. |
| `cachedb.admin.ui.schema.createTableStepsLabel` | `create table steps` | Schema-status içindeki create-table-steps etiketi. |
| `cachedb.admin.ui.schema.addColumnStepsLabel` | `add column steps` | Schema-status içindeki add-column-steps etiketi. |
| `cachedb.admin.ui.schema.ddlEntitiesLabel` | `ddl entities` | Schema-status içindeki ddl-entities etiketi. |
| `cachedb.admin.ui.schema.stepsPrefix` | `steps=` | Schema-history step özetlerinde kullanılan prefix. |
| `cachedb.admin.ui.profiles.guardrailsEnabledLabel` | `guardrails` | Guardrails açıkken starter-profile satır etiketi. |
| `cachedb.admin.ui.profiles.guardrailsDisabledLabel` | `no guardrails` | Guardrails kapalıyken starter-profile satır etiketi. |
| `cachedb.admin.ui.registry.columnsPrefix` | `cols=` | Registry kolon sayısı özet prefix'i. |
| `cachedb.admin.ui.registry.hotPrefix` | `hot=` | Registry hot-entity özet prefix'i. |
| `cachedb.admin.ui.registry.pagePrefix` | `page=` | Registry page-size özet prefix'i. |
| `cachedb.admin.ui.alertRouting.deliveredLabel` | `delivered` | Route son durum fallback etiketi, delivered aktivite varsa. |
| `cachedb.admin.ui.alertRouting.idleLabel` | `idle` | Route son durum fallback etiketi, aktivite yoksa. |
| `cachedb.admin.ui.chart.trend.backlogColor` | `#9c3f2b` | Backlog trend sparkline çizgi rengi. |
| `cachedb.admin.ui.chart.trend.memoryColor` | `#2563eb` | Memory trend sparkline çizgi rengi. |
| `cachedb.admin.ui.chart.trend.deadLetterColor` | `#dc2626` | DLQ trend sparkline çizgi rengi. |
| `cachedb.admin.ui.chart.backgroundColor` | `#fbf7ef` | Yerleşik grafiklerde kullanılan ortak SVG arka plan rengi. |
| `cachedb.admin.ui.chart.axisColor` | `#c9baa2` | Yerleşik grafiklerde kullanılan ortak eksen/kılavuz rengi. |
| `cachedb.admin.ui.chart.mutedTextColor` | `#7b8794` | Yerleşik grafiklerde kullanılan soluk açıklama rengi. |
| `cachedb.admin.ui.chart.route.webhookColor` | `#9c3f2b` | `webhook` route trend rengi. |
| `cachedb.admin.ui.chart.route.queueColor` | `#2563eb` | `queue` route trend rengi. |
| `cachedb.admin.ui.chart.route.smtpColor` | `#0f766e` | `smtp` route trend rengi. |
| `cachedb.admin.ui.chart.route.deliveryDlqColor` | `#dc2626` | `delivery-dlq` route trend rengi. |
| `cachedb.admin.ui.chart.route.fallbackColor` | `#1d2525` | Bilinmeyen kanallar için fallback route trend rengi. |
| `cachedb.admin.ui.chart.severity.criticalColor` | `#dc2626` | `critical` incident severity trend rengi. |
| `cachedb.admin.ui.chart.severity.warningColor` | `#d97706` | `warning` incident severity trend rengi. |
| `cachedb.admin.ui.chart.severity.infoColor` | `#2563eb` | `info` incident severity trend rengi. |
| `cachedb.admin.ui.chart.churn.lineColor` | `#9c3f2b` | Runtime-profile churn çizgi rengi. |
| `cachedb.admin.ui.chart.churn.dotColor` | `#1d2525` | Runtime-profile churn nokta rengi. |
| `cachedb.admin.ui.chart.churn.axisTextColor` | `#6d5e49` | Runtime-profile churn eksen yazı rengi. |
| `cachedb.admin.ui.chart.profile.aggressiveLabel` | `AGGRESSIVE` | Aggressive profile eksen etiketi. |
| `cachedb.admin.ui.chart.profile.balancedLabel` | `BALANCED` | Balanced profile eksen etiketi. |
| `cachedb.admin.ui.chart.profile.standardLabel` | `STANDARD` | Standard profile eksen etiketi. |

## Benchmark Catalog Tuning

Bu property'ler production-test senaryo kataloglarını yerleşik değerler yerine tamamen dışarıdan tanımlamanı sağlar.

| Property | Default | Ne işe yarar |
| --- | --- | --- |
| `cachedb.prod.catalog.scenarios` | yerleşik base scenario catalog | `ScenarioCatalog` listesini tamamen değiştirir. |
| `cachedb.prod.catalog.fullScaleScenarios` | yerleşik 50k scenario catalog | `FullScaleBenchmarkCatalog` listesini tamamen değiştirir. |
| `cachedb.prod.catalog.representativeScenarioNames` | `campaign-push-spike-50k,weekend-browse-storm-50k,write-behind-backpressure-50k` | Representative benchmark senaryo seçimini değiştirir. |

`cachedb.prod.catalog.scenarios` ve `cachedb.prod.catalog.fullScaleScenarios` formatı:

```text
name;kind;description;targetTps;durationSeconds;workerThreads;customerCount;productCount;hotProductSetSize;browsePercent;productLookupPercent;cartWritePercent;inventoryReservePercent;checkoutPercent;customerTouchPercent;writeBehindWorkerThreads;writeBehindBatchSize;hotEntityLimit;pageSize;entityTtlSeconds;pageTtlSeconds
```

Birden fazla senaryo `|` ile ayrılır.
