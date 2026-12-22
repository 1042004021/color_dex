#!/bin/bash
set -e
cd /tmp/opencode/touchpad
SDK=/home/elder/Android/Sdk
BT=$SDK/build-tools/37.0.0
AJ=$SDK/platforms/android-36/android.jar
rm -rf build
mkdir -p build/gen build/classes build/dex
$BT/aapt2 compile --dir res -o build/res.zip
$BT/aapt2 link -o build/unsigned.apk -I "$AJ" --manifest AndroidManifest.xml -R build/res.zip \
  --java build/gen --auto-add-overlay --min-sdk-version 29 --target-sdk-version 36
javac -source 8 -target 8 -bootclasspath "$AJ" -cp "$AJ" -d build/classes \
  $(find src build/gen -name '*.java')
$BT/d8 --min-api 29 --lib "$AJ" --output build/dex $(find build/classes -name '*.class')
cp build/unsigned.apk build/unaligned.apk
(cd build/dex && zip -q ../unaligned.apk classes.dex)
$BT/zipalign -f 4 build/unaligned.apk build/aligned.apk
if [ ! -f debug.keystore ]; then
  keytool -genkeypair -keystore debug.keystore -alias touchpad -storepass android -keypass android \
    -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=Touchpad" >/dev/null 2>&1
fi
$BT/apksigner sign --ks debug.keystore --ks-pass pass:android --key-pass pass:android \
  --v1-signing-enabled true --v2-signing-enabled true --v3-signing-enabled true \
  --out build/touchpad.apk build/aligned.apk
$BT/apksigner verify build/touchpad.apk
ls -la build/touchpad.apk
