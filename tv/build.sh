#!/bin/bash
# Builds AirCast.apk. Run ../build-deps.sh once and build-native.sh after changes in native/.
set -euo pipefail
cd "$(dirname "$0")"
H=${ANDROID_HOME:-$HOME/Library/Android/sdk}
SDK_BT=${SDK_BT:-$(ls -d "$H"/build-tools/* 2>/dev/null | sort -V | tail -1)}
SDK_PF=${SDK_PF:-$(ls -d "$H"/platforms/android-* 2>/dev/null | sort -V | tail -1)}
[ -x "$SDK_BT/aapt2" ] && [ -f "$SDK_PF/android.jar" ] || { echo "Android SDK not found. Set ANDROID_HOME, or SDK_BT and SDK_PF."; exit 1; }
O=$(mktemp -d)
"$SDK_BT/aapt2" compile --dir res -o "$O/res.zip"
"$SDK_BT/aapt2" link -o "$O/a.apk" -I "$SDK_PF/android.jar" --manifest AndroidManifest.xml --java "$O" "$O/res.zip"
mkdir "$O/cls"
javac -nowarn -Xlint:-options -source 8 -target 8 -bootclasspath "$SDK_PF/android.jar:$SDK_BT/core-lambda-stubs.jar" -d "$O/cls" src/local/aircast/*.java "$O/local/aircast/R.java"
"$SDK_BT/d8" --release --min-api 26 --lib "$SDK_PF/android.jar" --output "$O" "$O"/cls/local/aircast/*.class
(cd "$O" && zip -q a.apk classes.dex)
for d in ../.build/*/; do (cd "$d" && zip -qr "$O/a.apk" lib); done
"$SDK_BT/zipalign" -f 4 "$O/a.apk" "$O/b.apk"
[ -f signing.jks ] || (umask 077; keytool -genkeypair -keystore signing.jks -storepass android -keypass android -alias k -keyalg RSA -keysize 2048 -validity 10000 -dname CN=AirCast 2>/dev/null)
"$SDK_BT/apksigner" sign --ks signing.jks --ks-pass pass:android --out ../AirCast.apk "$O/b.apk"
echo "built AirCast.apk"
