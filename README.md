# pimote

Turn a PC on and put it to sleep from your phone, through a Raspberry Pi Zero
plugged into the PC's USB port.

- **Turn on:** Wake-on-LAN magic packet from the Pi over the LAN.
- **Sleep / Power off:** the Pi is a USB keyboard to the PC and presses the
  real *Sleep* or *Power* key (HID System Control). Works with any OS; the PC
  decides what the key does, as with a physical keyboard.
- **Schedule:** wake at 02:00, sleep at 06:00, chosen weekdays.
- **Status:** on / asleep / off, from a ping and the USB bus state.
- **One command at a time:** until the PC has woken up or gone to sleep, further
  commands are refused, not queued. The one in progress can be cancelled.
- One static Go binary (~7 MB), no runtime to install. A small web panel is
  built in; a native Android app talks to the same API.

```
Phone ──Tailscale──► Pi Zero 2 W ──USB (HID: Sleep/Power keys)──► PC
                          └──LAN broadcast (Wake-on-LAN)────────► PC
```

## Hardware

- Raspberry Pi Zero 2 W (Zero W works too) + microSD (8 GB is plenty)
- A USB cable **with data lines**
- Separate power for the Pi, so it stays up while the PC is off
- A PC with a Wake-on-LAN capable network card, on a cable to the router

The Zero has two micro-USB ports. **PWR** (outer) is power only: the charger
goes there. **USB** (the middle one) is data: the cable to the PC goes there.
Swapped cables are the most common reason the PC does not see the keyboard.

## Install

### 1. System

Either works; DietPi idles at ~110 MiB RAM, Pi OS Lite at ~175 MiB.

- **DietPi** (ARMv8, Trixie). Before the first boot edit `dietpi.txt` on the
  card: hostname, `AUTO_SETUP_NET_WIFI_ENABLED=1`, Wi-Fi country, timezone,
  `AUTO_SETUP_SSH_SERVER_INDEX=-2` (OpenSSH), your SSH key, and
  `AUTO_SETUP_INSTALL_SOFTWARE_ID=58` (Tailscale). Wi-Fi name and key go in
  `dietpi-wifi.txt`.
- **Raspberry Pi OS Lite (64-bit)** through Raspberry Pi Imager, with hostname,
  SSH, user, Wi-Fi and timezone set in its settings.

### 2. Tailscale

```bash
curl -fsSL https://tailscale.com/install.sh | sh   # skip on DietPi with ID 58
sudo tailscale up --ssh
```

### 3. pimote

```bash
curl -fsSL https://raw.githubusercontent.com/kwiato/pimote/master/get.sh | bash
sudo reboot    # first install only: turns on USB device mode
```

The installer asks for the PC's MAC address, its IP (for the status), the port,
whether the LAN may reach the panel besides Tailscale, and a password. Re-run it
any time to change them. From a clone: `sudo ./install.sh`. To build the binary
yourself instead of downloading the release: `make dist`, then `sudo ./install.sh`
picks up `dist/`.

Open `http://<pi-tailscale-ip>:5000` and log in.

Later updates need no SSH: the Android app has a button for them (Settings →
pimote on the Pi). By hand: `sudo systemctl start pimote-update`.

Remove: `sudo ./uninstall.sh` (`--purge` also deletes settings and password).

## Android app

`android/` holds a native app (Kotlin, Jetpack Compose, Android 8+, English and
Polish): the PC state, Turn on / Sleep / Power off, the schedule, logged-in
devices, a Tailscale hint when the VPN is off, and an optional fingerprint lock.
Also a Quick Settings tile and two home-screen widgets (state with buttons, and
a one-button toggle). The toggle and the tile first ask the Pi whether the PC is
on, and send nothing when it does not answer. A tap there shows at once that it is being carried out, and
more taps do nothing until it is done. Sleep from a widget or the tile is sent
after 10 seconds; until then the X in the app cancels it. Each push to `master` that changes the app publishes a
signed APK as an `app-v0.1.N` release; in Obtainium add this repo and filter
release titles by `^pimote app`.

## PC setup

**BIOS/UEFI:** Wake-on-LAN (often "Power on by PCI-E") on, ErP / EuP off.

**Wake-on-LAN in the OS** (needed to wake from sleep, and for some boards from off):

- Linux with NetworkManager: `nmcli connection modify "<wired connection>" 802-3-ethernet.wake-on-lan magic`
- Windows: network adapter → Power Management → allow magic packet; turn off Fast Startup.

**What the keys do:** Sleep suspends the PC by default. The Power key often asks
first or does nothing; set it to "shut down" in the desktop's power settings
(KDE: System Settings → Power Management; GNOME: Settings → Power; plain systemd:
`HandlePowerKey=poweroff` in `/etc/systemd/logind.conf`; Windows: Power Options →
"When I press the power button").

