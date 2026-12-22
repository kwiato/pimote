#!/bin/bash
# Build the pimote USB gadget via configfs and bind it to the Pi's USB device
# controller. Run at boot by pimote-gadget.service. Needs
# dtoverlay=dwc2,dr_mode=peripheral in config.txt (install.sh adds it).
#
# Two HID functions:
#   hid.usb0 -> /dev/hidg0  boot keyboard, 8-byte reports (for typing, later)
#   hid.usb1 -> /dev/hidg1  System Control, 1-byte reports:
#                           bit 0 Power Down (0x81), bit 1 Sleep (0x82),
#                           bit 2 Wake Up (0x83), the codes of a keyboard's
#                           power and sleep keys.
# Safe to re-run: a gadget already bound with both functions is left alone.
set -euo pipefail
# configfs attribute files always report a size, so test the content, not -s
bound() { [ -d "$1" ] && [ -n "$(cat "$1/UDC" 2>/dev/null)" ]; }
OWNER="${PIMOTE_USER:-pimote}"
G=pimote
modprobe libcomposite
cd /sys/kernel/config/usb_gadget/

# Earlier pimote (Python) and the Synchrofazotron plugin build their own
# gadget; only one can hold the controller.
for old in picontroller synchrofazotron; do
  if bound "$old"; then
    echo "unbinding old gadget $old"
    echo "" > "$old/UDC"
  fi
done

if bound "$G" && [ -L "$G/configs/c.1/hid.usb1" ]; then
  echo "gadget $G already bound"
else
  if bound "$G"; then echo "" > "$G/UDC"; fi
  mkdir -p "$G"
  cd "$G"
  echo 0x1d6b > idVendor   # Linux Foundation
  echo 0x0104 > idProduct  # Multifunction Composite Gadget
  echo 0x0200 > bcdDevice  # v2.0.0 (Windows caches the layout per VID/PID/bcdDevice)
  echo 0x0200 > bcdUSB     # USB 2.0
  mkdir -p strings/0x409
  # serial from the Pi's own serial number, so two Pis on one PC differ
  serial="$(sed -n 's/^Serial[[:space:]]*: //p' /proc/cpuinfo | tail -1)"
  echo "${serial:-0000000000000000}" > strings/0x409/serialnumber
  echo "pimote"          > strings/0x409/manufacturer
  echo "pimote keyboard" > strings/0x409/product
  mkdir -p configs/c.1/strings/0x409
  echo "keyboard + power keys" > configs/c.1/strings/0x409/configuration
  echo 100 > configs/c.1/MaxPower   # mA; the Pi has its own power supply

  mkdir -p functions/hid.usb0
  if [ ! -L configs/c.1/hid.usb0 ]; then
    echo 1 > functions/hid.usb0/protocol
    echo 1 > functions/hid.usb0/subclass
    echo 8 > functions/hid.usb0/report_length
    echo -ne \\x05\\x01\\x09\\x06\\xa1\\x01\\x05\\x07\\x19\\xe0\\x29\\xe7\\x15\\x00\\x25\\x01\\x75\\x01\\x95\\x08\\x81\\x02\\x95\\x01\\x75\\x08\\x81\\x03\\x95\\x05\\x75\\x01\\x05\\x08\\x19\\x01\\x29\\x05\\x91\\x02\\x95\\x01\\x75\\x03\\x91\\x03\\x95\\x06\\x75\\x08\\x15\\x00\\x25\\x65\\x05\\x07\\x19\\x00\\x29\\x65\\x81\\x00\\xc0 > functions/hid.usb0/report_desc
    ln -s functions/hid.usb0 configs/c.1/
  fi

  mkdir -p functions/hid.usb1
  if [ ! -L configs/c.1/hid.usb1 ]; then
    echo 0 > functions/hid.usb1/protocol
    echo 0 > functions/hid.usb1/subclass
    echo 1 > functions/hid.usb1/report_length
    echo -ne \\x05\\x01\\x09\\x80\\xa1\\x01\\x15\\x00\\x25\\x01\\x75\\x01\\x95\\x03\\x09\\x81\\x09\\x82\\x09\\x83\\x81\\x02\\x95\\x05\\x81\\x03\\xc0 > functions/hid.usb1/report_desc
    # input only: drop the OUT endpoint where the kernel allows it (5.19+)
    [ -e functions/hid.usb1/no_out_endpoint ] && echo 1 > functions/hid.usb1/no_out_endpoint
    ln -s functions/hid.usb1 configs/c.1/
  fi

  UDC="$(ls /sys/class/udc | head -1)"
  if [ -z "$UDC" ]; then
    echo "no USB device controller: is dtoverlay=dwc2,dr_mode=peripheral in config.txt and the Pi rebooted?" >&2
    exit 1
  fi
  echo "$UDC" > UDC
fi

# Device nodes appear a moment after binding. The udev rule sets the owner too;
# this covers a run before udev had a chance.
for _ in $(seq 20); do [ -e /dev/hidg1 ] && break; sleep 0.1; done
for d in /dev/hidg0 /dev/hidg1; do
  [ -e "$d" ] && chown "$OWNER": "$d" && chmod 600 "$d"
done
exit 0
