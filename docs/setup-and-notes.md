# Setup, Safety & Reference Notes

Detailed notes moved out of the top-level [README.md](../README.md) so the landing page stays concise.

## Desktop Notifications (`run watch --notify`)

`jks run watch` supports opt-in local desktop alerts in both editions via `--notify`, `--notify=all`, or `--notify=failure` (lowercase, attached with `=`; bare `--notify` means `all`). Omitting it disables notifications and OS probing completely. Not supported on `run start --watch`.

- **Foreground lifetime only:** alerts stop when `jks run watch` exits; there is no background daemon or persistent subscription.
- **Following a job or merge request:** `jks run watch -j <job> [-b <branch>] --follow --notify` alerts for every new build until you stop it. Without `--follow` it watches only the latest build.
- **Lock-screen visibility & formatting:** notifications use title `jks` and show `Build #<n> on project <alias> <passed|failed|unstable|aborted|not built> (<duration>)` (or `Queue #q<id> on project <alias> cancelled`, or aggregate counts when multiple builds complete in one pass) — never branch names, PR titles, parameters, URLs, logs, or tokens. Plain text is used across all OSes (inline red/green colors and bold spans are not reliably supported by native helpers). OS banners may still appear on lock screens depending on OS privacy settings.
- **Best-effort & non-blocking:** on unavailable/headless backends, permission denial, or timeout, `jks` warns once on stderr (even with `-q`/`--quiet`) and leaves stdout, JSON, archives, and exit codes unchanged.
- **System helpers, icons & permissions:**
  - **macOS:** built-in `/usr/bin/osascript` (Notification Center permission for Terminal / Script Editor may be required; macOS `osascript` always displays Script Editor's icon).
  - **Linux:** `notify-send` (`libnotify-bin`) or `gdbus` (`glib2`) with an active desktop session (`DBUS_SESSION_BUS_ADDRESS`, `DISPLAY`, or `WAYLAND_DISPLAY`); automatically attaches `jks-logo.png` when installed under `$XDG_DATA_HOME/jks/` or `~/.local/share/jks/`.
  - **Windows:** built-in Windows PowerShell WinRT toast notifications (respects Windows notification / Focus Assist settings); automatically attaches `jks-logo.png` when installed under `%LOCALAPPDATA%\Programs\jks\`.

## Running Safely With AI Agents

A read-only `jks` binary removes mutating subcommands at compile time, **and** pairing it with a dedicated read-only Jenkins account enforces the permission boundary on the server itself (so even direct `curl` calls using the stored API token cannot trigger deploys or read secrets).

Recommended minimal Jenkins Role-Based Authorization (`role-strategy`) setup for an agent user:

- **Global Role:** `Overall/Read` only (do **not** grant `Overall/SystemRead`, `Credentials/*`, or `Overall/Administer`).
- **Item Role (scoped regex to your team's folders/jobs):** `Job/Read` (plus `View/Read` if desired). Do **not** grant `Job/Build`, `Job/Cancel`, `Job/Configure`, `Job/Workspace`, `Job/ExtendedRead`, or `Run/Replay`.

Save the built-in [SKILL.md](../SKILL.md) into your project or personal agent skills directory with `jks skill -o <agent-skills-folder>/jks-jenkins-cli/SKILL.md`, and run it again after updating `jks`.

## Platform Notes & Release Provenance

- **macOS Gatekeeper:** If macOS quarantines a manually downloaded binary from a browser, clear the attribute once with `xattr -d com.apple.quarantine ~/.local/bin/jks`.
- **Windows prerequisite:** Native binaries compiled on Windows require the Microsoft Visual C++ Redistributable (`vc_redist.x64.exe`, preinstalled on most developer machines).
- **SLSA build provenance (optional):**
  ```sh
  gh attestation verify jks-vX.Y.Z-macos-arm64.tar.gz --repo razvan-grq/jks-cli
  ```

## Architecture & Local Development

- `build-logic/` — Gradle convention plugins (`jks.kotlin`, `jks.library`, `jks.serialization`, `jks.native`)
- `:core:model` — Pure Kotlin domain models, parsers, exit codes, and ports
- `:core:io` — YAML/JSON codecs (`kaml`, `kotlinx.serialization`), atomic writes, POSIX `0600` & Windows NTFS ACL security
- `:core:config` — Profile/alias loading, alias expansion, parameter validation, comment-preserving job mapping writer, and safety policy merging
- `:jenkins` — Ktor HTTP client (`EnvProxySelector`, manual redirects, allowlist), Jenkins DTOs, archive writer, and `testFixtures`
- `:os` — Process execution, git context inference, origin-bound file/OS-keychain/DPAPI credential stores, `token_cmd`, and desktop notifier adapters
- `:cli` — Clikt subcommands, read-only & full entrypoints, and GraalVM Native Image target (`jks`)

```sh
./gradlew check                                            # JVM build, unit & integration tests, Detekt
./gradlew testAggregateTestReport combinedCodeCoverageReport
python3 .github/scripts/spec-traceability.py --check       # Spec traceability check
./gradlew :cli:nativeCompile -PjksEdition=readonly         # Standalone native binary (or -PjksEdition=all)
.github/scripts/verify-native.sh cli/build/native/nativeCompile/jks
```

> **macOS GraalVM note (`gradle/gradle#28583`):** Gradle's Foojay tarball unpacker can flatten GraalVM's internal `bin/native-image` symlink into a 0-byte file on macOS. Install GraalVM CE 25 via SDKMAN/Homebrew/tarball (or `graalvm/setup-graalvm` in CI), or repair once with `ln -sf ../lib/svm/bin/native-image <graalvm-home>/bin/native-image`.
