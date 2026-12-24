#!/usr/bin/env sh
# Zero-dependency POSIX installer for jnks (macOS arm64/x86_64, Linux amd64/arm64).
# Downloads the requested GitHub Release tarball and checksums.txt, verifies SHA-256,
# installs `jnks` into ~/.local/bin (or --install-dir), and places companion docs/SKILL.md
# alongside in ~/.local/share/jnks.
#
# Usage:
#   sh install.sh                         # Installs latest read-only default release
#   sh install.sh --all                   # Installs latest full (-all) release
#   sh install.sh --version v0.7.2        # Installs a specific tag
#   sh install.sh --install-dir /usr/local/bin

set -eu

REPO="${JNKS_REPO:-razvan-grq/jnks-cli}"
VERSION="${JNKS_VERSION:-latest}"
EDITION="${JNKS_EDITION:-readonly}"
INSTALL_DIR="${JNKS_INSTALL_DIR:-$HOME/.local/bin}"
SHARE_DIR="${XDG_DATA_HOME:-$HOME/.local/share}/jnks"

usage() {
    cat <<'EOF'
Usage: install.sh [OPTIONS]

Options:
  --all                 Install the full (-all) edition instead of the read-only default
  --version <tag>       Install a specific release tag (default: latest)
  --install-dir <dir>   Binary install directory (default: ~/.local/bin)
  --repo <owner/repo>   GitHub repository (default: razvan-grq/jnks-cli)
  -h, --help            Show this help message
EOF
}

while [ "$#" -gt 0 ]; do
    case "$1" in
        --all)
            EDITION="all"
            shift
            ;;
        --version)
            [ "$#" -ge 2 ] || { echo "Error: --version requires a value" >&2; exit 2; }
            VERSION="$2"
            shift 2
            ;;
        --install-dir)
            [ "$#" -ge 2 ] || { echo "Error: --install-dir requires a value" >&2; exit 2; }
            INSTALL_DIR="$2"
            shift 2
            ;;
        --repo)
            [ "$#" -ge 2 ] || { echo "Error: --repo requires a value" >&2; exit 2; }
            REPO="$2"
            shift 2
            ;;
        -h|--help)
            usage
            exit 0
            ;;
        *)
            echo "Error: unknown option '$1'" >&2
            usage >&2
            exit 2
            ;;
    esac
done

detect_target() {
    os="$(uname -s)"
    arch="$(uname -m)"

    case "$os" in
        Linux)  os_part="linux" ;;
        Darwin) os_part="macos" ;;
        *)
            echo "Error: unsupported OS '$os' (use scripts/install.ps1 on Windows)" >&2
            exit 1
            ;;
    esac

    case "$arch" in
        x86_64|amd64)
            if [ "$os_part" = "linux" ]; then
                arch_part="amd64"
            else
                arch_part="x86_64"
            fi
            ;;
        aarch64|arm64)
            arch_part="arm64"
            ;;
        *)
            echo "Error: unsupported architecture '$arch'" >&2
            exit 1
            ;;
    esac

    printf '%s-%s' "$os_part" "$arch_part"
}

download() {
    url="$1"
    dest="$2"
    if command -v curl >/dev/null 2>&1; then
        curl --proto '=https' --tlsv1.2 -fsSL -H "User-Agent: jnks-installer" "$url" -o "$dest"
    elif command -v wget >/dev/null 2>&1; then
        wget --https-only --secure-protocol=TLSv1_2 -qO "$dest" --header="User-Agent: jnks-installer" "$url"
    else
        echo "Error: either curl or wget is required" >&2
        exit 1
    fi
}

sha256_file() {
    file="$1"
    if command -v sha256sum >/dev/null 2>&1; then
        sha256sum "$file" | awk '{print $1}'
    elif command -v shasum >/dev/null 2>&1; then
        shasum -a 256 "$file" | awk '{print $1}'
    else
        echo "Error: neither sha256sum nor shasum is available for checksum verification" >&2
        exit 1
    fi
}

resolve_latest_tag() {
    meta_file="$1"
    # Prefer the non-API /releases/latest redirect (not subject to GitHub's 60 req/hr unauthenticated API limit).
    if command -v curl >/dev/null 2>&1; then
        effective_url="$(curl --proto '=https' --tlsv1.2 -fsSL -o /dev/null -w '%{url_effective}' -H "User-Agent: jnks-installer" "https://github.com/$REPO/releases/latest" || true)"
        case "$effective_url" in
            */releases/tag/*)
                tag_part="${effective_url##*/releases/tag/}"
                tag_part="${tag_part%%\?*}"
                tag_part="${tag_part%%#*}"
                printf '%s' "$tag_part"
                return 0
                ;;
        esac
    fi
    download "https://api.github.com/repos/$REPO/releases/latest" "$meta_file"
    sed -n 's/.*"tag_name"[[:space:]]*:[[:space:]]*"\([^"]*\)".*/\1/p' "$meta_file" | head -n 1
}

