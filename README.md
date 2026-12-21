<p align="center">
  <img alt="jks — hooded, red-eyed terminal butler logo" src="docs/assets/jks-logo.png" width="180">
</p>

# jks (`jkscli`)

A standalone, fast, native command-line client for Jenkins — built with `gh`/`glab` ergonomics for developers and AI agent sessions.

- **No JVM required for end users:** ships as a single GraalVM native binary (~10 ms warm startup) for macOS (`arm64`, `x86_64`), Linux (`amd64`, `arm64`), and Windows (`x86_64`).
- **Safe by default for AI agents:** default releases (`vX.Y.Z`) are **compile-time read-only** (`run start` and `api` are omitted completely). Full editions with triggering, aliases, and safety guards ship as `vX.Y.Z-all`.
- **Byte-exact & scriptable:** raw byte streaming for logs/artifacts, deterministic exit codes (`CLI-01`), structured `--json` (`schema_version: 1`), and a companion [SKILL.md](SKILL.md) for AI coding agents.

---

## Editions: Read-Only Default vs `-all`

| Edition | Release Tag | Included Commands | Intended Audience |
|---|---|---|---|
| **Read-Only** *(default)* | `v0.4.0` | `auth`, `profile`, `completion`, `job`, `alias`, `run list/view/watch/log/params/artifacts/download/save` | AI coding agents, CI observers, shared read-only setups |
| **Full (`-all`)** | `v0.4.0-all` | Everything above **plus** `run start` (guarded trigger) and `api` (read-only allowlisted GET) | Developers triggering & inspecting builds from their laptop |

---

## Install

### macOS & Linux

```sh
# Read-only default (latest)
curl -fsSL https://raw.githubusercontent.com/razvan-grq/jks-cli/main/scripts/install.sh | sh

# Full edition (-all)
curl -fsSL https://raw.githubusercontent.com/razvan-grq/jks-cli/main/scripts/install.sh | sh -s -- --all
```

Both installers verify the archive's SHA-256 against the release `checksums.txt` before installing (`~/.local/bin/jks` and `~/.local/share/jks/SKILL.md` on POSIX).

> **macOS Gatekeeper note:** If macOS quarantines a manually downloaded binary from a browser, clear the quarantine attribute once with `xattr -d com.apple.quarantine ~/.local/bin/jks`.

### Windows (PowerShell, no admin required)

```powershell
# Read-only default (latest)
irm https://raw.githubusercontent.com/razvan-grq/jks-cli/main/scripts/install.ps1 | iex

# Full edition (-all)
& ([scriptblock]::Create((irm https://raw.githubusercontent.com/razvan-grq/jks-cli/main/scripts/install.ps1))) -All
```

Installs `jks.exe` and `SKILL.md` into `%LOCALAPPDATA%\Programs\jks` and adds it to your User `PATH` (preserving `REG_EXPAND_SZ`).

> **Windows prerequisite:** Native binaries compiled on Windows require the Microsoft Visual C++ Redistributable (`vc_redist.x64.exe`, preinstalled on most developer machines).

### Verify Release Provenance (Optional)

Release archives are published with GitHub SLSA build provenance attestations:

```sh
gh attestation verify jks-v0.4.0-macos-arm64.tar.gz --repo razvan-grq/jks-cli
```

---

## Quickstart

```sh
# 1. Authenticate (hidden prompt; supports file 0600/ACL, OS keychain, or dynamic token_cmd)
jks auth login -P work                     # saves to credentials.yaml (default)
jks auth login -P work --store keychain    # saves to macOS Keychain / Linux secret-tool / Windows DPAPI
jks auth status
jks auth logout -P work                    # removes stored credential from active backend

# 2. List, inspect, and watch runs (auto-infers job/branch from your git repo)
jks run list --mine
jks run view service-a#14
jks run watch --save ./runs/latest
jks run watch service-a#14 --notify          # optional foreground alert (all terminal outcomes)
jks run watch --notify=failure --timeout 20m # alert only on failed or unstable builds
jks run log service-a#14 --tail 200

# 3. Inspect jobs, parameters, and aliases
jks job list
jks job params service-a
jks alias list

# 4. Trigger a build with safety guards (-all edition only)
jks run start --alias smoke --dry-run
jks run start --alias smoke --watch
```

### Desktop Notifications (Opt-In, Both Editions)

`jks run watch` supports opt-in local desktop alerts via `--notify`, `--notify=all`, or `--notify=failure` (lowercase, attached with `=`; bare `--notify` means `all`; omitting it disables notifications and OS probes completely). Not supported on `run start --watch`.

