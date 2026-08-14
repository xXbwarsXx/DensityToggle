#!/usr/bin/env bash
# Density Toggle - one-time installer (macOS / Linux).
#
# After this runs once, the watch never needs a computer again: the
# WRITE_SECURE_SETTINGS grant it sets up survives reboots and app updates.
#
#   bash install.sh                        # a watch is already connected
#   bash install.sh 192.168.1.50:37123     # connect to this IP:port, then install
#   bash install.sh <adb-serial>           # pick one of several connected devices
#
# See INSTALL.md for how to find the IP:port and pair the watch the first time.
set -e

PKG=com.dt.toggle
PERM=android.permission.WRITE_SECURE_SETTINGS
APK="$(cd "$(dirname "$0")" && pwd)/DensityToggle.apk"

if ! command -v adb >/dev/null 2>&1; then
  cat <<'MSG'
adb (Android Platform Tools) is not installed or not on your PATH.

  macOS:  brew install --cask android-platform-tools
  Linux:  sudo apt install adb   (or your distro's package)
  Any OS: https://developer.android.com/tools/releases/platform-tools

Then run this script again.
MSG
  exit 1
fi

if [ ! -f "$APK" ]; then
  echo "DensityToggle.apk not found next to this script."
  exit 1
fi

ARG="$1"

# An IP:port argument means "connect first". mDNS serials (adb-XXXX._adb-...)
# are left alone - they're passed straight through as a serial.
if printf '%s' "$ARG" | grep -Eq '^[0-9]+\.[0-9]+\.[0-9]+\.[0-9]+:[0-9]+$'; then
  echo "==> Connecting to $ARG ..."
  adb connect "$ARG" >/dev/null || true
  sleep 1
  SERIAL="$ARG"
elif [ -n "$ARG" ]; then
  SERIAL="$ARG"
else
  # No argument: use the only ready device, or ask the user to name one.
  # (adb get-state is unreliable with stale 'offline' entries - count instead.)
  READY="$(adb devices | sed '1d' | awk '$2=="device" {print $1}')"
  COUNT="$(printf '%s\n' "$READY" | grep -c . || true)"
  if [ "$COUNT" -eq 0 ]; then
    echo "No watch is connected. Current adb state:"
    adb devices
    echo ""
    echo "Connect it first:   bash install.sh <watch-ip>:<port>"
    echo "Clear stale entries: adb disconnect"
    exit 1
  fi
  if [ "$COUNT" -gt 1 ]; then
    echo "More than one device is connected:"
    printf '  %s\n' $READY
    echo ""
    echo "Name the watch:  bash install.sh <serial-or-ip:port>"
    exit 1
  fi
  SERIAL="$READY"
fi

ADB="adb -s $SERIAL"

# Make sure the chosen target is actually online.
if ! $ADB get-state >/dev/null 2>&1; then
  echo "Device '$SERIAL' is not connected/authorised."
  echo "On the watch, accept the 'Allow debugging?' prompt, then re-run."
  exit 1
fi
echo "==> Device: $SERIAL"

echo "==> Installing the app..."
$ADB install -r "$APK"

echo "==> Granting $PERM ..."
$ADB shell pm grant $PKG $PERM

echo "==> Verifying the grant landed..."
if $ADB shell dumpsys package $PKG | grep -q "WRITE_SECURE_SETTINGS: granted=true"; then
  echo "    granted=true  <-- good"
else
  echo "    NOT GRANTED. The app would fail with a SecurityException."
  echo "    Re-run this script; if it keeps failing see INSTALL.md."
  exit 1
fi

echo ""
echo "Done. Open Density Toggle on the watch."
echo "Read the small grey line at the bottom - it says which method worked."
echo "The grant survives reboots and updates: no computer needed again."
echo ""
echo "If the screen ever gets too small to tap, plug back in and run:"
echo "  adb -s $SERIAL shell wm density reset"
