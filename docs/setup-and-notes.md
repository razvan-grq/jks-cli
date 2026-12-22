# Setup, Safety & Reference Notes

Detailed notes moved out of the top-level [README.md](../README.md) so the landing page stays concise.

## Upgrading from jks

Version 0.7.0 renamed the command from `jks` to `jnks`. Nothing is moved for you, because the old folder holds credentials:

1. Install `jnks`, then rename the settings folder: `mv ~/.config/jks ~/.config/jnks` (PowerShell: `Rename-Item "$HOME\.config\jks" jnks`). If you use the default folder, `jnks` reminds you until you do.
2. If a profile uses `credential_store: keychain` on macOS or Linux, run `jnks auth login -P <profile>` again; the stored entry has a new name.
3. Rename `JKS_CONFIG_DIR`, `JKS_PROFILE` and `JKS_CREDENTIALS` to `JNKS_...` in your shell profile and scripts, and set up shell completion again.
4. Replace the agent skill: delete the `jks-jenkins-cli` folder and run `jnks skill -o <agent-skills-folder>/jnks-jenkins-cli/SKILL.md`.
5. Delete the old `jks` command and its companion folder (`~/.local/bin/jks` and `~/.local/share/jks`, or `%LOCALAPPDATA%\Programs\jks`).

Saved runs and their JSON are unchanged.

## Desktop Notifications (`run watch --notify`)

`jnks run watch` supports opt-in local desktop alerts in both editions via `--notify`, `--notify=all`, or `--notify=failure` (lowercase, attached with `=`; bare `--notify` means `all`). Omitting it disables notifications and OS probing completely. Not supported on `run start --watch`.

- **Foreground lifetime only:** alerts stop when `jnks run watch` exits; there is no background daemon or persistent subscription.
- **Following a job or merge request:** `jnks run watch -j <job> [-b <branch>] --follow --notify` alerts for every new build until you stop it. Without `--follow` it watches only the latest build.
- **Lock-screen visibility & formatting:** notifications use title `Jenkins CLI` and show `Build #<n> on project <alias> <passed|failed|unstable|aborted|not built> (<duration>)` (or `Queue #q<id> on project <alias> cancelled`, or aggregate counts when multiple builds complete in one pass) — never branch names, PR titles, parameters, URLs, logs, or tokens. Plain text is used across all OSes (inline red/green colors and bold spans are not reliably supported by native helpers). OS banners may still appear on lock screens depending on OS privacy settings.
- **Best-effort & non-blocking:** on unavailable/headless backends, permission denial, or timeout, `jnks` warns once on stderr (even with `-q`/`--quiet`) and leaves stdout, JSON, archives, and exit codes unchanged.
- **System helpers, icons & permissions:**
  - **macOS:** built-in `/usr/bin/osascript` (Notification Center permission for Terminal / Script Editor may be required; macOS `osascript` always displays Script Editor's icon).
  - **Linux:** `notify-send` (`libnotify-bin`) or `gdbus` (`glib2`) with an active desktop session (`DBUS_SESSION_BUS_ADDRESS`, `DISPLAY`, or `WAYLAND_DISPLAY`); automatically attaches `jnks-logo.png` when installed under `$XDG_DATA_HOME/jnks/` or `~/.local/share/jnks/`.
  - **Windows:** built-in Windows PowerShell WinRT toast notifications (respects Windows notification / Focus Assist settings); automatically attaches `jnks-logo.png` when installed under `%LOCALAPPDATA%\Programs\jnks\`.

## Running Safely With AI Agents

The read-only `jnks` edition has no `run start` or `api` command, and no option turns them on. The code behind them is still inside the binary, so treat the edition as protection against mistakes, not as a security boundary. Pair it with a dedicated read-only Jenkins account: that enforces the limit on the server itself (so even direct `curl` calls using the stored API token cannot trigger deploys or read secrets).

Recommended minimal Jenkins Role-Based Authorization (`role-strategy`) setup for an agent user:

- **Global Role:** `Overall/Read` only (do **not** grant `Overall/SystemRead`, `Credentials/*`, or `Overall/Administer`).
- **Item Role (scoped regex to your team's folders/jobs):** `Job/Read` (plus `View/Read` if desired). Do **not** grant `Job/Build`, `Job/Cancel`, `Job/Configure`, `Job/Workspace`, `Job/ExtendedRead`, or `Run/Replay`.

Save the built-in [SKILL.md](../SKILL.md) into your project or personal agent skills directory with `jnks skill -o <agent-skills-folder>/jnks-jenkins-cli/SKILL.md`, and run it again after updating `jnks`.

## Protecting Branches in the Full Edition

`protected_branches` checks the branch of the Jenkins job that `run start` targets. It does not look at build parameters. On a plain (not multibranch) job that takes its branch as a parameter, `jnks run start -p BRANCH=main` is therefore still sent, even with `main` protected.

Protect that parameter as well, listing the values that are safe to build:

```yaml
protected_branches: [main]
protected_params:
  BRANCH:                          # the parameter name your job uses
    safe_values: [develop, staging]
```

Any other `BRANCH` value, including the job's own default, is then refused (exit `13`) unless you pass `--allow-protected`. Values are matched exactly, without wildcards.

## Platform Notes & Release Provenance

- **macOS Gatekeeper:** If macOS quarantines a manually downloaded binary from a browser, clear the attribute once with `xattr -d com.apple.quarantine ~/.local/bin/jnks`.
- **Windows prerequisite:** Native binaries compiled on Windows require the Microsoft Visual C++ Redistributable (`vc_redist.x64.exe`, preinstalled on most developer machines).
- **SLSA build provenance (optional):**
  ```sh
  gh attestation verify jnks-vX.Y.Z-macos-arm64.tar.gz --repo razvan-grq/jnks-cli
  ```

## Architecture & Local Development

- `build-logic/` — Gradle convention plugins (`jnks.kotlin`, `jnks.library`, `jnks.serialization`, `jnks.native`)
- `:core:model` — Pure Kotlin domain models, parsers, exit codes, and ports
- `:core:io` — YAML/JSON codecs (`kaml`, `kotlinx.serialization`), atomic writes, POSIX `0600` & Windows NTFS ACL security
- `:core:config` — Profile/alias loading, alias expansion, parameter validation, comment-preserving job mapping writer, and safety policy merging
- `:jenkins` — Ktor HTTP client (`EnvProxySelector`, manual redirects, allowlist), Jenkins DTOs, archive writer, and `testFixtures`
- `:os` — Process execution, git context inference, origin-bound file/OS-keychain/DPAPI credential stores, `token_cmd`, and desktop notifier adapters
- `:cli` — Clikt subcommands, read-only & full entrypoints, and GraalVM Native Image target (`jnks`)

```sh
./gradlew check                                            # JVM build, unit & integration tests, Detekt
./gradlew testAggregateTestReport combinedCodeCoverageReport
python3 .github/scripts/spec-traceability.py --check       # Spec traceability check
./gradlew :cli:nativeCompile                               # Standalone native binary, read-only like releases (full: -PjnksEdition=all)
.github/scripts/verify-native.sh cli/build/native/nativeCompile/jnks
```

> **macOS GraalVM note (`gradle/gradle#28583`):** Gradle's Foojay tarball unpacker can flatten GraalVM's internal `bin/native-image` symlink into a 0-byte file on macOS. Install GraalVM CE 25 via SDKMAN/Homebrew/tarball (or `graalvm/setup-graalvm` in CI), or repair once with `ln -sf ../lib/svm/bin/native-image <graalvm-home>/bin/native-image`.
