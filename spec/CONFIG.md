# Domain: `CONFIG` — Directory Layout, Profiles, Aliases & Git Inference

```text
~/.config/jnks/                  # overridable via JNKS_CONFIG_DIR
  config.yaml                   # default_profile + shared defaults (protected_branches, protected_params, aliases)
  credentials.yaml              # 0600, origin-bound tokens only (AUTH-01)
  profiles/
    work.yaml                   # url, user, tls_trust, timeouts, jobs, safety rules
    work.aliases.yaml           # optional closed-schema companion (param_aliases + aliases only)
    personal.yaml               # isolated profile for another Jenkins instance
```

### Annotated File Formats (`CONFIG-01`, `CONFIG-03`)

#### `config.yaml` (shared defaults, no secrets)
```yaml
default_profile: "work"                     # optional default profile name when -P/env/repo_match do not match

# Union-additive across config.yaml + profiles/<name>.yaml + job config (CONFIG-06)
protected_branches:
  - main
  - develop
  - "release/*"
  - "hotfix/*"

protected_params:
  TARGET_ENV:
    safe_values: ["NONE", "STAGING"]        # intersected across layers (lower layer can only tighten)

aliases:                                    # global parameter bundles (map of alias -> param map)
  clean-build:
    CLEAN_WORKSPACE: "true"
```

#### `profiles/work.yaml` (instance & safety, no secrets)
```yaml
url: https://jenkins.example.com            # required; base URL (may include context prefix e.g. /jenkins)
user: jdoe                                  # required; Jenkins username paired with credentials.yaml token
tls_trust: certs/corporate-ca.pem           # optional; PEM CA bundle (relative paths resolve against configDir; ~/ supported)

allow_unlisted_jobs: false                  # default: false (TRIGGER-07)
allow_unrestricted_api: false               # default: false; scopes `jnks api` to configured jobs (API-02)
allow_insecure_localhost: false             # default: false; allows plain HTTP only on literal loopback (AUTH-02)
require_tty_for_protected: true             # default: true; requires TTY for `--allow-protected` (TRIGGER-06)
request_timeout_seconds: 30                 # optional (default: 30s); response header timeout (API-03)
idle_timeout_seconds: 30                    # optional (default: 30s); per-chunk stream idle timeout (API-03)

protected_branches:                         # optional; union-merged with config.yaml (CONFIG-06)
  - "staging/*"
protected_params:                           # optional; union keys, intersected safe_values (CONFIG-06)
  TARGET_ENV:
    safe_values: ["NONE", "STAGING"]
aliases:                                    # optional profile-level parameter bundles
  quick:
    RUN_E2E: "false"

jobs:
  service-a:
    path: Platform/CI-Service-A             # required; Jenkins folder/job path (without `/job/` prefixes)
    repo_match: "*/service-a"               # optional; glob matched against normalized git remote URL (CONFIG-04)
    triggerable: true                       # default: true; set false for read/watch-only jobs (TRIGGER-07)
    protected_branches:                     # optional; union-merged with profile + config.yaml
      - "prod/*"
    protected_params:
      RELEASE_ARTIFACT:
        safe_values: ["false"]
      TARGET_ENV:
        safe_values: ["NONE", ""]

  service-a-e2e:
    path: Platform/Test/Service-A-E2E
    triggerable: false
```

