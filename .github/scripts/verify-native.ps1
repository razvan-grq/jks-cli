param(
    [Parameter(Mandatory = $true)]
    [string]$BinaryPath,
    [string]$ExpectedEdition = ""
)

$ErrorActionPreference = "Stop"

if (-not (Test-Path -Path $BinaryPath -PathType Leaf)) {
    throw "Native binary not found at: $BinaryPath"
}

$isolatedDir = Join-Path ([System.IO.Path]::GetTempPath()) ("jnks-native-verify-" + [System.Guid]::NewGuid().ToString("N"))
New-Item -ItemType Directory -Path $isolatedDir | Out-Null

try {
    $bin = Join-Path $isolatedDir "jnks.exe"
    Copy-Item -Path $BinaryPath -Destination $bin

    Write-Host "==> Checking --version (standalone isolated copy):"
    $versionOut = & $bin --version
    if ($LASTEXITCODE -ne 0) {
        throw "jnks --version exited with $LASTEXITCODE"
    }
    Write-Host "    output: $versionOut"

    Write-Host "==> Measuring warm startup time (5 runs):"
    $times = @()
    for ($i = 0; $i -lt 5; $i++) {
        $sw = [System.Diagnostics.Stopwatch]::StartNew()
        & $bin --version | Out-Null
        $sw.Stop()
        $times += [math]::Round($sw.Elapsed.TotalMilliseconds, 1)
    }
    $minMs = ($times | Measure-Object -Minimum).Minimum
    Write-Host "    runs_ms=[$($times -join ', ')] min=${minMs}ms"
    if ($minMs -gt 500) {
        throw "Warm startup too slow: ${minMs}ms (limit 500ms)"
    }

    Write-Host "==> Checking --help exits 0:"
    & $bin --help | Out-Null
    if ($LASTEXITCODE -ne 0) {
        throw "jnks --help exited with $LASTEXITCODE"
    }

    Write-Host "==> Checking exit-code trap (unknown option must exit 10):"
    $errOut = & $bin --nonexistent-flag 2>&1 | Out-String
    $trapRc = $LASTEXITCODE
    Write-Host "    rc=$trapRc"
    if ($trapRc -ne 10) {
        throw "Expected exit code 10 for unknown option, got $trapRc ($errOut)"
    }

    Write-Host "==> Checking PowerShell completion output:"
    $compOut = & $bin completion powershell | Out-String
    if ($LASTEXITCODE -ne 0 -or $compOut -notmatch "Register-ArgumentCompleter") {
        throw "jnks completion powershell failed (rc=$LASTEXITCODE)"
    }

    Write-Host "==> Checking that the embedded agent skill matches SKILL.md (LF line endings):"
    $skillFile = Join-Path $isolatedDir "SKILL.md"
    & $bin skill -o $skillFile
    if ($LASTEXITCODE -ne 0) { throw "jnks skill -o exited with $LASTEXITCODE" }
    $repoSkill = Join-Path $PSScriptRoot "..\..\SKILL.md"
    if ((Get-FileHash -LiteralPath $skillFile).Hash -ne (Get-FileHash -LiteralPath $repoSkill).Hash) {
        throw "jnks skill differs from SKILL.md"
    }
    if ([System.IO.File]::ReadAllBytes($skillFile) -contains 13) {
        throw "jnks skill has CRLF line endings; SKILL.md must be checked out with LF (.gitattributes)"
    }

    if ($ExpectedEdition -eq "readonly") {
        if ($versionOut -notmatch "\(read-only\)") {
            throw "Expected '(read-only)' in version output, got: $versionOut"
        }
        & $bin run start 2>&1 | Out-Null
        if ($LASTEXITCODE -ne 10) { throw "Expected exit 10 for 'run start' in read-only edition, got $LASTEXITCODE" }
        & $bin api /whoAmI/api/json 2>&1 | Out-Null
        if ($LASTEXITCODE -ne 10) { throw "Expected exit 10 for 'api' in read-only edition, got $LASTEXITCODE" }
        Write-Host "==> Verified read-only edition restrictions (rc=10 on run start & api)."
    } elseif ($ExpectedEdition -eq "all") {
        & $bin run start --help | Out-Null
        if ($LASTEXITCODE -ne 0) { throw "Expected exit 0 for 'run start --help' in full edition, got $LASTEXITCODE" }
        Write-Host "==> Verified full (-all) edition includes run start."
    }

    Write-Host "==> Checking private-CA TLS (tls_trust) + Windows NTFS owner-only ACL enforcement:"
    $opensslCmd = Get-Command openssl -ErrorAction SilentlyContinue
    if (-not $opensslCmd) {
        $gitOpenSsl = "C:\Program Files\Git\usr\bin\openssl.exe"
        if (Test-Path $gitOpenSsl) { $opensslPath = $gitOpenSsl } else { throw "openssl not found on Windows runner" }
    } else {
        $opensslPath = $opensslCmd.Source
    }

    $opensslCnf = Join-Path $isolatedDir "openssl.cnf"
    @"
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
"@ | Set-Content -Path $opensslCnf -Encoding Ascii

    $serverKey = Join-Path $isolatedDir "server.key"
    $caPem = Join-Path $isolatedDir "ca.pem"
    & $opensslPath req -x509 -newkey ec -pkeyopt ec_paramgen_curve:prime256v1 -nodes `
        -keyout $serverKey -out $caPem -days 1 -config $opensslCnf 2>$null
    if ($LASTEXITCODE -ne 0) { throw "openssl cert generation failed" }

    $pyScript = @'
import base64, http.server, json, os, ssl, subprocess, sys, threading

bin_path, work_dir = sys.argv[1], sys.argv[2]
ca_pem = os.path.join(work_dir, "ca.pem")
key_pem = os.path.join(work_dir, "server.key")
SECRET = "win-canary-secret-12345"
EXPECTED_AUTH = "Basic " + base64.b64encode(f"ci-user:{SECRET}".encode()).decode()

class Handler(http.server.BaseHTTPRequestHandler):
    def do_GET(self):
        if self.path.startswith("/whoAmI/api/json"):
            if self.headers.get("Authorization") != EXPECTED_AUTH:
                self.send_response(401)
                self.end_headers()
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
threading.Thread(target=httpd.serve_forever, daemon=True).start()

try:
    origin = f"https://127.0.0.1:{port}"
    cfg_dir = os.path.join(work_dir, "jnks-config")
    profiles_dir = os.path.join(cfg_dir, "profiles")
    os.makedirs(profiles_dir, exist_ok=True)
    with open(os.path.join(profiles_dir, "untrusted.yaml"), "w") as f:
        f.write(f"url: {origin}\nuser: ci-user\n")
    with open(os.path.join(profiles_dir, "trusted.yaml"), "w") as f:
        f.write(f"url: {origin}\nuser: ci-user\ntls_trust: {ca_pem.replace(os.sep, '/')}\n")

    creds_path = os.path.join(cfg_dir, "credentials.yaml")
    with open(creds_path, "w") as f:
        f.write(
            "profiles:\n"
            f'  untrusted:\n    origin: {origin}\n    token: "{SECRET}"\n'
            f'  trusted:\n    origin: {origin}\n    token: "{SECRET}"\n'
        )

    env = os.environ.copy()
    env["JNKS_CONFIG_DIR"] = cfg_dir
    env.pop("JNKS_CREDENTIALS", None)
    env.pop("JNKS_PROFILE", None)

    # 1. Loose ACL (Everyone:R) must be refused with exit 11
    subprocess.check_call(["icacls", creds_path, "/grant", "Everyone:(R)"], stdout=subprocess.DEVNULL)
    res_loose = subprocess.run([bin_path, "-P", "trusted", "auth", "status", "--json"], capture_output=True, text=True, env=env)
    print(f"    WIN_ACL_LOOSE rc={res_loose.returncode}")
    if res_loose.returncode != 11:
        raise AssertionError(f"Expected exit 11 for Everyone:R ACL, got {res_loose.returncode}: {res_loose.stderr}")

    # 2. Reset explicit ACEs (removes Everyone:R) and tighten ACL to current user only
    user = os.environ["USERNAME"]
    subprocess.check_call(["icacls", creds_path, "/reset"], stdout=subprocess.DEVNULL)
    subprocess.check_call(["icacls", creds_path, "/inheritance:r", "/grant:r", f"{user}:(R,W)"], stdout=subprocess.DEVNULL)

    # 3. Untrusted CA must fail with exit 15
    res_untrusted = subprocess.run([bin_path, "-P", "untrusted", "auth", "status", "--json"], capture_output=True, text=True, env=env)
    print(f"    TLS_UNTRUSTED rc={res_untrusted.returncode}")
    if res_untrusted.returncode != 15:
        raise AssertionError(f"Expected exit 15 for untrusted CA, got {res_untrusted.returncode}: {res_untrusted.stderr}")

    # 4. Trusted CA (`tls_trust`) must succeed with exit 0
    res_trusted = subprocess.run([bin_path, "-P", "trusted", "auth", "status", "--json"], capture_output=True, text=True, env=env)
    print(f"    TLS_CA_PEM rc={res_trusted.returncode} bytes={len(res_trusted.stdout)}")
    if res_trusted.returncode != 0 or "ci-user" not in res_trusted.stdout:
        raise AssertionError(f"Expected exit 0 + ci-user, got rc={res_trusted.returncode}: {res_trusted.stderr}")
finally:
    httpd.shutdown()
'@
    $pyFile = Join-Path $isolatedDir "verify_tls_acl.py"
    Set-Content -Path $pyFile -Value $pyScript -Encoding Utf8
    & python $pyFile $bin $isolatedDir
    if ($LASTEXITCODE -ne 0) {
        throw "Windows TLS/ACL verification failed (rc=$LASTEXITCODE)"
    }

    Write-Host "==> All Windows native binary checks PASSED."
} finally {
    Remove-Item -Path $isolatedDir -Recurse -Force -ErrorAction SilentlyContinue
}
