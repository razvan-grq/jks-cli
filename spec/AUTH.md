# Domain: `AUTH` — Credentials, TLS, Transport & Redirects

All token storage goes through a narrow `CredentialStore` interface so future backends plug in without changing CLI or HTTP code.

```yaml
# ~/.config/jnks/credentials.yaml (mode 0600, origin-bound secrets only)
# For headless machines without an interactive TTY, write this file directly with chmod 0600.
profiles:
  work:
    origin: https://jenkins.example.com    # must match profiles/work.yaml url origin; mismatch exits 11
    token: "11a2b3c4d5e6..."
```

> **Honest agent-isolation boundary:** Storing tokens in `~/.config/jnks/credentials.yaml` (`0600`) keeps them out of repos, config/alias YAML, shell history, logs, and default agent context. A `jnks` process running inside a workspace sandbox that blocks `~/.config/jnks/` cannot read `credentials.yaml` either; isolation holds when an agent's file-reading tools stay workspace-sandboxed while `jnks` runs with user-approved access outside that sandbox. Against an **unsandboxed** shell running as the same OS user, protection relies on Jenkins permissions, origin binding, explicit user consent (`TRIGGER-08`), and future OS Keychain / Touch-ID helpers (`AUTH-08`).

---

### AUTH-01 — Origin-bound `0600` credentials file outside git repos
- **Axes:** `invariant` | `0.1` | `must` | `verified-live`
- **Rule:** API tokens live only in `~/.config/jnks/credentials.yaml` (overridable via `JNKS_CREDENTIALS`) or a future `CredentialStore` backend — never in `config.yaml`, `profiles/*.yaml`, `*.aliases.yaml`, CLI args, env vars, logs, JSON, or `toString()`. Each entry records the exact canonical `origin` (`scheme://host[:port]`); origin mismatch against the profile URL fails with exit `11`. On POSIX, permissions looser than `0600` are refused. Any credentials path inside a directory containing `.git` below `$HOME` is refused on load; `auth login` also refuses git-tracked paths. Headless machines may write `credentials.yaml` (`0600`) directly.
- **Done when:** Loading `0644` credentials, repo-local credentials, or origin-mismatched credentials exits `11`; `Credential.toString()` redacts the token.
- **Verified by:** `FileCredentialStoreTest`, `OriginAndSluggerTest`, `.github/scripts/verify-native.sh`

### AUTH-02 — HTTPS-only transport with strict literal loopback HTTP opt-in
- **Axes:** `invariant` | `0.1` | `must` | `verified-test`
- **Rule:** Tokens are sent only over HTTPS. Plain HTTP is refused with exit `11` unless `allow_insecure_localhost: true` is set in the profile **and** the target host is literally `127.0.0.1`, `::1`, `[::1]`, or `localhost` (and resolves exclusively to loopback addresses). Arbitrary DNS hostnames are rejected even if they resolve to `127.0.0.1` (prevents DNS-rebinding TOCTOU).
- **Done when:** `http://127.0.0.1` without the flag exits `11`; `http://rebind.evil.test` resolving to `127.0.0.1` with the flag exits `11`; `http://127.0.0.1` and `http://localhost` with the flag succeed.
- **Verified by:** `LoopbackGuardAndTlsTest`, `JenkinsSecurityRegressionTest`

### AUTH-03 — Manual redirects with permanent auth stripping & bound-origin path guard
- **Axes:** `invariant` | `0.1` | `must` | `verified-test`
- **Rule:** HTTP redirects are followed manually up to 5 hops (`> 5` hops exits `15`). Only artifact downloads may leave the bound `config.origin` (external artifact storage); a cross-origin redirect on any other request exits `15`, so a sign-on page is never mistaken for a log or API response. Once any redirect hop leaves the bound `config.origin`, `Authorization` and `Cookie` headers are stripped permanently for that hop and **never** re-attached even if a subsequent hop redirects back to `config.origin`. HTTPS→HTTP downgrades fail with exit `11`. Any redirect landing on `config.origin` must satisfy `API-01` (blocking redirects to `/build*`, `/doDelete`, etc. with exit `15`).
- **Done when:** Cross-origin artifact download strips auth on external host; `jenkins → external → jenkins` sends no auth on hop 3; a console log redirected to another origin exits `15` and writes nothing; same-origin redirect to `/build` is refused without executing; HTTP downgrade exits `11`.
- **Verified by:** `JenkinsClientAndArchiverTest`, `JenkinsSecurityRegressionTest`, `DegradedJenkinsIntegrationTest`

