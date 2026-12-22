# Domain: `CLI` — Exit Codes, JSON Output, TTY Rules & Agent Skill

### Exit Code Table (`CLI-01`)
| Code | Meaning |
|---|---|
| `0` | Success (command completed cleanly, or all watched runs succeeded) |
| `1` | Jenkins build ended `FAILURE` (or waited-for downstream build failed) |
| `2` | Jenkins build ended `UNSTABLE` |
| `3` | Jenkins build ended `ABORTED` |
| `4` | Jenkins build ended `NOT_BUILT` |
| `5` | Queued item cancelled before receiving a build number |
| `6` | Nothing to watch (`run watch` with no `<run>` found zero active builds, or `-j` found no build) |
| `7` | Watch timed out (`--timeout` exceeded while build remained active) |
| `10` | CLI usage error, invalid target/run ID, ambiguous `repo_match`, conflicting flags, policy/validation error |
| `11` | Authentication required, rejected (`HTTP 401`), origin mismatch, or disallowed plain HTTP |
| `12` | Authorization denied (`HTTP 403`) |
| `13` | Refused by safety guard (`TRIGGER-06`/`TRIGGER-07`, including `--dry-run`) |
| `14` | Run, expired queue item, or resource not found (`HTTP 404`) |
| `15` | Network, TLS, timeout, malformed Jenkins response, or unexpected internal error |

**Multi-run `run watch` precedence:** `15`/`11`/`12`/`14`/`13`/`10` > `7` > `1` > `2` > `3` > `4` > `5` > `6` > `0`.

---

### CLI-01 — Non-overlapping exit-code table & top-level exit trap
- **Axes:** `contract` | `0.1` | `must` | `verified-live`
- **Rule:** Every command shares the exit-code table above. `executeWithExitTrap` catches `ProgramResult`, `CliktError` (→ `10`), `JnksException` (→ its `ExitCode`), and any unexpected `Throwable` (→ `15`). Tool errors and crashes **never** exit with codes `0`–`5`.
- **Done when:** Unknown CLI option exits `10`; unexpected runtime exceptions exit `15`; watch statuses map strictly to `0`–`7`.
- **Verified by:** `ExitCodeTest`, `JnksCommandTest`, `CliWorkflowIntegrationTest`, `.github/scripts/verify-native.sh`

### CLI-02 — Versioned `--json` output (`schema_version: 1`)
- **Axes:** `contract` | `0.1` | `must` | `verified-live`
- **Rule:** Every structured command supports `--json` on stdout with `"schema_version": 1` and stable snake_case field names (including `"profile"` on run payloads). Errors and warnings always go to stderr as text and never interleave with JSON stdout. Warnings that a result may be incomplete are additionally listed, with the same text, in the payload's `warnings` array (empty when nothing is missing): `run list`, `run view`, `run save`, `status`, `run watch` (per result, plus a top-level array for the initial scan), and `run start --watch` (inside `watch_result`).
- **Done when:** All `0.1` commands emit valid decodable JSON with `schema_version: 1` on stdout and route warning/error text to stderr; a skipped or partly searched job appears in both stderr and the payload's `warnings`.
- **Verified by:** `CliWorkflowIntegrationTest`, `CliSecurityRegressionTest`, `DegradedJenkinsIntegrationTest`, `spike/jenkins-api.md`

### CLI-03 — Non-interactive by default & global flags
- **Axes:** `contract` | `0.1` | `must` | `verified-live`
- **Rule:** Global flags (`-P/--profile`, `--json`, `-q/--quiet`, `--no-color`, plus `NO_COLOR` env var) work before or after any subcommand (conflicting `-P` flags exit `10`). No command ever prompts interactively except `auth login` and protected-build confirmation when `require_tty_for_protected: true` (`TRIGGER-06`).
- **Done when:** Read commands run cleanly with stdin closed / no TTY; `auth login` without a TTY fails immediately with exit `11` instead of hanging.
- **Verified by:** `CliWorkflowIntegrationTest`, `.github/scripts/verify-native.sh`

### CLI-04 — Shell completions
- **Axes:** `contract` | `0.1` | `must` | `verified-test`
- **Rule:** `jnks completion zsh | bash | fish | powershell` prints a valid shell completion script to stdout (`zsh`/`bash`/`fish` in `0.1`, PowerShell `Register-ArgumentCompleter` in `0.3` reflecting read-only vs `-all` subcommands).
- **Done when:** `completion zsh`, `bash`, `fish`, and `powershell` exit `0` with non-empty completion scripts.
- **Verified by:** `CliWorkflowIntegrationTest`, `JnksCommandTest`

