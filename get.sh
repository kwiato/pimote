#!/usr/bin/env bash
# pimote bootstrap: fetch the repo scripts and run install.sh with sudo.
#     curl -fsSL https://raw.githubusercontent.com/kwiato/pimote/master/get.sh | bash
# Another branch or tag:  PIMOTE_REF=v1.0.0 … | bash
set -euo pipefail
REPO="kwiato/pimote"
REF="${PIMOTE_REF:-master}"
TMP="$(mktemp -d)"; trap 'rm -rf "$TMP"' EXIT
printf '\033[36m•\033[0m pimote: downloading %s@%s…\n' "$REPO" "$REF"
curl -fsSL "https://github.com/$REPO/archive/$REF.tar.gz" | tar -xz -C "$TMP"
SRC="$(find "$TMP" -mindepth 1 -maxdepth 1 -type d | head -1)"
[[ -n $SRC ]] || { echo "Failed to unpack." >&2; exit 1; }
# curl | bash leaves stdin on the pipe: give the questions the real terminal.
[[ -e /dev/tty ]] || { echo "No terminal: clone the repo and run sudo ./install.sh" >&2; exit 1; }
if [[ $EUID -eq 0 ]]; then bash "$SRC/install.sh" </dev/tty; else sudo bash "$SRC/install.sh" </dev/tty; fi
