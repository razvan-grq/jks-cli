# `jnks` (`jnkscli`) Specification

The specification is organized as a modular, multi-axis catalog under **[`spec/`](spec/INDEX.md)** so every requirement has a stable domain ID (`AUTH-xx`, `CONFIG-xx`, `NAMING-xx`, `COMMANDS-xx`, `IO-xx`, `API-xx`, `TRIGGER-xx`, `CLI-xx`, `RELEASE-xx`) and four orthogonal axes (**Domain · Kind · Scope · Evidence**).

Start here: **[`spec/INDEX.md`](spec/INDEX.md)**

## Domain Specs
- [`spec/AUTH.md`](spec/AUTH.md) — Credentials (`0600` origin-bound), TLS (`tls_trust`), loopback guard, redirect policy
- [`spec/CONFIG.md`](spec/CONFIG.md) — YAML layout, multi-profile isolation, closed-schema `*.aliases.yaml`, git inference
- [`spec/NAMING.md`](spec/NAMING.md) — Canonical run IDs, target grammar, multibranch `NameMangler`, collision-free slugs
- [`spec/COMMANDS.md`](spec/COMMANDS.md) — `run list/view/watch/params`, `--mine`, discovery, error propagation & retries
- [`spec/IO.md`](spec/IO.md) — Byte-exact `log`/`api` streaming, safe `download`, atomic `save` layout & commit order
- [`spec/API.md`](spec/API.md) — `jnks api` structural read allowlist, scoping, polling & request-timeout discipline
- [`spec/TRIGGER.md`](spec/TRIGGER.md) — `0.2` `job list/params`, `alias list/show`, `run start`, MR/PR targeting, safety guards
- [`spec/CLI.md`](spec/CLI.md) — Exit-code table & trap, `--json` (`schema_version: 1`), TTY rules, completions, `SKILL.md`
- [`spec/RELEASE.md`](spec/RELEASE.md) — GraalVM native binaries, internal test DSL, release provenance & Windows support

## Empirical Spike Evidence
- [`spike/stack-gates.md`](spike/stack-gates.md) — GraalVM CE 25 native build & TLS gates (macOS arm64 + Linux amd64)
- [`spike/jenkins-api.md`](spike/jenkins-api.md) — Live Jenkins `2.580.3` LTS API & multibranch verification (`spike/jenkins/`)
