# Domain: `COMMANDS` — Run Discovery, Inspection, Watch & Parameters

### Definition of "my runs" (`--mine`)
"My runs" is the union of:
1. Runs whose `UserIdCause` matches the active profile's `user` (across configured jobs).
2. Runs on the specified or inferred branch (and its associated MR/PR job in `0.2`) — covering push/webhook-triggered runs without a `UserIdCause`.
3. Downstream runs whose `UpstreamCause` / `BuildUpstreamCause` links transitively back to any run in (1) or (2).

> **Downstream discovery scope:** Downstream runs are discovered by scanning the latest builds of jobs configured in the active profile. For a single run (`run view`, `run watch`, `run save`, `run log --downstream`), a job whose latest 10 builds all started after that run is searched up to its latest 100 builds, and a stderr warning names any job whose builds still do not reach back that far. `run list` scans `--limit` builds per job.

---

### COMMANDS-01 — `run list` modes, filtering, ordering & `--limit` cap
- **Axes:** `contract` | `0.1` | `must` | `verified-live`
- **Rule:** `jnks run list [-j job] [-b branch] [--mine | --all] [--status <state>] [--limit N]` supports:
  - Default (in mapped repo): inferred job + branch + linked downstream refs (deduplicated).
  - Default (outside mapped repo) or `--mine`: "my runs" union across configured jobs (including repo-mapped branch runs identically to `run watch`).
  - `--all`: all branches of the target job, newest first.
  `--mine` and `--all` are mutually exclusive (exit `10`). `--limit` defaults to `20` and is bounded to `1..500` (exit `10` outside range).
- **Done when:** `--mine` inside a mapped repo includes webhook-triggered branch runs + linked downstream runs; `--limit 100000` exits `10`; live multibranch `--all` and `-b` return exact runs across all 8 branches.
- **Verified by:** `CliWorkflowIntegrationTest`, `CliSecurityRegressionTest`, `spike/jenkins-api.md`

### COMMANDS-02 — Change-request / MR / PR job inclusion & `name` vs `displayName`
- **Axes:** `contract` | `0.2` | `must` | `verified-test`
- **Rule:** Branch runs (`run list` default and `--mine`) include associated change-request / MR / PR job runs when present in the multibranch project (GitLab Branch Source and GitHub Branch Source). For multibranch child jobs, canonical `runId` uses `decodePathSegment(name)` (e.g. `PR-403` / `MR-403`, or decoded branch name) rather than `displayName` — because Jenkins Branch Source sets `displayName` to the PR/MR title (which often contains `:` and `#` and breaks `runId` round-tripping). When `displayName` differs from decoded `name`, it is carried separately as an optional `title` field/column. Bare `run list` on a profile with no configured `jobs:` prints an actionable hint (`-j <path> --all`, `jnks job list`, or profile `jobs:` config).
- **Done when:** Listing runs for a branch with an active MR/PR job shows runs from both the branch job and the MR/PR job; PR/MR `runId`s round-trip cleanly into `run view`/`run log` while showing PR/MR titles separately; empty-`jobs:` profiles emit a helpful hint.
- **Verified by:** `TriggerAndChangeRequestTest`, `TriggerAndAliasIntegrationTest`, `MultibranchGoldenFixtureTest`

### COMMANDS-03 — Queued run tracking (`#q<id>`) & job-ownership verification
- **Axes:** `contract` | `0.1` | `must` | `verified-test`
- **Rule:** Active queued items appear as `queued` (`#q<id>`) and are never confused with the previous completed build. A queue entry for a multibranch project itself is a repository scan, not a build, and is never listed or picked as a run. Queries for one job match queue entries against that job alone, whether or not it is configured. Queue item attribution strips a matching `baseUrl` path prefix when present, or otherwise anchors at the first `/job/` segment — supporting reverse-proxy path prefixes (`/ci/job/...`) while preventing nested folders (`/job/Folder/job/Service`) from matching a shorter root job (`/job/Service`). `run view` and `run watch` verify that the fetched queue item's `task.url` matches the `<job>[:<child>]` named in the run ID (exiting `10` on mismatch). Expired/forgotten queue items (HTTP `404`) exit `14` with a hint to run `jnks run list`.
- **Done when:** Mismatched queue IDs exit `10`; nested-folder queue items do not misattribute; alternate proxy path prefixes match cleanly; expired queue items exit `14` with hint.
- **Verified by:** `JenkinsClientAndArchiverTest`, `CliSecurityRegressionTest`, `MultibranchGoldenFixtureTest`, `JobTargetIntegrationTest`

