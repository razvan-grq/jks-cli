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
| `6` | Nothing active to watch (`run watch` with no `<run>` found zero active builds) |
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
- **Rule:** Every command shares the exit-code table above. `executeWithExitTrap` catches `ProgramResult`, `CliktError` (→ `10`), `JksException` (→ its `ExitCode`), and any unexpected `Throwable` (→ `15`). Tool errors and crashes **never** exit with codes `0`–`5`.
- **Done when:** Unknown CLI option exits `10`; unexpected runtime exceptions exit `15`; watch statuses map strictly to `0`–`7`.
- **Verified by:** `ExitCodeTest`, `JksCommandTest`, `CliWorkflowIntegrationTest`, `.github/scripts/verify-native.sh`

### CLI-02 — Versioned `--json` output (`schema_version: 1`)
- **Axes:** `contract` | `0.1` | `must` | `verified-live`
- **Rule:** Every structured command supports `--json` on stdout with `"schema_version": 1` and stable snake_case field names (including `"profile"` on run payloads). Errors and warnings always go to stderr, never polluting JSON stdout.
- **Done when:** All `0.1` commands emit valid decodable JSON with `schema_version: 1` on stdout and route warnings/errors exclusively to stderr.
- **Verified by:** `CliWorkflowIntegrationTest`, `CliSecurityRegressionTest`, `spike/jenkins-api.md`

### CLI-03 — Non-interactive by default & global flags
- **Axes:** `contract` | `0.1` | `must` | `verified-live`
- **Rule:** Global flags (`-P/--profile`, `--json`, `-q/--quiet`, `--no-color`, plus `NO_COLOR` env var) work before or after any subcommand (conflicting `-P` flags exit `10`). No command ever prompts interactively except `auth login` and protected-build confirmation when `require_tty_for_protected: true` (`TRIGGER-06`).
- **Done when:** Read commands run cleanly with stdin closed / no TTY; `auth login` without a TTY fails immediately with exit `11` instead of hanging.
- **Verified by:** `CliWorkflowIntegrationTest`, `.github/scripts/verify-native.sh`

### CLI-04 — Shell completions
- **Axes:** `contract` | `0.1` | `must` | `verified-test`
- **Rule:** `jks completion zsh | bash | fish | powershell` prints a valid shell completion script to stdout (`zsh`/`bash`/`fish` in `0.1`, PowerShell `Register-ArgumentCompleter` in `0.3` reflecting read-only vs `-all` subcommands).
- **Done when:** `completion zsh`, `bash`, `fish`, and `powershell` exit `0` with non-empty completion scripts.
- **Verified by:** `CliWorkflowIntegrationTest`, `JksCommandTest`

### CLI-05 — Companion agent skill (`SKILL.md`)
- **Axes:** `contract` | `0.2` | `should` | `verified-test`
- **Rule:** Publish a companion `SKILL.md` documenting commands, `--json` schemas, exit codes, `jks api`, polling discipline (`--timeout`), explicit user consent (`TRIGGER-08`), and treating Jenkins logs/job metadata as untrusted data (prompt-injection awareness).
- **Done when:** `SKILL.md` is verified against live `0.2` CLI output and published in the repository.
- **Verified by:** `SKILL.md`, `.github/workflows/release.yml`

### CLI-06 — Terminal control-sequence filtering on interactive TTYs
- **Axes:** `invariant` | `0.1` | `should` | `verified-test`
- **Rule:** When `run log` writes directly to an interactive TTY, `TtySanitizingOutputStream` preserves UTF-8, `\t`/`\n`/`\r`, and ANSI SGR color sequences (`ESC [ ... m`) while stripping OSC sequences (`ESC ] ... BEL/ST`), BEL, and C0 controls (pipes and `-o` remain 100% byte-exact per `IO-01`). Extending the same sanitization to human-mode Jenkins metadata tables (job/branch names, causes, queue reasons) finishes in `0.2`.
- **Done when:** OSC/BEL sequences inside `run log` are stripped on interactive TTYs while SGR color sequences pass and pipes remain byte-identical.
- **Verified by:** `CliSecurityRegressionTest`

### CLI-07 — `gh`-style aligned tabular human output
- **Axes:** `contract` | `0.2` | `should` | `verified-live`
- **Rule:** Human-mode list commands (`run list`, `profile list`, `job list`, `alias list`, `run params`, `run artifacts`) render `gh`-style borderless aligned columns with headers, dynamic column widths, clean truncation of long optional fields (such as PR/MR `TITLE`), control-sequence sanitization (`CLI-06`), and subtle status colors on interactive TTYs (disabled when `--no-color`, `NO_COLOR`, or non-TTY stdout). `--json` and `--quiet` outputs remain strictly machine-parseable and unchanged.
- **Done when:** Long PR/MR titles and mixed-length run IDs align cleanly across columns without broken tabs; colors disable under `--no-color` and non-TTY; `--json` and `-q` stay unchanged.
- **Verified by:** `TerminalSanitizerAndTableTest`, `CliWorkflowIntegrationTest`