#### `profiles/work.aliases.yaml` (optional closed-schema companion)
```yaml
# Profile-wide parameter bundles
aliases:
  no-e2e:
    RUN_E2E: "false"

# Per-job param_aliases and aliases (keys must already exist under `jobs:` in profiles/work.yaml)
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

---

### CONFIG-01 — Split multi-profile YAML configuration
- **Axes:** `contract` | `0.1` | `must` | `verified-test`
- **Rule:** Configuration is split into `config.yaml` (shared defaults), `profiles/<name>.yaml` (instance URL, user, TLS trust, timeouts, jobs, safety rules), and optional `profiles/<name>.aliases.yaml` (agent-editable parameter aliases & bundles). Every YAML file is decoded in strict mode (unknown keys exit `10`). Switching `-P` targets an isolated instance, origin-bound token, aliases, and safety rules.
- **Rule:** Up to `0.6` the command was `jks` and the folder `~/.config/jks`. While `~/.config/jnks` does not exist and the former folder does, every command that uses the configuration says on stderr which folder to rename. `jnks` never reads, copies or moves it by itself.
- **Done when:** All three documented YAML examples decode strictly without error; multi-profile configs merge global defaults per profile with zero cross-profile leakage; unknown YAML keys exit `10`.
- **Verified by:** `CoreConfigTest`, `CliWorkflowIntegrationTest`

### CONFIG-02 — Profile isolation & warning-skip for malformed unrelated profiles
- **Axes:** `invariant` | `0.1` | `must` | `verified-test`
- **Rule:** Explicit profile selection (`-P <name>`, `<profile>@`, `JNKS_PROFILE`) loads only `profiles/<name>.yaml` without reading unrelated profile files. Implicit inference and `profile list` load valid profiles while skipping malformed unrelated profile files with a stderr warning so one broken file never breaks other profiles. Explicitly naming the broken profile (`-P broken`) still fails with exit `10`.
- **Done when:** With `default_profile: work` and a broken `profiles/broken.yaml`, `profile list` and inferred `run list` warn on stderr and succeed using `work`, while `-P broken` exits `10`.
- **Verified by:** `CoreConfigTest`, `CliSecurityRegressionTest`

### CONFIG-03 — Closed schema on `*.aliases.yaml` and `.aliases` profile-name guard
- **Axes:** `invariant` | `0.1` | `must` | `verified-test`
- **Rule:** `profiles/<name>.aliases.yaml` permits only top-level `aliases:` and `jobs:<existing-job-alias>:{ param_aliases, aliases }`. Unknown keys (`url`, `path`, `protected_params`, etc.) or unknown job aliases exit `10`. Profile names ending in `.aliases` (case-insensitive) are rejected everywhere profile names are validated so `auth login -P work.aliases` can never overwrite `work`'s aliases file. Where an alias appears in both `profiles/<name>.yaml` and `<name>.aliases.yaml`, `<name>.aliases.yaml` wins.
- **Done when:** Invalid keys/jobs in `*.aliases.yaml` exit `10`; `auth login -P work.aliases` exits `10` without touching disk.
- **Verified by:** `CoreConfigTest`, `CliSecurityRegressionTest`

### CONFIG-04 — Git repository context inference
- **Axes:** `contract` | `0.1` | `should` | `verified-test`
- **Rule:** Inside a git working tree, `jnks` resolves:
  1. **Normalized remote URL:** reads `origin` (or sole remote; multiple remotes without `origin` exits `10`), strips scheme/credentials/port/trailing `.git`, normalizes SCP `git@host:org/repo` to `host/org/repo`.
  2. **Profile:** `-P/--profile` → `JNKS_PROFILE` → `repo_match` glob across profiles → `default_profile`.
  3. **Job:** explicit target/flag → `repo_match` glob in active profile.
  4. **Branch:** explicit target/flag → local branch (`git branch --show-current`; detached `HEAD` fails with exit `10` asking for `-b`). Never auto-follows `@{u}`; prints a one-line stderr warning if `@{u}` differs (`--upstream` opts in).
  Ambiguous `repo_match` (>1 profile or >1 job) or conflicting positional target + `-j`/`-b` exits `10`.
- **Done when:** Remote normalization, `repo_match` inference, ambiguity exit `10`, detached HEAD exit `10`, and `@{u}` mismatch warning all pass tests.
- **Verified by:** `GitContextResolverTest`, `CoreConfigTest`, `CliSecurityRegressionTest`

### CONFIG-05 — `profile list` and safe comment-preserving `profile use`
- **Axes:** `contract` | `0.1` | `must` | `verified-test`
- **Rule:** `jnks profile list` lists valid profiles, job counts, and active default (skipping broken profiles with warnings per `CONFIG-02`). `jnks profile use <name>` validates `<name>` in isolation and edits only a top-level `default_profile:` line in `config.yaml` (never indented nested keys), quotes the value (`"<name>"`) so YAML keywords/symbols like `null` or `-` stay strings, preserves inline comments and CRLF/LF line endings, and inserts new keys below leading `---` markers and directives.
- **Done when:** `profile use` preserves comments, inline comments, CRLF, nested `default_profile` keys, leading `---` document markers, and special names (`null`, `-`).
- **Verified by:** `CoreConfigTest`, `CliWorkflowIntegrationTest`, `CliSecurityRegressionTest`

### CONFIG-06 — Union-additive & safe-value-intersected safety merging
- **Axes:** `invariant` | `0.1` | `must` | `verified-test`
- **Rule:** Across `config.yaml` → `profiles/<name>.yaml` → job config, `protected_branches` patterns and `protected_params` keys are **union-additive** (a lower layer can never clear a higher layer's protection). When the same protected parameter appears at two levels, `safe_values` are **intersected** (a lower layer can only tighten, never widen, allowed values).
- **Done when:** Profile/job rules cannot remove a global protected branch or widen a global `safe_values` list.
- **Verified by:** `CoreConfigTest`

### CONFIG-07 — Interactive `jnks init` setup wizard
- **Axes:** `contract` | `0.5` | `must` | `verified-test`
- **Rule:** `jnks init` (available in both read-only and full editions) guides a developer from a fresh or existing profile to a mapped repository and job without hand-editing YAML:
  1. Reuses valid existing profiles and credentials (including `keychain` and `token_cmd`) or creates/authenticates one via the shared `auth login` flow, explaining any `default_profile` change before login.
  2. Accepts one Jenkins job URL or path, validates origin and context-path prefix match locally on segment boundaries (rejecting embedded credentials or mismatched controllers with exit `10` before any network request), and reads only that single job (never scanning the controller).
  3. Suggests a valid short alias and, inside a git checkout, an optional credential-free `repo_match` glob.
  4. Checks for duplicate/conflicting mappings, previews the exact affected file and mapping, requires confirmation before saving, preserves existing comments/mappings/safety overrides in `profiles/<name>.yaml`, and sets `triggerable: false` explicitly on new mappings (leaving existing `triggerable` unchanged). Cancelling leaves mappings untouched and notes any completed login.
  5. Prints recent runs and the exact repeat command (plus an `--all` hint when the current branch has no builds).
  Non-interactive invocations exit `10` promptly with guidance; existing scriptable commands never start the wizard.
- **Done when:** Fresh, returning, repeat (idempotent), conflict/cancel, controller-mismatch, `token_cmd`, non-git, branchless-repo, comment-preservation, and non-TTY tests all pass in both editions.
- **Verified by:** `JenkinsJobUrlParserTest`, `ConfigJobMappingWriterTest`, `InitCommandIntegrationTest`
