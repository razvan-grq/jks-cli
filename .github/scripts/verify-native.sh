#!/usr/bin/env bash
set -euo pipefail

# Verifies that the GraalVM native binary `jnks` is truly standalone, starts cleanly,
# upholds the SPEC Section 4 exit-code trap, validates private-CA TLS (`tls_trust: /path/to/ca.pem`),
# and hides API tokens in a real PTY (`jnks auth login` via JDK System.console().readPassword()).
#
# Usage: .github/scripts/verify-native.sh [path/to/jnks] [readonly|all]

BIN_SRC="${1:-cli/build/native/nativeCompile/jnks}"
EXPECTED_EDITION="${2:-}"

if [[ ! -x "$BIN_SRC" ]]; then
  echo "ERROR: Native binary not found or not executable: $BIN_SRC" >&2
  exit 1
fi

BIN_DIR="$(cd "$(dirname "$BIN_SRC")" && pwd)"
echo "==> Build output directory contents ($BIN_DIR):"
ls -lh "$BIN_DIR"

# Phase 0 follow-up (spike/stack-gates.md finding #6):
# Copy ONLY the `jnks` binary into an isolated directory without any sibling
# libawt*.so / libjava.so / libjvm.so shims emitted by GraalVM on Linux.
ISOLATED_DIR="$(mktemp -d)"
trap 'rm -rf "$ISOLATED_DIR"' EXIT
cp "$BIN_SRC" "$ISOLATED_DIR/jnks"
chmod +x "$ISOLATED_DIR/jnks"
BIN="$ISOLATED_DIR/jnks"

echo "==> Checking dynamic library dependencies:"
if command -v ldd >/dev/null 2>&1; then
  LDD_OUT="$(ldd "$BIN" || true)"
  echo "$LDD_OUT"
  if echo "$LDD_OUT" | grep -q "not found"; then
    echo "ERROR: Standalone binary has unresolved shared library dependencies!" >&2
    exit 1
  fi
  if echo "$LDD_OUT" | grep -qi "libawt"; then
    echo "ERROR: Standalone binary links against libawt!" >&2
    exit 1
  fi
elif command -v otool >/dev/null 2>&1; then
  OTOOL_OUT="$(otool -L "$BIN")"
  echo "$OTOOL_OUT"
  NON_SYSTEM_LIBS="$(echo "$OTOOL_OUT" | tail -n +2 | awk '{print $1}' | grep -Ev '^(/usr/lib/|/System/Library/|@)' || true)"
  if [[ -n "$NON_SYSTEM_LIBS" ]]; then
    echo "ERROR: Standalone macOS binary links non-system libraries:" >&2
    echo "$NON_SYSTEM_LIBS" >&2
    exit 1
  fi
fi

echo "==> Checking --version (standalone, no companion .so files):"
VERSION_OUT="$("$BIN" --version)"
echo "    output: $VERSION_OUT"
if [[ -z "$VERSION_OUT" ]]; then
  echo "ERROR: --version produced empty output" >&2
  exit 1
fi

echo "==> Measuring warm startup time:"
python3 - "$BIN" <<'PY'
import subprocess, sys, time
bin_path = sys.argv[1]
runs = []
for _ in range(5):
    t0 = time.perf_counter()
    subprocess.run([bin_path, "--version"], capture_output=True, text=True, check=True)
    runs.append((time.perf_counter() - t0) * 1000.0)
print(f"    runs_ms={[round(x, 1) for x in runs]} min={min(runs):.1f}ms")
PY

echo "==> Checking --help exits 0:"
"$BIN" --help >/dev/null

echo "==> Checking that the embedded agent skill matches SKILL.md:"
"$BIN" skill | cmp - "$(dirname "${BASH_SOURCE[0]}")/../../SKILL.md"

if [[ -n "$EXPECTED_EDITION" && "$EXPECTED_EDITION" != "readonly" && "$EXPECTED_EDITION" != "all" ]]; then
  echo "ERROR: Invalid expected edition '$EXPECTED_EDITION' (expected 'readonly' or 'all')" >&2
  exit 1
fi

if [[ "$EXPECTED_EDITION" == "readonly" ]]; then
  if [[ "$VERSION_OUT" != *"(read-only)"* ]]; then
    echo "ERROR: Expected '(read-only)' in version output, got: $VERSION_OUT" >&2
    exit 1
  fi
  set +e
  START_ERR="$("$BIN" run start 2>&1 >/dev/null)"
  RC_START=$?
  API_ERR="$("$BIN" api 2>&1 >/dev/null)"
  RC_API=$?
  set -e
  if [[ "$RC_START" -ne 10 || "$RC_API" -ne 10 ]]; then
    echo "ERROR: Expected exit 10 on run start ($RC_START) and api ($RC_API) in read-only edition" >&2
    exit 1
  fi
  if [[ "$START_ERR" != *"no such subcommand"* || "$API_ERR" != *"no such subcommand"* ]]; then
    echo "ERROR: Expected 'no such subcommand' on omitted readonly commands (got: start='$START_ERR', api='$API_ERR')" >&2
    exit 1
  fi
  echo "==> Verified read-only edition restrictions (rc=10, omitted subcommands)."
