# Installing Density Toggle

You need a computer **once**. After the grant lands, the watch is standalone
forever — reboots and app updates keep it.

There are two ways below: the **script** (one command) and the **manual
commands** (works everywhere, nothing to trust). Both do the same three things:
install the APK, grant one permission, verify it.

---

## 1. Prerequisites

**On the computer — install `adb` (Android Platform Tools):**

- macOS: `brew install --cask android-platform-tools`
- Linux: `sudo apt install adb` (or your distro's package)
- Windows / any: download Platform Tools and add it to your PATH —
  <https://developer.android.com/tools/releases/platform-tools>

Check it works: `adb version`.

**On the watch — turn on wireless debugging:**

1. Settings → About watch → Software → tap **Software version** ~7 times until
   "Developer mode turned on".
2. Settings → **Developer options** → turn on **Wireless debugging**.
3. Keep that screen open — it shows the watch's **IP address & port**, e.g.
   `192.168.1.50:37123`. This port **changes every time the watch sleeps**, so
   read it fresh right before connecting.

---

## 2. Connect the watch

**First time only — pair.** In Wireless debugging tap **Pair new device**. It
shows a 6-digit code and a *pairing* IP:port (a different port from the main
one). On the computer:

```bash
adb pair 192.168.1.50:PAIRING_PORT
```

Enter the code when asked. Pairing is remembered; you won't repeat it.

**Every time — connect** using the IP:port from the main Wireless debugging
screen:

```bash
adb connect 192.168.1.50:37123
```

The watch may show "Allow debugging?" — tick "Always allow" and accept.

Confirm it's there:

```bash
adb devices
```

You should see your watch listed as `device` (not `offline`).

---

## 3. Install — pick ONE

### Option A — the script (easiest)

From this folder:

```bash
# macOS / Linux  (it will connect for you if you pass the IP:port)
bash install.sh 192.168.1.50:37123
```

```bat
:: Windows
install.bat 192.168.1.50:37123
```

If the watch is already connected you can just run `bash install.sh` with no
argument. The script installs, grants the permission, and verifies it landed.

### Option B — manual commands

Three commands. Replace nothing — the package name is literal.

```bash
# 1. install the app
adb install -r DensityToggle.apk

# 2. grant the one permission (this is the step that needs a computer)
adb shell pm grant com.dt.toggle android.permission.WRITE_SECURE_SETTINGS

# 3. verify it worked - look for granted=true
adb shell dumpsys package com.dt.toggle | grep WRITE_SECURE_SETTINGS

# 4. usage access - reliable foreground-app detection. Without it the service
#    misses "warm" re-opens of already-running apps (YouTube especially).
adb shell appops set com.dt.toggle android:get_usage_stats allow
```

**Rotation lock (the script applies this by default).** Shrunk phone apps use
their *tablet* layouts, and tablet layouts rotate with the accelerometer, so
apps flip sideways when you tilt your wrist. Android's normal auto-rotate
setting can't stop apps that request sensor orientation themselves; this
window-manager mode overrides every app's request, and the system remembers
it across reboots:

```bash
adb shell settings put system user_rotation 0
adb shell cmd window fixed-to-user-rotation enabled
```

The script runs these for you — pass `--no-lock-rotation` to skip it. Undo
anytime with `adb shell cmd window fixed-to-user-rotation disabled`.

On Windows use `findstr WRITE_SECURE_SETTINGS` instead of `grep` in step 3.

If you have more than one device connected, add `-s <serial>` to each command,
e.g. `adb -s 192.168.1.50:37123 install -r DensityToggle.apk`.

---

## 4. Finish on the watch

Open **Density Toggle**. Read the small grey line at the bottom:

| Grey line | Meaning |
|---|---|
| `via binder/direct` or `via binder/exempt` | working |
| `via exec wm` | working (fallback route) |
| `SecurityException: Must hold permission…` | the grant didn't land — redo step 2 |
| `NoSuchMethodException` | this OS blocked the reflection route (rare; report it) |

Then turn **Auto** on, tap **Choose apps**, and set a size per app.

---

## Troubleshooting

**`adb: device offline` / nothing in `adb devices`.**
The port changed (the watch slept). Re-read IP:port on the watch, then:

```bash
adb disconnect
adb connect 192.168.1.50:NEW_PORT
```

**`INSTALL_FAILED_UPDATE_INCOMPATIBLE` / signature mismatch.**
An older Density Toggle signed with a different key is installed. Remove it and
retry:

```bash
adb uninstall com.dt.toggle
```

**Grant shows `granted=false`.**
Some watches need the app installed before the grant — that's the order the
script uses. Run step 1 then step 2 again. The permission cannot be granted
from the watch's own UI; the `adb` command is the only way (by Android design).

**The screen got too small to tap.**
Plug back in and reset density:

```bash
adb shell wm density reset
```

---

## Why a computer at all?

`WRITE_SECURE_SETTINGS` is a locked-down permission with no user-facing "allow"
dialog — the only way to hand it to a normal app is `adb shell pm grant`. That
one command is the whole reason for this setup. It persists across reboots and
updates, so you do it once per watch and never again.
