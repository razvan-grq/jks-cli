# jks (`jkscli`): specification

Draft 5 (Phase 0 complete — ready for Milestone 1), 2026-12-17.

- **Repository:** `jkscli`
- **Binary:** `jks`
- **License:** MIT
- **Platforms:** macOS and Linux in v1 (macOS first, Windows-safe design from day 1); Windows in v1.1.
- **Distribution:** Releases ship standalone native binaries (no Java required by end users). The JAR is for local development and testing only.

## 1. Purpose & Design Philosophy

`jks` is a standalone, open-source command-line client for Jenkins — designed with the ergonomics of `gh` and `glab` — for developers and the AI agent sessions working alongside them.

It follows a strict **three-layer separation** so it works across wildly different Jenkins setups without turning into a bloated monolith:
1. **`jks` binary (the common language):** Small, deterministic primitives (`run list/view/watch/log/params/save/start`, `api`, exit codes, `--json`, safety guards).
2. **Profile & alias YAML files (the dictionary):** Structured, org-specific vocabulary mapping local jobs, parameters, and safety rules into `jks` — kept declarative (names, lists, mappings; never scripts or conditionals).
3. **Agent skills / memories (the idioms):** Soft, contextual judgment (choosing parameters from a diff, interpreting custom plugin descriptions, org release rituals). Safety and invariants **never** depend solely on layer 3.

## 2. Goals and non-goals

### Goals
- **G1 — Multi-instance profiles:** Work cleanly across multiple Jenkins instances via isolated per-profile files and automatic git-repo/branch context inference.
- **G2 — Trigger builds safely with minimal typing:** Start parameterized builds using parameter name shorthands (`param_aliases`) and reusable parameter bundles (`aliases`), validated against the job's real schema before anything is sent.
- **G3 — Monitor runs & know when they finish:** List and watch specific runs or all active runs associated with you (whether triggered from `jks` or the Jenkins UI), including downstream runs they spawn.
- **G4 — Archive complete runs:** Save console logs (parent + downstream), raw stage API JSON, derived timing summaries, test reports, and build artifacts into a deterministic, Windows-safe local folder with one command.
- **G5 — First-class for both humans and AI agents:** Predictable `gh`/`glab`-style grammar, TTY-aware output, versioned `--json` on every read command, non-overlapping exit codes, read-only `jks api` escape hatch, zero unexpected prompts, and concurrency-safe file writes.
- **G6 — Safe by default:** Bind tokens to their Jenkins origin in a separate `0600` file outside repos/config/logs/default agent context; guard protected branches and deploy/publish parameters (checking effective values including Jenkins defaults) with an explicit override and optional TTY confirmation.

### Non-goals (v1)
- A general Jenkins administration client (no job XML editing, credential management, node administration, or plugin management).
- `jks run abort`, `jks run replay`, `jks run compare`, external `token_cmd`, and OS Keychain backends — deferred to v2.
- Windows native binary, PowerShell completion, and Windows credential ACL enforcement — deferred to v1.1 (v1 keeps all layouts and paths Windows-safe).
- Desktop notifications (`--notify`) — deferred; callers and agents monitor exit codes and status lines.
- Fetching data from external systems (GitLab/GitHub statuses, Sonar, etc.).
- Built-in log analysis or AI summarization (`jks` fetches and saves; reading stays with the human or agent).
- A daemon, web UI, or local database.

## 3. CLI Grammar & Run Naming

Follows the `gh` / `glab` `<noun> <verb> [target] [flags]` pattern so commands are easy to remember for humans and predictable for agents.

### Global flags
- `-P, --profile <name>` — Select Jenkins profile (overrides env and git-repo inference).
- `--json` — Machine-readable JSON output on stdout with `"schema_version": 1` (errors always go to stderr).
- `-q, --quiet` — Minimal output (e.g. canonical run ID or status line only).
- `--no-color` — Disable ANSI styling (also automatic when stdout is not a TTY or `NO_COLOR` is set).

### Context inference
When run inside a git working tree, `jks` resolves:
1. **Normalized remote URL:** reads the `origin` remote (or the sole remote if only one exists; if multiple remotes exist with no `origin`, fails with exit `10` listing them), strips scheme/credentials/trailing `.git`, and converts SCP syntax (`git@host:org/repo`) to `host/org/repo`.
2. **Profile:** `-P/--profile` → `JKS_PROFILE` → matching `repo_match` glob across `profiles/*.yaml` → `default_profile` in `config.yaml`.
3. **Job:** explicit target job (job alias or full Jenkins path) → matching `repo_match` glob in the active profile.
4. **Branch:** explicit target branch → **local git branch name** (`git branch --show-current`; on detached `HEAD`, fails with exit `10` asking for explicit `-b/--branch`). *(Never auto-follows `@{u}` because `git checkout -b feature/x origin/develop` sets `@{u}` to `origin/develop` until the first `git push -u`! If `@{u}` exists and its branch name differs from the local branch name, `jks` prints a one-line warning to stderr; users can opt in with `--upstream` or pass `-b <branch>` explicitly.)*

If more than one profile or more than one job matches `repo_match`, `jks` fails with exit code `10` listing the ambiguous matches. Passing a positional `[target]` together with `-j`/`-b` is an error (exit `10`).

### Run identifier & target grammar (unambiguous parsing)
Profile names and configured job aliases are restricted to `[a-zA-Z0-9._-]+`. Because Jenkins folder paths (`Platform/Service-A`) and git branches (`feature/foo`) both contain `/`, and git branches may contain `#` (`fix#12`), while `:` is forbidden in git branch names:

