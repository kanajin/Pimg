#!/bin/sh
# Compile test classpath only; never rebuild or replace the immutable 0.10 user APK.
set -eu
cd "$(dirname "$0")/.."
SDK=${PIMG_ANDROID_SDK:-"$HOME/Library/Android/sdk"}
JDK=${PIMG_ANDROID_JDK:-"$HOME/Applications/Rider.app/Contents/jbr/Contents/Home"}
export JAVA_HOME="$JDK" PATH="$JDK/bin:$PATH"
BT="$SDK/build-tools/36.0.0"
PLATFORM="$SDK/platforms/android-37.0/android.jar"
test "$(df -Pk . | awk 'NR==2 {print $4}')" -gt 1048576
python3 scripts/check-export-inputs.py . ../../docs/evidence/android-video-export/SOURCE-0.10-COMPLETE.sha256
mkdir -p .build/export-resource-check .build/generated .build/classes
"$BT/aapt2" compile --dir res -o .build/export-resource-check/resources.zip
"$BT/aapt2" link -o .build/export-resource-check/base.apk --manifest AndroidManifest.xml -I "$PLATFORM" --java .build/generated .build/export-resource-check/resources.zip
find src .build/generated -name '*.java' > .build/export-resource-check/sources.txt
javac --release 17 -Xlint:all,-deprecation,-serial -classpath "$PLATFORM" -d .build/classes @.build/export-resource-check/sources.txt
(cd .build/classes && zip -qr ../classes.jar .)
sh build-tests.sh
