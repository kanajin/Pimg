#!/bin/sh
set -eu
cd "$(dirname "$0")/.."
TEST=${1:-PhoneNasAcceptance}
case "$TEST" in PhoneNasAcceptance|PhoneNetworkUiAcceptance) ;; *) exit 2;; esac
SDK=${PIMG_ANDROID_SDK:-"$HOME/Library/Android/sdk"}
JDK=${PIMG_ANDROID_JDK:-"$HOME/Applications/Rider.app/Contents/jbr/Contents/Home"}
export JAVA_HOME="$JDK" PATH="$JDK/bin:$PATH"
BT="$SDK/build-tools/36.0.0"
PLATFORM="$SDK/platforms/android-37.0/android.jar"
mkdir -p .build/phone-nas/app .build/phone-nas/tests .build/phone-nas/dex
"$BT/aapt2" compile --dir res -o .build/phone-nas/resources.zip
"$BT/aapt2" link -o .build/phone-nas/resources.apk --manifest AndroidManifest.xml -I "$PLATFORM" --java .build/phone-nas/generated .build/phone-nas/resources.zip
find src .build/phone-nas/generated -name '*.java' > .build/phone-nas/sources.txt
javac --release 17 -classpath "$PLATFORM:vendor/jump3r/jump3r-1.0.5.jar" -d .build/phone-nas/app @.build/phone-nas/sources.txt
(cd .build/phone-nas/app && zip -qr ../app.jar .)
javac --release 17 -classpath "$PLATFORM:.build/phone-nas/app" -d .build/phone-nas/tests instrumentation/dev/pimg/android/PhoneNasAcceptance.java instrumentation/dev/pimg/android/PhoneNetworkUiAcceptance.java
(cd .build/phone-nas/tests && zip -qr ../tests.jar .)
"$BT/d8" --release --min-api 34 --lib "$PLATFORM" --classpath .build/phone-nas/app.jar --output .build/phone-nas/dex .build/phone-nas/tests.jar
cat > .build/phone-nas/AndroidManifest.xml <<MANIFEST
<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="dev.pimg.android.tests"><uses-sdk android:minSdkVersion="34" android:targetSdkVersion="36"/><application android:label="Pimg NAS focused tests"/><instrumentation android:name="dev.pimg.android.$TEST" android:targetPackage="dev.pimg.android"/></manifest>
MANIFEST
"$BT/aapt2" link -o .build/phone-nas/base.apk --manifest .build/phone-nas/AndroidManifest.xml -I "$PLATFORM"
(cd .build/phone-nas/dex && zip -q -j ../base.apk classes*.dex)
"$BT/zipalign" -f -p 4 .build/phone-nas/base.apk .build/phone-nas/aligned.apk
"$BT/apksigner" sign --ks .keys/pimg-test.keystore --ks-pass pass:android --key-pass pass:android --out .build/phone-nas/tests.apk .build/phone-nas/aligned.apk
