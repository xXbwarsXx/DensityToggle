#!/usr/bin/env bash
# Build DensityToggle.apk on macOS.
#
#   bash build-macos.sh
#   BT_VERSION=30.0.3 bash build-macos.sh     # pin a build-tools version
#
# Dexing is the fragile step (R8 has version-specific crashes), so this tries
# several strategies and reports which one worked.
set -e

find_sdk() {
  for c in "$ANDROID_HOME" "$ANDROID_SDK_ROOT" \
           "$HOME/Library/Android/sdk" \
           "/opt/homebrew/share/android-commandlinetools" \
           "/usr/local/share/android-commandlinetools"; do
    if [ -n "$c" ] && [ -d "$c/build-tools" ]; then echo "$c"; return; fi
  done
}

SDK="$(find_sdk)"
if [ -z "$SDK" ]; then
  cat <<'MSG'
Android SDK build-tools not found. One-time setup:

  brew install --cask temurin android-commandlinetools android-platform-tools
  sdkmanager "build-tools;34.0.0" "platforms;android-34"
MSG
  exit 1
fi

if [ -n "$BT_VERSION" ]; then
  BT="$BT_VERSION"
  [ -d "$SDK/build-tools/$BT" ] || { echo "build-tools $BT not installed"; exit 1; }
else
  # 34.0.0 is skipped on purpose: its d8 (R8 8.2.2-dev) dies with a null-String
  # NPE on ANY nested or inner class. Confirmed on this project. See FIX-NOTES.md.
  ALL_BT="$(ls -1 "$SDK/build-tools" | sort -V)"
  BT="$(printf '%s\n' "$ALL_BT" | grep -v '^34\.0\.0$' | tail -1)"
  if [ -z "$BT" ]; then
    BT="$(printf '%s\n' "$ALL_BT" | tail -1)"
    echo "WARNING: build-tools $BT is the only one installed and its d8 is known"
    echo "         broken for this project. Install another:"
    echo "           sdkmanager \"build-tools;35.0.0\""
  fi
fi
TOOLS="$SDK/build-tools/$BT"
echo "==> SDK:         $SDK"
echo "==> build-tools: $BT"

command -v javac >/dev/null 2>&1 || { echo "No JDK. brew install --cask temurin"; exit 1; }

# ---------------------------------------------------------------- android.jar
# A real platform jar is preferred over the small bundled one - the bundled jar
# is a convenience for machines with no SDK, not a better input.
PLAT="$(ls -1d "$SDK"/platforms/android-* 2>/dev/null | sort -V | tail -1 || true)"
if [ -n "$PLAT" ] && [ -f "$PLAT/android.jar" ]; then
  echo "==> android.jar: $PLAT/android.jar"
  cp -f "$PLAT/android.jar" android.jar
elif [ -f android.jar ]; then
  echo "==> android.jar: bundled (no SDK platform installed)"
  echo "    If dexing fails, install one:  sdkmanager \"platforms;android-34\""
else
  echo "==> Downloading android.jar..."
  curl -L -o android.jar \
    https://raw.githubusercontent.com/Sable/android-platforms/master/android-25/android.jar
fi