elif [[ "$EXPECTED_EDITION" == "all" ]]; then
  "$BIN" run start --help >/dev/null
  echo "==> Verified full (-all) edition includes run start."
fi

echo "==> Checking exit-code trap (unknown option must exit 10, never 0-5):"
set +e
ERR_OUT="$("$BIN" --nonexistent-flag 2>&1 >/dev/null)"
RC=$?
set -e
echo "    rc=$RC stderr=$ERR_OUT"
if [[ "$RC" -ne 10 ]]; then
  echo "ERROR: Expected exit code 10 for unknown option, got $RC" >&2
  exit 1
fi
if [[ -z "$ERR_OUT" ]]; then
  echo "ERROR: Expected non-empty stderr for unknown option" >&2
  exit 1
fi

echo "==> Checking private-CA TLS (tls_trust) + real-PTY hidden prompt (jnks auth login):"
cat > "$ISOLATED_DIR/openssl.cnf" <<'EOF'
[req]
distinguished_name = dn
x509_extensions = v3_ext
prompt = no

[dn]
CN = 127.0.0.1

[v3_ext]
basicConstraints = CA:TRUE
keyUsage = digitalSignature, keyEncipherment, keyCertSign
extendedKeyUsage = serverAuth
subjectAltName = IP:127.0.0.1, DNS:localhost
EOF

openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:prime256v1 -nodes \
  -keyout "$ISOLATED_DIR/server.key" \
  -out "$ISOLATED_DIR/ca.pem" \
  -days 1 \
  -config "$ISOLATED_DIR/openssl.cnf" 2>/dev/null

python3 - "$BIN" "$ISOLATED_DIR" <<'PY'
import base64
import http.server
import json
import os
import pty
import select
import ssl
import stat
import subprocess
import sys
import threading
import time

bin_path = sys.argv[1]
work_dir = sys.argv[2]
ca_pem = os.path.join(work_dir, "ca.pem")
key_pem = os.path.join(work_dir, "server.key")

SECRET = "pty-canary-secret-987654"
EXPECTED_AUTH = "Basic " + base64.b64encode(f"ci-user:{SECRET}".encode()).decode()

class Handler(http.server.BaseHTTPRequestHandler):
    def do_GET(self):
        if self.path.startswith("/whoAmI/api/json"):
            if self.headers.get("Authorization") != EXPECTED_AUTH:
                self.send_response(401)
                self.end_headers()
                self.wfile.write(b"Unauthorized")
                return
            payload = json.dumps({
                "_class": "hudson.security.WhoAmI",
                "anonymous": False,
                "authenticated": True,
                "authorities": ["authenticated"],
                "name": "ci-user",
            }).encode()
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(payload)))
            self.end_headers()
            self.wfile.write(payload)
            return
        self.send_response(404)
        self.end_headers()

    def log_message(self, fmt, *args):
        pass

httpd = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Handler)
port = httpd.server_address[1]
ssl_ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
ssl_ctx.load_cert_chain(certfile=ca_pem, keyfile=key_pem)
httpd.socket = ssl_ctx.wrap_socket(httpd.socket, server_side=True)
thread = threading.Thread(target=httpd.serve_forever, daemon=True)
thread.start()