Before either key the Pi taps Shift and waits two seconds. With the screen off,
KDE uses up the first key to turn the screen on, so Sleep alone would do nothing
else.

| PC state | Turn on (WoL) | Status shows |
|---|---|---|
| S3 sleep | yes | asleep (no ping, USB still linked) |
| S5 off | yes | off |
| S4 hibernate | unreliable on many boards, avoid | off |

## Security

- **Network allowlist first:** by default only loopback and Tailscale addresses
  (`100.64.0.0/10`, `fd7a:115c:a1e0::/48`) reach the panel; every other client
  gets 403 before any password check. The installer can add private LAN ranges.
- **One password, one token per device.** Logging in issues a random token for
  that device (phone, browser, script), sent as `Authorization: Bearer …`. The Pi
  stores only SHA-256 hashes of tokens and a PBKDF2-SHA256 hash of the password
  (600 000 rounds). Each device can be logged out on its own; a password change
  logs out all of them.
- **No cookies**, so no cross-site request forgery. Strict CSP, no framing.
- **Brute force:** after 5 wrong passwords a client waits 30 s, doubling up to 1 h.
- **Least privilege:** the service runs as the `pimote` system user with no
  capabilities, a read-only system and systemd sandboxing. `/dev/hidg*` belong
  to that user only (mode 0600).
- **Updates from the app** cannot be steered: the service only leaves a request
  file, and a separate root unit (`pimote-update.path`) then installs the latest
  release of this repo, checked against its SHA256SUMS. A version that does not
  stay up is rolled back.
- Plain HTTP: over Tailscale the traffic is WireGuard-encrypted; on a LAN it is not.

## API

All endpoints except login need `Authorization: Bearer <token>`.

| Method | Path | Body / result |
|---|---|---|
| POST | `/api/login` | `{"password","device"}` → `{"token","id"}` |
| GET | `/api/status` | `{"state":"on\|sleep\|off\|unknown","ping","usb","hid","has_mac","version","job","failure"}` |
| POST | `/api/action/{wake\|sleep\|poweroff}` | `{"ok":true,"job"}` or `{"ok":false,"error"}`; `?delay=10` sends it after 10 s (0-60) |
| POST | `/api/cancel` | stops the command in progress: `{"job","sent"}`, `sent` = it had already gone out |
| GET / PUT | `/api/schedule` | `{"entries":[{"id","action","time":"HH:MM","days":[0-6],"enabled","label"}]}` |
| GET | `/api/devices` | logged-in devices |
| DELETE | `/api/devices/{id}` | log a device out |
| POST | `/api/logout` | log this device out |
| GET | `/api/log` | last actions |
| GET / POST | `/api/update` | version, latest release and update state / update to the latest release |

`job` is the command in progress, or null: `{"action","origin","phase","left_ms"}`.
In phase `waiting` it has not been sent yet, in phase `sent` the Pi waits for the
PC: for a ping after a wake, for no ping after a sleep or power off. A new command
gets `409 busy` until then, until a cancel, or until the time is up (wake 90 s,
sleep 30 s, power off 3 min; then `failure` says `pc_did_not_react`).

For a Glance tile or a script, log in once with curl and keep the token:

```bash
curl -s -X POST -d '{"password":"…","device":"glance"}' http://<pi>:5000/api/login
curl -X POST -H "Authorization: Bearer <token>" http://<pi>:5000/api/action/wake
```

## On the Pi

The settings live in `/var/lib/pimote`, readable only by the service user, so
the CLI runs with sudo:

```bash
sudo pimote status                # state=on ping=true usb="configured" …
sudo pimote wake                  # also: sleep, poweroff
sudo pimote passwd                # new password, logs out every device
sudo pimote devices               # sudo pimote revoke <id>
journalctl -u pimote -f
```

## Troubleshooting

| Symptom | Cause / fix |
|---|---|
| `/sys/class/udc/` empty | `dtoverlay=dwc2,dr_mode=peripheral` missing under `[all]` in config.txt, or no reboot yet |
| USB state `not attached` while the PC is on | cable in PWR instead of USB, or a charge-only cable |
| Sleep: "PC did not take the key" | PC off or asleep, or USB not enumerated: `pimote status` |
| The same, though the PC is on | the PC does not answer ping (Windows blocks it by default): allow ICMP echo, or leave the PC IP empty. No key is sent to a PC that looks asleep: it would get it on waking up and go back to sleep |
| WoL does nothing | ErP on, WoL off in BIOS or in the OS, PC on Wi-Fi |
| Status always `unknown` | set the PC IP: re-run `install.sh` |

## License

MIT
