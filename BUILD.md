# Build instructions

## Overview

Convex main repository is structured as a multi-module Maven project.

## Fast local iteration

Use the Maven wrapper so local builds use the repository's pinned Maven
version. Avoid `clean` while iterating: it deliberately discards every compiled
class and generated source across all modules.

Commands below use the Unix/Git Bash wrapper spelling. In Windows PowerShell,
replace `./mvnw` with `.\mvnw.cmd` and keep the remaining arguments unchanged.

```bash
# Compile and test one changed module plus its dependencies
./mvnw -B -T1C test -pl convex-peer -am

# Incrementally compile and test the complete reactor
./mvnw -B -T1C test
```

Use `./mvnw -B clean verify` for a clean everyday build. `install` also assembles
`convex-integration/target/convex.jar` and copies the artifacts into `~/.m2`, where
other local projects resolve them, so keep it for releases, for running the jar and
for a sibling project that needs the fresh snapshot. Ordinary
builds do not generate source/Javadoc jars or load Maven Central publishing;
`-Prelease` enables those release-only artifacts and services.

### Everyday and extended tests

Local builds use the everyday suite on every branch. Select the extended suite
explicitly to reproduce QA or release testing. Neither `clean`, `verify`,
`install` nor `-Prelease` selects it.

```bash
# Everyday core tests
./mvnw -B -T1C test -pl convex-core -am

# Extended core tests
./mvnw -B -T1C test -pl convex-core -am '-Dconvex.test.extended=true'

# Clean extended build of all modules
./mvnw -B '-Dconvex.test.extended=true' clean verify
```

In Eclipse, add `-Dconvex.test.extended=true` to the JUnit launch's VM arguments
for the extended run. Omit it for everyday testing.

Maven stops a module's tests after 600 seconds and fails the build. Pass
`-Dsurefire.timeout=<seconds>` for a longer run.

| Coverage | Everyday | Extended adds |
|---|---|---|
| Canonical decoding | Both decoders round-trip all seeds, check every single byte and mutate the shortest and longest seed per decoded class | Up to 16 seeds per class for header mutations, fixed-seed random mutations and all two-byte inputs |
| Etch durability | Cut every operation halfway through flush and close traces for plain v3. Check header prefixes, tail repair and cleanup for all configurations | Cut each operation before, halfway through and after writing its range across all five configurations |
| Etch lifecycle and rebuild | Representative lifecycle cases, one complete rebuild, damaged files and tails | Full lifecycle and rebuild format matrices |
| Hash map and set merges | Tree shape and regression tests | Randomised `HashMergeFuzzTest` |

Both suites run the ordinary property tests and local client/server tests.
Soak tests and deployment smoke checks have separate switches.

### Soak tests

Soak tests need `-Dconvex.soak=true`, so neither suite runs them.
`JoinNetworkSoakTest` runs in the QA workflow. The lattice soak tests make long
random runs of transactions and forks, DLFS edits and three-node replication, and
compare the results with exact models. Run them when changing lattice code:

```bash
./mvnw -B test -pl convex-core,convex-dlfs,convex-integration -am '-Dtest=ShopSoakTest,DLFSSoakTest,ReplicationSoakTest' '-Dsurefire.failIfNoSpecifiedTests=false' '-Dsurefire.timeout=600' '-Dconvex.soak=true'
```

