#!/usr/bin/env bash
#
# pimote installer for a Raspberry Pi with USB OTG (Zero 2 W, Zero W).
# Tested target: DietPi and Raspberry Pi OS Lite (Debian 13 "trixie").
#
#     sudo ./install.sh            from a clone or an unpacked release
#     curl -fsSL https://raw.githubusercontent.com/kwiato/pimote/master/get.sh | bash
#
# sudo ./install.sh --update asks nothing: new binary and system files, the same
# settings and password. pimote-update.sh runs it for an update from the app.
#
# Safe to re-run: it keeps the current settings as defaults, keeps the
# password unless you ask to change it, and only updates what differs.
# The binary comes from ./dist/pimote-linux-<arch> when present (local build),
# otherwise from the latest GitHub release, checked against its SHA256SUMS.

set -euo pipefail

ok()   { printf '\033[32m✓\033[0m %s\n' "$*"; }
info() { printf '\033[36m•\033[0m %s\n' "$*"; }
warn() { printf '\033[33m!\033[0m %s\n' "$*"; }
die()  { printf '\033[31m✗\033[0m %s\n' "$*" >&2; exit 1; }

same() { [[ -f $1 && -f $2 && "$(sha256sum < "$1")" == "$(sha256sum < "$2")" ]]; }

REPO_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO="kwiato/pimote"
STATE=/var/lib/pimote
BIN=/usr/local/bin/pimote
SVC_USER=pimote

[[ "$(uname -s)" == Linux ]] || die "Linux only (the USB gadget is a kernel feature)."
[[ $EUID -eq 0 ]] || die "Run as root: sudo ./install.sh"
command -v systemctl >/dev/null || die "systemd required."
UPDATE=0
case "${1:-}" in
    "") ;;
    --update) UPDATE=1; [[ -f $STATE/config.json ]] || die "Not installed yet: run without --update first." ;;
    *) die "Unknown option: $1" ;;
esac

case "$(uname -m)" in
    aarch64) ARCH=arm64 ;;
    armv7l)  ARCH=armv7 ;;
    armv6l)  ARCH=armv6 ;;
    x86_64)  ARCH=amd64 ;;   # for trying the API on a PC; no gadget there
    *) die "Unsupported CPU: $(uname -m)" ;;
esac

# --- 1. questions ------------------------------------------------------------
cfg_get() { [[ -f $STATE/config.json ]] && sed -n "s/.*\"$1\": *\"\\([^\"]*\\)\".*/\\1/p" "$STATE/config.json" | head -1 || true; }
OLD_MAC="$(cfg_get pc_mac)"; OLD_HOST="$(cfg_get pc_host)"; OLD_LISTEN="$(cfg_get listen)"
OLD_LAN=n; [[ -f $STATE/config.json ]] && grep -q '192.168.0.0/16' "$STATE/config.json" && OLD_LAN=y

ask() { # ask VAR "prompt" default
    local __v; read -rp "› $2${3:+ [$3]}: " __v; printf -v "$1" '%s' "${__v:-$3}"
}

echo
info "pimote installer ($ARCH)"
if (( ! UPDATE )); then
while :; do
    ask PC_MAC "PC network card MAC (Wake-on-LAN), e.g. AA:BB:CC:DD:EE:FF" "$OLD_MAC"
    PC_MAC="$(tr 'a-f-' 'A-F:' <<<"$PC_MAC")"
    [[ -z $PC_MAC || $PC_MAC =~ ^([0-9A-F]{2}:){5}[0-9A-F]{2}$ ]] && break
    warn "Not a MAC address (6 hex pairs). Enter to skip."
done
[[ -z $PC_MAC ]] && warn "No MAC: 'Turn on' stays disabled until you re-run this."
ask PC_HOST "PC IP or hostname, for the on/off status (optional)" "$OLD_HOST"
OLD_PORT="${OLD_LISTEN##*:}"
ask PORT "Panel port" "${OLD_PORT:-5000}"
[[ $PORT =~ ^[0-9]+$ ]] && (( PORT > 0 && PORT < 65536 )) || die "Bad port: $PORT"
ask LAN "Allow the local network too, not only Tailscale? (y/n)" "$OLD_LAN"
fi

