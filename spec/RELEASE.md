# Domain: `RELEASE` — Native Binaries, Test DSL, CI & Cross-Platform Support

### Installation & macOS Gatekeeper Note
Distribute via release tarballs (or a Homebrew tap). Until Apple Developer signing/notarization is configured, macOS users downloading a release tarball may need to clear Gatekeeper quarantine once: `xattr -d com.apple.quarantine ./jnks`.

---

### RELEASE-01 — Standalone GraalVM CE 25 native binaries (macOS arm64 + Linux)
- **Axes:** `ops` | `0.1` | `must` | `verified-live`
- **Rule:** Releases ship standalone GraalVM CE 25 native binaries with no Java runtime required and zero companion `.so`/`.dylib` shims (`ldd` / `otool -L` verified). Warm startup must stay `< 200ms` (currently `7–10ms`). Every native CI build runs `.github/scripts/verify-native.sh` covering `--version`, warm startup, `--help`, exit-code trap (`10`), private-CA `tls_trust`, and real-PTY hidden token prompt (`secret_echoed=False`).
- **Done when:** Native macOS arm64 and Linux builds pass `.github/scripts/verify-native.sh` (recorded locally in `spike/stack-gates.md` and enforced in `.github/workflows/ci.yml` + `main.yml`).
- **Verified by:** `.github/scripts/verify-native.sh`, `.github/workflows/main.yml`, `spike/stack-gates.md`

### RELEASE-02 — Internal fluent Kotlin test DSL backed by real spike fixtures
- **Axes:** `ops` | `0.1` | `should` | `verified-test`
- **Rule:** Provide an internal-only fluent Kotlin DSL (`givenJenkins { ... }` in `0.1`, plus internal trigger builders in `0.2`; no public API stability promise) built on `ktor-client-mock` and backed by sanitized golden fixtures captured from real containerized Jenkins LTS (`spike/jenkins/docker-compose.yml`).
- **Done when:** Offline tests cover standalone and multibranch scenarios using `givenJenkins` + contract tests over all 14 golden fixtures.
- **Verified by:** `GoldenFixturesContractTest`, `MultibranchGoldenFixtureTest`, `JenkinsClientAndArchiverTest`, `CliWorkflowIntegrationTest`

### RELEASE-03 — Release pipeline hardening (SHA-pinned actions, dynamic `--version`, read-only default vs `-all`, checksums)
- **Axes:** `ops` | `0.1` | `must` | `verified-live`
- **Rule:** Before cutting any `v*` release tag:
  - Pin all GitHub Actions in `.github/workflows/{ci,main,release}.yml` to immutable commit SHAs.
  - Inject release version dynamically via `-PjnksVersion=...` into generated `jnks-version.properties` read once by `BuildVersion` for `jnks --version` and the HTTP `User-Agent` (a build without it reports `unknown`, never a hard-coded version; verified in `release.yml` against the tag).
  - `scripts/release.py` makes a release: it updates the version in every place that names it, runs the checks, asks, and pushes the commit and its tags together or not at all. `scripts/release.py check` fails CI when the places disagree, and the release build when the tag does not match.
  - Default `vX.Y.Z` release tags build the **read-only edition** (`-PjnksEdition=readonly`, with an entrypoint, `ReadOnlyMain.kt`, that never registers `run start` or `api`, printing `(read-only)` in `--version`); opt-in `vX.Y.Z-all` tags build the **full edition** (`-PjnksEdition=all`). A build without `-PjnksEdition` is read-only too; the CI and main-branch workflows request `all` explicitly so the full edition stays verified. Both editions ship `SKILL.md` and `jnks-logo.png` in the archive and publish combined SHA-256 `checksums.txt`. *(Note: the read-only binary still contains the unreachable trigger and `run start` code, so documentation must not claim it is stripped; splitting a `ReadOnlyJenkinsClient` is tracked post-`0.6`.)*
- **Done when:** All workflow actions are SHA-pinned, `jnks --version` reads `jnks-version.properties`, read-only builds exit `10` on `run start` and `api`, and `release.yml` verifies tag version + publishes `checksums.txt`.
- **Verified by:** `JnksCommandTest`, `BuildVersionTest`, `scripts/test_release.py`, `.github/workflows/release.yml`

### RELEASE-04 — Windows native binary, PowerShell completion, ACLs & multi-arch matrix
- **Axes:** `compat` | `0.3` | `must` | `verified-test`
- **Rule:** Ship standalone Windows x64 (`jnks.exe` + `scripts/install.ps1`), `linux-arm64`, and `macos-x86_64` native binaries alongside `linux-amd64` and `macos-arm64` with SLSA build provenance attestations (`actions/attest-build-provenance`), add `jnks completion powershell`, and enforce Windows owner-only NTFS ACL checks on `credentials.yaml` via JDK `AclFileAttributeView` matching `AUTH-01` POSIX `0600` semantics.
- **Done when:** Windows CI builds and verifies `jnks.exe` (`.github/scripts/verify-native.ps1`), `jnks completion powershell` outputs a valid `Register-ArgumentCompleter` script, and overly permissive Windows ACLs (`Everyone`, `BUILTIN\Users`, other users) exit `11`.
- **Verified by:** `WindowsAclSecurityTest`, `JnksCommandTest`, `CliWorkflowIntegrationTest`, `.github/scripts/verify-native.ps1`, `.github/workflows/release.yml`

### RELEASE-05 — Desktop delivery on native release targets
- **Axes:** `ops` | `0.6` | `must` | `verified-test`
- **Rule:** Support the local desktop notification facility on macOS, Linux and Windows in both native editions. Preserve RELEASE-01 standalone packaging. Document any optional system utilities, permissions and desktop session requirements. No bundled daemon, remote notification service, automatic installs or new Jenkins permissions. Headless systems retain normal watch behavior under CLI-09.
- **Rule:** Delivery must not block polling or consume the remaining watch timeout. Use a managed, ordered dispatcher with bounded resources. Limit each backend attempt to two seconds and final drain to two seconds total. On exhaustion or timeout apply CLI-09, cancel outstanding work and reap owned helpers. On interruption cancel promptly without waiting for the normal drain. Never launch background work that survives the command.
- **Done when:** Offline tests simulate missing, denied, hung and successful adapters without displaying real notifications. A blocked adapter cannot delay another poll or change its result. Check all release builds in CI and manually demonstrate one visible single alert and one grouped alert per OS family with native binaries. Record OS, architecture, edition, backend, permission state and observed result, including a headless or disabled case. Distinguish OS submission from observed display. Keep untested combinations explicit.
- **Verified by:** `DesktopNotifiersTest`, `WatchNotificationsIntegrationTest` *(manual live desktop smoke across OS families pending)*