### CLI-05 — Companion agent skill (`SKILL.md`)
- **Axes:** `contract` | `0.2` | `should` | `verified-test`
- **Rule:** Publish a companion `SKILL.md` documenting commands, `--json` schemas, exit codes, `jnks api`, polling discipline (`--timeout`), explicit user consent (`TRIGGER-08`), and treating Jenkins logs/job metadata as untrusted data (prompt-injection awareness).
- **Rule:** Both editions embed the `SKILL.md` they were built with. `jnks skill` prints it byte for byte without reading any configuration, `jnks skill -o <file>` writes it atomically, and `jnks --help` and both installers point AI agents to it. Installers never write into an agent's own folders.
- **Done when:** `SKILL.md` is verified against live `0.2` CLI output and published in the repository.
- **Verified by:** `SKILL.md`, `JnksCommandTest`, `.github/scripts/verify-native.sh`, `.github/workflows/release.yml`

### CLI-06 — Terminal control-sequence filtering on interactive TTYs
- **Axes:** `invariant` | `0.1` | `should` | `verified-test`
- **Rule:** When `run log` writes directly to an interactive TTY, `TtySanitizingOutputStream` preserves UTF-8, `\t`/`\n`/`\r`, and ANSI SGR color sequences (`ESC [ ... m`) while stripping OSC sequences (`ESC ] ... BEL/ST`), BEL, and C0 controls (pipes and `-o` remain 100% byte-exact per `IO-01`). Extending the same sanitization to human-mode Jenkins metadata tables (job/branch names, causes, queue reasons) finishes in `0.2`.
- **Done when:** OSC/BEL sequences inside `run log` are stripped on interactive TTYs while SGR color sequences pass and pipes remain byte-identical.
- **Verified by:** `CliSecurityRegressionTest`

### CLI-07 — `gh`-style aligned tabular human output
- **Axes:** `contract` | `0.2` | `should` | `verified-live`
- **Rule:** Human-mode list commands (`status`, `run list`, `profile list`, `job list`, `alias list`, `run params`, `run artifacts`) render `gh`-style borderless aligned columns with headers, dynamic column widths, clean truncation of long optional fields (such as PR/MR `TITLE`), control-sequence sanitization (`CLI-06`), and subtle status colors on interactive TTYs (disabled when `--no-color`, `NO_COLOR`, or non-TTY stdout). `--json` and `--quiet` outputs remain strictly machine-parseable and unchanged.
- **Done when:** Long PR/MR titles and mixed-length run IDs align cleanly across columns without broken tabs; colors disable under `--no-color` and non-TTY; `--json` and `-q` stay unchanged.
- **Verified by:** `TerminalSanitizerAndTableTest`, `CliWorkflowIntegrationTest`, `StatusCommandIntegrationTest`

### CLI-08 — Opt-in desktop notifications for `run watch`
- **Axes:** `contract` | `0.6` | `must` | `verified-test`
- **Rule:** In both editions accept one `--notify`, `--notify=all` or `--notify=failure` on `run watch`. Bare means all. Omission disables notifications completely, including platform probing. Values are lowercase and attached with `=`. A bare flag never consumes the next token, so `run watch --notify service-a#42` watches that run. Reject empty, unknown or repeated options with usage exit `10` before I/O. Preserve argument ordering, global flags and `--` handling. No global setting, automatic enablement, prompts, subscription or `run start --watch` option.
- **Done when:** Help and completion expose the option. Explicit and implicit watches work with `--json`, `--quiet`, `--save`, `--timeout` and redirected stdout. For identical input and clock, stdout bytes, JSON v1, archive contents, Jenkins requests and CLI-01 exit codes match the unflagged watch. Only a delivery warning (CLI-09) may be added to stderr. Root SKILL.md and README document opt-in use, lock-screen visibility and foreground lifetime.
- **Verified by:** `NotificationsTest`, `WatchNotificationsIntegrationTest`, `JnksCommandTest`

### CLI-09 — Private, best-effort desktop delivery
- **Axes:** `invariant` | `0.6` | `must` | `verified-test`
- **Rule:** Render only COMMANDS-10 batches. One result shows a locally configured job alias (fallback `Build`), build number or cancelled queue ID, outcome and duration when available. Use the fixed title `Jenkins CLI` (on Linux also the app name). For a group show only total and counts by outcome, omitting zero counts. Never include a raw run ID, profile, URL, branch, title, parameter, token, log, path, backend output or error text. Remove controls, bound text and encode per backend. No clickable actions. Pass data separately from executable code, with no interpolation into shell commands, scripts or markup.
- **Rule:** On the first observable delivery failure (including unavailable backend, permission denial or deadline), disable further attempts for this invocation and warn once on stderr, even in quiet mode. Use a fixed message such as “Desktop notifications unavailable. Watch results are unchanged.” Never retry a submission. Do not treat the absence of a user-visible banner after OS acceptance as a detectable failure. Preserve cancellation and interrupt semantics.
- **Done when:** Capture exact payloads with a fake adapter for single and grouped results. Include malicious metadata, quoting, control characters, secrets in backend diagnostics and an unmapped nested job. Confirm no leakage or command evaluation. A failing adapter across multiple passes produces one warning, no changed build result and no lost watch output.
- **Verified by:** `NotificationsTest`, `DesktopNotifiersTest`, `WatchNotificationsIntegrationTest`
