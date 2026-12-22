# `jnks` (`jnkscli`) Specification Catalog

- **Repository:** `jnkscli` · **Binary:** `jnks` · **License:** MIT
- **Release plan:** `0.6.x` hardening & dogfooding → `1.0.0` (`0.5.0` `jnks init`, `0.6.0` desktop notifications, `jnks status`, and `0.6.1`/`0.6.2` shipped; daily corporate Jenkins dogfooding before GA freeze)
- **Supported Jenkins:** Current Jenkins LTS; multibranch Pipeline (`GitLab`/`GitHub` Branch Source MR/PR metadata added in `0.2.0`) and standalone Pipeline jobs (freestyle best-effort); graceful degradation when Stage View (`wfapi`), Timestamper, or JUnit test reports are absent.
- **Distribution:** Releases ship standalone GraalVM native binaries (no Java runtime required by end users). The JVM JAR is for local development and testing only.

## 1. Philosophy (Three-Layer Separation)

1. **`jnks` binary (the common language):** Small, deterministic primitives (`auth`, `profile`, `run`, `job`, `alias`, `api`, exit codes, `--json`, safety guards).
2. **Profile & alias YAML files (the dictionary):** Declarative org-specific vocabulary mapping jobs, parameters, and safety rules (never scripts or conditionals).
3. **Agent skills / local memories (the idioms):** Soft contextual judgment (choosing parameters from a diff, org release rituals). Safety and invariants **never** depend solely on layer 3.

## 2. Orthogonal Spec Axes

Every requirement card is cataloged across four independent axes:

| Axis | Dimension | Values | Purpose |
|---|---|---|---|
| **Domain** | ID prefix (owning subsystem) | `AUTH` · `CONFIG` · `NAMING` · `COMMANDS` · `IO` · `API` · `TRIGGER` · `CLI` · `RELEASE` | Stable namespaces; adding items never renumbers another domain. |
| **Kind** | Nature of rule / review lens *(curated, open to careful evolution)* | `contract` · `invariant` · `compat` · `ops` | `contract`: CLI UX/output; `invariant`: security/safety/integrity; `compat`: Jenkins/plugin/OS/FS quirks; `ops`: timeouts/concurrency/rate/release. |
| **Scope** | Target SemVer & Priority | Target: `0.1` · `0.2` · `0.3` · `0.4` · `0.5` · `0.6` · `0.7` · `1.0`<br>Priority: `must` · `should` · `later` | A `must` blocks cutting `0.y.0`; a `should` may slip to `0.y.z` patch. |
| **Evidence** | Epistemic proof level | `verified-live` · `verified-test` · `unverified` · `planned` | Distinguishes real Jenkins / native binary proof from offline tests and unbuilt plans. |

## 3. Versioning & Release Roadmap (Honest Pre-1.0 SemVer)