### AUTH-04 — Private-CA TLS via PEM `SSLContext` (`tls_trust`)
- **Axes:** `compat` | `0.1` | `must` | `verified-live`
- **Rule:** Uses bundled JDK `cacerts` by default (macOS `KeychainStore` JNI throws `UnsatisfiedLinkError` under GraalVM CE 25). Private corporate CAs are configured via `tls_trust: <path-to-pem>` (`TLSv1.3` `SSLContext` with full hostname verification). Relative `tls_trust` paths resolve strictly against `configDir` (never CWD); leading `~/` expands against `user.home`; `~otheruser` is rejected with exit `10`.
- **Done when:** Untrusted CA exits `15`; matching cert with `tls_trust` exits `0` on native binary; relative `tls_trust` never loads a CWD file.
- **Verified by:** `LoopbackGuardAndTlsTest`, `CliSecurityRegressionTest`, `.github/scripts/verify-native.sh`, `spike/stack-gates.md`

### AUTH-05 — Interactive `auth login` with verified-before-write semantics
- **Axes:** `contract` | `0.1` | `must` | `verified-live`
- **Rule:** `jnks auth login [-P <name>]` guards credential path safety first, prints `<url>/me/security/` (never `/me/configure`, which returns `404` on Jenkins `2.580.3` LTS), reads the hidden API token via JDK `System.console().readPassword()` (avoiding Mordant PTY echo under native-image), and verifies `/whoAmI/api/json` **before** persisting `profiles/<name>.yaml`, `config.yaml`, or `credentials.yaml`. A rejected token leaves zero files behind.
- **Done when:** Real PTY login hides the secret (`secret_echoed=False`), writes `0600` credentials, and succeeds on `auth status`; wrong token exits `11` and creates no profile/config/credentials files.
- **Verified by:** `CliWorkflowIntegrationTest`, `CliSecurityRegressionTest`, `.github/scripts/verify-native.sh`

### AUTH-06 — `auth status` and `auth logout`
- **Axes:** `contract` | `0.1` | `must` | `verified-live`
- **Rule:** `jnks auth status [-P <name>]` performs a read-only `GET /whoAmI/api/json` check and reports profile, URL, configured user, and resolved Jenkins user. `jnks auth logout [-P <name>]` removes the stored token; explicit `-P <name>` removes orphaned tokens even if `profiles/<name>.yaml` was already deleted.
- **Done when:** `auth status` returns `0` when valid and `11` after `auth logout`; `auth logout -P deleted` cleans up orphaned entries cleanly.
- **Verified by:** `CliWorkflowIntegrationTest`, `.github/scripts/verify-native.sh`, `spike/jenkins-api.md`

### AUTH-07 — Concurrency-safe credential updates
- **Axes:** `ops` | `0.1` | `must` | `verified-test`
- **Rule:** `FileCredentialStore.save` and `delete` acquire an exclusive `FileChannel.lock()` on a sibling `.credentials.yaml.lock` file before read-modify-write and persist via atomic temp-file (`0600`) + rename (`IO-05`).
- **Done when:** Concurrent multi-threaded `save` calls preserve every profile entry without dropping updates or corrupting `credentials.yaml`.
- **Verified by:** `FileCredentialStoreTest`

### AUTH-08 — Pluggable credential backends (`token_cmd`, OS Keychains)
- **Axes:** `contract` | `0.4` | `must` | `verified-live`
- **Rule:** Support per-profile `token_cmd` argv lists (no shell interpolation, rejected in repo `.aliases.yaml` overlays) and native OS stores (`credential_store: keychain`: macOS Keychain via `/usr/bin/security -i`, Linux Secret Service via `secret-tool`, Windows DPAPI `CurrentUser`) behind `CredentialStore`, streaming secrets strictly over stdin (never argv).
- **Done when:** Configuring `token_cmd` or `credential_store: keychain` supplies tokens with the same `AUTH-01` origin-binding invariants and redaction guarantees as `FileCredentialStore`.
- **Verified by:** `CredentialBackendsTest`, `AuthBackendsIntegrationTest`, `spike/jenkins/README.md` (live native macOS Keychain and token-command round-trip)
