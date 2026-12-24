# `jnkscli` — Agent & Contributor Guide

For Kotlin implementation, refactoring, tests and review, use [`jnkscli-development`](.agents/skills/jnkscli-development/SKILL.md). The root [`SKILL.md`](SKILL.md) covers operating the installed CLI.

## Source of Truth
- **Specifications:** [`spec/INDEX.md`](spec/INDEX.md) — organized by semantic domain (`AUTH`, `CONFIG`, `NAMING`, `COMMANDS`, `IO`, `API`, `TRIGGER`, `CLI`, `RELEASE`) and four orthogonal axes (`Domain · Kind · Scope · Evidence`).
- **Empirical Evidence:** [`spike/stack-gates.md`](spike/stack-gates.md) (GraalVM CE 25 native builds & TLS) and [`spike/jenkins-api.md`](spike/jenkins-api.md) (live Jenkins `2.580.3` LTS API & multibranch verification).
- **On-Demand Local Jenkins:** [`spike/jenkins/README.md`](spike/jenkins/README.md) (`docker compose -f spike/jenkins/docker-compose.yml up -d --build --wait`).

## Architecture & Module Boundaries
- `:core:model` — Pure Kotlin domain models, parsers (`RunId`, `Target`, `JenkinsPathEncoder`), `Slugger`, `ExitCode`, `TimestampWaitParser`. Zero external I/O dependencies.
- `:core:io` — `YamlCodec`, `JsonCodec` (`schema_version: 1`), `AtomicFileWriter`, `SafePathResolver`, `PosixFileSecurity`. Keep `kaml`, `kotlinx-serialization-json`, and `okio` hidden via `implementation`.
- `:core:config` — `ConfigLoader`, `ContextResolver`, `SafetyMerger` (union-additive protected branches/params, intersected `safe_values`).
- `:os` — `JvmProcessRunner`, `GitContextResolver`, `FileCredentialStore` (`0600`, origin-bound, `.lock` guarded, repo-checked).
- `:jenkins` — Ktor HTTP client (`AUTH-02`/`AUTH-03` manual redirects, `API-01`/`API-02` allowlist, `API-03` timeouts), `RunArchiver`, and `testFixtures` (`givenJenkins` DSL + 14 golden fixtures).
- `:cli` — Clikt subcommands, top-level exit-code trap (`CLI-01`), GraalVM Native Image target (`jnks`), and `integrationTest` suite.

## Engineering & Safety Rules
1. **Spec traceability:** Tag classes/functions with `@Spec("AUTH-03")` (`AnnotationRetention.SOURCE` in `:core:model` — zero bytecode/native-image footprint) and start statement-level spec comments directly with the spec ID (`// AUTH-03: ...`). Run `python3 .github/scripts/spec-traceability.py --check` to keep [`spec/TRACEABILITY.md`](spec/TRACEABILITY.md) up to date. Never put temporary review ticket IDs in `src/main/`.
2. **Secrets & TTY:** Never log, echo, or serialize API tokens; use JDK `System.console().readPassword()` for hidden prompts (`AUTH-05`).
3. **Byte-exact I/O:** Piped `run log`, `run log -o`, `jnks api`, and saved `console.txt` must stream raw bytes without UTF-8 re-encoding or buffering whole bodies (`IO-01`); interactive TTY `run log` filters non-color control sequences (`CLI-06`).
4. **Static analysis & quality reporting:** Kotlin `extraWarnings = true` + `allWarningsAsErrors = true` and Detekt (`config/detekt/detekt.yml`, enforced with `ignoreFailures = false`, cognitive complexity ≤ 10, zero string literal duplication, zero unused code) run automatically inside `./gradlew check`; Qodana JVM Community (`qodana.yaml`) runs on pull requests and fails on any new problem in the changed code. Prefer `when` over chained `if/else if` (`kotlin:S6511`), use `TLSv1.3` (`S4423`), avoid hardcoded `Dispatchers.IO` (`S6310`), use interface delegation `by` (`S6514`), and lambda `HostResolver` (`S6516`).
5. **Cross-platform tests:** Keep JVM tests portable across macOS, Linux, and Windows.

6. **Runs and jobs from the command line:** Resolve them with `CliContext.resolveRunInput` or `CliContext.selectJob`, so that every command accepts run IDs, targets and Jenkins links alike (`NAMING-04`). A test checks this for every command.

## Writing Docs
Write for a developer who has never seen `jnks`. Use short sentences and everyday words, say what something does before how it works, and leave spec IDs to `spec/`. Examples use made-up names such as `service-a`, never a real company, host or job.

## Verification Commands
```bash
# Full JVM build, unit tests, integration tests, and coverage
./gradlew check testAggregateTestReport testCodeCoverageReport

# Standalone GraalVM native binary + end-to-end native checks (TLS, PTY, exit trap)
./gradlew :cli:nativeCompile
.github/scripts/verify-native.sh cli/build/native/nativeCompile/jnks
```

## Releases
Use `scripts/release.py <version>`; see [Making a release](docs/setup-and-notes.md#making-a-release). It keeps the version the same everywhere, and CI fails when a version was changed by hand. Test changes to it with `python3 scripts/test_release.py`. Only the maintainer decides when to release.

## Optional Local Workspace Extensions
If present in a local checkout (excluded via `.git/info/exclude`), read:
- `memory/context.md` — lean rolling focus and local environment notes.
- `cross-agent/PROTOCOL.md`, `cross-agent/ROUTING.md` & `cross-agent/BOARD.md` — inter-agent hand-off rules, tiered model budgets, impulse convergence protocol, and active status.
