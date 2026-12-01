#!/bin/sh
set -eu
cd "$(dirname "$0")"
# Invoke from repository root: direnv exec . sh apps/android/build.sh
SDK=${PIMG_ANDROID_SDK:-"$HOME/Library/Android/sdk"}
JDK=${PIMG_ANDROID_JDK:-"$HOME/Applications/Rider.app/Contents/jbr/Contents/Home"}
BT="$SDK/build-tools/36.0.0"
PLATFORM="$SDK/platforms/android-37.0/android.jar"
VENDOR="vendor/jump3r/jump3r-1.0.5.jar"
(cd vendor/jump3r && shasum -a 256 -c SHA256SUMS)
export JAVA_HOME="$JDK"
export PATH="$JDK/bin:$PATH"
for executable in "$JDK/bin/javac" "$BT/aapt2" "$BT/d8" "$BT/zipalign" "$BT/apksigner"; do
 test -x "$executable" || { echo "Missing tool: $executable" >&2; exit 1; }
done
test -f "$PLATFORM"
free_kb=$(df -Pk . | awk 'NR==2 {print $4}')
test "$free_kb" -gt 1048576 || { echo 'Need at least 1 GiB free' >&2; exit 1; }
rm -rf .build/classes .build/generated .build/dex .build/test .build/classes.jar .build/resources.zip
mkdir -p .build/classes .build/generated .build/dex .build/test .keys artifacts
chmod 700 .keys
{
 java -version 2>&1
 "$BT/aapt2" version
 "$BT/d8" --version
 "$BT/apksigner" version
 cat "$SDK/platforms/android-37.0/source.properties"
} > artifacts/tool-versions.txt 2>&1
javac --release 17 -d .build/test src/dev/pimg/android/Core.java test/dev/pimg/android/CoreTest.java
java -ea -cp .build/test dev.pimg.android.CoreTest
"$BT/aapt2" compile --dir res -o .build/resources.zip
"$BT/aapt2" link -o .build/base.apk --manifest AndroidManifest.xml -A assets -I "$PLATFORM" --java .build/generated .build/resources.zip
find src .build/generated -name '*.java' > .build/sources.txt
javac --release 17 -Xlint:all,-deprecation,-serial -classpath "$PLATFORM:$VENDOR" -d .build/classes @.build/sources.txt
python3 scripts/check-api.py .build/classes "$SDK/platforms/android-37.0/data/api-versions.xml" 34 > artifacts/api-34-check.json
(cd .build/classes && zip -q -r ../classes.jar .)
# Exclude the desktop Java Sound wrapper; core bytecode remains unmodified.
python3 - "$VENDOR" <<'PY_VENDOR'
import sys, zipfile
with zipfile.ZipFile(sys.argv[1]) as source, zipfile.ZipFile('.build/jump3r-core.jar', 'w', zipfile.ZIP_DEFLATED) as dest:
    for name in source.namelist():
        if name.endswith('.class') and ('/mp3/' in name or '/mpg/' in name):
            dest.writestr(name, source.read(name))
PY_VENDOR
"$BT/d8" --release --min-api 34 --lib "$PLATFORM" --output .build/dex .build/classes.jar .build/jump3r-core.jar
cp .build/base.apk .build/unsigned.apk
(cd .build/dex && zip -q -j ../unsigned.apk classes*.dex)
"$BT/zipalign" -f -p 4 .build/unsigned.apk .build/aligned.apk
if [ ! -f .keys/pimg-test.keystore ]; then
 keytool -genkeypair -keystore .keys/pimg-test.keystore -storepass android -keypass android -alias pimg-android-test -dname 'CN=Pimg local development' -keyalg RSA -keysize 2048 -validity 3650 >/dev/null 2>&1
fi
chmod 600 .keys/pimg-test.keystore
"$BT/apksigner" sign --ks .keys/pimg-test.keystore --ks-pass pass:android --key-pass pass:android --out artifacts/Pimg-Android-test.apk .build/aligned.apk
"$BT/apksigner" verify --verbose --print-certs artifacts/Pimg-Android-test.apk > artifacts/signature.txt
shasum -a 256 artifacts/Pimg-Android-test.apk > artifacts/SHA256SUMS
cat artifacts/SHA256SUMS
