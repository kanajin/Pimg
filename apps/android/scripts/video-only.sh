#!/bin/sh
set -eu
export PIMG_ANDROID_VIDEO_ONLY=1
exec sh apps/android/scripts/acceptance.sh "${1:?local schema9 server executable required}"