# --- 2. binary ---------------------------------------------------------------
TMP="$(mktemp -d)"; trap 'rm -rf "$TMP"' EXIT
if [[ -x $REPO_DIR/dist/pimote-linux-$ARCH ]]; then
    cp "$REPO_DIR/dist/pimote-linux-$ARCH" "$TMP/pimote"
    ok "Using local build dist/pimote-linux-$ARCH"
else
    URL="https://github.com/$REPO/releases/latest/download"
    [[ -z ${PIMOTE_TAG:-} ]] || URL="https://github.com/$REPO/releases/download/$PIMOTE_TAG"
    info "Downloading pimote-linux-$ARCH from the ${PIMOTE_TAG:-latest} release…"
    curl -fsSL "$URL/pimote-linux-$ARCH" -o "$TMP/pimote-linux-$ARCH" || die "Download failed (no release yet? build locally: make dist)."
    curl -fsSL "$URL/SHA256SUMS" -o "$TMP/SHA256SUMS" || die "Could not fetch SHA256SUMS."
    (cd "$TMP" && grep " pimote-linux-$ARCH\$" SHA256SUMS | sha256sum -c --quiet -) || die "Checksum mismatch: refusing to install."
    mv "$TMP/pimote-linux-$ARCH" "$TMP/pimote"
    ok "Downloaded and verified."
fi
install -m 0755 "$TMP/pimote" "$BIN"
ok "Installed $BIN ($("$BIN" version))"

# --- 3. service user, state, config ----------------------------------------
if ! id "$SVC_USER" >/dev/null 2>&1; then
    useradd --system --home-dir "$STATE" --no-create-home --shell /usr/sbin/nologin "$SVC_USER"
    ok "Created system user $SVC_USER"
fi
install -d -m 0700 -o "$SVC_USER" -g "$SVC_USER" "$STATE"
if (( ! UPDATE )); then
LANFLAG=(); [[ ${LAN,,} == y* ]] && LANFLAG=(-lan)
PIMOTE_DIR=$STATE "$BIN" init -mac "$PC_MAC" -host "$PC_HOST" -listen ":$PORT" "${LANFLAG[@]}" >/dev/null
ok "Config: $STATE/config.json"

if [[ -f $STATE/auth.json ]]; then
    ask CHPW "Change the password? This logs out every device (y/n)" n
else
    CHPW=y; info "Set the password for the panel and the phone app (8+ characters)."
fi
if [[ ${CHPW,,} == y* ]]; then
    until PIMOTE_DIR=$STATE "$BIN" passwd </dev/tty; do warn "Try again."; done
fi
fi

# --- 4. ICMP for the status ping --------------------------------------------
# iputils ping runs unprivileged through ICMP datagram sockets when the
# service's group is inside net.ipv4.ping_group_range (Debian default: all).
command -v ping >/dev/null || { apt-get update -qq && apt-get install -y -qq iputils-ping; }
read -r lo hi < /proc/sys/net/ipv4/ping_group_range
gid="$(id -g "$SVC_USER")"
if (( gid < lo || gid > hi )); then
    echo "net.ipv4.ping_group_range = $gid $gid" > /etc/sysctl.d/60-pimote-ping.conf
    sysctl -q -p /etc/sysctl.d/60-pimote-ping.conf
    ok "Allowed unprivileged ping for group $SVC_USER"
fi

# --- 5. USB gadget -----------------------------------------------------------
NEED_REBOOT=0
BOOT_CFG=""
for p in /boot/firmware/config.txt /boot/config.txt; do [[ -f $p ]] && { BOOT_CFG=$p; break; }; done
if [[ -z $BOOT_CFG ]]; then
    warn "config.txt not found: add 'dtoverlay=dwc2,dr_mode=peripheral' under [all] yourself."