- **Target syntax** (used by `run start`, `job params`):
  - Multibranch: `<job>:<child>` (e.g. `service-a:feature/my-branch`, `Platform/Service-A:MR-42`, `service-a:fix#12`)
  - Non-multibranch or job-only (branch inferred): `<job>` (e.g. `service-a`)
  - Branch-only (job inferred): `:<child>` or `-b/--branch <child>`
  - Target commands **never** split on `#`; they split on the **first `:`** only.
  - `<child>` is Jenkins' decoded child job name (so branches like `feature/my-branch` and change-request jobs like `MR-42` are handled identically and map cleanly to Jenkins URLs).
- **Run identifier syntax** (used by `run view`, `run watch`, `run log`, `run params`, `run artifacts`, `run download`, `run save`):
  - Multibranch: `<job>:<child>#<number>` or queued `<job>:<child>#q<queue-id>`
  - Non-multibranch: `<job>#<number>` or queued `<job>#q<queue-id>`
  - Optional cross-profile prefix: `<profile>@<run-id>` (or pass `-P <profile>`).
  - **Strict parsing order:** split on the **last `#`** first (`<left>` + `#<number|q-id>`), then split `<left>` on the **first `:`** (`<profile-and-job>` + `<child>`), then split `<profile-and-job>` on `@` (if present) for an explicit profile prefix.

Any run ID printed by `run list` or `run start` uses the configured job alias when available (avoiding spaces in raw Jenkins folder/job paths) and is accepted unchanged by every command that takes a `<run>`.

### Commands

```text
# Authentication & profiles [Milestone 1]
jks auth login [-P profile]             # Interactive setup: create/update profile & save origin-bound token (0600)
jks auth status [-P profile]            # Verify auth & print resolved user/instance (read-only)
jks auth logout [-P profile]            # Remove stored token for profile
jks profile list                        # List profiles in profiles/*.yaml and active default
jks profile use <name>                  # Set default_profile in config.yaml

# Runs — Read, Watch, Save [Milestone 1]
jks run list   [-j job] [-b branch] [--mine | --all]
               [--status queued|running|success|failure|unstable|aborted|not_built] [--limit N]
jks run view   <run>                    # Summary: status, stages, node-wait, tests, downstream runs
jks run watch  [run] [--save <dir>] [--interval 20s] [--timeout <dur>]
                                        # Wait for a run, or (with no arg) all active runs in --mine
                                        # Default: no timeout (agent skill instructs agents to pass --timeout)
jks run log    <run> [--tail N] [--downstream] [-o <file>]
jks run params <run> [--diff] [--yaml]  # Show parameters used by a run (diff vs defaults / YAML alias)
jks run artifacts <run>                 # List archived artifacts
jks run download  <run> [--pattern <glob>] [-o <dir>]
jks run save   <run> <dir> [--partial]  # Save full run bundle (refuses active runs without --partial)

# Read-only API escape hatch [Milestone 1]
jks api <path> [--query k=v ...]        # GET against allowlisted read endpoints on active profile's Jenkins

# Jobs, Aliases & Triggering [Milestone 2]
jks job list                            # List configured jobs (aliases + Jenkins paths)
jks job params [target] [-j J] [-b B] [--upstream]
                                        # Show job parameter definitions: type, choices, defaults, aliases
jks alias list [-j job]                 # List param_aliases and aliases for active profile/job
jks alias show <name> [-j job]          # Print the exact expanded parameters for an alias
jks run start  [target] [-j J] [-b B] [--upstream] [--branch-job]
               [-a|--alias <name> ...] [-p|--param <key>=<val> ...]
               [--queue-timeout 30s] [--watch] [--save <dir>] [--dry-run] [--allow-protected]

# Shell completions [Milestone 1]
jks completion zsh | bash | fish

# Planned [v2]
jks run abort   <run>                   # Stop an active build
jks run replay  <run>                   # Replay a run with an edited pipeline
jks run compare <dirA> <dirB>           # Compare two saved runs stage by stage
```

### Definition of "my runs" (`--mine`, R3, R22)
"My runs" is the union of:
1. Runs whose `UserIdCause` matches the active profile's `user` (across configured jobs).
2. Runs on the specified or inferred branch and its associated change-request/MR/PR job (covering push/webhook-triggered runs whose cause is SCM/webhook rather than `UserIdCause`).
3. Downstream runs whose `UpstreamCause` links back to any run in (1) or (2).

`run list` modes:
- **Default (inside a mapped repo):** runs on the inferred job + branch (including its MR/PR job and linked downstream runs).
- **Default (outside a mapped repo) or `--mine`:** "my runs" across configured jobs, newest first.
- **`--all`:** runs across **all branches** of the target job (bounded by `--limit`), regardless of user.

