# Maven Central Yayımlama Rehberi

[English guide](../../docs/maven-central-publishing.md)

CacheDB, kök [pom.xml](../../pom.xml) içindeki `oss-release` profilinde Sonatype Central Portal (`central-publishing-maven-plugin:0.7.0`) yapılandırmasına ve [.github/workflows/maven-central-publish.yml](../../.github/workflows/maven-central-publish.yml) otomasyon iş akışına sahiptir.

Tüm **23 genel POM** (kök POM + `cachedb-bom` + 21 genel modül) Maven Central Portal meta veri kurallarına (`licenses`, `developers`, `scm`, `url`, `name`, `description`) uygundur; dahili test modülleri (`cachedb-integration-tests`, `cachedb-production-tests`) `<maven.deploy.skip>true</maven.deploy.skip>` ve `<skipPublishing>true</skipPublishing>` ile yayımlamadan dışlanmıştır.

---

## 1. Yerel Hazırlık Doğrulaması

Herhangi bir sürüm etiketini yayımlamadan önce otomatik Maven Central uyumluluk kontrolünü çalıştırın:

```powershell
pwsh -NoProfile -File tools/ci/check-maven-central-readiness.ps1
mvn -B -T 1C -Poss-release "-Dgpg.skip=true" -DskipTests package
```

Bu kontrol şunları doğrular:
- Tüm 23 yayımlanabilir POM dosyasında eksiksiz `<name>`, `<description>`, `<url>`, `<licenses>`, `<developers>` ve `<scm>` meta verileri
- `-Poss-release` altında `-sources.jar` ve `-javadoc.jar` paketlerinin üretilmesi
- Sürüm POM dosyalarında `-SNAPSHOT` bağımlılığı bulunmaması
- Dahili test modüllerinin Central Portal yüklemesinden dışlanması

---

## 2. Tek Seferlik Sonatype Central Portal ve GPG Kurulumu

1. [central.sonatype.com](https://central.sonatype.com) üzerinde **ad alanı doğrulaması** yapın:
   - `com.reactor.cachedb` ad alanını DNS TXT kaydı ile doğrulayın **veya** otomatik GitHub doğrulaması kullanmak için `io.github.esasmer-dou` koordinatını tercih edin.
2. **Sonatype Central Portal kullanıcı belirteci (User Token) oluşturun:**
   - **Account -> Generate User Token** menüsünden kullanıcı adı ve parolayı alın.
3. **GPG imzalama anahtarı oluşturup genel anahtar sunucusuna gönderin:**
   ```bash
   gpg --full-generate-key
   gpg --keyserver keyserver.ubuntu.com --send-keys <KEY_ID>
   gpg --armor --export-secret-keys <KEY_ID>
   ```
4. GitHub deposunda **Settings -> Secrets and variables -> Actions** altına 4 sırrı ekleyin:
   - `CENTRAL_USERNAME` — Sonatype Central Portal token kullanıcı adı
   - `CENTRAL_PASSWORD` — Sonatype Central Portal token parolası
   - `GPG_PRIVATE_KEY` — ASCII-armored gizli anahtar bloğu (`-----BEGIN PGP PRIVATE KEY BLOCK-----...`)
   - `GPG_PASSPHRASE` — GPG anahtar parolası

---

## 3. Sürüm Etiketi İçin Yayımlamayı Tetikleme

Kararlı bir etiket (örneğin `v1.0.0`) GitHub Releases üzerinde yayımlanıp `CI Unit and Contracts` ile `Public Maven Repository Publish` yeşil geçtikten sonra:

```bash
# Çerçeve paketi yayımlaması (imzalı JAR/sources/javadoc/POM)
gh workflow run maven-central-publish.yml --ref v1.0.0 -f releaseTag=v1.0.0 -f gaRelease=false
```

Fiziksel staging ve Oracle Data Guard Production GA kanıtlarıyla birlikte yayımlamak için:

```bash
gh workflow run maven-central-publish.yml --ref v1.0.0 -f releaseTag=v1.0.0 -f gaRelease=true
```