- **Foreground lifetime only:** alerts stop when `jks run watch` exits; there is no background daemon or persistent subscription.
- **Lock-screen visibility:** notifications use title `jks` and show only a configured job alias (or `Build`), build/queue number, outcome, and duration (or aggregate counts when multiple builds complete in one polling pass) — never branch names, PR titles, parameters, URLs, logs, or tokens. Note that OS notification banners may still appear on lock screens depending on your OS privacy settings.
- **Best-effort & non-blocking:** on unavailable/headless backends, permission denial, or timeout, `jks` warns once on stderr (even with `-q`/`--quiet`) and finishes watching with unchanged stdout, JSON, archives, and exit codes.
- **System helpers & permissions:**
  - **macOS:** built-in `/usr/bin/osascript` (Notification Center permission for Terminal / Script Editor may be required).
  - **Linux:** `notify-send` (`libnotify-bin`) or `gdbus` (`glib2`) with an active desktop session (`DBUS_SESSION_BUS_ADDRESS`, `DISPLAY`, or `WAYLAND_DISPLAY`).
  - **Windows:** built-in Windows PowerShell WinRT toast notifications (respects Windows notification / Focus Assist settings).

### Shell Completion

```sh
# zsh
eval "$(jks completion zsh)"

# bash
eval "$(jks completion bash)"

# fish
jks completion fish | source
```

```powershell
# PowerShell ($PROFILE)
jks completion powershell | Out-String | Invoke-Expression
```

---

## Running Safely With AI Agents

A read-only CLI binary removes mutating subcommands, **and** pairing it with a dedicated read-only Jenkins account enforces the permission boundary on the Jenkins server itself (so even direct `curl` calls using the stored API token cannot trigger deploys or read secrets).

Recommended minimal Jenkins Role-Based Authorization (`role-strategy`) setup for an agent user:
- **Global Role:** `Overall/Read` only (do **not** grant `Overall/SystemRead`, `Credentials/*`, or `Overall/Administer`).
- **Item Role (scoped regex to your team's folders/jobs):** `Job/Read` (plus `View/Read` if desired). Do **not** grant `Job/Build`, `Job/Cancel`, `Job/Configure`, `Job/Workspace`, or `Job/ExtendedRead`.

For agent workflows, copy [SKILL.md](SKILL.md) into your project or personal agent skills directory.

---

## Architecture & Specifications

- [Roadmap](ROADMAP.md) — interactive setup, everyday Jenkins workflows and 1.0 verification.
- **Specifications:** [spec/INDEX.md](spec/INDEX.md) — multi-axis spec catalog (`AUTH`, `CONFIG`, `NAMING`, `COMMANDS`, `IO`, `API`, `TRIGGER`, `CLI`, `RELEASE`) and [spec/TRACEABILITY.md](spec/TRACEABILITY.md).
- **Empirical Spikes:** [spike/stack-gates.md](spike/stack-gates.md) (GraalVM CE 25 & TLS) and [spike/jenkins-api.md](spike/jenkins-api.md) (live Jenkins LTS verification).

### Modules

- `build-logic/` — Gradle convention plugins (`jks.kotlin`, `jks.library`, `jks.serialization`, `jks.native`)
- `:core:model` — Pure Kotlin domain models, parsers, exit codes, and ports
- `:core:io` — YAML/JSON codecs (`kaml`, `kotlinx.serialization`), atomic writes, POSIX `0600` & Windows NTFS ACL security
- `:core:config` — Profile/alias loading, alias expansion, parameter validation, and safety policy merging
- `:jenkins` — Ktor HTTP client (`EnvProxySelector`, manual redirects, allowlist), Jenkins DTOs, archive writer, and `testFixtures`
- `:os` — Process execution, git context inference, origin-bound file/OS-keychain/DPAPI credential stores, and `token_cmd` provider
- `:cli` — Clikt subcommands, read-only & full entrypoints, and GraalVM Native Image target (`jks`)

---

## Local Development

```sh
# Full JVM build, unit & integration tests, and Detekt
./gradlew check

# Aggregated test and combined JaCoCo coverage reports (unit + integration)
./gradlew testAggregateTestReport combinedCodeCoverageReport

# Spec traceability check
python3 .github/scripts/spec-traceability.py --check

# Run the CLI on the JVM
./gradlew :cli:run --args="--version"

# Build the standalone native binary (default: full; pass -PjksEdition=readonly for read-only)
./gradlew :cli:nativeCompile
.github/scripts/verify-native.sh cli/build/native/nativeCompile/jks
```

> **macOS GraalVM note (`gradle/gradle#28583`):** Gradle's Foojay tarball unpacker can flatten GraalVM's internal `bin/native-image` symlink into a 0-byte file on macOS.
> - **Recommended locally:** install GraalVM CE 25 via SDKMAN (`sdk install java 25.0.2-graalce` or latest patched 25 CE) or Homebrew/tarball so Gradle detects it directly.
> - **In GitHub Actions:** use `graalvm/setup-graalvm`.
> - **If Foojay already unpacked it into `~/.gradle/jdks/`:** repair the symlink once:
>   ```sh
>   ln -sf ../lib/svm/bin/native-image <graalvm-home>/bin/native-image
>   ```

## License

[MIT](LICENSE)
