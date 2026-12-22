#!/usr/bin/env bash
#
# Updates pimote to the latest GitHub release. Runs as root, started by
# pimote-update.service when the app asks for it, or by hand:
#     sudo systemctl start pimote-update && journalctl -u pimote-update
#
# The request file carries no parameters on purpose: the unprivileged service
# that writes it can ask for an update, not choose what gets installed.
# If the new version does not stay up, the previous binary comes back.

set -euo pipefail

REPO="kwiato/pimote"
STATE="${PIMOTE_DIR:-/var/lib/pimote}"
BIN="${PIMOTE_BIN:-/usr/local/bin/pimote}"
# Root-owned: writing results to $STATE would mean following whatever symlinks
# the service user left there.
OUT="${RUNTIME_DIRECTORY:-/run/pimote-update}"
SETTLE="${PIMOTE_SETTLE:-6}"

# First, or the path unit would start us again.
rm -f "$STATE/update.request"
mkdir -p "$OUT"

FROM="$("$BIN" version 2>/dev/null || echo none)"
TAG=""
ERR=update_failed

report() { # report STATE [ERROR]
    printf '{"state":"%s","error":"%s","from":"%s","to":"%s"}\n' "$1" "${2:-}" "$FROM" "$TAG" > "$OUT/status.tmp"
    chmod 0644 "$OUT/status.tmp"
    mv "$OUT/status.tmp" "$OUT/status.json"
}

TMP="$(mktemp -d)"
finish() {
    local rc=$?
    rm -rf "$TMP"
    if (( rc != 0 )); then report failed "$ERR"; echo "Update failed: $ERR" >&2; fi
}
trap finish EXIT
report running

ERR=no_network
URL="$(curl -fsS --max-time 20 -o /dev/null -w '%{redirect_url}' "https://github.com/$REPO/releases/latest")"
TAG="${URL##*/}"
if [[ ! $TAG =~ ^v[0-9]+\.[0-9]+\.[0-9]+$ ]]; then TAG=""; ERR=no_release; exit 1; fi

if [[ $TAG == "$FROM" ]]; then
    echo "Already on $TAG."
    report done
    exit 0
fi

echo "Updating $FROM -> $TAG"
report running
curl -fsSL --max-time 120 -o "$TMP/src.tar.gz" "https://github.com/$REPO/archive/refs/tags/$TAG.tar.gz"
ERR=install_failed
mkdir "$TMP/src"
tar -xz -C "$TMP/src" --strip-components=1 -f "$TMP/src.tar.gz"
cp "$BIN" "$TMP/pimote.old"

same() { [[ -f $1 && -f $2 && "$(sha256sum < "$1")" == "$(sha256sum < "$2")" ]]; }
healthy() {
    sleep "$SETTLE"
    systemctl is-active --quiet pimote.service && [[ "$(systemctl show -p NRestarts --value pimote.service)" == 0 ]]
}

if PIMOTE_TAG="$TAG" bash "$TMP/src/install.sh" --update && healthy; then
    echo "Updated to $TAG."
    report done
    exit 0
fi

# Failed before the binary was replaced: the old one is still running.
if same "$TMP/pimote.old" "$BIN"; then exit 1; fi

echo "$TAG does not work here, going back to $FROM" >&2
install -m 0755 "$TMP/pimote.old" "$BIN"
systemctl reset-failed pimote.service || true
systemctl restart pimote.service || true
ERR=rolled_back
exit 1
