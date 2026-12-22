# Domain: `API` — Read-Only Escape Hatch, Scoping & Request Discipline

---

### API-01 — Read-only `GET` discipline & strict structural allowlist (`jnks api`)
- **Axes:** `invariant` | `0.1` | `must` | `verified-live`
- **Rule:** All read commands (`auth status`, `profile list`, `job *`, `run list/view/watch/log/params/artifacts/download/save`, `alias *`) and `jnks api <path>` issue `GET` requests only. `ApiPathPolicy` validates `jnks api` paths against a strict whole-path structural grammar:
  - Rejects full URLs, `//`, `\`, `?`/`#` in path (use `--query k=v`), whitespace/control chars, and `;` matrix parameters (raw, `%3B`, `%253B`).
  - Checks every segment raw, decoded once and decoded twice: none may be `.` or `..` (`%2e%2e`, `%252E%252E`) or contain `\`, and neither the raw nor the once-decoded form may contain `/` (`%2F`, `..%2F..%2Fbuild`). A `/` that appears only after the second decode (`%252F`) is how Jenkins names multibranch children (`feature%252Fx`, `NAMING-02`) and is allowed, provided no `/`-separated component of the twice-decoded segment is empty, `.` or `..` (`x%252F..%252Fbuild` is refused).
  - Under `/job/...`, accepts only job-level `/api/json|xml` or `<buildRef>` (`<digits>` or `last*Build`) followed by `/api/json|xml`, `/consoleText`, `/timestamps`, `/wfapi[/describe|/artifacts]`, `/execution/node/<digits>/wfapi/<describe|log>`, `/logText/progressiveText|progressiveHtml`, `/testReport[/api/json|xml]`, or `/artifact/<path>`.
  - Refuses `/build*`, `/doDelete`, `/disable`, `/stop`, `/polling`, `/script`, `/manage`, `/queue/cancelItem`, and branches named `artifact` with `/build`.
- **Done when:** All mutating, matrix, and encoded-separator paths (`..%2F..%2Fbuild`, `a%2Fb`, `%252E%252E`, `x%252F..%252Fbuild`) exit `10`; multibranch child segments such as `feature%252Fx`, and every branch of the spike seed, are allowed; `artifact/a..b.txt`, `artifact/build/output.jar`, and `execution/node/12/wfapi/log` are allowed; live Jenkins `2.580.3` confirmed `HTTP 400`/`405` as server-side defense-in-depth.
- **Verified by:** `ApiPathPolicyTest`, `JenkinsClientAndArchiverTest`, `spike/jenkins-api.md`

### API-02 — Configured-job scoping for `jnks api`
- **Axes:** `invariant` | `0.1` | `must` | `verified-test`
- **Rule:** When `allow_unrestricted_api: false` (default), `jnks api` allows only `/whoAmI[/api/json|xml]`, `/queue/item/<digits>/api/json|xml`, and `/job/<configured>...` (or multibranch children beneath a configured job). Root listings (`/api/json`, `/api/xml`, `/queue/api/json`, `/queue/api/xml`), `/view/...`, and unlisted `/job/...` paths are refused with exit `10` unless `allow_unrestricted_api: true` is set in the profile.
- **Done when:** Root `/api/json`, `/queue/api/json`, `/view/...`, and unlisted `/job/...` exit `10` in scoped mode and succeed when `allow_unrestricted_api: true`; a multibranch child of a configured job (`/job/<configured>/job/feature%252Fx/1/api/json`) is allowed in scoped mode.
- **Verified by:** `ApiPathPolicyTest`, `CliSecurityRegressionTest`

### API-03 — Gentle API usage, header & idle stream timeouts, and server-error classification
- **Axes:** `ops` | `0.1` | `must` | `verified-test`
- **Rule:** Batch listing uses `tree=` queries. `run watch` defaults to `--interval 20s` and enforces a minimum poll interval floor (`5s`; intervals below floor exit `10`). HTTP requests enforce a configurable **header timeout** (`request_timeout_seconds`, default `30s`) while waiting for response headers and a configurable **per-chunk idle timeout** (`idle_timeout_seconds`, default `30s`) while streaming response bodies — so steady long-running log/artifact transfers succeed while stalled servers or stalled mid-body streams fail cleanly with exit `15`. Malformed server payloads (e.g. `ftp://` redirect or `{}` run JSON with `number <= 0`) map to `RuntimeJnksException` (exit `15`), never `UsageException` (exit `10`).
- **Done when:** `--interval 1s` exits `10`; stalled header server exits `15`; steady multi-chunk stream longer than `requestTimeoutMillis` succeeds; mid-body stall longer than `idleTimeoutMillis` exits `15`; `ftp://` redirect and `{}` run JSON exit `15`.
- **Verified by:** `CliWorkflowIntegrationTest`, `JenkinsSecurityRegressionTest`

### API-04 — Proxy handling (`HTTPS_PROXY`/`NO_PROXY`) & real artifact redirect verification
- **Axes:** `compat` | `0.2` | `should` | `verified-live`
- **Rule:** `EnvProxySelector` wires `HTTPS_PROXY`/`https_proxy`, `HTTP_PROXY`/`http_proxy`, and `NO_PROXY`/`no_proxy` (exact hosts, `.domain` suffixes, `:port`, IPv6 brackets, `*`) into JDK's `HttpClient` under both JVM and GraalVM native-image, falling back to `ProxySelector.getDefault()` when unset. Real cross-origin artifact redirects strip auth cleanly per `AUTH-03`.
- **Done when:** Native binary respects proxy env vars and `NO_PROXY` cleanly, verified by unit tests and live native proxy check.
- **Verified by:** `EnvProxySelectorTest`, `JenkinsSecurityRegressionTest`