### COMMANDS-04 — `run view` summary with graceful plugin degradation
- **Axes:** `contract` | `0.1` | `must` | `verified-live`
- **Rule:** `jnks run view <run>` displays status, timestamps, duration, causes, stage summary (`wfapi/describe`), node-wait breakdown (`COMMANDS-05`), test report counts (`testReport/api/json`), and linked downstream runs. Missing optional plugins (`wfapi`, `testReport`, `timestamps` returning HTTP `404`) degrade gracefully (with a stderr warning for missing `wfapi`) without crashing.
- **Done when:** Installed plugins populate stages/tests/downstream; HTTP `404` on optional plugins degrades cleanly; non-404 errors propagate.
- **Verified by:** `CliWorkflowIntegrationTest`, `JenkinsClientAndArchiverTest`, `spike/jenkins-api.md`

### COMMANDS-05 — Stage node-wait parsing from Timestamper logs
- **Axes:** `compat` | `0.1` | `should` | `verified-test`
- **Rule:** Since `wfapi/describe` does not separate executor wait from `durationMillis`, `TimestampWaitParser` measures `[Pipeline] node` → `Running on <agent> in <workspace>` inside stage boundaries (`[Pipeline] { (<Stage>)`), supporting both bracketed (`[2026-12-16T...]`) and unbracketed (`2026-12-17T...  `) ISO-8601 prefixes. Avoids `Still waiting...` (15 s lag) and app-log false positives; degrades to `null` when timestamps are absent or parallel branches are ambiguous. Skips `/timestamps/` when raw `consoleText` already carries timestamps. `run view` never downloads a console log over 16 MiB for this: it reads the log size first (or stops at the limit when Jenkins does not report one), leaves node waits out and warns on stderr and in JSON `warnings`. `run save` still measures logs of any size from the saved file.
- **Done when:** Known wait durations match to the millisecond; untimestamped logs degrade to `null`; bracketed logs skip extra `/timestamps/` HTTP calls; `run view` on a 300 MiB log never requests `consoleText`.
- **Verified by:** `TimestampWaitParserTest`, `JenkinsClientAndArchiverTest`, `LargeConsoleLogIntegrationTest`

### COMMANDS-06 — `run watch` (single & multi-run), downstream reporting & timeout clamping
- **Axes:** `contract` | `0.1` | `must` | `verified-test`
- **Rule:** `jnks run watch [run] [--save <dir>] [--interval 20s] [--timeout <dur>]` watches one explicit run or (with no arg) all active (`queued`/`running`) runs in `--mine` in a single shared poll loop; `-j/--job` selects runs by job instead (`COMMANDS-12`). There is **no default timeout** (interactive users wait until completion; `SKILL.md` instructs AI agents to pass `--timeout`). Upon completion, `run watch` reports discovered downstream runs and their results (detached fire-and-forget downstream runs are reported as discovered and never awaited forever), and saves immediately if `--save` is passed. Exits `6` if nothing is active; exits `7` on `--timeout`. Each sleep is clamped to remaining time before deadline (`minOf(interval, remaining)`). Duration parsing uses exact arithmetic (overflows exit `10`) and deadline addition saturates at `Long.MAX_VALUE`.
- **Done when:** Distinct exit codes `0`–`7` and `10`–`15` match `CLI-01`; `--timeout 1s --interval 10m` sleeps at most `1s`; huge durations exit `10`; downstream runs are reported on completion.
- **Verified by:** `CliWorkflowIntegrationTest`, `CliSecurityRegressionTest`, `DegradedJenkinsIntegrationTest`, `DurationParserTest`

### COMMANDS-07 — Strict error propagation, per-run watch isolation & terminal status safety
- **Axes:** `ops` | `0.1` | `must` | `verified-test`
- **Rule:** Only the three documented optional-plugin `404`s (`wfapi`, `testReport`, `timestamps`) are silently degraded; explicit `-j`/`-b` `404` exits `14`; a configured profile job returning `404` during `--mine`/`watch` scans emits a stderr warning; and queue/console auth/server errors (`401`/`403`/`5xx`) always propagate. The `status` dashboard is the one scan that skips a configured job failing with `403`/`5xx`, or an unreadable current stage, with a warning (`COMMANDS-11`). When configured jobs are scanned only to link downstream runs, a job failing with `403`/`404`/`5xx` is skipped with a warning (stderr and JSON `warnings`, `CLI-02`) and never changes the result or exit code of the requested run (`401` still propagates). In `run watch`, transient `RuntimeJnksException` errors retry up to 2 times per run until its first successful poll, then for about 10 minutes of consecutive failures (`10m / --interval`, between 2 and 120 retries), always bounded by `--timeout`; in multi-run watches, exhausted or non-retryable per-run errors record a failed `WatchResultEntryJson` (with `exitCode` + `error`), remove that target, let healthy runs finish, and exit with `CLI-01` highest-severity precedence. `RunStatus.fromJenkins` rejects `building == false && result == null` and unrecognized result strings with `RuntimeJnksException` (exit `15` — naturally retried in `run watch` if Jenkins is mid-finalization, rather than fabricating `NOT_BUILT`).
- **Done when:** Explicit missing job exits `14`; missing configured job warns on stderr; queue `401` exits `11`; one `404` run during multi-run watch does not drop healthy runs; an unreadable sibling job leaves `run view/watch/list/save` results intact; a mid-build outage does not end the watch; `building=false, result=null` throws exit `15`.
- **Verified by:** `JenkinsSecurityRegressionTest`, `CliSecurityRegressionTest`, `DegradedJenkinsIntegrationTest`