# ------------------------------------------------------------------- compile
echo "==> Compiling Java..."
rm -rf build
mkdir -p build/classes
javac -encoding UTF-8 -nowarn --release 8 -cp android.jar -d build/classes \
  src/com/dt/toggle/*.java

echo "==> Compiled classes:"
ls -1 build/classes/com/dt/toggle/ | sed 's/^/    /'
if ls -1 build/classes/com/dt/toggle/ | grep -qE '\$[0-9]'; then
  echo "    WARNING: unnamed \$N classes present - these crash R8 8.2.2"
fi

# ----------------------------------------------------------------- dexing
CLASSES=(build/classes/com/dt/toggle/*.class)
DEXED=""

attempt() {
  local label="$1"; shift
  echo "==> Dexing strategy: $label"
  if "$@" >/tmp/dt-dex.log 2>&1; then
    DEXED="$label"
    return 0
  fi
  echo "    failed:"
  grep -m3 -E "^Error|Exception|NullPointer" /tmp/dt-dex.log | sed 's/^/      /' || true
  return 1
}

if [ -z "$DEXED" ]; then
  attempt "d8 --release --lib" \
    "$TOOLS/d8" --release --lib android.jar --min-api 24 --output build "${CLASSES[@]}" || true
fi
if [ -z "$DEXED" ]; then
  attempt "d8 --release (no --lib)" \
    "$TOOLS/d8" --release --min-api 24 --output build "${CLASSES[@]}" || true
fi
if [ -z "$DEXED" ]; then
  attempt "d8 --debug --min-api 21" \
    "$TOOLS/d8" --debug --min-api 21 --output build "${CLASSES[@]}" || true
fi
# Any other installed build-tools may carry a different R8.
if [ -z "$DEXED" ]; then
  for alt in $(ls -1 "$SDK/build-tools" | sort -Vr); do
    [ "$alt" = "$BT" ] && continue
    [ -x "$SDK/build-tools/$alt/d8" ] || continue
    attempt "d8 from build-tools $alt" \
      "$SDK/build-tools/$alt/d8" --release --lib android.jar --min-api 24 \
      --output build "${CLASSES[@]}" && break || true
  done
fi
# dx is the legacy dexer, present in build-tools <= 30.x. Different codebase,
# different bugs - a good last resort.
if [ -z "$DEXED" ]; then
  for alt in $(ls -1 "$SDK/build-tools" | sort -Vr); do
    [ -x "$SDK/build-tools/$alt/dx" ] || continue
    attempt "dx from build-tools $alt" \
      "$SDK/build-tools/$alt/dx" --dex --output=build/classes.dex build/classes && break || true
  done
fi

if [ -z "$DEXED" ]; then
  cat <<'MSG'

All dexing strategies failed. Full log of the last attempt: /tmp/dt-dex.log

Most useful next step - install another toolchain and pin it:

  sdkmanager "build-tools;35.0.0"
  BT_VERSION=35.0.0 bash build-macos.sh

  sdkmanager "build-tools;30.0.3"     # this one also provides dx
  BT_VERSION=30.0.3 bash build-macos.sh
MSG
  exit 1
fi
echo "==> Dexed via: $DEXED"

# ------------------------------------------------------------------- package
if [ -x "$TOOLS/aapt" ]; then
  echo "==> Packaging with aapt..."
  "$TOOLS/aapt" package -f -M AndroidManifest.xml -S res -I android.jar -F build/dt.unsigned.apk
  ( cd build && "$TOOLS/aapt" add dt.unsigned.apk classes.dex >/dev/null )
else
  echo "==> Packaging with aapt2..."
  "$TOOLS/aapt2" compile --dir res -o build/res.zip
  "$TOOLS/aapt2" link -I android.jar --manifest AndroidManifest.xml \
    --min-sdk-version 24 --target-sdk-version 27 \
    -o build/dt.unsigned.apk build/res.zip
  ( cd build && zip -q dt.unsigned.apk classes.dex )
fi

IN=build/dt.unsigned.apk
if [ -x "$TOOLS/zipalign" ]; then
  "$TOOLS/zipalign" -f 4 build/dt.unsigned.apk build/dt.aligned.apk
  IN=build/dt.aligned.apk
fi

if [ ! -f dt.keystore ]; then
  echo "==> Generating signing key (first run only)..."
  keytool -genkeypair -keystore dt.keystore -alias dt -keyalg RSA -keysize 2048 \
    -validity 10000 -storepass android -keypass android -dname CN=DensityToggle
fi

echo "==> Signing..."
"$TOOLS/apksigner" sign --ks dt.keystore --ks-pass pass:android \
  --key-pass pass:android --out DensityToggle.apk "$IN"

echo ""
echo "Done -> DensityToggle.apk   (dexed via: $DEXED)"
echo "Now:  adb connect <watch-ip>:<port>  &&  bash install.sh"
