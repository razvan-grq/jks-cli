# Domain: `IO` — Raw Streaming, Safe Downloads & Atomic Archives

### Saved Run Layout (`IO-04`)
```text
<target-dir>/
  metadata.json               # written LAST (commit marker): schema_version, profile, run_id, params, downstream_run_ids, skipped_artifacts
  summary.json                # derived stage timings, node-wait breakdown (or null), test counts
  console.txt                 # raw consoleText (byte-for-byte, streamed directly to disk)
  wfapi.json                  # raw wfapi/describe response (present if plugin installed)
  test-report.json            # raw testReport/api/json response (present if available)
  artifacts/                  # archived build artifacts (validated by SafePathResolver)
  downstream/
    <Slugger.runDirectoryName>/
      metadata.json
      summary.json
      console.txt
      wfapi.json
      test-report.json
      artifacts/
```

---

### IO-01 — Byte-exact streaming for `run log` (pipes & `-o`) and `jks api`
- **Axes:** `contract` | `0.1` | `must` | `verified-live`
- **Rule:** `jks run log <run> [--tail N] [--downstream] [-o <file>]`, `jks api <path>`, and `RunArchiver`'s `console.txt` stream raw response bytes directly through `ByteReadChannel` into `OutputStream` (`System.out`) or `AtomicFileWriter.beginStagedWrite` without UTF-8 re-encoding or buffering whole bodies in memory (when `--tail`/`--downstream` are not used). Pipes, `-o`, `console.txt`, and `jks api` are 100% byte-exact. When `run log` writes directly to an **interactive TTY**, non-color control sequences (OSC, BEL, C0 controls other than `\t`/`\n`/`\r`) are stripped while preserving ANSI SGR color sequences (`CLI-06`). `--tail N` scans backward on `0x0A` bytes without UTF-8 decoding.
- **Done when:** Serving bytes `0x00..0xFF` and ANSI/tab/non-UTF-8 logs through piped `run log`, `run log --tail`, `run log -o`, `run save`, and `jks api` returns identical bytes; interactive TTY `run log` preserves SGR color and strips OSC/BEL.
- **Verified by:** `AdversarialJenkinsRegressionTest`, `AdversarialCliRegressionTest`, `spike/jenkins-api.md`

### IO-02 — Safe, byte-identical `run artifacts` & `run download`
- **Axes:** `invariant` | `0.1` | `must` | `verified-test`
- **Rule:** `jks run artifacts <run>` lists archived artifact relative paths. `jks run download <run> [--pattern <glob>] [-o <dir>] [--overwrite] [--windows-safe]` streams byte-identical artifact payloads and defaults `-o` to a new run-specific subfolder (`Slugger.runDirectoryName(...)`) under CWD rather than `.`. `SafePathResolver` always rejects `..` traversal, absolute paths, Windows drive prefixes, null bytes, control chars `< 0x20`, symlink escapes, and any `.git` path segment (case-insensitive). Existing files are never overwritten unless `--overwrite` is passed (exit `10` otherwise).
- **Done when:** Downloaded files are byte-identical to Jenkins artifacts; downloading without `-o` leaves existing CWD files untouched; explicit `-o` over an existing file exits `10` without `--overwrite` and succeeds with `--overwrite`; `.git/config` artifact exits `10`.
- **Verified by:** `CoreIoTest`, `AdversarialJenkinsRegressionTest`, `AdversarialCliRegressionTest`, `Milestone1CliIntegrationTest`

### IO-03 — OS-aware & opt-in Windows-safe artifact path validation
- **Axes:** `compat` | `0.1` | `must` | `verified-test`
- **Rule:** `Slugger` always produces Windows-safe directory names (`CON`, `PRN`, `AUX`, `NUL`, `COM0`–`COM9`, `LPT0`–`LPT9`, illegal chars, trailing dots/spaces). For Jenkins artifact relative paths, `SafePathResolver` enforces Windows-specific restrictions (`:*?"<>|`, reserved device names, trailing dots/spaces) automatically on Windows hosts and on POSIX hosts when `--windows-safe` is passed — allowing legal POSIX artifact names (such as `logs/2026-12-17T10:00:00.log` or `tools/aux.txt`) on macOS/Linux by default.
- **Done when:** `COM0`, `LPT0.txt`, `CON.log`, `foo:bar.txt`, `trailing.`, and `trailing ` are rejected when `windowsSafe = true` and mangled safely by `Slugger`, while legal POSIX names succeed when `windowsSafe = false`.
- **Verified by:** `OriginAndSluggerTest`, `AdversarialJenkinsRegressionTest`

### IO-04 — Safe, idempotent `run save` & `run watch --save` layout and error isolation
- **Axes:** `invariant` | `0.1` | `must` | `verified-live`
- **Rule:** `jks run save <run> <dir> [--partial] [--windows-safe]` refuses in-progress runs unless `--partial` is passed (exit `10`), refuses symlink target directories, and refuses any **non-empty** target directory that does not contain a valid `metadata.json` belonging to the **same `run_id`** (never deleting unrelated user files). On idempotent re-save of the same run, `metadata.json` is deleted **first** before cleaning stale `wfapi.json`, `test-report.json`, and `artifacts/` without ever following symlinks, and `metadata.json` is written **last** as the completion commit marker so a failed re-save never appears complete. Individual unsafe artifact paths are skipped with a stderr warning and recorded in `metadata.json` (`skipped_artifacts`) instead of aborting the archive. Terminal parent saves skip active detached downstream runs (noting them in `skipped_active_downstream` and stderr) while keeping their IDs in `metadata.json`. In `run watch --save`, a save failure never overwrites the run's true terminal Jenkins status in JSON output (`save_error` is recorded alongside the real `status`).
- **Done when:** Non-empty foreign directory is refused with files intact; symlinked `artifacts` is unlinked without deleting external targets; failed re-save removes `metadata.json`; unsafe artifact skips cleanly; watch-save preserves terminal status on save error; live multibranch `run save` archives parent + downstream.
- **Verified by:** `JenkinsClientAndArchiverTest`, `AdversarialJenkinsRegressionTest`, `AdversarialCliRegressionTest`, `spike/jenkins-api.md`

### IO-05 — Concurrency-safe atomic file writes
- **Axes:** `ops` | `0.1` | `must` | `verified-test`
- **Rule:** `AtomicFileWriter` writes every file (`config.yaml`, `profiles/*.yaml`, `credentials.yaml`, downloaded artifacts, saved run files) to a sibling `.name.<uuid>.tmp` file (creating with POSIX `0600` when `ownerOnly = true`) and atomically renames it over the target (`ATOMIC_MOVE` with fallback). `beginStagedWrite` supports streaming chunks directly to disk and deletes uncommitted temp files automatically on failure.
- **Done when:** Concurrent multi-threaded writes produce intact files with zero errors and `ownerOnly` writes enforce `0600` on POSIX.
- **Verified by:** `CoreIoTest`, `FileCredentialStoreTest`