A failure prints its seed; add `-Dconvex.soak.seed=<seed>` to make the same choices
again. The [Soak workflow](#soak-soakyml) runs several seeds on GitHub.

### Core test execution

Core tests run in one JVM using JUnit 6's worker thread pool. Jupiter runs classes
and methods concurrently with separate test instances by default. Classes that
share setup use both `@TestInstance(PER_CLASS)` and `@Execution(CONCURRENT)`;
`PER_CLASS` alone silently serialises their methods. CVM tests inherit both from
`ACVMTest`, sharing initial setup and forking a context for each test. Keep mutable
scratch data local to a test. Use a narrow `@ResourceLock` for shared mutable
resources, or `SAME_THREAD` within a class only when its lifecycle requires it.
Vintage runs the existing JUnit 4/quickcheck classes concurrently.
Canonical decoding header mutations run once per selected seed as parameterised tests,
sharing the snapshot fixtures and retaining every decoder, byte and position.
The Etch durability matrix injects each selected failure and checks the live state
each time. It reopens and repairs each byte-distinct crash image once per
configuration, including images common to flush and close.
Watch lifetime tests prepare all live and abandoned handles before requesting a
single collection. They check that the cleaner unregisters abandoned paths on
idle roots before closing the surviving siblings.
Ordinary persistence tests reuse `Samples.TEST_STORE` and `TEST_STORE2`; private
stores are reserved for lifecycle, GC, configuration and exact-content tests.
Ordinary filesystem fixtures can use a static `@TempDir` for one directory per
class with automatic cleanup; parallel tests must use distinct child paths.
Maven test JVMs use the module's `target/` as `java.io.tmpdir`, so Etch files
Windows cannot delete while still mapped go with `clean`, not into the system
temp directory.

On JDK 22+, `test-compile` compiles the FFM backend alongside its tests.
`prepare-package` builds the versioned copy for the multi-release jar. This
keeps the versioned output from invalidating an unchanged `mvnw test` run.

### CLI, database and local integration tests

CLI and database Jupiter tests also use the worker thread pool, with concurrent
classes and methods in a single test JVM. The properties live in each module's
`src/test/resources/junit-platform.properties`, so Eclipse uses the same defaults.
CLI tests replacing standard input take `@ResourceLock("java.lang.System.in")`.
Keystore tests share one file per class and lock its mutations. Local network
fixtures share their servers across methods and use OS-assigned ports.

Database tests use distinct registry names per invocation and close only the
managed instances they own; suite-wide driver cleanup would close other tests'
active connections. Private stores remain appropriate for persistence lifecycle
tests. Keep command state and JDBC connections local to each test.

`CLTester` bounds asynchronous completion and cancellation, reports worker errors
to JUnit, and includes captured output in failed assertions. Use try-with-resources
for asynchronous commands so failed assertions still stop the worker. Local child
process tests also bound startup and shutdown and isolate temporary files for
cleanup on Windows. These tests run cross-platform; CI remains Linux-based.

Client correctness coverage in `convex-integration` also runs locally in the
ordinary test phase: JSON, native HTTP and TCP clients share one in-memory peer
and REST server, with separate clients and accounts per test. Deployment smoke
checks are a separate opt-in profile; see
[the integration module](convex-integration/README.md#deployment-smoke-checks).

REST test classes run concurrently in one JVM, reusing the shared peer and HTTP
server. Methods within each class remain sequential because SDK clients, payer
accounts and signing identities are reused. Payment suites own their recipient
accounts too, so exact balance assertions cannot observe another suite's payments.

### Property tests

Name ordinary JUnit test classes `*Test` (including parameterised tests), so
Surefire discovers them without a `-Dtest` filter. Keep reusable assertion helpers
separate from test classes where several suites use the same checks.

Core property tests use the existing `junit-quickcheck` generators and runners,
executed by the JUnit 6 Vintage engine alongside the Jupiter tests. Classes are
named `*PropertyTest` so ordinary Maven test runs discover them.

```bash
./mvnw -B test -pl convex-core -am '-Dtest=*PropertyTest' -Dsurefire.failIfNoSpecifiedTests=false
```

Quickcheck retains sized generation through `GenerationStatus.size()`, trial
counts through `@Property(trials=...)`, and its existing shrinkers. Failures
report the generated arguments and a seed for each parameter. To reproduce a
failure, temporarily add `@When(seed=...)` from `com.pholser.junit.quickcheck` to
each generated parameter using the reported seeds, then rerun the property.
Keep the generator and trial settings unchanged during replay. Add a small
deterministic regression for a confirmed bug while retaining fresh random
generation in the property suite.

### Test hazards and diagnosis

Small `CVMLong`s, booleans, empty collections and core functions are cached cells
shared across the test JVM. Never write one under a synthetic Etch key or a fake
hash: that corrupts its hash for every later test in the JVM. Use fresh, randomly
seeded blobs of about 30 bytes instead.

To reproduce an intermittent failure, loop it in one JVM under CPU load in a soak
test gated by `-Dconvex.soak=true`, as `JoinNetworkSoakTest` does.

A test run that hangs at near-zero CPU is a class-initialisation deadlock: run
`ClassInitCycles` (`convex-integration/src/test/java/convex/tools`) to find the
cycle.

### Expected log records

Tests write warnings and errors only, and the test logging configuration sets no
logger's level: a warning a test does not expect is written. A test that causes
one on purpose captures it, so it is asserted and not written:

- Core tests use `convex.test.LogCapture`, which takes what a `System.Logger` logs
  on the test's own thread.
- Peer, P2P, REST and database tests share `convex.testsupport.ExpectedLogs` and the
  warning-level logback configuration in [convex-test-support](convex-test-support),
  a test-scope dependency that is not published. A scope takes the records carrying an
  object the test created, such as the exception it injects or the component it
  isolates, or the records of one logger on threads the test owns: its own, or
  the threads of a component it created. Code a test injects into a component
  that runs on a shared thread, such as a network event loop, calls
  `expectOnThisThread()` before failing, so the scope takes the next record of
  its logger there. A scope is open for the whole life of what logs, and fails if
  nothing was logged; `ifLogged()` makes one for a site that warns only the first
  time in the JVM. It needs logback as the test logging backend.

## CI Workflows

### Build (`build.yml`)

Build runs on pushes and pull requests on Linux with JDK 21 and 25. JDK 25
also checks release packaging. Superseded runs on the same branch or PR are
cancelled automatically.

| Push branch or pull request target | Build tests |
|---|---|
| `develop` and other development branches | Everyday |
| `qa` and `master` | Extended |

### QA (`qa.yml`)

Pushing a candidate to `qa` also runs the separate QA workflow on Linux.
It exercises 3,000 network joins under CPU load and a 3 GiB DLFS copy,
checks the packaged jar's version and SBOM generation, starts a four-peer
network from the jar and runs deployment smoke checks against it. It also
builds and starts the Docker image and queries the local network. A pull
request targeting `qa` gets the extended Build checks. The additional QA
jobs run only after a push to `qa` and publish nothing.

### Soak (`soak.yml`)

Manual-dispatch only: runs the lattice [soak tests](#soak-tests) on a branch, once
for each seed. Run it on each release candidate (step 3), or on demand from
Actions > Soak > Run workflow or the CLI:

```bash
gh workflow run soak.yml --ref <branch>
gh workflow run soak.yml --ref <branch> -f seeds="7 101"
```

### CodeQL (`codeql.yml`)

Static security analysis for the Java codebase (tests run separately in `build.yml`). Runs on pushes and pull requests targeting `develop` and `master`, plus a weekly scheduled scan. Superseded analyses for the same ref are cancelled automatically.

### Release (`release.yml`)

Run by hand on `master` with the version to release (step 6). Runs the extended
suite on JDK 25, then creates the version tag and a GitHub Release with
`convex.jar`, its SHA-256 checksum, an SBOM and a signed build-provenance
attestation. A second job then publishes the Docker image through `docker.yml`.

### Docker (`docker.yml`)

Builds a Docker image and pushes it to Docker Hub under the given tag, and also as `latest` when asked. The release workflow calls it for each release; run it by hand for snapshot builds or to publish an image again.

- Snapshot: go to Actions > Docker > Run workflow, set tag to `snapshot`
- Or via CLI: `gh workflow run docker.yml --ref <branch-or-tag> -f tag=<tag>`, adding `-f latest=true` to move `latest` too

Requires two secrets configured in the GitHub repository:

- `DOCKERHUB_USERNAME` — Docker Hub username
- `DOCKERHUB_TOKEN` — Docker Hub access token (not password)

## Release process

### 1. Ensure clean build

```bash
./mvnw -B '-Dconvex.test.extended=true' clean install
```

All tests must pass headless. The following Git commands use Bash and keep the
candidate commit in a shell variable through step 3. Pushes, QA promotion and
release each need authorisation.

### 2. Update CHANGELOG

The changelog is for users and operators: people running nodes and services, and
clients using SQL, JDBC, PostgreSQL, WebDAV, REST or the CLI. Entries are written
this way as changes land, and the unreleased section is cleaned up before each
release:

- Each entry is a short, positive headline in the imperative ("Support…", "Speed
  up…", "Keep…"), with at most one link, to its doc or issue.
- Related entries are merged. Implementation detail stays out: class, method and
  constant names, dependency bumps, build plumbing, test-only refactors and agent
  tooling. Embedders read the code, so Java API changes share one entry pointing
  at the design notes.
- A fix for an exploitable flaw gets no entry of its own: at most one general
  hardening headline, never the flaw or what it allowed.
- A breaking change gets one entry pointing at its doc.

Then:

- Rename the `## [X.Y.Z-SNAPSHOT] - Unreleased` heading to `## [X.Y.Z] - YYYY-MM-DD` (exact format — the release workflow parses the section header by `## [<version>]`, so the version and heading must match).
- Commit to `develop` and push it. Include the changelog in the candidate sent to QA.

### 3. Promote to QA and merge the tested candidate to master

Fetch the pushed candidate and record its commit. Confirm the Build run for
that commit on `develop` succeeded on both JDKs.

```bash
git fetch origin
candidate=$(git rev-parse origin/develop)
gh run list --workflow build.yml --branch develop --event push --commit "$candidate"
```

Move `qa` to exactly that commit. `qa` only ever holds commits from `develop`, so
this is a fast-forward; if Git refuses it, find out what else was pushed to `qa`
rather than forcing it.

```bash
git push origin "$candidate":refs/heads/qa
```

Then run the lattice soak tests once on the same commit, and wait for **Build, QA
and Soak** to succeed on it. A missing, failed or cancelled run does not qualify.

```bash
gh workflow run soak.yml --ref qa
gh run list --branch qa --commit "$candidate"
```

Keep the candidate SHA even if `develop` advances. Fix failures on `develop`
and repeat promotion with the corrected candidate.

The release runs in its own worktree on `master`. The main checkout stays on
`develop` for everyone else working in it, and nothing there can move the release
tree off the tag before the deploy in step 8. Steps 4 to 8 run in this worktree:

```bash
git fetch origin
git worktree add ../convex-release master
cd ../convex-release
git merge --ff-only origin/master
git merge --no-ff "$candidate"
```

This excludes later development commits.

### 4. Set version

```bash
./mvnw -B versions:set -DnewVersion='0.8.4' -DgenerateBackupPoms=false
git add pom.xml '**/pom.xml' && git commit -m "Prepare for Release 0.8.4"
```

`./mvnw versions:set` only rewrites `pom.xml` files — stage those explicitly rather than `git add -A`, which would sweep in any unrelated working-tree changes (stray `.env` files, editor scratch files, partial WIP).

As part of the same version-bump commit, also update:

- **`project.build.outputTimestamp`** in the parent `pom.xml` — `versions:set`
  refreshes it to the current UTC time (e.g. `2026-04-18T16:08:52Z`); check that the
  diff shows the new value. It is frozen for reproducible builds, so a stale value
  would give the new artifacts the previous release's timestamp.
- **Module README install snippets** — the Maven/Gradle `<version>` examples in the
  module `README.md` files should reference the new release version:

  ```bash
  # from the repo root (Git Bash / Linux / macOS)
  grep -rl --include=README.md "<previous-version>" . | xargs sed -i 's/<previous-version>/<new-version>/g'
  ```

- **Downstream docs and website** (separate repos) each hold the version in one constant, which
  must be bumped in lockstep, otherwise onboarding goes stale:
  - **`design`** — `CONVEX_RELEASE_VERSION` in `src/data/release.mjs`, which fills in the
    `convex-java` coordinates and `convex.jar` download links across the docs (plain `x.y.z`,
    with no `v` prefix). Check the pages that use it still match the release.
  - **`convex.world`** — `CONVEX_RELEASE_VERSION` in `src/data/release.ts`, shared by
    the footer and Downloads page (plain `x.y.z`, with no `v` prefix). Deploy the
    website update after the GitHub release is available.

### 5. Rebuild and smoke test the built jar

**Rebuild first** — the jar from step 1 was built *before* `versions:set`, so it still
carries the snapshot version. Smoke-testing it would validate the wrong artifact:

```bash
./mvnw -B '-Dconvex.test.extended=true' clean install
java -jar convex-integration/target/convex.jar --version
```

Verify the reported version is the release version (e.g. `0.8.4`, not `-SNAPSHOT`).
The `install` also puts the release into `~/.m2`, where other local projects can
use it before Maven Central has it.

Quick last-line-of-defence check: the uberjar launches, main class resolves, CLI wiring is intact. Maven Central publishes are irrevocable, so catch uberjar class-path regressions now.

### 6. Push master and run the release workflow

```bash
git push origin master
gh workflow run release.yml --ref master -f version=0.8.4
```

The workflow checks that the version matches the poms, has a changelog section and
is not yet tagged, then builds and tests `master`. Only when all of that passes does
it create the tag and the GitHub Release, on the commit it built. A ruleset stops
release tags being moved or deleted, so a tag is final once created.

### 7. Confirm GitHub Release is live

**Wait for the workflow's `release` job to complete successfully** before proceeding (its `docker` job runs on; see step 10). Check at:

https://github.com/Convex-Dev/convex/releases

Verify:
- Release status is not draft/pre-release
- `convex.jar` is attached as an asset, along with its SHA-256 checksum (`convex.jar.sha256`) and the SBOM (`convex-<version>-sbom.json`)
- Build provenance verifies against the downloaded jar: `gh attestation verify convex.jar -R Convex-Dev/convex` (it may print nothing on success: exit code 0 means verified, or add `--format json`)
- The release text is the version's changelog section, with its links pointing at the tagged files.

Do **not** proceed to Maven Central until the GitHub Release is confirmed live.

#### If the release workflow fails

If the `release` job fails, there is no tag and no release (for the `docker` job,
see step 10). Fix code failures on `develop`,
repeat the QA checks in step 3, merge the tested candidate into the existing
release worktree, rebuild as in step 5 and repeat step 6.
A failure outside the commit, such as a runner fault, needs only
`gh run rerun <run-id>`.

### 8. Deploy to Maven Central

Only after confirming the GitHub Release is live, from the release worktree, once
`git fetch --tags` shows the new tag on its `HEAD`:

```bash
git fetch --tags && git describe --tags --exact-match HEAD
./mvnw deploy -Prelease
```

This signs all artifacts with GPG and uploads to Maven Central via the Sonatype Central Publishing plugin. The command returns only after Central confirms publication. It requires a GPG signing key and Maven Central credentials configured locally.

Run this local publishing command interactively: GPG needs to open pinentry for the
signing-key passphrase. Do not add Maven's `-B` batch flag, which prevents that
prompt. Unattended CI publishing must provide signing credentials through its
secret environment rather than command-line properties.

Deploy is the priority once the GitHub Release is live. Until Central confirms
publication, keep the release worktree on `master` at the tag: do not switch
branches or run `versions:set` in it. The deploy publishes whatever version the
working tree holds, so a tree already moved to the next snapshot would publish the
wrong artifacts. The main checkout can carry on with `develop` meanwhile.

### 9. Prepare next development version

Only after Central has confirmed publication, remove the release worktree and, in
the main checkout on `develop`:

```bash
git worktree remove ../convex-release
git merge master --no-ff
./mvnw -B versions:set -DnewVersion='0.8.5-SNAPSHOT' -DgenerateBackupPoms=false
git add pom.xml '**/pom.xml' && git commit -m "Prepare for next development cycle (0.8.5-SNAPSHOT)"
```

- Add new `## [0.8.5-SNAPSHOT] - Unreleased` section to `CHANGELOG.md` with empty `### Added` / `### Changed` / `### Fixed` subsections.
- Commit and push `develop`.

### 10. Check the Docker image

The release workflow's `docker` job publishes the image under the release version and
`latest`. Check that both are new on
[Docker Hub](https://hub.docker.com/r/convexlive/convex/tags). If the job failed, the
release itself stands; re-run only the failed job:

```bash
gh run rerun <run-id> --failed
```

## Docker

The `Dockerfile` is a self-contained multi-stage build. No pre-built artifacts needed.

### Local Docker build

```bash
docker build -t convexlive/convex:latest .
```

### Push to Docker Hub

```bash
docker login -u convexlive docker.io
docker push convexlive/convex:latest
```

Or use the automated Docker workflow as described in "CI Workflows" above.

## JPackage Build

For a deployable application build

```bash
jpackage -n convex --main-class convex.main.Main --main-jar convex.jar
```

## Repeatable Builds

It is the intention that builds should be repeatable. Any issues, please report!

## Known Issues and Fixes

### ANTLR Generated Sources

Some IDEs (including Eclipse) may not automatically recognise the source directory for generated ANTLR4 source files. A manual fix is to add "target/generated-sources/antlr4" as a source directory in the project build path.
