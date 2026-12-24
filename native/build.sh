#!/bin/sh
# Builds libacexec.so for every Android ABI the app ships and puts the results
# in prebuilts/native-jniLibs/<abi>/. Needs the Android NDK (r26 or newer).
#
#   ANDROID_NDK_HOME=/path/to/ndk sh native/build.sh
set -eu
here=$(cd "$(dirname "$0")" && pwd)
root=$(dirname "$here")
ndk=${ANDROID_NDK_HOME:-}
if [ -z "$ndk" ]; then
    sdk=${ANDROID_HOME:-$HOME/Library/Android/sdk}
    ndk=$(ls -d "$sdk"/ndk/* 2>/dev/null | sort | tail -1)
fi
[ -d "$ndk" ] || { echo "Android NDK not found; set ANDROID_NDK_HOME" >&2; exit 1; }
bin=$(ls -d "$ndk"/toolchains/llvm/prebuilt/*/bin | head -1)

# minSdk of the app is 28.
for pair in arm64-v8a:aarch64-linux-android28 armeabi-v7a:armv7a-linux-androideabi28 \
            x86_64:x86_64-linux-android28 x86:i686-linux-android28; do
    abi=${pair%%:*}
    target=${pair##*:}
    out="$root/prebuilts/native-jniLibs/$abi"
    mkdir -p "$out"
    "$bin/clang" --target="$target" -Os -fPIE -pie -Wall -Wextra -Werror \
        -Wl,-z,max-page-size=16384 -Wl,--build-id=none -s \
        -o "$out/libacexec.so" "$here/acexec.c"
    echo "$abi: $(wc -c < "$out/libacexec.so") bytes"
done
