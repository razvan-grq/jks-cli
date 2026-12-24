# Domain: `NAMING` — Run IDs, Target Grammar, Multibranch Encoding & Slugs

Jenkins `/checkJobName` (verified on Jenkins `2.580.3` LTS) forbids `:`, `@`, `#`, `/`, and `%` in job and folder names, while git branch names forbid `:` and may contain `/`, `#`, `+`, `(`, `@`, `=`, `,`, and non-ASCII UTF-8. This makes the `<profile>@<job>:<child>#<ref>` grammar mathematically unambiguous.

---

### NAMING-01 — Canonical run ID & target grammar
- **Axes:** `contract` | `0.1` | `must` | `verified-live`
- **Rule:** Profile names and job aliases match `[a-zA-Z0-9._-]+` (excluding `*.aliases` per `CONFIG-03`).
  - **Target syntax** (`run start`, `job params`): `[<profile>@]<job>:<child>`, `[<profile>@]<job>`, or `:<child>`. Never splits on `#`; splits on the **first `:`** only, then `@` for optional profile prefix.
  - **Run ID syntax** (`run view/watch/log/params/artifacts/download/save`): `[<profile>@]<job>[:<child>]#<number|q<id>>`. **Strict parse order:** split on **last `#`** first (`<left>` + ref), then **first `:`** (`<profile-and-job>` + decoded `<child>`), then `@` for optional profile prefix.
  - Every run ID printed by `run list` or `run start` (using configured job alias when present) is accepted unchanged by every run command.
- **Done when:** Round-tripping `service-a:feature/x#14`, `service-a:fix#12#1`, `service-a:rel/1.0+b#1`, `service-a:team/@scope/pkg#1`, `work@service-a#q7` parses unambiguously and fails malformed inputs with exit `10`.
- **Verified by:** `IdentifiersTest`, `CliWorkflowIntegrationTest`, `spike/jenkins-api.md`

### NAMING-02 — Multibranch `NameEncoder` encoding & URL decoding
- **Axes:** `compat` | `0.1` | `must` | `verified-live`
- **Rule:** Matches Jenkins `branch-api`'s `jenkins.branch.NameEncoder.encode(String)`: handles `""`, `"."` (`%2E`), and `".."` (`%2E%2E`), and percent-encodes **only** `#`, `%`, `/`, `?`, `[`, `]`, and `\` in uppercase hex, keeping all other characters (`(`, `)`, `@`, `=`, `,`, `+`, spaces, non-ASCII UTF-8) unencoded in the child job's `name` while `displayName` holds the raw branch name. HTTP `/job/<segment>` paths then percent-encode that job `name`. Decoding Jenkins path segments, `task.url`, and `upstreamProject` must never turn `+` into a space.
- **Done when:** Live native `jnks run list`, `run view`, `run log`, and `run save` succeed (`rc=0`) against real Jenkins `2.580.3` LTS across all 8 branches (`main`, `feature/x`, `fix#12`, `rel/1.0+b`, `feature/add(x)`, `team/@scope/pkg`, `a=b,c`, `feature/übung`) and contract tests pass on the captured 8-branch fixture (with `displayName`).
- **Verified by:** `MultibranchGoldenFixtureTest`, `spike/jenkins-api.md`

### NAMING-03 — Collision-free, case-insensitive-safe, bounded directory slugs
- **Axes:** `invariant` | `0.1` | `must` | `verified-test`
- **Rule:** No raw run IDs containing `:` or `/` are used as filesystem paths. `Slugger.slug` replaces characters outside `[a-zA-Z0-9._-]` with `_`, prefixes Windows reserved names (including `CON`, `PRN`, `AUX`, `NUL`, `COM0`–`COM9`, `LPT0`–`LPT9`), handles dot/trailing-dot edges, caps segment length (`64`), and appends a 6-hex SHA-256 hash when modified. `Slugger.runDirectoryName(job, child, number)` appends an 8-hex SHA-256 hash of the canonical `(job, child, hasChild, number)` tuple so distinct tuples, case-only variants (`Foo` vs `foo` on macOS/Windows), and 300-char names never collide or exceed safe path lengths.
- **Done when:** `(a-b, c, 1)` vs `(a, b-c, 1)` and `(Foo, null, 1)` vs `(foo, null, 1)` produce distinct bounded names.
- **Verified by:** `OriginAndSluggerTest`

### NAMING-04 — Links copied from Jenkins
- **Axes:** `contract` | `0.8` | `must` | `verified-live`
- **Rule:** An `http(s)://` link copied from the browser is accepted wherever a name is:
  - A **build link** stands for a run ID in every `run` command that takes one. Anything after the build number (`/console`, `/artifact/...`, a query or a fragment) is ignored.
  - A **job link** stands for `-j/--job` and for the target of `job params` and `run start`. A link to a branch selects that branch, so it cannot be combined with `-b` or with `run list --all`, and `run start` starts that branch job even when a merge request exists (as `--branch-job` does). Pages below the job (`/changes`) are ignored.
  - The view parts Jenkins adds while browsing (`/view/<name>`, `/user/<id>/my-views`, `/me/my-views`) are dropped.
  - The link is read locally, before any request. It must match the profile's scheme, host, port and context path on whole path segments, and must not contain credentials. Requests are always built from the profile's own URL and the parsed job path, never from the pasted text.
  - The profile is chosen as for any other command and never switched by a link. When the link belongs to another configured profile, the error names it and shows how to use it.
  - The job is shown as `run list` would show it: the alias of a configured job, `<alias>:<branch>` below a configured multibranch job, otherwise its Jenkins path. The result is a valid run ID (`NAMING-01`).
  - `lastBuild` and the other `last...Build` links are refused, because they mean a different build tomorrow. So are a job link where a run is needed and a build link where a job is needed. Each error says what to use instead (exit `10`).
- **Done when:** Links taken from Jenkins `2.580.3` (all 8 fixture branches, nested views, a context path) resolve to the same runs as their run IDs, and every refused link exits `10` without a request.
- **Verified by:** `JenkinsLinkTest`, `JenkinsLinksIntegrationTest`, `CoreConfigTest`