- **`0.1.0` / `0.1.x`** — Read, Watch, Save (`auth`, `profile`, `completion`, `api`, `run list/view/watch/log/params/artifacts/download/save`, macOS arm64 + Linux amd64 native binaries, SHA-pinned workflows, dynamic `--version`, release checksums). Patches (`0.1.x`) carry bug fixes, hardening, and `should` polish.
- **`0.2.0`** — Trigger, Aliases, Guards & MR/PR (`job list/params`, `alias list/show`, `run start`, MR/PR listing & targeting, protected branch/param guards, companion `SKILL.md`, metadata TTY sanitization).
- **`0.3.0`** — Windows native binary, PowerShell completion, Windows credential ACLs, full multi-arch target matrix (`linux-arm64`, `macos-x86_64`, `windows-x86_64`), build provenance attestations.
- **`0.4.0`** — `AUTH-08` pluggable credential backends (`token_cmd`, macOS Keychain, Linux Secret Service, Windows DPAPI) + security/streaming/CI hardening. *(Post-1.0 / on-demand only: `COMMANDS-09` `run abort`/`replay`/`compare`.)*
- **`0.5.0`** — Interactive setup (`jnks init`, `CONFIG-07`) in both editions. See [ROADMAP.md](../ROADMAP.md#050--interactive-setup).
- **`0.6.0`** — Opt-in desktop alerts during `run watch` (`CLI-08`, `CLI-09`, `COMMANDS-10`, `RELEASE-05`) and `jnks status` (`COMMANDS-11`) in both editions. See [implementation brief](../docs/0.6.0-notifications.md).
- **`0.7.0`** — The command is now `jnks` (was `jks`; `CONFIG-01`). Dashboards and alerts for one job or branch (`status -j`, `run watch -j`, `--follow`: `COMMANDS-11`, `COMMANDS-12`) and the built-in agent skill (`jnks skill`, `CLI-05`) in both editions.
- **`1.0.0` (GA)** — Cut only once all `must` specs are implemented **and** proven in real daily use (including real corporate Jenkins instances) with `Evidence: verified-live`, frozen CLI grammar, and stable `--json` `schema_version: 1`. Classic SemVer (`MAJOR.MINOR.PATCH`) applies from `1.0.0` onward.

## 4. Non-Goals (Pre-1.0)

- General Jenkins administration (job XML editing, credential management, node/plugin admin).
- Persistent notification subscriptions, external issue/SCM/Sonar fetching, built-in AI log summarization, daemons, web UIs, or local databases.

## 5. Master Catalog Index

| File | Domain | Spec IDs | Current Status |
|---|---|---|---|
| [AUTH.md](AUTH.md) | Credentials, TLS, loopback, redirects | `AUTH-01`..`AUTH-08` | `0.4` complete (`AUTH-08` `verified-live` on macOS Keychain + `token_cmd`) |
| [CONFIG.md](CONFIG.md) | YAML layout, profiles, isolation, git inference, `jnks init` | `CONFIG-01`..`CONFIG-07` | `0.5` complete (`CONFIG-07` `verified-test`) |
| [NAMING.md](NAMING.md) | Run IDs, target grammar, `NameEncoder`, slugs | `NAMING-01`..`NAMING-03` | `0.1`/`0.2` complete (`verified-live` on 8-branch Jenkins `2.580.3`) |
| [COMMANDS.md](COMMANDS.md) | `run list/view/watch/params`, `status`, discovery, retries | `COMMANDS-01`..`COMMANDS-12` | `0.6` implemented (`COMMANDS-10`..`12` `verified-test`; `COMMANDS-09` deferred/later) |
| [IO.md](IO.md) | Byte-exact streaming, safe downloads, atomic archives | `IO-01`..`IO-05` | `0.1`/`0.2` complete |
| [API.md](API.md) | `jnks api` structural allowlist, scoping, timeouts, proxy | `API-01`..`API-04` | `0.2` complete (`EnvProxySelector` + `NO_PROXY`) |
| [TRIGGER.md](TRIGGER.md) | `job`, `alias`, `run start`, MR/PR, safety guards | `TRIGGER-01`..`TRIGGER-08` | `0.2` complete (`verified-live` on local Jenkins LTS) |
| [CLI.md](CLI.md) | Exit codes, `--json`, TTY, completions, `SKILL.md`, `--notify` | `CLI-01`..`CLI-09` | `0.6` complete (`CLI-08`/`09` `verified-test`) |
| [RELEASE.md](RELEASE.md) | Native binaries, read-only default vs `-all`, Windows & multi-arch, provenance | `RELEASE-01`..`RELEASE-05` | `0.6` complete (`RELEASE-05` `verified-test`; live multi-OS smoke pending) |

## 6. Verified Technology Stack (Phase 0)

Verified in [spike/stack-gates.md](../spike/stack-gates.md) (macOS arm64; Linux aarch64 in Docker) and [spike/jenkins-api.md](../spike/jenkins-api.md) (containerized Jenkins `2.580.3` LTS). Linux amd64 is verified by CI, not by the spike: the native build-and-verify jobs in `.github/workflows/ci.yml` (`native-linux`) and `.github/workflows/main.yml` (`linux-amd64`).

| Layer | Choice | Notes |
|---|---|---|
| Language & build | Kotlin `2.4.21` + Gradle `9.9.4` + GraalVM CE 25 Native Image | Standalone binaries (`~36 MiB` macOS, `~50 MiB` Linux; `7–10 ms` warm startup). |
| CLI & TTY | Clikt + Mordant + `System.console().readPassword()` | `System.console()` required for hidden token prompt under native-image. |
| HTTP & TLS | Ktor Client (`ktor-client-java` + `ktor-client-mock`, `slf4j-nop`) | Manual redirect loop (`AUTH-03`); bundled JDK `cacerts` + custom PEM `SSLContext` (`AUTH-04`). |
| Serialization | `kotlinx.serialization` (JSON + YAML via `kaml`) | Compile-time codecs encapsulated in `:core:io`. |
| Filesystem & OS | `okio` + `java.nio.file` + thin `ProcessRunner` (`:os`) | Atomic temp+rename writes (`IO-05`), path-escape checks (`IO-02`). |

## 7. Legacy Crosswalk (`R1..R29`, `S1..S6` → Domain IDs)

| Legacy ID | New Spec ID(s) | Legacy ID | New Spec ID(s) |
|---|---|---|---|
| `R1` | `NAMING-01` | `R17` | `COMMANDS-09` |
| `R2` | `COMMANDS-02` | `R18` | `CLI-03` |
| `R3` | `COMMANDS-01` | `R19` | `CLI-02` |
| `R4` | `COMMANDS-03` | `R20` | `IO-05`, `AUTH-07` |
| `R5` | `COMMANDS-06` | `R21` | `CLI-05` |
| `R6` | `COMMANDS-06`, `COMMANDS-04` | `R22` | `COMMANDS-06` |
| `R7` | `IO-01` | `R23` | `CONFIG-01`, `CONFIG-02`, `CONFIG-03` |
| `R8` | `COMMANDS-04` | `R24` | `CONFIG-04` |
| `R9` | `COMMANDS-05` | `R25` | `TRIGGER-02` |
| `R10` | `IO-02`, `IO-03` | `R26` | `RELEASE-02` |
| `R11` | `COMMANDS-04` | `R27` | `COMMANDS-08` |
| `R12` | `IO-04`, `NAMING-03` | `R28` | `TRIGGER-04` |
| `R13` | `IO-04`, `COMMANDS-06` | `R29` | `API-01`, `API-02`, `IO-01` |
| `R14` | `TRIGGER-01` | `S1` | `AUTH-01`, `AUTH-02`, `AUTH-03` |
| `R15` | `TRIGGER-03` | `S2` | `CONFIG-06`, `TRIGGER-06` |
| `R16` | `TRIGGER-05` | `S3` / `S4` / `S5` / `S6` | `TRIGGER-07` / `TRIGGER-08` / `API-01` / `API-03` |
