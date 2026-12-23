#!/usr/bin/env bash
# Builds ByeDPI (as an executable) and hev-socks5-tunnel (JNI) into app/src/main/jniLibs
set -euo pipefail
NDK="${ANDROID_NDK_HOME:-$ANDROID_NDK_LATEST_HOME}"
BIN="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin"
OUT="$PWD/app/src/main/jniLibs"
TMP="$(mktemp -d)"

git clone --depth 1 https://github.com/hufrea/byedpi "$TMP/byedpi"
git clone --depth 1 --branch 2.15.0 --recursive https://github.com/heiher/hev-socks5-tunnel "$TMP/hev/jni"
perl -0pi -e 's/(ssize_t desync_udp\([^)]*\)\s*\{)/$1\n    if (((const struct sockaddr_in *)dst)->sin_port == htons(443)) return n; \/* noquic *\//' "$TMP/byedpi/desync.c"
grep -q noquic "$TMP/byedpi/desync.c"
# the Java declarations in Tun2Socks.java must match the native ones
grep -q '(Ljava/lang/String;I)V' "$TMP/hev/jni/src/hev-jni.c"


"$NDK/ndk-build" -C "$TMP/hev" NDK_PROJECT_PATH="$TMP/hev" APP_BUILD_SCRIPT="$TMP/hev/jni/Android.mk" \
  NDK_APPLICATION_MK="$TMP/hev/jni/Application.mk" NDK_LIBS_OUT="$OUT" \
  APP_ABI="arm64-v8a armeabi-v7a x86_64" APP_PLATFORM=android-26 APP_SUPPORT_FLEXIBLE_PAGE_SIZES=true \
  APP_CFLAGS="-O3 -DPKGNAME=io/github/tgwsproxy/android -DCLSNAME=Tun2Socks"

# after ndk-build: it wipes *.so files in the output folders
for pair in arm64-v8a:aarch64-linux-android26 armeabi-v7a:armv7a-linux-androideabi26 x86_64:x86_64-linux-android26; do
  abi="${pair%%:*}"; triple="${pair##*:}"
  mkdir -p "$OUT/$abi"
  (cd "$TMP/byedpi" && "$BIN/$triple-clang" -O2 -std=c99 -D_DEFAULT_SOURCE -fPIE -pie \
     -Wl,-z,max-page-size=16384 $(ls *.c | grep -v win_) -o "$OUT/$abi/libciadpi.so")
done