### COMMANDS-08 — `run params` with safe YAML export & password omission
- **Axes:** `contract` | `0.1` | `must` | `verified-test`
- **Rule:** `jnks run params <run> [--diff] [--yaml]` reads actual run parameters from `ParametersAction`, omits `PasswordParameterValue` (recording omitted names in JSON `omitted_passwords`), and always warns on stderr to review string parameters for secrets before sharing. `--yaml` serializes via `YamlCodec.encode` (`kaml`) so special keys/values (`:`, `#`, control chars) produce valid `*.aliases.yaml` YAML. `--json` and `--yaml` cannot be combined (exit `10`).
- **Done when:** Password params never appear in output; `--yaml` output with `NOTE: x`, `#HASH`, and ESC control chars round-trips cleanly via `YamlCodec.decode(AliasesOverlayYaml.serializer(), ...)`.
- **Verified by:** `CliWorkflowIntegrationTest`, `CliSecurityRegressionTest`

### COMMANDS-09 — `run abort`, `run replay`, and `run compare`
- **Axes:** `contract` | `0.4` | `later` | `planned`
- **Rule:** `run abort <run>` stops an active user-started build; `run replay <run>` replays with an edited pipeline; `run compare <dirA> <dirB>` diffs two saved run archives stage by stage.
- **Done when:** All three subcommands work cleanly with `--json` and `CLI-01` exit codes.
- **Verified by:** *(planned for `0.4`)*

### COMMANDS-10 — Watch completion selection and grouping
- **Axes:** `contract` | `0.6` | `must` | `verified-test`
- **Rule:** Use the existing COMMANDS-06 watch set. Select actual terminal results from each completed polling pass, independently of human rendering and aggregate exit code. Include an explicitly watched run already terminal on first observation. A discovered downstream reference alone never qualifies. No extra Jenkins requests.
- **Rule:** Deduplicate within the invocation by profile, resolved Jenkins job path, child and final typed reference. A queue handoff adopts the build number without emitting a queue event. Verified cancellation before assignment retains the queue ID and displays “Queue cancelled”. Distinct builds, branches and queue IDs remain distinct even when displayed aliases or numbers coincide.
- **Rule:** Filter before grouping. Submit zero or one notification per pass as soon as the pass completes, without waiting for unrelated targets to finish. A single eligible result gets the individual format. Multiple eligible results form one summary in the order below. Dedupe across passes, with no state carried into the next invocation.
- **Done when:** The following matrix holds, including after transient retries and IO-04 save errors. A failed build with a failed save alerts as failed and exits `15`. A successful build with a failed save is silent in failure mode and also exits `15`.
- **Verified by:** `NotificationsTest`, `WatchNotificationsIntegrationTest`

| Observed outcome | All | Failure only |
|---|---|---|
| FAILURE | Yes | Yes |
| UNSTABLE | Yes | Yes |
| SUCCESS | Yes | No |
| ABORTED build | Yes | No |
| NOT_BUILT | Yes | No |
| Verified queue cancellation (exit 5) | Yes | No |
| Pending, retry, missing or invalid result, timeout, empty watch, expired queue, interruption or isolated tool error | No | No |

Example with failure filtering. Pass one observes a success, a failure, an unstable build and a pending run. Submit one summary covering two builds. Pass two finishes the pending run successfully. Submit nothing further. The normal watch output still covers all four runs.

