#!/bin/sh
set -eu
pimg_android_root=$(CDPATH= cd "$(dirname "$0")/.." && pwd)
export ANDROID_USER_HOME="$pimg_android_root/.build/android-user"
exec "${PIMG_ANDROID_SDK:-$HOME/Library/Android/sdk}/platform-tools/adb" -P 5038 -s emulator-5566 "$@"
