#!/bin/sh
set -eu
cd "$(dirname "$0")"
SDK=${PIMG_ANDROID_SDK:-"$HOME/Library/Android/sdk"}
JDK=${PIMG_ANDROID_JDK:-"$HOME/Applications/Rider.app/Contents/jbr/Contents/Home"}
export JAVA_HOME="$JDK" PATH="$JDK/bin:$PATH"
BT="$SDK/build-tools/36.0.0"
PLATFORM="$SDK/platforms/android-37.0/android.jar"
rm -rf .build/instrumentation/classes .build/instrumentation/dex .build/instrumentation/classes.jar
mkdir -p .build/instrumentation/classes .build/instrumentation/dex
javac --release 17 -Xlint:all,-deprecation -classpath "$PLATFORM:.build/classes" -d .build/instrumentation/classes instrumentation/dev/pimg/android/*.java
(cd .build/instrumentation/classes && zip -qr ../classes.jar .)
"$BT/d8" --release --min-api 34 --lib "$PLATFORM" --classpath .build/classes.jar --output .build/instrumentation/dex .build/instrumentation/classes.jar
"$BT/aapt2" link -o .build/instrumentation/base.apk --manifest instrumentation/AndroidManifest.xml -I "$PLATFORM"
(cd .build/instrumentation/dex && zip -q -j ../base.apk classes*.dex)
"$BT/zipalign" -f -p 4 .build/instrumentation/base.apk .build/instrumentation/aligned.apk
"$BT/apksigner" sign --ks .keys/pimg-test.keystore --ks-pass pass:android --key-pass pass:android --out .build/instrumentation/tests.apk .build/instrumentation/aligned.apk
