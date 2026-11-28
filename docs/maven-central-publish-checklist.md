# Maven Central Publish Checklist

Turkish version: [../tr/docs/maven-central-publish-checklist.md](../tr/docs/maven-central-publish-checklist.md)

Use this checklist when Maven Central is the selected distribution channel.
Maven Central is not the only possible channel, but it is the BEST default for
public Java consumption.

## Coordinates and Metadata

- confirm final `groupId`, `artifactId`, and version strategy
- confirm repository URL, SCM URL, issue URL, and CI URL in [../pom.xml](../pom.xml)
- replace placeholder maintainer identity fields in [../pom.xml](../pom.xml)
- confirm license choice is final

## Artifact Shape

- `oss-release` profile builds cleanly
- sources jars are attached
- javadocs jars are attached
- signing runs with real keys in CI or release environment

## Publishing Setup

- Sonatype Central account or target registry is ready
- namespace ownership is verified
- secrets are configured in GitHub Actions or release environment
- `Maven Central Publish` is run manually on the intended tag
- for GA, `gaRelease=true` is used so the workflow runs the GA preflight before
  deploying signed artifacts

## Versioning

- release version chosen
- `-SNAPSHOT` removed for the release commit
- [../CHANGELOG.md](../CHANGELOG.md) updated
- beta vs GA wording verified in docs and release notes
- Maven Central is explicitly selected as the official distribution channel

## Evidence

- production evidence workflow green
- coordination evidence workflow green
- local Docker or CI outage/restart evidence green when targeting framework GA
- staging Redis HA workflow green only when the release claim includes managed
  Redis topology evidence
- staging MSSQL HA workflow green only when the release claim includes managed
  SQL Server HA or Always On evidence
- full migration route coverage validation green only for a consuming
  application's production cutover
- `Production GA Release Readiness` green with the selected optional gates
  before publishing the GitHub release
- framework readiness workflow green
- any recent performance-sensitive change has fresh benchmark evidence

## GitHub Release

- release notes prepared
- tag chosen
- signed Maven Central publish completed for the tag
- release title chosen
- release artifacts uploaded if needed

## After Publish

- smoke-test dependency consumption from a fresh example project
- verify generated annotation-processor path works from a clean Maven cache
- restore next development version if using a release branch flow
