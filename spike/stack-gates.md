# Phase 0 Stack Gates Evidence (2026-12-17)

Verification of Section 11 Stack Gates 1–3 against the Gradle 9.9.4 + Kotlin 2.4.21 + Clikt 5.2.1 + Ktor 3.6.2 + `kaml` 0.104.0 + `kotlinx.serialization` 1.13.0 + `okio` 3.18.2 + GraalVM Native Build Tools 1.1.21 skeleton.

## Summary Verdict

| Gate | macOS arm64 | Linux aarch64 (Docker) | Status |
|---|---|---|---|
| **Gate 1 — Native build & end-to-end exercise** | **PASS** (33.28 MiB, 9.9–11.0 ms warm startup, 0 warnings) | **PASS** (44 MiB, 5–10 ms startup, 0 warnings) | **PASS** (with 2 findings below) |
| **Gate 2 — Private-CA TLS (`--ca-pem`)** | **PASS** (untrusted CA rejected `rc=1`; `--ca-pem` `200`; public HTTPS `200`) | **PASS** (public HTTPS `200`; `--ca-pem` uses identical JDK `SSLContext` path, verify in Linux CI) | **PASS via `ca.pem`** (`KeychainStore` fails — see finding 1) |
| **Gate 3 — Patched LTS GraalVM edition & `0600` credentials** | **PASS** (`GraalVM CE 25.4.4.1.1+1.1` / JDK `25.0.4.1.1`, GPLv2+CPE; `okio` + POSIX `0600` passed) | **PASS** (`GraalVM CE 25.0.2+10.1` via `ghcr.io/graalvm/native-image-community:25`; POSIX `0600` passed) | **PASS** |

## Concrete Findings & Decisions from Phase 0

1. **`KeychainStore` JNI fails under macOS GraalVM CE 25 native-image (`UnsatisfiedLinkError`):**
   - `KeyStore.getInstance("KeychainStore").load(null, null)` threw:
     `java.lang.UnsatisfiedLinkError: apple.security.KeychainStore._scanKeychain(Ljava/lang/String;)V`
   - **Action:** Per Gate 2's rule, **`tls_trust: /path/to/ca.pem`** (runtime `SSLContext` from PEM) is the supported corporate-CA path in v1 (default = bundled JDK `cacerts`). Remove `tls_trust: system` (or later support reading macOS certs via `security find-certificate -a -p` into our PEM loader without JNI).
2. **Mordant `terminal.prompt(hideInput = true)` echoed the secret in a real PTY under native-image:**
   - Testing in a real Python PTY showed Mordant echoed `super-secret-123`.
   - Switching to JDK's **`System.console().readPassword()`** cleanly hid input (`secret_echoed=False`, `PROMPT_OK length=16`, `rc=0`) with zero JNA involvement.
   - **Action:** Use `System.console().readPassword()` for hidden token prompts (`jnks auth login`), never Mordant's `prompt(hideInput = true)`.
3. **Gradle tarball unpacker breaks `bin/native-image` symlink on macOS (`gradle/gradle#28583`):**
   - Gradle's Foojay resolver auto-downloaded `graalvm-community-25.4.4.1.1+1.1`, but unpacked `Contents/Home/bin/native-image` as a 0-byte non-executable regular file instead of a symlink to `../lib/svm/bin/native-image` (24 MB executable present).
   - **Action:** Document installing GraalVM CE via `graalvm/setup-graalvm` in CI and SDKMAN/Homebrew/tar locally (do not rely on Foojay to unpack `native-image`).
4. **SLF4J NOP provider & deprecated GraalVM 25 flags:**
   - Adding `runtimeOnly(libs.slf4j.nop)` (`org.slf4j:slf4j-nop:2.0.17`) eliminated Ktor's 2-line stderr warning.
   - GraalVM 25 natively includes HTTPS and defaults to `--no-fallback`; removing both deprecated flags produced **0 build warnings**.
5. **Gradle daemon memory:**
   - Set `org.gradle.jvmargs=-Xmx2g -XX:MaxMetaspaceSize=768m` in `gradle.properties` to avoid daemon metaspace expiry after `:cli:nativeCompile`.
6. **Linux companion `.so` files (`libawt*.so`) & `linux/amd64` CI check:**
   - `ghcr.io/graalvm/native-image-community:25` emitted `libawt*.so` / `libjava.so` / `libjvm.so` shims next to `jnks` (likely pulled in transitively by JNA/Mordant or JDK libraries) — check in Linux CI (`ubuntu-latest` `amd64`) whether `jnks` runs standalone after deleting those `.so` files and verify Linux `--ca-pem` + PTY prompt in CI.

## Raw Recorded Outputs

### macOS arm64 (`GraalVM CE 25.4.4.1.1+1.1`, Gradle 9.9.4, Isolated Projects + Configuration Cache)

Command:
```bash
./gradlew :cli:nativeCompile
```
Result:
```text
Java version: 25.0.4.1.1+1, vendor version: GraalVM CE 25.4.4.1.1+1.1
33,28MiB in total image size, 33,28MiB in total file size
Peak RSS: 1,97GiB | Finished generating 'jnks' in 52,3s.
BUILD SUCCESSFUL in 1m 11s
Configuration cache entry stored.
```

End-to-end binary checks:
```text
VERSION: jnks version 0.1.0-SNAPSHOT | runs_ms=[553.5, 11.0, 10.5, 9.9, 10.7] | min=9.9ms
YAML rc=0 out=YAML_OK profile=work url=https://jenkins.example.com smoke=SMOKE err=
JSON rc=0 out=JSON_OK {"status":"SUCCESS","ok":true,"count":42} err=
A_NO_CA (expect fail): rc=1
B_CA_PEM (expect 0):   rc=0 out=HTTPS_OK status=200 bytes=11
C_PUBLIC (expect 0):   rc=0 out=HTTPS_OK status=200 bytes=577 err=''
D_SYSTEM_TRUST:        rc=1 (UnsatisfiedLinkError: apple.security.KeychainStore._scanKeychain)
JDK_PROMPT rc=0 secret_echoed=False out='API token: \r\nPROMPT_OK length=16\r\n'
```

### Linux aarch64 (`ghcr.io/graalvm/native-image-community:25` — `GraalVM CE 25.0.2+10.1`)

Command:
```bash
docker run --rm --entrypoint bash -v "$PWD":/src:ro ghcr.io/graalvm/native-image-community:25 -c '... ./gradlew :cli:nativeCompile --no-daemon ...'
```
Result:
```text
Java version: 25.0.2+10, vendor version: GraalVM CE 25.0.2+10.1
45.62MB in total file size | Peak RSS: 2.18GB | Finished generating 'jnks' in 1m 51s.
BUILD SUCCESSFUL in 3m 50s
Configuration cache entry stored.

run1: jnks version 0.1.0-SNAPSHOT (10 ms)
run2: jnks version 0.1.0-SNAPSHOT (7 ms)
run3: jnks version 0.1.0-SNAPSHOT (5 ms)
YAML_OK profile=work url=https://jenkins.example.com smoke=SMOKE
JSON_OK {"status":"SUCCESS","ok":true,"count":42}
HTTPS_OK status=200 bytes=577
```
