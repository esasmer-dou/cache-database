# CacheDB Yük, Dayanıklılık ve Kapasite Senaryoları

**CacheDB için yüksek eşzamanlı yük üreticileri, okuma modeli karşılaştırmaları, kesinti/yeniden başlatma toparlanma simülasyonları ve uzun süreli kararlılık (soak) koşucuları.**

[English](../../cachedb-production-tests/README.md) | Türkçe

> **Uygulama kurulumu ve hızlı başlangıç mı arıyorsunuz?** [**CacheDB Ana README**](../README.md) sayfasına veya bağımsız [**PostgreSQL**](../../sample-cache-database-postgresql/README.tr.md), [**SQL Server**](../../sample-cache-database-mssql/README.tr.md) ve [**Oracle**](../../sample-cache-database-oracle/README.tr.md) örneklerine geçin. Bu modül, kendi altyapınızda kapasite ve dayanıklılık senaryoları denemek için isteğe bağlı simülasyon araçları içerir.

---

## Senaryo Özeti

| Senaryo Aracı | Ölçtüğü Davranış |
| :--- | :--- |
| **E-Ticaret Temel Yükü** | Katalog gezintisi, ürün sorgulama, sepet güncelleme, stok ayırma ve sipariş tamamlama karışımı |
| **API ve Okuma Şekli Karşılaştırması** | Özet projection listeleri, sınırlı ilişki önizlemeleri ve tam nesne ağacı okumaları arasındaki bellek/gecikme farkı |
| **Kademeli Ölçek ve 50k TPS Anlık Yük** | Kampanya/bildirim trafik sıçramaları, sıcak ürün (hot-SKU) çekişmesi ve write-behind geri basıncı |
| **Yeniden Başlatma ve Hata Enjeksiyonu** | Süreç kapanması, geçici SQL kesintisi, DLQ yeniden oynatma (replay) ve silme koruması (tombstone) |
| **Uzun Süreli Kararlılık (Soak)** | Saatler süren yük altında Redis bellek zarfı, kuyruk dengesi ve otomatik profil geçişleri |

Tüm senaryo çıktıları geçici `cachedb_prodtest_*` tablolarını kullanır ve raporları `target/cachedb-prodtest-reports/` dizinine Markdown ve JSON olarak yazar.

---

## Senaryoları Yerelde Çalıştırma

Uçtan uca yük senaryolarını çalıştırırken test amaçlı bir Redis ve PostgreSQL örneği verin:

### 1. Temel E-Ticaret Senaryosu

```powershell
mvn -q -pl cachedb-production-tests -am exec:java `
  "-Dexec.mainClass=com.reactor.cachedb.prodtest.scenario.EcommerceProductionScenarioMain" `
  "-Dcachedb.prod.redis.uri=redis://default:welcome1@127.0.0.1:6379" `
  "-Dcachedb.prod.postgres.url=jdbc:postgresql://127.0.0.1:5432/postgres" `
  "-Dcachedb.prod.postgres.user=postgres" `
  "-Dcachedb.prod.postgres.password=postgresql"
```

### 2. Okuma Şekli ve Repository Ek Yükü Karşılaştırması (Bellek İçi)

Harici veritabanı gerektirmeden özet projection ile tam entity yükleme farkını ölçün:

```powershell
mvn -q -f cachedb-production-tests/pom.xml exec:java `
  "-Dexec.mainClass=com.reactor.cachedb.prodtest.scenario.ReadShapeBenchmarkMain"

mvn -q -f cachedb-production-tests/pom.xml exec:java `
  "-Dexec.mainClass=com.reactor.cachedb.prodtest.scenario.RepositoryRecipeBenchmarkMain"
```

### 3. Kademeli Ölçek (Scale Ladder)

```powershell
mvn -q -pl cachedb-production-tests -am exec:java `
  "-Dexec.mainClass=com.reactor.cachedb.prodtest.scenario.ScaleLadderBenchmarkMain" `
  "-Dcachedb.prod.scaleLadder=0.10,0.25,0.50,1.0" `
  "-Dcachedb.prod.redis.uri=redis://default:welcome1@127.0.0.1:6379" `
  "-Dcachedb.prod.postgres.url=jdbc:postgresql://127.0.0.1:5432/postgres"
```

### 4. Yeniden Başlatma ve Hata Enjeksiyonu

```powershell
mvn -q -pl cachedb-production-tests -am exec:java `
  "-Dexec.mainClass=com.reactor.cachedb.prodtest.scenario.RestartRecoverySuiteMain"

mvn -q -pl cachedb-production-tests -am exec:java `
  "-Dexec.mainClass=com.reactor.cachedb.prodtest.scenario.FaultInjectionMain"
```

---

## Kapsanan Yazma Semantikleri

| Entity | Yazma / Silme Modu | Amacı |
| :--- | :--- | :--- |
| `EcomCustomerEntity` | `LATEST_STATE` | Sık müşteri profil güncellemelerini bilinen son duruma birleştirir |
| `EcomInventoryEntity` | `LATEST_STATE` | Yoğun kampanya anında sıcak ürün stok değişimlerini son stok değerinde toplar |
| `EcomCartEntity` | `LATEST_STATE` | Sepet hareketlerini kompakt oturum durumu olarak işler |
| `EcomOrderEntity` | `EXACT_SEQUENCE` | Sipariş durum geçişlerinde kesin sıralamayı korur |

Tüm çalışma zamanı ayarları için [Production Tuning Rehberi](../docs/production-tuning-rehberi.md) ve [Tuning Parametreleri](../docs/tuning-parameters.md) belgelerini inceleyebilirsiniz.
