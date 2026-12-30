#!/usr/bin/env bash
# Updates the portable Linux build (app-image) in place, keeping data/ intact.
set -euo pipefail

REPO="${UPDATE_REPO:-Kekbaber/superset-importer}"
ASSET_PLATFORM="linux-x64"

CHECK_ONLY=false
NO_RESTART=false
LOCAL_FILE=""

usage() {
    cat <<EOF
Usage: ./update.sh [options]

Options:
  --check              Check whether a newer release exists; do not download or change anything
  --file <path>        Update from a local .tar.gz archive (its <path>.sha256 sidecar is required);
                       GitHub is not contacted
  --no-restart         Do not start SupersetImporter after a successful update
  -h, --help           Show this help

Environment:
  UPDATE_REPO          GitHub repository (default: Kekbaber/superset-importer)
  GITHUB_TOKEN         Optional token for GitHub API requests (e.g. rate limits/private repos)

The application must be stopped before updating. The data/ folder is never modified.
EOF
}

while [[ $# -gt 0 ]]; do
    case "$1" in
        --check)
            CHECK_ONLY=true
            shift
            ;;
        --no-restart)
            NO_RESTART=true
            shift
            ;;
        --file)
            if [[ $# -lt 2 ]]; then
                echo "ERROR: --file requires a path argument." >&2
                exit 2
            fi
            LOCAL_FILE="$2"
            shift 2
            ;;
        --file=*)
            LOCAL_FILE="${1#--file=}"
            shift
            ;;
        -h|--help)
            usage
            exit 0
            ;;
        *)
            echo "ERROR: unknown argument: $1" >&2
            usage >&2
            exit 2
            ;;
    esac
done

if [[ "$CHECK_ONLY" == "true" && -n "$LOCAL_FILE" ]]; then
    echo "ERROR: --check cannot be combined with --file." >&2
    exit 2
fi

APP_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd -P)"
VERSION_FILE="$APP_DIR/VERSION"

if [[ ! -f "$VERSION_FILE" ]]; then
    echo "ERROR: VERSION file not found next to update.sh: $VERSION_FILE" >&2
    exit 1
fi
CURRENT_VERSION="$(tr -d '[:space:]' < "$VERSION_FILE")"
if [[ -z "$CURRENT_VERSION" ]]; then
    echo "ERROR: VERSION file is empty: $VERSION_FILE" >&2
    exit 1
fi

TEMP_DIR=""
BACKUP_DIR=""

cleanup() {
    if [[ -n "$TEMP_DIR" && -d "$TEMP_DIR" ]]; then
        rm -rf -- "$TEMP_DIR" || true
    fi
}
trap cleanup EXIT

fail() {
    echo "ERROR: $*" >&2
    exit 1
}

normalize_version() {
    local v="${1:-}"
    v="${v#v}"
    v="${v#V}"
    v="${v%%[-+]*}"
    printf '%s' "$v"
}

# Returns 0 when $1 is strictly newer than $2 (numeric dotted components).
version_gt() {
    local left right
    left="$(normalize_version "$1")"
    right="$(normalize_version "$2")"
    awk -v a="$left" -v b="$right" '
        BEGIN {
            na = split(a, A, ".");
            nb = split(b, B, ".");
            n = (na > nb ? na : nb);
            for (i = 1; i <= n; i++) {
                x = (i <= na ? A[i] : 0) + 0;
                y = (i <= nb ? B[i] : 0) + 0;
                if (x > y) exit 0;
                if (x < y) exit 1;
            }
            exit 1;
        }'
}

check_not_running() {
    local launcher="$APP_DIR/bin/SupersetImporter"
    if pgrep -f -- "$launcher" >/dev/null 2>&1; then
        echo "ERROR: SupersetImporter is running ($launcher)." >&2
        echo "Close the application and run the update again." >&2
        exit 1
    fi
    if [[ -f "$APP_DIR/data/app.lock" ]] && command -v python3 >/dev/null 2>&1; then
        if python3 - "$APP_DIR/data/app.lock" <<'PY' >/dev/null 2>&1
import fcntl
import sys

with open(sys.argv[1], 'r+b') as handle:
    try:
        fcntl.lockf(handle, fcntl.LOCK_EX | fcntl.LOCK_NB)
    except OSError:
        sys.exit(1)
    finally:
        try:
            fcntl.lockf(handle, fcntl.LOCK_UN)
        except OSError:
            pass
PY
        then
            :
        else
            echo "ERROR: SupersetImporter appears to be running (data/app.lock is locked)." >&2
            echo "Close the application and run the update again." >&2
            exit 1
        fi
    fi
}

