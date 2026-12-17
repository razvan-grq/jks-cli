# Phase 0 Jenkins API Spike Evidence (2026-12-17)

Verified empirically against a local containerized **Jenkins `2.580.3` LTS** (`spike/jenkins/Dockerfile`) served under context prefix `--prefix=/jenkins`, with `workflow-aggregator`, `pipeline-stage-view`, `timestamper`, `junit`, and `cloudbees-folder` installed and anonymous read disabled.

All captured neutral golden fixtures are saved in `jenkins/src/testFixtures/resources/fixtures/`.

## Verified Items (Section 11)

| # | Item | Verified behavior on Jenkins `2.580.3` LTS | Fixture |
|---|---|---|---|
| 1 | **CSRF crumbs + API tokens** | Both `POST /build` (bare, unparameterized) and `POST /buildWithParameters` (parameterized) succeed with **`201 Created`** using Basic `user:api-token` and **no CSRF crumb**. **Quirk:** once a job has `parameterDefinitions`, `POST /build` fails with `400` — callers must use `POST /buildWithParameters`. | — |
| 2 | **Token UI page path** | **`/me/security/`** and **`/user/<id>/security/`** return **`200`** with the API Token UI. `/me/configure` returns **`404`**. `jks auth login` must direct users to `<url>/me/security/`. | `whoami.json` |
| 3 | **Causes** | User trigger: `hudson.model.Cause$UserIdCause` (`userId`, `userName`). Pipeline downstream (`build job:`): **`org.jenkinsci.plugins.workflow.support.steps.build.BuildUpstreamCause`** (`upstreamProject`, `upstreamBuild`, `upstreamUrl`). Match both `Cause$UpstreamCause` and `BuildUpstreamCause` (or any cause carrying `upstreamProject` + `upstreamBuild`). | `run-parent.json`, `run-downstream.json` |
| 4 | **Queue → build & cancel** | Waiting: `hudson.model.Queue$WaitingItem` (`why`, no `executable`). Assigned: `hudson.model.Queue$LeftItem` (`cancelled: false`, `executable.number`, `executable.url`). Cancelled: `hudson.model.Queue$LeftItem` (`cancelled: true`, `executable: null`). Expired/missing queue item or discarded build: HTTP **`404`**. | `queue-item-waiting.json`, `queue-item-assigned.json`, `queue-item-cancelled.json` |
| 5 | **MR/PR branch-source metadata** | Deferred to GitLab/GitHub Branch Source verification right before R2/R28 implementation (requires a Git host; does not block Milestone 1 foundation). | — |
| 6 | **Stage API & Timestamper** | `wfapi/describe` returns `pauseDurationMillis: 0` (confirming node wait is not separated there). Timestamper exposes `/timestamps/?time=yyyy-MM-dd'T'HH:mm:ss.SSSX&appendLog` returning clean ISO-8601 timestamps (`2026-12-17T14:02:27.471Z  ...`) inside `timestamps {}` blocks; degrade cleanly when absent. | `wfapi-describe.json` |
| 7 | **Parameters & unbuilt branch** | Before first build, `Unbuilt-Branch` has `"property": []` (no `parameterDefinitions`). After one bare `POST /build`, `hudson.model.ParametersDefinitionProperty` is populated. All 5 types verified (`String`, `Boolean`, `Choice`, `Text`, `Password`). `ParametersAction` masks `PasswordParameterValue` completely (omits `value` field; secret never leaked). | `job-unbuilt.json`, `job-parameter-definitions.json`, `run-parent.json` |
| 8 | **Special chars in job/folder names** | `/checkJobName` explicitly rejects **`:`**, **`@`**, **`#`**, **`/`**, **`%`** (`is an unsafe character`). Only spaces (`"a b"`) are allowed. Confirms `<profile>@<job>:<child>#<number>` is mathematically unambiguous. | — |
| 9 | **Context prefix, `tree=`, artifacts & testReport** | `--prefix=/jenkins` worked cleanly across all endpoints. Single `tree=` call fetched all 4 jobs + builds + causes in 1 request. `artifact/build-report.txt` returned `200` byte-identical; `testReport/api/json` returned `200` (`passCount`, `failCount`, `skipCount`). | `folder-batch-tree.json`, `test-report.json` |
| 10 | **GET side effects** | On Jenkins `2.580.3`, `GET /build?token=...` returned **`405 Method Not Allowed`** and triggered nothing. Keeping R29's strict read-endpoint allowlist + `/build*` block remains valuable defense-in-depth for older Jenkins / Build Token Root plugin. | — |

## Captured Golden Fixtures (`jenkins/src/testFixtures/resources/fixtures/`)
- `whoami.json`
- `job-unbuilt.json`
- `job-parameter-definitions.json`
- `queue-item-waiting.json`
- `queue-item-assigned.json`
- `queue-item-cancelled.json`
- `run-parent.json`
- `run-downstream.json`
- `wfapi-describe.json`
- `test-report.json`
- `folder-batch-tree.json`
