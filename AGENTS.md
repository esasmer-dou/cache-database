# Agent Instructions

## Build & Verification
| Task | Command |
| --- | --- |
| Unit tests (all non-container modules) | `mvn -B -T 1C test -pl "!cachedb-integration-tests,!cachedb-production-tests"` |
| Single module test | `mvn -B test -pl cachedb-storage-redis "-Dtest=ClassName"` |
| Release packaging | `mvn -B -T 1C -Poss-release "-Dgpg.skip=true" -DskipTests install` |
| Architecture & doc guards | `pwsh -NoProfile -File tools/ci/validate-framework-readiness.ps1` |
| Public API compatibility | `pwsh -NoProfile -File tools/ci/check-public-api-compatibility.ps1` |
| Turkish doc quality | `pwsh -NoProfile -File tools/ci/check-tr-docs.ps1` |
| README / release note lint | `pwsh -NoProfile -File tools/ci/check-readme-quality.ps1` |

## Commit & Release Note Rules
- **Commits:** Always use a single short plain line (e.g., `Release 1.0.0`, `Fix Lua hot-set trailer guard`). Never write multi-paragraph commit bodies.
- **GitHub Release Notes (Mandatory Format):**
  1. Start directly with a concise 1–2 sentence English summary (no `# Title`, no `Release Date` banner, no `## English` header).
  2. Add `### Highlights` (short, human-readable bullets — no internal `tools/ci/` paths or dense code dumps).
  3. Add `### Upgrade` with simple version update instructions and a link to `docs/releases/vX.Y.Z.md`.
  4. Add `---`, then `## Türkçe` with matching 1–2 sentence Turkish summary, `### Öne Çıkanlar`, and `### Geçiş` linking to `tr/docs/releases/vX.Y.Z.md`.
- **Encoding & Language:** UTF-8 without BOM, zero mojibake (`\uFFFD`), proper Turkish diacritics (`ç, ğ, ı, İ, ö, ş, ü`).
- **Distribution Channel:** Publish via GitHub Releases, GitHub Pages Public Maven Repository (`public-maven`), and GitHub Packages (Maven Central is not used).
- **Retention:** Keep releases and packages clean; use `.github/workflows/prune-github-packages.yml` when pruning obsolete versions.

## Key Constraints
- Zero runtime reflection in `src/main/java` (compile-time generation in `cachedb-processor`).
- Never break public API compatibility on the `1.x` line (`check-public-api-compatibility.ps1`).
- Feature & Performance Freeze applies on `1.0.x` (bug, reliability, and security fixes only).

## External References
| Topic | File |
| --- | --- |
| Release flow | `docs/release-flow.md`, `tr/docs/release-flow.md` |
| Production readiness contract | `PRODUCTION_GA_CRITERIA.md`, `tr/docs/production-olgunlugu.md` |
| Documentation index | `DOCUMENTATION_MAP.md`, `tr/DOKUMAN_HARITASI.md` |
| Contributing | `CONTRIBUTING.md` |
| Security policy | `SECURITY.md` |