verify_sha256() {
    local archive="$1"
    local sha_file="$2"
    local expected actual
    if [[ ! -f "$sha_file" ]]; then
        fail "Checksum file not found: $sha_file"
    fi
    expected="$(awk 'NF { print $1; exit }' "$sha_file" | tr -d '\r\n')"
    if [[ ! "$expected" =~ ^[0-9a-fA-F]{64}$ ]]; then
        fail "Invalid SHA-256 checksum file: $sha_file"
    fi
    expected="$(printf '%s' "$expected" | tr '[:upper:]' '[:lower:]')"
    actual="$(sha256sum "$archive" | awk '{ print $1 }')"
    actual="$(printf '%s' "$actual" | tr '[:upper:]' '[:lower:]')"
    if [[ "$actual" != "$expected" ]]; then
        fail "SHA-256 mismatch for $(basename "$archive"): expected $expected, got $actual"
    fi
}

remove_program_files() {
    local entry
    shopt -s dotglob nullglob
    for entry in "$APP_DIR"/*; do
        [[ "$(basename "$entry")" == "data" ]] && continue
        rm -rf -- "$entry" || return 1
    done
}

replace_from() {
    local src="$1"
    local entry
    remove_program_files || return 1
    shopt -s dotglob nullglob
    for entry in "$src"/*; do
        [[ "$(basename "$entry")" == "data" ]] && continue
        cp -a -- "$entry" "$APP_DIR/" || return 1
    done
    return 0
}

if [[ -n "$LOCAL_FILE" ]]; then
    if [[ ! -f "$LOCAL_FILE" ]]; then
        fail "Archive not found: $LOCAL_FILE"
    fi
    ARCHIVE_PATH="$(cd "$(dirname "$LOCAL_FILE")" && pwd -P)/$(basename "$LOCAL_FILE")"
    ARCHIVE_NAME="$(basename "$ARCHIVE_PATH")"
    SHA_PATH="${ARCHIVE_PATH}.sha256"
    if [[ ! -f "$SHA_PATH" ]]; then
        fail "Checksum file not found: $SHA_PATH (expected next to the archive)"
    fi
else
    TEMP_DIR="$(mktemp -d "${TMPDIR:-/tmp}/superset-update.XXXXXX")"
    RELEASE_JSON="$TEMP_DIR/release.json"
    CURL_ARGS=(-fsSL --retry 3 --retry-delay 2 -H "User-Agent: SupersetImporter-Updater" -H "Accept: application/vnd.github+json")
    if [[ -n "${GITHUB_TOKEN:-}" ]]; then
        CURL_ARGS+=(-H "Authorization: Bearer $GITHUB_TOKEN")
    fi

    if ! curl "${CURL_ARGS[@]}" -o "$RELEASE_JSON" "https://api.github.com/repos/$REPO/releases/latest"; then
        fail "Failed to query the latest GitHub release for $REPO"
    fi

    # GitHub may return compact (single-line) or pretty-printed JSON; strip
    # whitespace and parse the fields we need robustly in both cases.
    TAG="$(tr -d '[:space:]' < "$RELEASE_JSON" | awk '{
        key = "\"tag_name\":\""
        p = index($0, key)
        if (p > 0) {
            rest = substr($0, p + length(key))
            q = index(rest, "\"")
            if (q > 0) {
                print substr(rest, 1, q - 1)
                exit
            }
        }
    }')"
    if [[ -z "$TAG" ]]; then
        fail "Could not determine the latest release tag for $REPO"
    fi
    LATEST_VERSION="$(normalize_version "$TAG")"
    if [[ -z "$LATEST_VERSION" ]]; then
        fail "Could not parse latest version from release tag: $TAG"
    fi

    if ! version_gt "$LATEST_VERSION" "$CURRENT_VERSION"; then
        echo "No update required: current version $CURRENT_VERSION, latest version $LATEST_VERSION."
        exit 0
    fi

    ASSET_NAME="SupersetImporter-$LATEST_VERSION-$ASSET_PLATFORM.tar.gz"
    ASSET_URL="$(tr -d '[:space:]' < "$RELEASE_JSON" | awk -v name="$ASSET_NAME" '{
        needle = "\"name\":\"" name "\""
        pos = index($0, needle)
        if (pos > 0) {
            rest = substr($0, pos + length(needle))
            key = "\"browser_download_url\":\""
            p = index(rest, key)
            if (p > 0) {
                rest = substr(rest, p + length(key))
                q = index(rest, "\"")
                if (q > 0) {
                    print substr(rest, 1, q - 1)
                    exit
                }
            }
        }
    }')"

    if [[ -z "$ASSET_URL" ]]; then
        fail "Release $TAG does not contain asset $ASSET_NAME"
    fi

    if [[ "$CHECK_ONLY" == "true" ]]; then
        echo "Update available: $CURRENT_VERSION -> $LATEST_VERSION ($ASSET_NAME)"
        exit 0
    fi

    check_not_running

    ARCHIVE_PATH="$TEMP_DIR/$ASSET_NAME"
    SHA_PATH="$TEMP_DIR/$ASSET_NAME.sha256"

    if ! curl "${CURL_ARGS[@]}" -o "$ARCHIVE_PATH" "$ASSET_URL"; then
        fail "Failed to download $ASSET_URL"
    fi
    if ! curl "${CURL_ARGS[@]}" -o "$SHA_PATH" "${ASSET_URL}.sha256"; then
        fail "Failed to download ${ASSET_URL}.sha256"
    fi
fi

if [[ -z "$LOCAL_FILE" ]]; then
    # Running check already happened above for the GitHub path.
    :
else
    check_not_running
fi

verify_sha256 "$ARCHIVE_PATH" "$SHA_PATH"

if [[ -z "$TEMP_DIR" ]]; then
    TEMP_DIR="$(mktemp -d "${TMPDIR:-/tmp}/superset-update.XXXXXX")"
fi
EXTRACT_DIR="$TEMP_DIR/extract"
mkdir -p "$EXTRACT_DIR"

if ! tar -xzf "$ARCHIVE_PATH" -C "$EXTRACT_DIR"; then
    fail "Failed to extract archive: $ARCHIVE_NAME"
fi

NEW_ROOT="$EXTRACT_DIR/SupersetImporter"
if [[ ! -f "$NEW_ROOT/bin/SupersetImporter" ]]; then
    fail "Archive does not contain SupersetImporter/bin/SupersetImporter: $ARCHIVE_NAME"
fi
if [[ ! -x "$NEW_ROOT/bin/SupersetImporter" ]]; then
    fail "New launcher is not executable: $NEW_ROOT/bin/SupersetImporter"
fi

NEW_VERSION="unknown"
if [[ -f "$NEW_ROOT/VERSION" ]]; then
    NEW_VERSION="$(tr -d '[:space:]' < "$NEW_ROOT/VERSION")"
    [[ -n "$NEW_VERSION" ]] || NEW_VERSION="unknown"
fi

PARENT_DIR="$(dirname "$APP_DIR")"
TIMESTAMP="$(date +%Y%m%d-%H%M%S)"
BACKUP_DIR="$PARENT_DIR/backup-$CURRENT_VERSION-$TIMESTAMP"
if [[ -e "$BACKUP_DIR" ]]; then
    BACKUP_DIR="${BACKUP_DIR}-$$"
fi

mkdir -p "$BACKUP_DIR"
shopt -s dotglob nullglob
for entry in "$APP_DIR"/*; do
    [[ "$(basename "$entry")" == "data" ]] && continue
    if ! cp -a -- "$entry" "$BACKUP_DIR/"; then
        rm -rf -- "$BACKUP_DIR" || true
        fail "Failed to create backup in $BACKUP_DIR; application files were not changed."
    fi
done

if ! replace_from "$NEW_ROOT"; then
    echo "ERROR: Failed to install update. Restoring backup from $BACKUP_DIR ..." >&2
    if replace_from "$BACKUP_DIR"; then
        echo "Rollback completed; previous version $CURRENT_VERSION restored." >&2
    else
        echo "CRITICAL: Rollback failed. Backup is kept at $BACKUP_DIR" >&2
    fi
    exit 1
fi

# Keep only the backup created by this run.
for old_backup in "$PARENT_DIR"/backup-*; do
    [[ -d "$old_backup" ]] || continue
    [[ "$old_backup" == "$BACKUP_DIR" ]] && continue
    case "$(basename "$old_backup")" in
        backup-*-*)
            rm -rf -- "$old_backup" || true
            ;;
    esac
done

echo "Update complete: $CURRENT_VERSION -> $NEW_VERSION"
echo "Backup kept at: $BACKUP_DIR"
echo "Data folder was not modified: $APP_DIR/data"

if [[ "$NO_RESTART" != "true" ]]; then
    echo "Starting SupersetImporter ..."
    (
        cd "$APP_DIR"
        nohup ./bin/SupersetImporter >/dev/null 2>&1 < /dev/null &
    )
fi