resolve_tag() {
    if [ "$VERSION" = "latest" ]; then
        tag="$(resolve_latest_tag "$1")"
        if [ -z "$tag" ]; then
            echo "Error: could not determine latest release tag from GitHub" >&2
            exit 1
        fi
    else
        case "$VERSION" in
            v*) tag="$VERSION" ;;
            *)  tag="v$VERSION" ;;
        esac
    fi

    if [ "$EDITION" = "all" ]; then
        case "$tag" in
            *-all) ;;
            *)     tag="${tag}-all" ;;
        esac
    fi

    printf '%s' "$tag"
}

# Releases before 0.7.0 were published as `jks` and need the installer from their own tag.
require_renamed_release() {
    case "$1" in
        v0.[0-6].*)
            echo "Error: $1 was released under the former name jks. Install it with:" >&2
            echo "  curl -fsSL https://raw.githubusercontent.com/$REPO/$1/scripts/install.sh | sh -s -- --version $1" >&2
            exit 1
            ;;
    esac
}

TARGET="$(detect_target)"
TMP_DIR="$(mktemp -d "${TMPDIR:-/tmp}/jnks-install.XXXXXX")"
cleanup() {
    rm -rf "$TMP_DIR"
}
trap cleanup EXIT
trap 'cleanup; trap - INT; kill -INT $$' INT
trap 'cleanup; trap - TERM; kill -TERM $$' TERM

TAG="$(resolve_tag "$TMP_DIR/release.json")"
require_renamed_release "$TAG"
ARCHIVE="jnks-${TAG}-${TARGET}.tar.gz"
BASE_URL="https://github.com/${REPO}/releases/download/${TAG}"

echo "Downloading ${ARCHIVE} (${TAG})..."
download "${BASE_URL}/${ARCHIVE}" "${TMP_DIR}/${ARCHIVE}"
download "${BASE_URL}/checksums.txt" "${TMP_DIR}/checksums.txt"

EXPECTED_HASH="$(tr -d '\r' < "${TMP_DIR}/checksums.txt" | awk -v file="$ARCHIVE" '$2 == file || $2 == "*" file {print tolower($1); exit}')"
if [ -z "$EXPECTED_HASH" ]; then
    echo "Error: checksum entry for ${ARCHIVE} not found in checksums.txt" >&2
    exit 1
fi

ACTUAL_HASH="$(sha256_file "${TMP_DIR}/${ARCHIVE}" | tr '[:upper:]' '[:lower:]')"
if [ "$ACTUAL_HASH" != "$EXPECTED_HASH" ]; then
    echo "Error: SHA-256 mismatch for ${ARCHIVE}: expected ${EXPECTED_HASH}, got ${ACTUAL_HASH}" >&2
    exit 1
fi
echo "SHA-256 verified (${ACTUAL_HASH})."

tar -xzf "${TMP_DIR}/${ARCHIVE}" -C "$TMP_DIR"
EXTRACTED_DIR="${TMP_DIR}/jnks-${TAG}-${TARGET}"

mkdir -p "$INSTALL_DIR" "$SHARE_DIR"
install -m 0755 "${EXTRACTED_DIR}/jnks" "${INSTALL_DIR}/jnks"

for doc in SKILL.md README.md LICENSE jnks-logo.png; do
    if [ -f "${EXTRACTED_DIR}/${doc}" ]; then
        cp "${EXTRACTED_DIR}/${doc}" "${SHARE_DIR}/${doc}"
    fi
done

VER="$("${INSTALL_DIR}/jnks" --version)"
echo "Installed: ${VER} -> ${INSTALL_DIR}/jnks"
echo "Companion docs: ${SHARE_DIR}"
if [ -f "${SHARE_DIR}/SKILL.md" ]; then
    echo "Using an AI agent? Copy ${SHARE_DIR}/SKILL.md into its skills folder so it uses jnks safely."
fi

if [ -x "${INSTALL_DIR}/jks" ]; then
    echo "The former jks command is still at ${INSTALL_DIR}/jks; delete it once you no longer need it."
fi

case ":${PATH}:" in
    *":${INSTALL_DIR}:"*) ;;
    *)
        echo ""
        echo "Note: ${INSTALL_DIR} is not currently on your PATH. Add it to your shell profile:"
        echo "  export PATH=\"${INSTALL_DIR}:\$PATH\""
        ;;
esac

echo "Optional shell completion: jnks completion zsh | bash | fish"
