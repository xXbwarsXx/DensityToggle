#!/data/data/com.termux/files/usr/bin/bash
# Build DensityToggle.apk entirely inside Termux.  Run with:  bash build-termux.sh
set -e

echo "==> Installing build tools (openjdk-17, aapt, d8, apksigner)..."
pkg install -y openjdk-17 aapt d8 apksigner >/dev/null

if [ ! -f android.jar ]; then
  echo "==> Downloading android.jar..."
  curl -L -o android.jar https://raw.githubusercontent.com/Sable/android-platforms/master/android-25/android.jar
fi

echo "==> Compiling Java..."
rm -rf build
mkdir -p build/classes
javac -encoding UTF-8 --release 8 -cp android.jar -d build/classes \
  src/com/dt/toggle/Density.java \
  src/com/dt/toggle/Prefs.java \
  src/com/dt/toggle/WatchService.java \
  src/com/dt/toggle/AppPickerActivity.java \
  src/com/dt/toggle/MainActivity.java

echo "==> Dexing..."
d8 --release --lib android.jar --min-api 24 --output build build/classes/com/dt/toggle/*.class

echo "==> Packaging (with resources)..."
aapt package -f -M AndroidManifest.xml -S res -I android.jar -F build/dt.unsigned.apk
( cd build && aapt add dt.unsigned.apk classes.dex >/dev/null )

if [ ! -f dt.keystore ]; then
  echo "==> Generating signing key (first run only)..."
  keytool -genkeypair -keystore dt.keystore -alias dt -keyalg RSA -keysize 2048 \
    -validity 10000 -storepass android -keypass android -dname CN=DensityToggle
fi

echo "==> Signing..."
apksigner sign --ks dt.keystore --ks-pass pass:android --key-pass pass:android \
  --out DensityToggle.apk build/dt.unsigned.apk

echo ""
echo "Done -> DensityToggle.apk"
echo "Now run:  bash install.sh"
