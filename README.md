# jks (`jkscli`)

A standalone, open-source command-line client for Jenkins — designed with `gh`/`glab` ergonomics for developers and AI agent sessions.

See [spec/INDEX.md](spec/INDEX.md) for the multi-axis specification catalog and [spike/stack-gates.md](spike/stack-gates.md) for the Phase 0 GraalVM/TLS verification results.

> **Release status (`0.1.x`):** Read, Watch, Save (`auth`, `profile`, `completion`, `api`, `run list/view/watch/log/params/artifacts/download/save`) is implemented and verified on macOS arm64 + Linux amd64 native binaries and live Jenkins `2.580.3` LTS. Triggering, aliases, safety guards, and MR/PR support (`COMMANDS-02`, `TRIGGER-01`..`TRIGGER-08`) target `0.2.0`.

## Repository layout

- `build-logic/` — Gradle convention plugins (`jks.kotlin`, `jks.library`, `jks.serialization`, `jks.native`)
- `:core:model` — Pure Kotlin domain models, parsers, exit codes, and interfaces
- `:core:io` — YAML/JSON codecs (`kaml`, `kotlinx.serialization`) and atomic/safe file I/O (`okio`)
- `:core:config` — Profile/alias loading, alias expansion, parameter validation, and safety rules
- `:jenkins` — Ktor HTTP client, TLS/redirect handling, Jenkins DTOs, archive writer, and `testFixtures`
- `:os` — Process execution, git context inference, and credential stores
- `:cli` — Clikt CLI entrypoint and GraalVM Native Image target (`jks`)

## Local development

```bash
# Build and run tests across all modules
./gradlew check

# Run aggregated test and coverage reports
./gradlew testAggregateTestReport testCodeCoverageReport

# Run the CLI on the JVM
./gradlew :cli:run --args="--version"

# Optional Develocity Build Scan
./gradlew check --scan
```

### Building the native binary (`jks`)

Releases ship standalone GraalVM native binaries (no Java runtime required by end users).

```bash
./gradlew :cli:nativeCompile
./cli/build/native/nativeCompile/jks --version
```

> **macOS GraalVM note (`gradle/gradle#28583`):** Gradle's Foojay tarball unpacker can flatten GraalVM's internal `bin/native-image` symlink into a 0-byte file on macOS.
> - **Recommended locally:** install GraalVM CE 25 via SDKMAN (`sdk install java 25.0.2-graalce` or latest patched 25 CE) or Homebrew/tarball so Gradle detects it directly.
> - **In GitHub Actions:** use `graalvm/setup-graalvm`.
> - **If Foojay already unpacked it into `~/.gradle/jdks/`:** repair the symlink once:
>   ```bash
>   ln -sf ../lib/svm/bin/native-image <graalvm-home>/bin/native-image
>   ```

## License

[MIT](LICENSE)
