#!/usr/bin/env sh
set -eu
HERE=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
ROOT=$(CDPATH= cd -- "$HERE/../.." && pwd)
if [ -z "${ANDROID_NDK_HOME:-}" ]; then
  SDK=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Android/Sdk}}
  ANDROID_NDK_HOME=$(ls -d "$SDK"/ndk/* 2>/dev/null | sort -V | tail -n 1)
fi
case "$(uname -s)" in
  Darwin*) TAG=darwin-x86_64 ;;
  *) TAG=linux-x86_64 ;;
esac
CC="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/$TAG/bin/aarch64-linux-android29-clang"
OUT=${1:-"$ROOT/app/src/main/jniLibs/arm64-v8a/libhicreate_compat.so"}
mkdir -p "$(dirname "$OUT")"
"$CC" -shared -fPIC -O2 -Wall -Wextra -Wno-unused-parameter \
  -I"$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/$TAG/sysroot/usr/include" \
  "$HERE/hicreate_compat.c" "$HERE/hicreate_compat_hooks.S" \
  -llog -ldl -o "$OUT"
echo "Built $OUT"
