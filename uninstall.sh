#!/usr/bin/env bash
# Remove pimote. --purge also deletes the settings, the password, the service
# user and the dtoverlay line in config.txt.
set -euo pipefail
[[ $EUID -eq 0 ]] || { echo "Run as root: sudo ./uninstall.sh [--purge]" >&2; exit 1; }
systemctl disable --now pimote-update.path pimote.service pimote-gadget.service 2>/dev/null || true
G=/sys/kernel/config/usb_gadget/pimote
if [[ -d $G ]]; then
    echo "" > "$G/UDC" 2>/dev/null || true
    rm -f "$G"/configs/c.1/hid.usb* 2>/dev/null || true
    rmdir "$G"/configs/c.1/strings/0x409 "$G"/configs/c.1 "$G"/functions/hid.usb* "$G"/strings/0x409 "$G" 2>/dev/null || true
fi
rm -f /etc/systemd/system/pimote.service /etc/systemd/system/pimote-gadget.service \
      /etc/systemd/system/pimote-update.service /etc/systemd/system/pimote-update.path \
      /usr/local/sbin/pimote-gadget.sh /usr/local/sbin/pimote-update.sh /usr/local/bin/pimote \
      /etc/udev/rules.d/70-pimote-hidg.rules /etc/sysctl.d/60-pimote-ping.conf
systemctl daemon-reload
echo "pimote removed."
if [[ ${1:-} == --purge ]]; then
    rm -rf /var/lib/pimote
    id pimote >/dev/null 2>&1 && userdel pimote
    for p in /boot/firmware/config.txt /boot/config.txt; do
        [[ -f $p ]] && sed -i '/^# pimote: USB device mode/d; /^dtoverlay=dwc2,dr_mode=peripheral$/d' "$p"
    done
    echo "Settings, user and dtoverlay removed (reboot to drop the USB device mode)."
fi
