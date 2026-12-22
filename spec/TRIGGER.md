# Domain: `TRIGGER` — Jobs, Aliases, `run start` & Safety Guards (`0.2`)

All specs in this domain target **`0.2.0`** (Milestone 2: Trigger, Aliases, Guards & MR/PR).

### Alias & Parameter Resolution Precedence (`TRIGGER-02`)
When running `jnks run start -a smoke -p e2e=false -p EXTRA=1`:
1. Expand `-a/--alias` bundles in order (job aliases > profile aliases > `config.yaml` aliases; `<name>.aliases.yaml` > inline `profiles/<name>.yaml`; later `-a` > earlier `-a`).
2. Apply explicit `-p/--param key=value` overrides.
3. Resolve all keys through the target job's `param_aliases` (unmapped keys stay as-is).
4. Merge onto live Jenkins default values from `parameterDefinitions` to produce the **effective** parameter map.
5. Validate schema (`TRIGGER-03`) and evaluate safety guards (`TRIGGER-06`, `TRIGGER-07`) **before** sending any write request.

---

### TRIGGER-01 — `job list` and `job params`
- **Axes:** `contract` | `0.2` | `must` | `verified-live`
- **Rule:** `jnks job list` lists configured jobs (alias, Jenkins path, `repo_match`, `triggerable`). `jnks job params [target] [-j J] [-b B] [--upstream]` fetches live `parameterDefinitions` (name, type, choices, default, description, configured `param_aliases`) and reports clearly when an unbuilt branch has no registered `parameterDefinitions` yet.
- **Done when:** Output matches Jenkins `parameterDefinitions` across string, boolean, choice, text, and password types; unbuilt branches print a clear message instead of crashing.
- **Verified by:** `TriggerAndAliasIntegrationTest`, `TriggerAndChangeRequestTest`

### TRIGGER-02 — `alias list` / `alias show` & deterministic expansion
- **Axes:** `contract` | `0.2` | `must` | `verified-live`
- **Rule:** `jnks alias list [-j job]` lists available `param_aliases` and `aliases` bundles across `config.yaml`, `profiles/<name>.yaml`, and `profiles/<name>.aliases.yaml`. `jnks alias show <name> [-j job]` prints the exact expanded key-value map. Expansion is identical in `alias show`, `run start --dry-run`, and real `run start`.
- **Done when:** Precedence rules hold across all 3 config layers and unknown alias names exit `10`.
- **Verified by:** `TriggerEngineTest`, `TriggerAndAliasIntegrationTest`

### TRIGGER-03 — Pre-flight parameter validation (`run start`)
- **Axes:** `invariant` | `0.2` | `must` | `verified-live`
- **Rule:** Before posting to Jenkins, `run start` validates the effective parameter map against Jenkins' live `parameterDefinitions`:
  - Rejects unknown parameter names (exit `10`, noting that a newly added Jenkinsfile parameter requires one build to register).
  - Rejects values not present in a non-empty `choices` list (exit `10`).
  - Uses `POST /buildWithParameters` when the job has `parameterDefinitions` and `POST /build` when unparameterized (Jenkins `2.580.3` returns `400` on `POST /build` for parameterized jobs).
  - On an unbuilt branch with no `parameterDefinitions` yet: bare `run start` (no `-a`/`-p`) is allowed (subject to `protected_branches`, warning on stderr that `protected_params` cannot be verified); parameterized `run start` exits `10` with a clear hint.
- **Done when:** Misspelt parameter or invalid choice sends zero `POST` requests and exits `10`; unbuilt branch bare vs parameterized rules pass tests.
- **Verified by:** `TriggerEngineTest`, `TriggerAndAliasIntegrationTest`, `TriggerSafetyEdgeCaseTest`

### TRIGGER-04 — Default MR/PR job targeting (`--branch-job` opt-out)
- **Axes:** `contract` | `0.2` | `must` | `verified-test`
- **Rule:** When a branch has an active same-repo change-request / MR / PR job (requiring explicit `SCMHeadOrigin$Default` — fork PRs and PRs with missing/unknown `origin` fail closed and are never auto-targeted), `run start` targets that job by default unless `--branch-job` is passed. Note: whether live GitHub/GitLab Branch Source servers export `sourceBranch`/`originName`/`target`/`origin` over Jenkins JSON is still `[unknown]` until verified against a real GitHub/GitLab Branch Source instance; when absent, MR/PR jobs fall back to source-unknown (`TRIGGER-06`).
- **Done when:** On a branch with an open same-repo MR/PR, `jnks run start` targets the MR/PR job, `--branch-job` targets the branch job, and fork/missing-origin PRs are never auto-targeted.
- **Verified by:** `TriggerAndChangeRequestTest`, `TriggerAndAliasIntegrationTest`

### TRIGGER-05 — Queue-to-build handoff (`--queue-timeout`, `--watch`, `--save`)
- **Axes:** `contract` | `0.2` | `must` | `verified-live`
- **Rule:** Jenkins accepts build triggers with `201 Created` (new queue item) or `303 See Other` (identical trigger deduplicated to an existing queue item on live Jenkins `2.580.3`), both carrying a bound-origin anchored `/queue/item/<id>/` `Location` header under the profile's context path (never followed as a redirect; other 3xx statuses fail with exit `15`).
  - If Jenkins returns `201`/`303` with a missing, off-origin, or malformed `Location` header, `jnks` **never** requests that `Location`, exits `15`, warns on `stderr` that Jenkins accepted the build trigger, and in `--json` mode prints a `RunStartJson` object with `queue_id` (extracted best-effort only when the URI path matches `…/queue/item/<id>/` with no query/fragment/`..`, else `null`) plus `error`.
  - Immediately after trigger acceptance (and **before** any queue-handoff or watch wait), `run start` emits `Triggered <run_id> (queue_id=<id>)` to `stderr` in every output mode so `SIGINT`/`SIGTERM`/tool timeouts never lose `#q<id>`.
  - After trigger acceptance, `run start` polls `/queue/item/<id>/api/json` up to `--queue-timeout` (default `30s`; `0s` returns `#q<id>` immediately):
    - Prints canonical `<job>[:<child>]#<n>` if assigned a build number.
    - Prints `<job>[:<child>]#q<id>` and exits `0` if still queued after `--queue-timeout` (handable directly to `run watch`).
    - Exits `5` if cancelled in queue.
    - If any error occurs **after** Jenkins accepted the trigger (`201`/`303`), `run start` still prints the triggered `run_id` and `queue_id` to stdout and warns on stderr so callers do not blindly re-trigger duplicates.
    - Supports `--watch` and `--save <dir>` seamlessly on the triggered run (validating `--save <dir>` before the `POST` per `IO-04`).