### COMMANDS-11 — `jnks status` snapshot and `--watch` refresh
- **Axes:** `contract` | `0.6` | `should` | `verified-test`
- **Rule:** `jnks status [-j <job> [-b <branch>]] [--all] [--watch] [--interval 10s] [--limit 5]` is available in both read-only and full editions. It renders a single snapshot (or repeated refreshes under `--watch`) of the selected profile, active (`queued`/`running`) runs across configured jobs (with optional `wfapi/describe` current stage for `running` builds, gracefully degraded on HTTP `404`), elapsed times, and recent non-success terminal runs (`failure`, `unstable`, `aborted`) up to `--limit` (`1..50`) from the latest `max(limit, 10)` builds per configured job. Reuses `RunDiscovery`, `AlignedTableFormatter`, and `API-03` poll interval validation. Plain piped output omits ANSI escapes; narrow terminals truncate only `TITLE`; `--json --watch` emits compact NDJSON (one object per line). Empty `jobs:` profiles return the `jnks init` hint without querying Jenkins. When a `--watch` refresh hits a transient `RuntimeJnksException` after an earlier successful snapshot, the last known snapshot is re-rendered visibly marked `STALE` with the sanitized error (including a `STALE` marker in `-q` when empty); auth/authz/usage/safety errors (`10`–`13`) exit immediately. Interruption exits `130`.
- **Rule:** On the dashboard (no `-j`), a configured job that cannot be read (`403`, `404`, `5xx`, timeout) is left out with a warning on stderr and in JSON `warnings`; the other jobs are shown and the exit code stays `0`. The same applies to an active run whose current stage cannot be read. A `401`, or an unreadable queue, still fails. When no configured job can be read and at least one failed with something other than `404`, the command fails with that error, preferring a transient one so `--watch` marks the snapshot `STALE` and keeps refreshing.
- **Rule:** `-j/--job` (alias or Jenkins path, configured or not) reads only that job, and `-b/--branch` only that branch and the change requests built from it; the payload names it in `target`. The branch is never inferred from git, `-b` without `-j` exits `10`, and an unknown job or branch exits `14`. `--all` replaces the failures section with the latest finished runs of any status, up to `--limit`, and lists them in JSON as `recent_runs`; `recent_failures` keeps its meaning.
- **Done when:** Both editions return identical snapshots with `--json`/`--quiet`/human output; piped output has no terminal controls; transient stale refresh preserves the previous snapshot; one job returning `403` or `500` leaves the others visible with exit `0` and a warning, while `401` or no readable job fails; mid-watch `401`, or `403` on every job, stops with `11`/`12`; clean interruption exits `130`; a scoped snapshot sends no request for other jobs.
- **Verified by:** `StatusCommandIntegrationTest`, `JobTargetIntegrationTest`

### COMMANDS-12 — `run watch -j`: latest run & `--follow`
- **Axes:** `contract` | `0.7` | `should` | `verified-test`
- **Rule:** `jnks run watch -j <job> [-b <branch>]` watches the newest run of the job or branch (a queued run counts as newest) and says on stderr which one it picked. A run that has already finished is reported at once; a job without runs exits `6`.
- **Rule:** With `--follow` it keeps watching: every build active at the start and every build that appears later, on any selected branch, is reported once when it finishes, including builds that start and finish between two passes and the first build of a new branch. Builds that had finished before the start are never reported, nor is an old build when newer ones are deleted. A build is picked up once it has a number, so an item cancelled in the queue is not reported.
- **Rule:** Following ends at `--timeout` or on interruption, or with an error when the job is gone (`14`), access is lost (`11`/`12`), or Jenkins stays unreachable for as long as `COMMANDS-07` tolerates (`15`). At `--timeout` the exit code is the most severe result seen, `7` if a build is still running, or `6` if there was none. `--json` prints one compact `run watch` object per pass that finished a build. `--save` uses the multi-run layout (`IO-04`) and `--notify` alerts per pass (`COMMANDS-10`).
- **Rule:** A run ID combined with `-j`, `-b` or `--follow`, and `-b` or `--follow` without `-j`, exit `10` before any request.
- **Done when:** On a job that changes during the watch, each qualifying build produces exactly one result and at most one alert, and none is missed after a tolerated outage.
- **Verified by:** `JobTargetIntegrationTest`, `SeenBuildsTest`

### COMMANDS-13 — `jnks run url`
- **Axes:** `contract` | `0.8` | `should` | `verified-live`
- **Rule:** `jnks run url <run>` prints the Jenkins page of a build, for sharing. It is worked out from the profile and the run ID without a request, so it does not check that the build exists. With `--json` it prints `profile`, `run_id` and `url`. A queued run has no page yet and exits `10`.
- **Done when:** The printed link is accepted by every `run` command and names the same run.
- **Verified by:** `JenkinsLinksIntegrationTest`
