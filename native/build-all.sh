#!/usr/bin/env bash
# Builds every bundled binary into app/src/main/jniLibs/. Pass ABIs to limit the build:
#   native/build-all.sh armeabi-v7a
# Set SKIP_FFMPEG=0 to also build the Android MediaCodec FFmpeg shim (omitted by default in Legacy).
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
"$here/build.sh" "$@"
"$here/build-proot.sh" "$@"
if [[ "${SKIP_FFMPEG:-1}" == "0" ]]; then
  "$here/build-ffmpeg.sh" "$@"
fi
