# Contributing to Tachyon MCP

## Setup

- JDK 21+
- Maven 3.9+ (the `./mvnw` wrapper pins the version; `maven-enforcer-plugin` checks it). Releases need 3.9.x: Maven 3.10 breaks the Central bundle
- Python 3 on `PATH`: `tachyon-core` generates the MCP protocol classes from `protocol/*.ts` with
  `ts2java.py` at `generate-sources`. Skip it with `-Dts2java.skip=true` when `target/generated-sources` is up to date.
- Rust (`cargo`) and [snips](https://crates.io/crates/snips) 0.0.6 for `make docs-check`, which `make all` runs and which
  `docs-sync` uses to copy example code into `docs/`: `cargo install --locked snips@0.0.6`

## Build & test

Use the `Makefile` targets (run `make help` for the full list):

```bash
make build   # compile, test, verify (mvn verify)
make test    # unit + e2e tests
make lint    # check style: Spotless + Detekt (SpotBugs runs automatically during build)
make format  # auto-fix style: Spotless + Detekt
make jmh     # JMH benchmarks + throughput regression gate (BenchmarkGate)
make ci      # what CI runs: clean + lint + build + revapi
make all     # everything: clean + format + lint + docs-check + full install + examples
```

`make deploy` runs the release build (`-P release,lint`, revapi, GPG signing, aggregate SBOM).
It only uploads to Maven Central with `PUBLISH=true`; otherwise it passes `-DskipPublishing=true`,
which is also how `release.yml`'s `dry_run` input rehearses a release. CI (`CI=true`) caps
`-Dsurefire.forkCount=1` and `-Dio.netty.eventLoopThreads=2` for every target -- runners run out of
threads otherwise.

The release workflow reuses lint, SpotBugs, Revapi and coverage only after a successful
`main` push build ran JDK 25 verification on the tagged commit. A missing, skipped or
unreadable result triggers full verification, as does a dry run. Every release runs
tests, generates documentation and the SBOM, and signs the artifacts.

`e2e`, `conformance` and `reports` are built by the default-active `tests` profile; pass `-DskipTestModules` to leave them out.

Conformance runs one `CoreConformanceTest` per spec version (`conformance/.../v2025_11_25`, `v2026_07_28`, upcoming `v2027_03_30`), plus an `ExtensionConformanceTest` in `v2026_07_28` and `v2027_03_30` for the extension scenarios. Each class runs upstream's whole suite in one `npx` process, and pins its upstream ref as a literal: an npm release (`0.2.0`) or a git commit/branch of [modelcontextprotocol/conformance](https://github.com/modelcontextprotocol/conformance). To move a suite, edit that literal. Known failures live in `conformance/conformance-baseline-<version>.yml`.

`lint`/`format` are Maven profiles (`-Plint`/`-Pformat`) kept out of the default
build so `make build`/`make test` stay fast; `make ci`/`make all` wire them back
in explicitly. Prefer the IDE MCP for building/running tests when available.

Coding conventions (TDD, SOLID, nullability, module layout, Kotlin DSL
patterns) live in [AGENTS.md](AGENTS.md), [tachyon-development](.agents/skills/tachyon-development), [guidance.md](specs/guidance.md), [tech-stack.md](specs/tech-stack.md) -- read them before opening a PR.

Security issues: see [SECURITY.md](SECURITY.md), not a public issue.