elif grep -q '^dtoverlay=dwc2' "$BOOT_CFG"; then
    ok "config.txt already has dtoverlay=dwc2"
else
    # [all] first: the file may end inside a [pi4]-style filter section, and
    # an overlay there would not load on a Zero.
    printf '\n[all]\n# pimote: USB device mode for the HID gadget\ndtoverlay=dwc2,dr_mode=peripheral\n' >> "$BOOT_CFG"
    ok "Added dtoverlay=dwc2 to $BOOT_CFG"
    NEED_REBOOT=1
fi

# Restarting the gadget unplugs it from the PC's point of view, which may wake a
# sleeping PC: on an update only when there is something new in it.
GADGET_NEW=1
if (( UPDATE )) && same "$REPO_DIR/system/pimote-gadget.sh" /usr/local/sbin/pimote-gadget.sh \
    && same "$REPO_DIR/system/pimote-gadget.service" /etc/systemd/system/pimote-gadget.service \
    && systemctl is-active --quiet pimote-gadget.service; then
    GADGET_NEW=0
fi

install -m 0755 "$REPO_DIR/system/pimote-gadget.sh" /usr/local/sbin/pimote-gadget.sh
install -m 0755 "$REPO_DIR/system/pimote-update.sh" /usr/local/sbin/pimote-update.sh
install -m 0644 "$REPO_DIR/system/70-pimote-hidg.rules" /etc/udev/rules.d/70-pimote-hidg.rules
install -m 0644 "$REPO_DIR/system/pimote-gadget.service" /etc/systemd/system/pimote-gadget.service
install -m 0644 "$REPO_DIR/system/pimote.service" /etc/systemd/system/pimote.service
install -m 0644 "$REPO_DIR/system/pimote-update.service" /etc/systemd/system/pimote-update.service
install -m 0644 "$REPO_DIR/system/pimote-update.path" /etc/systemd/system/pimote-update.path
udevadm control --reload-rules || true

# Older pimote (Python, pc-remote + hid-gadget services) would fight over the
# USB controller and the port.
for old in pc-remote hid-gadget; do
    if [[ -f /etc/systemd/system/$old.service ]]; then
        systemctl disable --now "$old.service" >/dev/null 2>&1 || true
        rm -f "/etc/systemd/system/$old.service"
        ok "Removed old $old.service"
    fi
done
rm -f /usr/local/bin/hid-gadget.sh
[[ -f /etc/systemd/system/synchrofazotron-hid-gadget.service ]] && \
    warn "The Synchrofazotron remote-keyboard plugin is installed: only one gadget can own the USB port. pimote takes it over at boot."

systemctl daemon-reload
systemctl enable pimote-gadget.service pimote.service pimote-update.path >/dev/null 2>&1
systemctl restart pimote-update.path || warn "Updates from the app will not work: journalctl -u pimote-update.path"
if (( NEED_REBOOT )); then
    systemctl restart pimote.service
else
    (( ! GADGET_NEW )) || systemctl restart pimote-gadget.service || warn "Gadget did not start: journalctl -u pimote-gadget"
    systemctl restart pimote.service
fi
sleep 1
systemctl is-active --quiet pimote.service && ok "pimote is running" || warn "pimote did not start: journalctl -u pimote"

if (( UPDATE )); then exit 0; fi

# --- summary -----------------------------------------------------------------
IP="$(command -v tailscale >/dev/null && tailscale ip -4 2>/dev/null | head -1 || true)"
echo
echo "  Panel:   http://${IP:-<tailscale-ip>}:$PORT"
echo "  Status:  pimote status        Logs: journalctl -u pimote -f"
command -v tailscale >/dev/null || info "Tailscale is not installed: without it (or -lan) nothing but the Pi itself can reach the panel."
(( NEED_REBOOT )) && warn "Reboot once to enable the USB gadget: sudo reboot"
exit 0
