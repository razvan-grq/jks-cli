#!/usr/bin/env bash
set -euo pipefail

# Verifies that the GraalVM native binary `jks` is truly standalone, starts cleanly,
# and upholds the SPEC Section 4 exit-code trap (tool errors never exit 0-5).
#
# Usage: .github/scripts/verify-native.sh [path/to/jks]

BIN_SRC="${1:-cli/build/native/nativeCompile/jks}"

if [[ ! -x "$BIN_SRC" ]]; then
  echo "ERROR: Native binary not found or not executable: $BIN_SRC" >&2
  exit 1
fi

BIN_DIR="$(cd "$(dirname "$BIN_SRC")" && pwd)"
echo "==> Build output directory contents ($BIN_DIR):"
ls -lh "$BIN_DIR"

# Phase 0 follow-up (spike/stack-gates.md finding #6):
# Copy ONLY the `jks` binary into an isolated directory without any sibling
# libawt*.so / libjava.so / libjvm.so shims emitted by GraalVM on Linux.
ISOLATED_DIR="$(mktemp -d)"
trap 'rm -rf "$ISOLATED_DIR"' EXIT
cp "$BIN_SRC" "$ISOLATED_DIR/jks"
chmod +x "$ISOLATED_DIR/jks"
BIN="$ISOLATED_DIR/jks"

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
  otool -L "$BIN"
fi

echo "==> Checking --version (standalone, no companion .so files):"
VERSION_OUT="$("$BIN" --version)"
echo "    output: $VERSION_OUT"
if [[ -z "$VERSION_OUT" ]]; then
  echo "ERROR: --version produced empty output" >&2
  exit 1
fi

echo "==> Measuring warm startup time:"
if command -v python3 >/dev/null 2>&1; then
  python3 - "$BIN" <<'PY'
import subprocess, sys, time
bin_path = sys.argv[1]
runs = []
for _ in range(5):
    t0 = time.perf_counter()
    res = subprocess.run([bin_path, "--version"], capture_output=True, text=True, check=True)
    runs.append((time.perf_counter() - t0) * 1000.0)
print(f"    runs_ms={[round(x, 1) for x in runs]} min={min(runs):.1f}ms")
PY
fi

echo "==> Checking --help exits 0:"
"$BIN" --help >/dev/null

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

# Milestone 1 Slices 3-4 will extend this script with:
#   - Linux private-CA TLS smoke (`tls_trust: /path/to/ca.pem` via `jks api` against a local Python HTTPS server)
#   - Linux real-PTY hidden prompt check (`jks auth login` via Python `pty`, asserting token is never echoed)

echo "==> All native binary checks PASSED."
