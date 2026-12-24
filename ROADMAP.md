# Roadmap

`jnks` should answer two questions developers ask after a push:

- **What happened to my change?** Find the build, tell me when it finishes and show me what failed.
- **What changed between two builds?** Save the evidence once, so that a colleague or an agent can check the answer without Jenkins.

The [specification](spec/INDEX.md) says exactly what each release must do. Ideas on this page are not promises until they have a card there.

## Releases

| Version | What it added | Status |
|---|---|---|
| 0.1 | Read, watch and save builds on macOS and Linux | Released |
| 0.2 | Start builds in the full version, with aliases and protected branches; merge requests | Released |
| 0.3 | Windows, and more processor types | Released |
| 0.4 | Tokens from the system keychain or a password manager | Released |
| 0.5 | `jnks init`, the guided setup | Released |
| 0.6 | `jnks status` and desktop notifications | Released |
| 0.7 | The new name `jnks`; follow one job or merge request; `jnks skill` for agents | Released |
| 0.8 | Paste Jenkins links anywhere a build or job is expected; `jnks run url` | Next |
| 1.0 | Commands and JSON output that stay stable | Planned |

## Before 1.0

From 1.0 on, scripts can rely on the commands and the JSON output not changing under them. Before that promise:

- every required card in the specification has been tried on a real Jenkins, not only in tests. The [traceability table](spec/TRACEABILITY.md) shows what is still missing;
- the installed program has been checked on every supported system;
- people have used it for their daily work, and their problems are fixed.

## Ideas for later

**Live logs.** `jnks run log <build> --follow` would print the log while the build runs, pick up again after a lost connection, and never repeat or skip a line.

**Failed tests.** `jnks run tests <build> --failed` would list the failed tests with their duration. It has to tell "no failures" apart from "no test report".

**Comparing builds.** `jnks run compare <folder> <folder>` would compare two saved builds without Jenkins: results, stage times, then tests. Two rules matter most:

- Missing data stays unknown and is never counted as zero.
- Time spent waiting for a free machine is shown separately. If a stage got 90 seconds faster but waited 85 seconds less, only 5 seconds are left to explain.

[COMMANDS-09](spec/COMMANDS.md) covers this together with stopping and replaying builds. It will be split first, so that the read-only part can ship by itself.

**Not planned:** managing Jenkins itself, built-in AI analysis, and alerts that keep running after the command ends.

Something missing? [Open an issue](https://github.com/razvan-grq/jnks-cli/issues) and describe what you wanted to find out.