try:
    origin = f"https://127.0.0.1:{port}"
    cfg_dir = os.path.join(work_dir, "jnks-config")
    profiles_dir = os.path.join(cfg_dir, "profiles")
    os.makedirs(profiles_dir, exist_ok=True)

    # Profile A: NO tls_trust (must reject untrusted private CA with exit 15)
    with open(os.path.join(profiles_dir, "untrusted.yaml"), "w") as f:
        f.write(f"url: {origin}\nuser: ci-user\n")

    # Profile B: WITH tls_trust: ca.pem (must succeed with exit 0)
    with open(os.path.join(profiles_dir, "trusted.yaml"), "w") as f:
        f.write(f"url: {origin}\nuser: ci-user\ntls_trust: {ca_pem}\n")

    creds_path = os.path.join(cfg_dir, "credentials.yaml")
    with open(creds_path, "w") as f:
        f.write(
            "profiles:\n"
            f"  untrusted:\n    origin: {origin}\n    token: \"{SECRET}\"\n"
            f"  trusted:\n    origin: {origin}\n    token: \"{SECRET}\"\n"
        )
    os.chmod(creds_path, 0o600)

    base_env = os.environ.copy()
    base_env["JNKS_CONFIG_DIR"] = cfg_dir
    base_env.pop("JNKS_CREDENTIALS", None)
    base_env.pop("JNKS_PROFILE", None)

    # Check 1: Untrusted CA must fail with exit 15
    res_untrusted = subprocess.run(
        [bin_path, "-P", "untrusted", "auth", "status", "--json"],
        capture_output=True, text=True, env=base_env,
    )
    print(f"    TLS_UNTRUSTED rc={res_untrusted.returncode}")
    if res_untrusted.returncode != 15:
        raise AssertionError(f"Expected exit 15 for untrusted CA, got {res_untrusted.returncode}: {res_untrusted.stderr}")

    # Check 2: Custom PEM CA (`tls_trust`) must succeed with exit 0
    res_trusted = subprocess.run(
        [bin_path, "-P", "trusted", "auth", "status", "--json"],
        capture_output=True, text=True, env=base_env,
    )
    print(f"    TLS_CA_PEM rc={res_trusted.returncode} bytes={len(res_trusted.stdout)}")
    if res_trusted.returncode != 0 or "ci-user" not in res_trusted.stdout:
        raise AssertionError(f"Expected exit 0 + ci-user with ca.pem, got rc={res_trusted.returncode}: {res_trusted.stderr}")

    # Check 3: Real PTY hidden prompt (`jnks auth login -P ptytest`)
    with open(os.path.join(profiles_dir, "ptytest.yaml"), "w") as f:
        f.write(f"url: {origin}\nuser: ci-user\ntls_trust: {ca_pem}\n")

    master_fd, slave_fd = pty.openpty()
    proc = subprocess.Popen(
        [bin_path, "auth", "login", "-P", "ptytest"],
        stdin=slave_fd,
        stdout=slave_fd,
        stderr=slave_fd,
        env=base_env,
        close_fds=True,
    )
    os.close(slave_fd)

    captured = bytearray()
    sent_token = False
    deadline = time.monotonic() + 20.0
    try:
        while time.monotonic() < deadline:
            ready, _, _ = select.select([master_fd], [], [], 0.1)
            if ready:
                try:
                    chunk = os.read(master_fd, 4096)
                except OSError:
                    break
                if not chunk:
                    break
                captured.extend(chunk)
                if (not sent_token) and (b"API token for " in captured):
                    os.write(master_fd, (SECRET + "\n").encode())
                    sent_token = True
            elif proc.poll() is not None:
                break
        rc = proc.wait(timeout=5)
    finally:
        os.close(master_fd)

    pty_text = captured.decode("utf-8", errors="replace")
    secret_echoed = SECRET in pty_text
    print(f"    PTY_LOGIN rc={rc} sent_token={sent_token} secret_echoed={secret_echoed}")
    if rc != 0:
        raise AssertionError(f"PTY auth login failed (rc={rc}): {pty_text!r}")
    if not sent_token:
        raise AssertionError(f"Never observed API token prompt in PTY output: {pty_text!r}")
    if secret_echoed:
        raise AssertionError(f"SECURITY FAILURE: API token was echoed in PTY output: {pty_text!r}")

    mode = stat.S_IMODE(os.stat(creds_path).st_mode)
    if mode != 0o600:
        raise AssertionError(f"Expected credentials.yaml mode 0600, got {oct(mode)}")

    # Check 4: Verify saved credential via `jnks auth status -P ptytest --json`
    res_status = subprocess.run(
        [bin_path, "auth", "status", "-P", "ptytest", "--json"],
        capture_output=True, text=True, env=base_env,
    )
    print(f"    AUTH_STATUS rc={res_status.returncode}")
    if res_status.returncode != 0:
        raise AssertionError(f"auth status failed: {res_status.stderr}")
    parsed = json.loads(res_status.stdout)
    if parsed.get("schema_version") != 1 or parsed.get("authenticated") is not True:
        raise AssertionError(f"Unexpected auth status JSON: {parsed}")

    # Check 5: Non-TTY `auth login` must fail cleanly with exit 11 (AUTH-05)
    res_notty = subprocess.run(
        [bin_path, "auth", "login", "-P", "ptytest"],
        stdin=subprocess.DEVNULL,
        capture_output=True, text=True, env=base_env,
    )
    print(f"    NON_TTY_LOGIN rc={res_notty.returncode}")
    if res_notty.returncode != 11:
        raise AssertionError(f"Expected exit 11 for non-TTY auth login, got {res_notty.returncode}: {res_notty.stderr}")

    # Check 6: World-readable `0644` credentials.yaml must be refused with exit 11 (AUTH-01)
    os.chmod(creds_path, 0o644)
    res_perm = subprocess.run(
        [bin_path, "auth", "status", "-P", "ptytest", "--json"],
        capture_output=True, text=True, env=base_env,
    )
    print(f"    INSECURE_CREDS_0644 rc={res_perm.returncode}")
    if res_perm.returncode != 11:
        raise AssertionError(f"Expected exit 11 for 0644 credentials.yaml, got {res_perm.returncode}: {res_perm.stderr}")
finally:
    httpd.shutdown()
    httpd.server_close()
PY

echo "==> All native binary checks PASSED."
