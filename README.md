<p align="center">
  <img alt="jks — hooded, red-eyed terminal butler logo" src="docs/assets/jks-logo.png" width="160">
</p>

# jks (`jkscli`)

A fast, standalone native CLI for Jenkins with `gh`/`glab` ergonomics for developers and AI coding agents.

- **No JVM required:** single GraalVM native binary (~10 ms warm startup) for macOS, Linux, and Windows.
- **Safe by default for agents:** default releases (`vX.Y.Z`) are **compile-time read-only** (`run start` and `api` omitted). Full releases ship as `vX.Y.Z-all`.
- **Byte-exact & scriptable:** raw byte streaming for logs/artifacts, deterministic exit codes, `--json` (`schema_version: 1`), and [SKILL.md](SKILL.md).

## Editions

| Edition | Tag | Commands |
|---|---|---|
| **Read-Only** *(default)* | `vX.Y.Z` | `init`, `status`, `auth`, `profile`, `completion`, `job`, `alias`, `run list/view/watch/log/params/artifacts/download/save` |
| **Full (`-all`)** | `vX.Y.Z-all` | Everything above **plus** `run start` (guarded trigger) and `api` (allowlisted GET) |

## Install

**macOS & Linux** (`~/.local/bin/jks`, SHA-256 verified):

```sh
curl -fsSL https://raw.githubusercontent.com/razvan-grq/jks-cli/main/scripts/install.sh | sh             # read-only
curl -fsSL https://raw.githubusercontent.com/razvan-grq/jks-cli/main/scripts/install.sh | sh -s -- --all # -all
```

**Windows PowerShell** (`%LOCALAPPDATA%\Programs\jks`, no admin required):

```powershell
irm https://raw.githubusercontent.com/razvan-grq/jks-cli/main/scripts/install.ps1 | iex
& ([scriptblock]::Create((irm https://raw.githubusercontent.com/razvan-grq/jks-cli/main/scripts/install.ps1))) -All
```

See [docs/setup-and-notes.md](docs/setup-and-notes.md) for macOS Gatekeeper, Windows VC++ Redistributable, SLSA provenance verification, and Jenkins read-only role setup.

### Using jks with AI agents

An agent doesn't find the skill by itself. Save it into the agent's skills folder; it always matches the installed version:

```sh
jks skill -o <agent-skills-folder>/jks-jenkins-cli/SKILL.md
```

## Quickstart

```sh
jks init                                       # interactive setup: profile, login, single job mapping
jks status                                     # active runs, current stage, elapsed time & recent failures
jks status --watch                             # live refresh (keeps last snapshot visibly STALE on transient errors)
jks status -j service-a --all --watch          # one job, anyone's branches, successful runs too (-b for one branch)
jks run list --mine                            # auto-infers job/branch from git
jks run watch --notify=failure --timeout 20m   # opt-in foreground desktop alert
jks run watch -j service-a -b PR-42 --follow --notify   # alert on every new build until you stop it
jks run log service-a#14 --tail 200
jks run start --alias smoke --dry-run          # -all edition only
```

### Shell Completion

```sh
eval "$(jks completion zsh)"    # or: bash
jks completion fish | source
```

```powershell
jks completion powershell | Out-String | Invoke-Expression
```

## Documentation

| Doc | Purpose |
|---|---|
| [SKILL.md](SKILL.md) | Agent safety rules, canonical IDs, commands, and exit codes |
| [docs/setup-and-notes.md](docs/setup-and-notes.md) | Desktop notifications, AI agent Jenkins roles, platform notes, architecture & dev commands |
| [ROADMAP.md](ROADMAP.md) | Remaining milestones toward `1.0.0` |
| [spec/INDEX.md](spec/INDEX.md) | Multi-axis specification catalog and [TRACEABILITY.md](spec/TRACEABILITY.md) |
| [AGENTS.md](AGENTS.md) | Contributor rules, module boundaries, and verification commands |

## License

[MIT](LICENSE)
