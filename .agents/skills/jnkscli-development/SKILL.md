---
name: jnkscli-development
description: Implement, refactor, test or review Kotlin code in the jnkscli repository using its domain language, module boundaries and spec evidence. For operating Jenkins with the installed jnks binary, use jnks-jenkins-cli instead.
---

# Developing jnkscli

Read [AGENTS.md](../../../AGENTS.md) for repository rules. Paths below are relative to the checkout. Use [the catalog](../../../spec/INDEX.md) to find the owning cards and their tests. Treat roadmap examples as proposals until adopted.

## Start with observable behavior

Trace one adjacent operation from its Clikt command through the domain decision to the adapter and back to the output. Identify what the user sees on success, missing data and failure. For a behavior change, reconcile the relevant spec card and its acceptance examples with the requested change. For a refactor, preserve those examples.

Use the project's distinctions consistently. A target selects a job or branch. A run ID identifies a particular queue item or build. A queue ID is never a build number. A Jenkins result and a local save error can both be true. Preserve both facts through the model and let CLI-01 decide the process exit code.

## Make the Kotlin read like the operation

- Name functions for decisions or outcomes. Read the coordinating function top to bottom. In AuthCommands.kt, the login sequence resolves the profile, prepares the backend, prompts, verifies, saves and reports. Keep the order of effects visible. Extract details where they obscure that sequence.
- Give domain values precise types at the boundary. Reuse RunId, Target, Origin and the shared path encoders. Keep wire names, YAML keys and Clikt option strings at their respective boundaries.
- Keep a rule with the code that owns it. SafetyMerger.kt expresses the policy through union and intersection. A new command should call that rule even when its inputs come from an interactive prompt.
- Prefer early checks such as requireUsage for invalid input, exhaustive when expressions for distinct states and small expression bodies for direct transformations. Give side-effecting sequences a block body. Follow nearby visibility, indentation and trailing commas.
- Write KDoc for a contract whose meaning is easy to lose. At a consequential line explain why the order or fallback matters. For example, RunArchiver.kt writes metadata last because readers use it as the completion marker. Avoid narrating syntax.
- Write diagnostics in the user's vocabulary. Identify the failed operation, the relevant safe identifier and a concrete recovery step. Keep secrets and raw server responses out of diagnostics.

## Choose the boundary

| Change | Where to start | What to keep outside |
|---|---|---|
| Parsing, identity, status or a pure calculation | :core:model | Files, environment, HTTP and terminal state |
| Profile selection and policy precedence | :core:config, ContextResolver and SafetyMerger | Prompting and UI defaults that bypass policy |
| Persistence or serialization | :core:io codecs, AtomicFileWriter and SafePathResolver | Library-specific types in callers |
| Git, credentials or operating system integration | :os adapters behind existing ports where applicable | OS-specific commands in domain logic |
| Jenkins operations | :jenkins query services, transport and fixtures | New HTTP clients in commands |
| Arguments, orchestration and presentation | :cli, RunLogCommand.kt and RunPoller.kt | Duplicate parsing and policy rules |

For Clikt, follow the existing context and dependency injection seams. Keep blocking bridges at synchronous entry points, use suspend functions below them and scope clients with use. Validate before effects. For a new command inspect both entry points and ensure the read-only edition retains its boundary.

Preserve each output channel independently. Keep machine-readable stdout stable, send warnings to stderr and apply terminal filtering only on the interactive path. Assert byte equality for raw streams. Missing optional plugin data means unknown, even when zero would be convenient.

## Demonstrate the change

- Test a pure rule close to its module. For Jenkins interactions use givenJenkins and synthetic fixtures. For CLI behavior use CliWorkflowIntegrationTest.kt as a pattern for temporary files, injected dependencies and assertions on output, errors and exit status. Verify an invalid operation caused no unwanted write or request.
- Link the owning implementation and tests with `@Spec("IO-01")` using the actual card ID. Start a statement-level link with the ID, for example `// IO-04: ...`. Keep review history out of production code.
- Run focused tests first. When trace links change, regenerate with `python3 .github/scripts/spec-traceability.py`, inspect the diff and run again with `--check`. The check alone never updates the file.
- Use the repository verification commands for broader changes. For combined unit and integration coverage use `./gradlew check testAggregateTestReport combinedCodeCoverageReport` (`extraWarnings`, `allWarningsAsErrors`, and Detekt are enforced). Exercise affected native editions for terminal, OS, packaging or entry-point changes.
- In review, tie each finding to an observable consequence and a reproducing input. Report checks actually run and any remaining gaps. Keep fixture evidence distinct from live Jenkins evidence.
