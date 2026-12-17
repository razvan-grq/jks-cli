# Domain: `TRIGGER` — Jobs, Aliases, `run start` & Safety Guards (`0.2`)

All specs in this domain target **`0.2.0`** (Milestone 2: Trigger, Aliases, Guards & MR/PR).

### Alias & Parameter Resolution Precedence (`TRIGGER-02`)
When running `jks run start -a smoke -p e2e=false -p EXTRA=1`:
1. Expand `-a/--alias` bundles in order (job aliases > profile aliases > `config.yaml` aliases; `<name>.aliases.yaml` > inline `profiles/<name>.yaml`; later `-a` > earlier `-a`).
2. Apply explicit `-p/--param key=value` overrides.
3. Resolve all keys through the target job's `param_aliases` (unmapped keys stay as-is).
4. Merge onto live Jenkins default values from `parameterDefinitions` to produce the **effective** parameter map.
5. Validate schema (`TRIGGER-03`) and evaluate safety guards (`TRIGGER-06`, `TRIGGER-07`) **before** sending any write request.

---

### TRIGGER-01 — `job list` and `job params`
- **Axes:** `contract` | `0.2` | `must` | `planned`
- **Rule:** `jks job list` lists configured jobs (alias, Jenkins path, `repo_match`, `triggerable`). `jks job params [target] [-j J] [-b B] [--upstream]` fetches live `parameterDefinitions` (name, type, choices, default, description, configured `param_aliases`) and reports clearly when an unbuilt branch has no registered `parameterDefinitions` yet.
- **Done when:** Output matches Jenkins `parameterDefinitions` across string, boolean, choice, text, and password types; unbuilt branches print a clear message instead of crashing.
- **Verified by:** *(planned for `0.2`)*

### TRIGGER-02 — `alias list` / `alias show` & deterministic expansion
- **Axes:** `contract` | `0.2` | `must` | `planned`
- **Rule:** `jks alias list [-j job]` lists available `param_aliases` and `aliases` bundles across `config.yaml`, `profiles/<name>.yaml`, and `profiles/<name>.aliases.yaml`. `jks alias show <name> [-j job]` prints the exact expanded key-value map. Expansion is identical in `alias show`, `run start --dry-run`, and real `run start`.
- **Done when:** Precedence rules hold across all 3 config layers and unknown alias names exit `10`.
- **Verified by:** *(planned for `0.2`)*

### TRIGGER-03 — Pre-flight parameter validation (`run start`)
- **Axes:** `invariant` | `0.2` | `must` | `planned`
- **Rule:** Before posting to Jenkins, `run start` validates the effective parameter map against Jenkins' live `parameterDefinitions`:
  - Rejects unknown parameter names (exit `10`, noting that a newly added Jenkinsfile parameter requires one build to register).
  - Rejects values not present in a non-empty `choices` list (exit `10`).
  - Uses `POST /buildWithParameters` when the job has `parameterDefinitions` and `POST /build` when unparameterized (Jenkins `2.580.3` returns `400` on `POST /build` for parameterized jobs).
  - On an unbuilt branch with no `parameterDefinitions` yet: bare `run start` (no `-a`/`-p`) is allowed (subject to `protected_branches`, warning on stderr that `protected_params` cannot be verified); parameterized `run start` exits `10` with a clear hint.
- **Done when:** Misspelt parameter or invalid choice sends zero `POST` requests and exits `10`; unbuilt branch bare vs parameterized rules pass tests.
- **Verified by:** *(planned for `0.2`)*

### TRIGGER-04 — Default MR/PR job targeting (`--branch-job` opt-out)
- **Axes:** `contract` | `0.2` | `must` | `planned`
- **Rule:** When a branch has an active change-request / MR / PR job (verified for GitLab Branch Source and GitHub Branch Source), `run start` targets that job by default unless `--branch-job` is passed.
- **Done when:** On a branch with an open MR/PR, `jks run start` targets the MR/PR job and `--branch-job` targets the branch job.
- **Verified by:** *(planned for `0.2`, gated on real GitLab/GitHub Branch Source fixture verification)*

### TRIGGER-05 — Queue-to-build handoff (`--queue-timeout`, `--watch`, `--save`)
- **Axes:** `contract` | `0.2` | `must` | `planned`
- **Rule:** After `POST` returns `201 Created` with a `Location` queue URL, `run start` polls `/queue/item/<id>/api/json` up to `--queue-timeout` (default `30s`):
  - Prints canonical `<job>[:<child>]#<n>` if assigned a build number.
  - Prints `<job>[:<child>]#q<id>` and exits `0` if still queued after `--queue-timeout` (handable directly to `run watch`).
  - Exits `5` if cancelled in queue.
  - Supports `--watch` and `--save <dir>` seamlessly on the triggered run.
- **Done when:** Never hangs when concurrent builds are disabled; `run start` → `run watch` tracks the exact triggered run.
- **Verified by:** *(planned for `0.2`)*

### TRIGGER-06 — Protected branch & parameter safety guards (`--allow-protected`)
- **Axes:** `invariant` | `0.2` | `must` | `planned`
- **Rule:** Using the union/intersection rules of `CONFIG-06`, `run start` checks **effective** parameter values (explicit + alias + live Jenkins defaults) and the target branch:
  - Refuses (exit `13`) if any protected parameter falls outside its `safe_values` or if the branch matches `protected_branches`, unless `--allow-protected` is passed.
  - For MR/PR jobs, `protected_branches` matches the **source branch** (never blocking merely because the MR targets `main`/`develop`). On unsupported plugins where source branch is unknown, warns and requires `--allow-protected` (or `--branch-job`).
  - When `require_tty_for_protected: true` (default), `--allow-protected` requires interactive TTY confirmation (exiting `13` without a TTY).
- **Done when:** Protected branch/param triggers exit `13` without override or without TTY when required; MR source-branch check works cleanly.
- **Verified by:** *(planned for `0.2`)*

### TRIGGER-07 — Job triggerability allowlist & `--dry-run` parity
- **Axes:** `invariant` | `0.2` | `must` | `planned`
- **Rule:** When `allow_unlisted_jobs: false` (default), only configured jobs with `triggerable: true` (default) may be started (exit `13` otherwise). `--dry-run` prints the resolved profile, URL, target, and full effective parameter map, sends **zero write requests**, and exits `13` if `TRIGGER-06`/`TRIGGER-07` would refuse (or `10` if `TRIGGER-03` fails).
- **Done when:** `triggerable: false` and unlisted jobs exit `13`; `--dry-run` sends zero `POST` requests and mirrors exact exit codes.
- **Verified by:** *(planned for `0.2`)*

### TRIGGER-08 — Explicit human-consent workflow rule for AI agents
- **Axes:** `contract` | `0.2` | `must` | `planned`
- **Rule:** An AI agent starts a Jenkins build only when the user explicitly asked for it. Documented prominently in `SKILL.md` (`CLI-05`) and backed mechanically by `require_tty_for_protected: true` (`TRIGGER-06`).
- **Done when:** Documented in companion `SKILL.md` and enforced via `TRIGGER-06` TTY guardrail.
- **Verified by:** *(planned for `0.2`)*