`run watch` with no `<run>` monitors all currently `queued` or `running` builds in the `--mine` set. If `--save <dir>` is passed with multi-run `run watch`, each completed run is saved into `<dir>/<job-slug>-<child-slug>-<number>/` (using the collision-free slug rule in [Section 9](#9-saved-run-layout-run-save)).

## 4. Exit Codes

All commands share one non-overlapping exit-code table. A top-level `Throwable` handler and custom Clikt exit handling guarantee that **tool errors and crashes never exit with codes `0`–`5`** (reserved strictly for Jenkins run outcomes).

| Code | Meaning |
|---|---|
| `0` | Success (all watched runs succeeded, or command completed cleanly) |
| `1` | Jenkins build ended `FAILURE` (or linked downstream waited-for build failed) |
| `2` | Jenkins build ended `UNSTABLE` |
| `3` | Jenkins build ended `ABORTED` |
| `4` | Jenkins build ended `NOT_BUILT` |
| `5` | Queued item was cancelled before receiving a build number |
| `6` | Nothing active to watch (`run watch` with no `<run>` found zero queued/running builds — prevents agents from misreading "not queued yet after push" as "passed") |
| `7` | Watch timed out (`--timeout` exceeded while build was still queued/running) |
| `10` | CLI usage error, invalid target/run ID, ambiguous `repo_match`, conflicting flags, or parameter validation error (R15) |
| `11` | Authentication required, rejected (HTTP `401`), or token origin mismatch |
| `12` | Authorization denied (HTTP `403` — valid login, insufficient Jenkins permission) |
| `13` | Refused by safety guard (S2/S3); `--dry-run` also exits `13` when the real trigger would be refused |
| `14` | Run, queue item (expired/forgotten), or resource not found (HTTP `404`) |
| `15` | Network, TLS, Jenkins API, or unexpected internal error |

**Multi-run `run watch` exit precedence:** prints every completed run's individual status line (or JSON entry) and exits with the highest-severity code: `15`/`11`/`12`/`14`/`13`/`10` > `7` > `1` > `2` > `3` > `4` > `5` > `6` > `0`.

## 5. Configuration Directory, Profiles & Aliases

Configuration is **YAML** under `~/.config/jks/` (overridable via `JKS_CONFIG_DIR`). Separating safety/instance settings, aliases, and credentials allows an agent or user to update aliases for one profile without touching `credentials.yaml` or safety/URL settings.

```text
~/.config/jks/
  config.yaml               # default_profile + shared defaults (common protected_branches, common aliases)
  credentials.yaml          # 0600, tokens bound to their Jenkins origin (strictly separate)
  profiles/
    work.yaml               # URL, user, TLS trust, jobs, safety rules (protected_branches/params, require_tty)
    work.aliases.yaml       # optional: param_aliases + aliases for `work` (safe to edit without touching URL/safety)
    personal.yaml           # isolated profile for another Jenkins instance
```

### Example `config.yaml` (shared defaults, no secrets)

```yaml
default_profile: work

# Union-additive across config.yaml + profiles/<name>.yaml (a profile can only ADD entries, never clear them)
protected_branches:
  - main
  - develop
  - "release/*"
  - "hotfix/*"

aliases:
  clean-build:
    CLEAN_WORKSPACE: "true"
```

### Example `profiles/work.yaml` (instance & safety, no secrets)

```yaml
url: https://jenkins.example.com
user: jdoe
# Optional: path to a PEM CA bundle for internal corporate CAs (default: bundled JDK truststore)
# tls_trust: /path/to/corporate-ca.pem

# Safety defaults for this instance (S2, S3)
allow_unlisted_jobs: false
allow_unrestricted_api: false              # default: false; restricts `jks api` job paths to configured jobs
allow_insecure_localhost: false            # default: false; allows plain HTTP only when host resolves to loopback
require_tty_for_protected: true            # default: true; set false to allow non-TTY --allow-protected

jobs:
  service-a:
    path: Platform/CI-Service-A
    repo_match: "*/service-a"              # glob anchored on path segment, matched against normalized remote URL
    protected_params:
      RELEASE_ARTIFACT:
        safe_values: ["false"]
      TARGET_ENV:
        safe_values: ["NONE", ""]

  service-a-e2e:
    path: Platform/Test/Service-A-E2E
    triggerable: false                     # readable/watchable, not directly triggerable
```

### Example `profiles/work.aliases.yaml` (optional companion file — closed schema)

`profiles/<name>.aliases.yaml` uses a **strict closed schema**: only top-level `aliases:` and `jobs:<existing-job-alias>:{ param_aliases, aliases }` are allowed. Any unknown key (such as `url`, `path`, or `protected_params`) or unknown job alias exits `10`. Where an alias name appears in both inline `profiles/<name>.yaml` and `<name>.aliases.yaml`, `<name>.aliases.yaml` takes precedence.

```yaml
# Profile-wide parameter bundles
aliases:
  no-e2e:
    RUN_E2E: "false"

# Per-job param_aliases and aliases (for jobs already defined in profiles/work.yaml)
jobs:
  service-a:
    param_aliases:
      filter: TEST_FILTER
      e2e: RUN_E2E
    aliases:
      smoke:
        TEST_FILTER: "SMOKE"
        RUN_E2E: "true"
```

### Example `credentials.yaml` (`0600`, origin-bound secrets only)

```yaml
profiles:
  work:
    origin: https://jenkins.example.com    # must match profiles/work.yaml url origin; mismatch exits 11
    token: "11a2b3c4d5e6..."
  personal:
    origin: https://ci.myhomelab.dev
    token: "11f9e8d7c6b5..."
```

### How `aliases` and `param_aliases` combine
When running `jks run start -a smoke -p e2e=false -p EXTRA=1`:
1. Each `-a/--alias` bundle expands in order (job aliases override profile aliases, which override `config.yaml` aliases; later `-a` flags override earlier ones).
2. Explicit `-p/--param key=value` flags override values from aliases.
3. All keys resolve through `param_aliases` for the target job (unknown keys stay as-is so raw Jenkins parameter names always work).
4. Effective parameter values are computed by merging the expanded map onto the job's live Jenkins defaults.
5. The effective parameter map is validated against Jenkins' live `parameterDefinitions` (R15) and checked against `protected_params` and `protected_branches` (S2) **before** sending the request.

An alias can never bypass parameter validation or safety guards.

## 6. Authentication & Credential Storage

`jks` accesses tokens through a narrow `CredentialStore` interface so additional backends plug in cleanly in v2 without touching CLI or HTTP code.

### v1: Origin-bound user credentials file (`~/.config/jks/credentials.yaml`)
- Stored outside any project repository at `~/.config/jks/credentials.yaml` (mode `0600`, overridable via `JKS_CREDENTIALS`).
- **Origin binding:** Each credential entry records the exact `origin` (`scheme://host[:port]`) it was created for. If `profiles/<name>.yaml`'s `url` has a different origin, `jks` refuses to send the token and exits `11`.
- **Permission & location checks on load:**
  - On macOS/Linux (POSIX): refuses to read if permissions are looser than `0600`. *(Windows ACL enforcement lands in v1.1.)*
  - Fast filesystem check (no `git` subprocess on every call): refuses if any parent directory below `$HOME` contains a `.git` directory/file (preventing repo-local credential files). `auth login` additionally refuses if the path is git-tracked.
- **First run & headless setup:**
  - Interactive: `jks auth login [-P <name>]` can create a new profile in `profiles/<name>.yaml` if none exists (prompting URL and username), prints/opens `<url>/me/security/` (verified on Jenkins 2.580.3 LTS; `/me/configure` returns 404), reads the API token via `System.console().readPassword()` (never CLI args; Mordant's `prompt(hideInput = true)` echoed under native-image in Phase 0), verifies it against `/whoAmI/api/json`, and writes `credentials.yaml` (`0600`) with the verified `origin`. `jks` never handles passwords or session cookies.
  - Headless: users can write `~/.config/jks/credentials.yaml` (`0600`) directly.

### Planned v2 backends (same `CredentialStore` interface)
- **External token helper (`token_cmd`):** Invoke a configured command (e.g. 1Password `op`, `pass`, or a private user script) that prints the token on stdout.
- **OS Credential Store:** macOS Keychain (`security`), Linux Secret Service (`secret-tool`), and Windows Credential Manager.

### Agent token isolation — honest boundary
- Keeping origin-bound tokens in `~/.config/jks/credentials.yaml` (`0600`) keeps them out of repositories, `config.yaml`, `profiles/*.yaml`, `*.aliases.yaml`, `.env` files, shell history, logs, and default agent context.
- **Sandbox nuance:** A `jks` process inside a workspace sandbox that blocks `~/.config/jks/` cannot read `credentials.yaml` either. Isolation holds when an agent's file-reading tools stay workspace-sandboxed while `jks` runs with user-approved access outside that sandbox.
- Against an **unsandboxed** shell running as the same OS user, any process running as that user can read `0600` files, edit profile files, or allocate a PTY. Effective protection there comes from Jenkins permissions, origin binding, workflow discipline (S4), and v2 Touch-ID/Keychain helpers.

## 7. Requirements

Priority: **M** Must, **S** Should (may slip without blocking the milestone), **L** Later.
Milestone: **M1** Read/Watch/Save, **M2** Trigger/Aliases/Guards, **v1.1** Windows, **v2** Later.

### Profiles, discovery & inspection
| ID | Pri | MS | Requirement | Accepted when |
|---|---|---|---|---|
| R1 | M | M1 | Canonical run IDs (`<job>:<child>#<n>`, `<job>:<child>#q<id>`, `<job>#<n>`, optional `<profile>@` prefix) work consistently across every run command. | Any run ID printed by `run list` or `run start` is accepted unchanged by `run view/watch/log/params/artifacts/download/save`. |
| R2 | M | M1 | Branch runs include associated change-request / MR / PR job runs when present in the multibranch project. | Listing runs for a branch with an active MR/PR job shows runs from both jobs. |
| R3 | M | M1 | `run list` supports inferred-target default, `--mine` (Section 3 definition), and `--all` (all branches of target job), newest first with state and linked downstream runs. | With `--mine`, a run started in the UI and the downstream run it triggered both appear without naming either. |
| R4 | M | M1 | Queued runs are reported as `queued` (`#q<id>`) and never confused with the previous completed build. Expired queue items exit `14` with a clear hint. | Listing or watching right after a trigger shows `queued`, not the earlier run's result. |
| R23 | M | M1 | Multiple named profiles in `profiles/<name>.yaml` (+ optional `<name>.aliases.yaml`) inheriting shared defaults from `config.yaml`. | Switching `-P` targets a different Jenkins instance, origin-bound token, aliases, and safety rules with zero cross-contamination. |
| R24 | S | M1 | Git context inference for profile, job (`repo_match` glob on normalized remote URL), and local git branch name (warning if `@{u}` differs; `--upstream` opt-in). | Inside a mapped git repo, commands infer profile, job, and local branch; >1 match or conflicting positional+flag exits `10`. |
| R27 | M | M1 | `run params <run>` fetches actual parameters from `ParametersAction`, supporting `--diff` (non-default only) and `--yaml` (ready-to-paste `aliases:` block), omitting `PasswordParameterValue` and warning on stderr to review string params for secrets. | Output matches Jenkins' `ParametersAction` and never emits `PasswordParameterValue`. |
| R29 | M | M1 | `jks api <path>` performs `GET` requests against allowlisted read endpoints (`.../api/json`, `.../api/xml`, `.../wfapi/...`, `.../consoleText`, `.../logText/...`, `.../testReport/...`, `.../artifact/...`, `/queue/...`, `/whoAmI/...`), refusing full URLs, `..` traversal, and `/build*` paths, and scoping job paths to configured jobs unless `allow_unrestricted_api: true`. | Returns raw response body with exit `0` on 2xx, `10` on disallowed/invalid path, `11`/`12`/`14`/`15` on HTTP/network errors. |

### Following, reading & archiving
| ID | Pri | MS | Requirement | Accepted when |
|---|---|---|---|---|
| R5 | M | M1 | `run watch <run>` waits until completion (or `--timeout`, exit `7`) and reports result via status line and Section 4 exit code. | Distinct exit codes `0`–`7` and `10`–`15`; crashes never return `0`–`5`. |
| R6 | S | M1 | Watching a build detects downstream runs it triggered and reports their results. If the parent waited for a downstream run, `run watch` reports it; detached fire-and-forget downstream runs are reported as discovered (not awaited forever). | Output names downstream run IDs and results. |
| R22 | M | M1 | `run watch` with no `<run>` monitors all active (`queued`/`running`) runs in the `--mine` set, reporting each as it completes, exiting `6` if nothing is active, and using Section 4 precedence otherwise. | Two active builds → reports both and exits after the second; zero active builds → exits `6`. |
| R7 | M | M1 | `run log <run>` prints full console log, `--tail N`, or writes to a file; `--downstream` includes triggered runs. | Saved console file matches Jenkins `consoleText` byte-for-byte. |
| R8 | M | M1 | `run view <run>` displays stage summary via `wfapi/describe`, degrading gracefully with a warning if the Stage View plugin is absent (HTTP 404). | Matches `wfapi/describe` when installed; missing plugin does not crash `run view`. |
| R9 | S | M1 | Per stage, parse executor/node wait time from console log timestamps (since `wfapi/describe` does not separate wait from `durationMillis`), degrading cleanly (`null`/omitted) when logs lack timestamps. | On a timestamped log with a known node wait, reported wait matches within a few seconds; untimestamped logs degrade cleanly. |
| R10 | M | M1 | `run artifacts` / `run download` list and download artifacts (all or glob-filtered). | Downloaded files are byte-identical to Jenkins artifacts; path traversal outside target dir is rejected. |
| R11 | S | M1 | Display test report summary (passed, failed, skipped, suite breakdown), degrading gracefully when absent. | Counts match Jenkins `testReport/api/json`. |
| R12 | M | M1 | `run save <run> <dir>` archives parent and downstream runs into the fixed, Windows-safe layout of Section 9. Refuses an in-progress run unless `--partial` is passed. | Re-running `run save` on a completed run is idempotent and leaves valid files. |
| R13 | S | M1 | `run watch --save <dir>` saves completed run(s) immediately (multi-run saves into `<dir>/<job-slug>-<child-slug>-<number>/`). | Matches `run save` layout. |

### Triggering builds & aliases
| ID | Pri | MS | Requirement | Accepted when |
|---|---|---|---|---|
| R14 | M | M2 | `job params` lists `parameterDefinitions` (type, choices, default, configured `param_aliases`). Reports clearly when an unbuilt branch has none yet. | Output matches Jenkins' parameter definitions for that target. |
| R15 | M | M2 | `run start` expands `aliases` and `param_aliases`, merges onto live Jenkins defaults, and rejects unknown parameter names (exit `10`, noting that a newly added Jenkinsfile param requires one build to register) or invalid values when Jenkins exposes a non-empty `choices` list. On an unbuilt branch with no `parameterDefinitions` yet: bare `run start` (no `-a`/`-p`) is allowed (subject to `protected_branches`, warning on stderr that `protected_params` cannot be checked); parameterized `run start` exits `10` with a clear hint. | Misspelt param or invalid choice starts nothing; bare first build works with warning; parameterized first build fails cleanly. |
| R28 | M | M2 | When a branch has an active change-request / MR / PR job (verified for GitLab Branch Source and GitHub Branch Source in v1), `run start` targets that job by default unless `--branch-job` is passed. | On a branch with an open MR/PR, `jks run start` starts the MR/PR job; `--branch-job` starts the branch job. |
| R16 | M | M2 | `run start` polls the queue item up to `--queue-timeout` (default `30s`) for a build number: prints `<job>:<child>#<n>` if assigned, `<job>:<child>#q<id>` (exit `0`) if still queued after timeout (handable directly to `run watch`), or exits `5` if cancelled. | Never hangs indefinitely when concurrent builds are disabled; `run start` → `run watch` tracks the exact run. |
| R25 | M | M2 | `param_aliases` and `aliases` configurable in `config.yaml`, `profiles/<name>.yaml`, and `profiles/<name>.aliases.yaml`; inspectable via `alias list` / `alias show`. | `-a/--alias` and `-p/--param` expand identically in `--dry-run` and real triggers, subject to R15 and S2. |
| R17 | L | v2 | `run abort <run>` stops an active build (restricted to user-started builds by default). | Aborts the specified run and confirms status. |

### Agent usability & developer experience
| ID | Pri | MS | Requirement | Accepted when |
|---|---|---|---|---|
| R18 | M | M1 | No command prompts interactively except `auth login` and protected-build confirmation when `require_tty_for_protected: true`. | Read commands and normal `run start` run cleanly with no TTY; protected `run start` exits `13` without hanging when no TTY is attached. |
| R19 | M | M1 | Every read command supports `--json` on stdout with `"schema_version": 1`, stable documented field names (including `"profile"` on run objects), and errors on stderr. | Valid JSON on stdout; non-empty error on stderr on failure. |
| R20 | M | M1 | Concurrent invocations are safe (atomic temp-file + rename writes, no shared mutable state corruption). | Two simultaneous `run save` or `run watch` processes produce no corrupted files. |
| R21 | S | M2 | Companion agent skill (`SKILL.md`) documenting commands, `--json` fields, exit codes, `jks api`, polling discipline, and S4. | Published alongside v1 after live verification. |
| R26 | S | M1/M2 | Internal fluent Kotlin DSL for test scenarios (`givenJenkins { ... }` in M1) and internal trigger builders (added and polished in M2; no unused M2 stubs in M1). Internal only — no public API compatibility promise. | Compiles as valid idiomatic Kotlin; test fixtures conform to real spike-verified Jenkins JSON shapes. |

## 8. Safety

| ID | Requirement |
|---|---|
| S1 | Tokens live only in `~/.config/jks/credentials.yaml` (`0600`, outside project git repos, bound to an exact `origin`) or a v2 `CredentialStore`. Never stored in `config.yaml`, `profiles/*.yaml`, `*.aliases.yaml`, env vars, CLI args, logs, or error output. Sent only over HTTPS to the bound origin — except plain HTTP when `allow_insecure_localhost: true` is set in `profiles/<name>.yaml` **and** the target host resolves to a loopback address (`127.0.0.1` or `::1`). HTTP redirects are followed up to 5 hops with **`Authorization` and cookies stripped on any origin change**, so presigned external artifact stores work safely. |
| S2 | `protected_branches` patterns and `protected_params` parameter names are **union-additive** across `config.yaml` and `profiles/<name>.yaml` (a profile cannot clear shared protections); for the same parameter defined at two levels, **`safe_values` are intersected** (a profile can only tighten, never widen, allowed values). `run start` checks **effective** parameter values (explicit + alias + live Jenkins defaults) and refuses (exit `13`) if any parameter falls outside `safe_values` or if the branch matches `protected_branches`, unless `--allow-protected` is passed. For MR/PR jobs (GitLab/GitHub Branch Source in v1), `protected_branches` matches the **source branch** (never blocking merely because the target is `develop`/`main`); on unsupported plugins where source branch is unknown, `jks` warns and requires `--allow-protected` (or `--branch-job`). On an unbuilt branch with no `parameterDefinitions`, bare `run start` checks `protected_branches` only and warns that `protected_params` cannot be verified. When `require_tty_for_protected: true` (default), `--allow-protected` requires interactive TTY confirmation (a practical friction guardrail, exiting `13` without a TTY). |
| S3 | When `allow_unlisted_jobs: false`, only configured jobs with `triggerable: true` (default) can be started. `--dry-run` prints the resolved profile, URL, target, and full effective parameter map, sends no write request, and exits `13` if S2/S3 would refuse (or `10` if R15 fails). |
| S4 | An AI agent starts a build only when the user explicitly asked for it. Enforced by workflow convention, documented in `SKILL.md` (R21), and backed by the `require_tty_for_protected: true` guardrail (S2). |
| S5 | Read commands (`auth status`, `profile list`, `job *`, `run list/view/watch/log/params/artifacts/download/save`, `alias *`) and `jks api` send only `GET` requests to allowlisted read paths (explicitly refusing `/build*` trigger endpoints). |
| S6 | Gentle API usage: batch `tree=` queries when listing, and enforce a minimum poll interval during `run watch` (default 20 s, safe floor). |

## 9. Saved Run Layout (`run save`)

Deterministic, **Windows-safe** directory layout (no raw run IDs containing `:` are used as file/folder names; raw Jenkins API payloads are kept separate from derived summaries). **Slug rule:** replace characters outside `[a-zA-Z0-9._-]` with `_`; whenever sanitization changes the string, append `-<first 6 hex chars of SHA-256 of the original string>` so names like `feature/x` and `feature-x` can never collide.

```text
<target-dir>/
  metadata.json               # schema_version, profile, run_id, url, result, timestamps, params, downstream IDs
  summary.json                # derived stage timings, node-wait breakdown (or null), test counts
  console.txt                 # raw consoleText (byte-for-byte)
  wfapi.json                  # raw wfapi/describe response (present if plugin installed)
  test-report.json            # raw testReport/api/json response (present if available)
  artifacts/                  # archived build artifacts (relative paths validated against traversal)
  downstream/
    <job-slug>-<number>/
      metadata.json
      summary.json
      console.txt
      wfapi.json
      test-report.json
      artifacts/
```

## 10. Technology Stack (Verified by Phase 0)

**Status: Chosen** — verified by Phase 0 Stack Gates 1–3 on macOS arm64 and Linux (`spike/stack-gates.md`) and containerized Jenkins `2.580.3` LTS (`spike/jenkins-api.md`).

| Layer | Choice | Rationale |
|---|---|---|
| Language & build | **Kotlin `2.4.21` on JVM**, compiled to native binaries with **GraalVM CE 25 Native Image** (`gradle 9.9.4`) | Maintainable by the owner; fast dev/test loop on JVM; standalone native binaries (~33 MiB macOS, ~44 MiB Linux; 5–11 ms warm startup; no Java needed). |
| JDK / GraalVM baseline | **GraalVM CE 25 LTS** (patched: `25.0.2+` / `25.4.4.1.1+`, GPLv2+CPE) | Verified on macOS arm64 and Linux (`ghcr.io/graalvm/native-image-community:25`). |
| CLI & terminal UI | **Clikt + Mordant** (plus **`System.console().readPassword()`** for hidden token prompts) | `gh`/`glab`-style subcommands, zsh/bash/fish completions, TTY tables; `System.console()` avoids Mordant echo under native-image. |
| HTTP client | **Ktor Client** (`ktor-client-java` + `ktor-client-mock`, `slf4j-nop`) | Idiomatic Kotlin HTTP API; `MockEngine` for offline tests; manual redirect loop strips auth on origin change (S1); custom PEM `SSLContext` verified for private CAs. |
| Serialization & config | **`kotlinx.serialization`** (JSON + YAML via `kaml`) | Compile-time serialization with minimal reflection for GraalVM. |
| Filesystem | **`okio`** / `java.nio.file` | Safe path-traversal checks and streaming artifact downloads. |
| OS interop | Thin **`ProcessRunner`** interface (`ProcessBuilder`) | Narrow testable boundary for `git` context inference (and v2 `token_cmd` / Keychain). |

### Supported Jenkins & Testing Strategy
- **Supported Jenkins:** Current Jenkins LTS; multibranch Pipeline (GitLab Branch Source and GitHub Branch Source verified in v1) and standalone Pipeline jobs (freestyle best-effort); graceful degradation when Stage View (`wfapi`), console timestamps, or test reports are absent.
- **Test environment:** Local containerized Jenkins (`docker compose` with Pipeline, Stage View, Timestamper, and JUnit plugins) used for the spike and repeatable contract tests. Any real-instance response shapes inspected locally during development stay outside git history and are replaced with neutral, generic/container-generated fixtures before OSS release.
- **Offline tests:** Fast unit/integration tests using `ktor-client-mock` (`MockEngine`) + the internal `givenJenkins { ... }` DSL, validated against real spike-captured JSON shapes.
- **Internal fluent Kotlin DSL (valid Kotlin):**
  ```kotlin
  // Milestone 1 — offline test scenario DSL
  givenJenkins("https://jenkins.example.com") {
      job("Platform/CI-Service-A") {
          child("feature/my-branch") {
              param("TEST_FILTER", choices = listOf("ALL", "SMOKE"), default = "ALL")
              run(14, result = SUCCESS, user = "jdoe") {
                  stage("Build", duration = 2.minutes, wait = 45.seconds)
                  downstream("Platform/Test/Service-A-E2E", number = 3899, result = FAILURE)
                  artifact("reports/output.xml", "<report/>")
              }
          }
      }
  }

  // Milestone 2 — internal fluent trigger spec (added in M2)
  val spec = buildSpec("service-a") {
      on("feature/my-branch")
      alias("smoke")
      param("e2e", false)
      watch(every = 20.seconds)
      saveTo("runs/smoke-1")
  }
  ```

### Release packaging & installation
- **Releases:** Standalone native binaries built on OS-native CI runners (v1: macOS arm64/x64, Linux x64/arm64; v1.1: Windows x64). No Java runtime required.
- **Install path (macOS Gatekeeper note):** Distribute via a Homebrew tap (`brew install ...`) or release tarball (documenting `xattr -d com.apple.quarantine` on macOS until Apple Developer signing/notarization is configured).
- **Local development:** Standard Gradle JVM build/test loop, with native-image builds verified in CI and before releases.

## 11. Pre-Build Spike (Stack + Jenkins API)

**Evidence-gated Phase 0 spike** (no arbitrary clock — Phase 0 exits only when each gate's commands and outputs are recorded in the repo under `spike/`).

### Stack gates (explicit pass/fail + fallbacks)
1. **Gate 1 — Native build & end-to-end exercise on macOS arm64 AND Linux x64 (Docker/CI):**
   - **Pass:** Compiles a native binary with Clikt + Mordant + Ktor (`ktor-client-java`) + `kotlinx.serialization` + `kaml` + `okio`; on **both** macOS and Linux, the compiled binary actually executes (1) a YAML config parse via `kaml`, (2) a JSON decode via `kotlinx.serialization`, (3) an HTTPS GET via Ktor, and (4) an interactive hidden TTY prompt; `jks --version` starts in **< 200 ms**; zero runtime reflection errors.
   - **Fallback on fail:** Swap only the failing library (`kaml` → TOML/JSON, `ktor-client-java` → JDK `HttpClient`, Mordant prompt → `System.console().readPassword()`). If GraalVM itself blocks reliable macOS+Linux native builds, owner chooses between **Kotlin/Native** (keeps Kotlin) or **Go**.
2. **Gate 2 — Private-CA TLS on macOS arm64 AND Linux x64:**
   - **Pass:** Native binary completes HTTPS GET against a local private-CA server on **both** OSes using **`tls_trust: /path/to/ca.pem`** (required pass!) AND tests **`tls_trust: system`** (if `system` fails under native-image while `ca.pem` works cleanly, Gate 2 passes and `tls_trust: /path/to/ca.pem` becomes the documented corporate-CA method).
   - **Fallback on fail:** If custom PEM `SSLContext` fails under GraalVM native-image, owner chooses between **Kotlin/Native** or **Go**.
3. **Gate 3 — GraalVM edition, licensing & credentials:**
   - **Pass:** Confirm a patched LTS GraalVM edition (never `.0`) with an active release cadence and compatible build license, and verify `0600` `credentials.yaml` read/write + origin check.
   - **Fallback on fail:** Pin JDK 21 LTS GraalVM CE if JDK 25 lacks a patched CE release, or evaluate **Kotlin/Native** / **Go**.

### Jenkins API checks (containerized Jenkins + manual checks where needed)
Phase 0 stack gates + containerized Jenkins checks (items 1–4, 6–10) gate Milestone 1 start; item 5 (MR/PR metadata from a Git host) may complete alongside early Milestone 1 and gates R2/R28 implementation.

1. **CSRF crumbs with API tokens:** Whether POSTing `/build` or `/buildWithParameters` with an API token skips crumbs.
2. **Token UI page path:** Confirm exact path on current Jenkins LTS (used by `auth login`).
3. **Causes:** Exact JSON for `UserIdCause`, SCM/webhook causes, Replay causes, and downstream `UpstreamCause` (including URL-encoded branch names).
4. **Queue → build transition:** Polling `/queue/item/<id>/api/json` for `executable.number`, `why`, `cancelled`, coalescing, and retention window before 404.
5. **Change-request / MR / PR jobs:** How GitLab Branch Source and GitHub Branch Source expose source branch metadata for `MR-*`/`PR-*` jobs (gates R2, R28, and S2 on MRs).
6. **Console timestamps & stage API:** Confirm console timestamp format from Timestamper plugin for R9 node-wait parsing (already confirmed `wfapi/describe` does not isolate node wait).
7. **Parameter definitions & `ParametersAction`:** Exact JSON across string, boolean, choice, text, and password parameter types, dynamic/Active Choice plugins, and empty `parameterDefinitions` on an unbuilt branch.
8. **Job/folder special characters:** Confirm whether Jenkins allows `:`, `@`, or `#` in folder/job names.
9. **Proxy, path prefix & redirects:** Confirm `HTTPS_PROXY`/`NO_PROXY` handling, Jenkins served under a URL path prefix (e.g. `https://host/jenkins`), artifact download redirects (S1), and `tree=` batch listing (S6).
10. **GET side effects:** Verify that Jenkins read endpoints in R29's allowlist have no mutating side effects and that remote-trigger GET endpoints (`/build*`) are blocked by R29.

## 12. Milestones & Settled Decisions

### Delivery milestones
- **Phase 0 (Spike):** Pass Stack Gates 1–3 (macOS + Linux) + Jenkins API checks in Section 11; lock in stack, GraalVM edition, and golden JSON shapes.
- **Milestone 1 (Read, Watch, Save — v1 slice 1):** `auth`, `profile`, `completion`, `api`, `run list/view/watch/log/params/artifacts/download/save`, origin-bound `0600` `credentials.yaml`, internal `givenJenkins` test DSL. *(Should items R6, R9, R11, R13, R24 may slip to M2 if needed without blocking M1.)*
- **Milestone 2 (Trigger, Aliases, Guards — v1 complete):** `job list/params`, `alias list/show`, `run start` (`-a`/`-p`/`--dry-run`/`--branch-job`/`--queue-timeout`/`--allow-protected`), S2/S3 guards, internal trigger DSL, companion agent skill (`SKILL.md`).
- **v1.1:** Windows native binary, PowerShell completion, Windows credential file ACL checks.
- **v2:** `run abort`, `run replay`, `run compare`, `token_cmd`, OS Keychain / Secret Service / Credential Manager backends.

### Settled decisions
| Topic | Decision |
|---|---|
| Repository, binary & license | Repo `jkscli`, binary **`jks`**, **MIT** license. |
| Distribution | Releases ship **native binaries only** (macOS + Linux in v1, Windows in v1.1); JAR is dev/local only. |
| Config & credentials | YAML split into `config.yaml` (shared), `profiles/<name>.yaml` (URL/jobs/safety), optional `profiles/<name>.aliases.yaml` (agent-editable aliases), and `0600` `credentials.yaml` (origin-bound tokens). |
| Run IDs & targets | Strict parse order: last `#`, first `:`, then `@` in job part; `:` separates job from decoded Jenkins child job name; target commands never split on `#`. |
| Git branch inference | Local branch name by default (warns if `@{u}` differs; `--upstream` opt-in). |
| MR builds & S2 | `run start` defaults to MR/PR job (GitLab/GitHub Branch Source in v1; `--branch-job` opt-out); S2 is union-additive, checks effective params + MR source branch (refuses if unknown). |
| Unbuilt branch first run | Bare `run start` allowed (checks `protected_branches`, warns `protected_params` unavailable); parameterized `run start` exits `10` with hint. |
| Aliases & escape hatch | `aliases` + `param_aliases` (`-a/--alias`, `-p/--param`); read-only `jks api <path>` escape hatch in M1. |
| Exit codes | `0`–`5` Jenkins outcomes, `6` nothing to watch, `7` timeout, `10`–`15` CLI/auth/safety/404/error (crashes never exit `0`–`5`). |
| GraalVM / JDK baseline | Latest patched LTS GraalVM (never `.0`); concrete pass/fail gates + Go fallback in Phase 0. |
| Kotlin DSL | Internal-only (no public API promise); `givenJenkins` test DSL in M1, trigger DSL added in M2 (no dead M2 stubs in M1). |