- **Done when:** Never hangs when concurrent builds are disabled; `201` and `303` both hand off cleanly; refused `Location` after `201`/`303` exits `15` while warning on `stderr` and emitting JSON `queue_id`/`error`; `#q<id>` is on `stderr` before the first wait in every mode; post-trigger poll failures still report `#q<id>` on stdout; `run start` → `run watch` tracks the exact triggered run.
- **Verified by:** `TriggerAndChangeRequestTest`, `TriggerAndAliasIntegrationTest`, `TriggerSafetyEdgeCaseTest`, `TriggerLocationAndDownloadTest`

### TRIGGER-06 — Protected branch & parameter safety guards (`--allow-protected`)
- **Axes:** `invariant` | `0.2` | `must` | `verified-live`
- **Rule:** Using the union/intersection rules of `CONFIG-06`, `run start` resolves the target's **canonical** Jenkins `fullName`/`name` from `getJobDetails` (matching job paths and `protected_branches` case-insensitively because Jenkins resolves item names case-insensitively) and evaluates guards and `POST`s strictly against that canonical identity — never the raw user-typed string. Any branch job (carrying `BranchJobProperty` or belonging to a multibranch project) is **always** evaluated as `<parent>:<branch>` against `protected_branches` whether or not its parent or branch is listed in `jobs:`. It checks **effective** parameter values (explicit + alias + live Jenkins defaults, failing closed on protected parameters whose server-side default is masked or unexported):
  - Refuses (exit `13`) if any protected parameter falls outside its `safe_values` or if the canonical branch matches `protected_branches`, unless `--allow-protected` is passed.
  - `protected_branches` never inspects parameter values: on a plain job that takes its branch as a parameter (`-p BRANCH=main`), only a `protected_params` rule for that parameter blocks the trigger.
  - For MR/PR jobs, `protected_branches` matches the **source branch** (never blocking merely because the MR targets `main`/`develop`). On unsupported plugins where source branch is unknown/blank, warns and requires `--allow-protected` (or `--branch-job`).
  - When `require_tty_for_protected: true` (default), `--allow-protected` requires an interactive console (`System.console() != null`) confirmation (exiting `13` without one; note that pseudo-TTYs such as `script` provide a console).
- **Done when:** Case-variant protected branches (`MAIN`), alternate path shapes (both listed and unlisted multibranch branch jobs), masked/unexported protected param defaults, and missing-TTY `--allow-protected` all exit `13` with zero `POST`s; MR source-branch check works cleanly.
- **Verified by:** `TriggerEngineTest`, `TriggerAndAliasIntegrationTest`, `TriggerSafetyEdgeCaseTest`, `TriggerLocationAndDownloadTest`

### TRIGGER-07 — Job triggerability allowlist & `--dry-run` parity
- **Axes:** `invariant` | `0.2` | `must` | `verified-live`
- **Rule:** When `allow_unlisted_jobs: false` (default), only configured jobs with `triggerable: true` (default) may be started (exit `13` otherwise, before any trigger `POST`). `triggerable: false` on any configured job **always survives `allow_unlisted_jobs: true`** — alternate case or path shapes (`-j platform/service-a-e2e`, `-j Platform/Test -b Service-A-E2E`) resolve to the canonical Jenkins `fullName` and are still refused with exit `13`. A **multibranch project or folder container** can never be a direct trigger target (refused before any `POST` with exit `10`; callers must specify a branch/child job via `<job>:<branch>` or `-b <branch>`). `--dry-run` prints the resolved profile, URL, target, and full effective parameter map (with password values redacted), sends **zero write requests**, and exits `13` if `TRIGGER-06`/`TRIGGER-07` would refuse (or `10` if `TRIGGER-03` or container validation fails).
- **Done when:** `triggerable: false` (including via alternate paths with `allow_unlisted_jobs: true`), unlisted jobs, and multibranch/folder containers send zero `POST` requests; `--dry-run` sends zero `POST` requests, never leaks password values, and mirrors exact exit codes.
- **Verified by:** `TriggerEngineTest`, `TriggerAndAliasIntegrationTest`, `TriggerSafetyEdgeCaseTest`

### TRIGGER-08 — Explicit human-consent workflow rule for AI agents
- **Axes:** `contract` | `0.2` | `must` | `verified-test`
- **Rule:** An AI agent starts a Jenkins build only when the user explicitly asked for it. Documented prominently in `SKILL.md` (`CLI-05`) and backed mechanically by `require_tty_for_protected: true` (`TRIGGER-06`) and the read-only default release edition (`RELEASE-03`).
- **Done when:** Documented in companion `SKILL.md` and enforced via `TRIGGER-06` TTY guardrail.
- **Verified by:** `SKILL.md`, `TriggerSafetyEdgeCaseTest`, `JnksCommandTest`
