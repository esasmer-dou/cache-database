# Maven Central Publishing Guide

[Türkçe rehber](../tr/docs/maven-central-yayimlama.md)

CacheDB ships with full Sonatype Central Portal (`central-publishing-maven-plugin:0.7.0`) support in root [pom.xml](../pom.xml) (`oss-release` profile) and an automated release workflow in [.github/workflows/maven-central-publish.yml](../.github/workflows/maven-central-publish.yml).

All **23 public POMs** (parent POM + `cachedb-bom` + 21 public modules) carry Maven Central Portal-compliant metadata (`licenses`, `developers`, `scm`, `url`, `name`, `description`), while internal test modules (`cachedb-integration-tests`, `cachedb-production-tests`) are excluded via `<maven.deploy.skip>true</maven.deploy.skip>` and `<skipPublishing>true</skipPublishing>`.

---

## 1. Local Readiness Preflight

Run the automated Maven Central compliance check before publishing any tag:

```powershell
pwsh -NoProfile -File tools/ci/check-maven-central-readiness.ps1
mvn -B -T 1C -Poss-release "-Dgpg.skip=true" -DskipTests package
```

This verifies:
- Complete `<name>`, `<description>`, `<url>`, `<licenses>`, `<developers>`, and `<scm>` metadata across all 23 publishable POMs
- Sources JAR + Javadoc JAR generation under `-Poss-release`
- Zero `-SNAPSHOT` dependencies in release POMs
- Exclusion of internal integration/production test modules from Central Portal uploads

---

## 2. One-Time Sonatype Central Portal & GPG Setup

1. **Verify namespace ownership** at [central.sonatype.com](https://central.sonatype.com):
   - Register namespace `com.reactor.cachedb` (via DNS TXT record on `reactor.com` / `cachedb.reactor.com`) **or** publish under GitHub-verified namespace `io.github.esasmer-dou` if using automatic GitHub repo verification.
2. **Generate a Sonatype Central Portal User Token:**
   - In Central Portal -> **Account -> Generate User Token**, copy the generated username and password.
3. **Create and publish a GPG signing key (RSA 4096 or Ed25519):**
   ```bash
   gpg --full-generate-key
   gpg --keyserver keyserver.ubuntu.com --send-keys <KEY_ID>
   gpg --armor --export-secret-keys <KEY_ID>
   ```
4. **Add 4 Repository Secrets** in GitHub (**Settings -> Secrets and variables -> Actions**):
   - `CENTRAL_USERNAME` — Sonatype Central Portal token username
   - `CENTRAL_PASSWORD` — Sonatype Central Portal token password
   - `GPG_PRIVATE_KEY` — ASCII-armored private key block (`-----BEGIN PGP PRIVATE KEY BLOCK-----...`)
   - `GPG_PASSPHRASE` — GPG key passphrase

---

## 3. Triggering Publication for a Release Tag

Once a stable tag (e.g. `v1.0.0`) has been published on GitHub Releases and its `CI Unit and Contracts` + `Public Maven Repository Publish` checks are green:

```bash
# Framework package publication (signed JAR/sources/javadoc/POM to Maven Central)
gh workflow run maven-central-publish.yml --ref v1.0.0 -f releaseTag=v1.0.0 -f gaRelease=false
```

To require full physical staging / Oracle Data Guard Production GA evidence before uploading:

```bash
gh workflow run maven-central-publish.yml --ref v1.0.0 -f releaseTag=v1.0.0 -f gaRelease=true
```

Monitor the deployment in GitHub Actions and on [central.sonatype.com/publishing/deployments](https://central.sonatype.com/publishing/deployments).
