#!/bin/zsh
set -e
cd "$(dirname "$0")"
SDK=/home/silver/.local/silverapk-toolchain/android-sdk
AJ=$SDK/platforms/android-36/android.jar
BT=$SDK/build-tools/36.0.0
JH=/home/silver/.local/silverapk-toolchain/jdk-21.0.13.1+2
rm -rf build && mkdir -p build/classes build/dex
$JH/bin/javac -source 17 -target 17 -classpath "$AJ" -d build/classes $(find src -name '*.java')
$BT/d8 --min-api 34 --lib "$AJ" --output build/dex $(find build/classes -name '*.class')
$BT/aapt2 link -o build/base.apk --manifest AndroidManifest.xml -I "$AJ" --min-sdk-version 34 --target-sdk-version 34
cp build/dex/classes.dex build/classes.dex
(cd build && zip -q -u base.apk classes.dex)
$BT/zipalign -f 4 build/base.apk build/aligned.apk
$BT/apksigner sign --ks ~/.android/debug.keystore --ks-pass pass:android --key-pass pass:android --ks-key-alias androiddebugkey --out AospTest.apk build/aligned.apk
ls -l AospTest.apk
