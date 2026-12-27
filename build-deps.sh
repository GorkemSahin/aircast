#!/bin/bash
# Builds OpenSSL (libcrypto only), libplist and FFmpeg (only its HEVC decoder) as static libraries for each CPU type. Needed once.
# Usage: ./build-deps.sh [armeabi-v7a] [arm64-v8a]
set -euo pipefail
cd "$(dirname "$0")"
ROOT=$PWD
export ANDROID_NDK_ROOT=${ANDROID_NDK_ROOT:-$ROOT/third_party/ndk/android-ndk-r27d}
TC=$ANDROID_NDK_ROOT/toolchains/llvm/prebuilt/darwin-x86_64
export PATH=$TC/bin:$PATH
API=26
[ $# -gt 0 ] || set -- armeabi-v7a
for ABI in "$@"; do
  case $ABI in
    armeabi-v7a) FFA=(--arch=arm --cpu=armv7-a --enable-neon --extra-cflags="-mfpu=neon -mtune=cortex-a55"); OSSL=android-arm; T=armv7a-linux-androideabi; HOST=arm-linux-androideabi ;;
    arm64-v8a) FFA=(--arch=aarch64); OSSL=android-arm64; T=aarch64-linux-android; HOST=aarch64-linux-android ;;
    *) echo "unknown CPU type $ABI"; exit 1 ;;
  esac
  B=$ROOT/.build/$ABI
  mkdir -p "$B/openssl" "$B/libplist"
  (cd "$B/openssl"
   "$ROOT/third_party/openssl/Configure" $OSSL -D__ANDROID_API__=$API no-shared no-tests no-apps no-docs no-engine no-legacy no-module no-ssl no-dso --prefix="$B/out" >configure.log 2>&1
   make -j8 build_generated >make.log 2>&1
   make -j8 libcrypto.a >>make.log 2>&1)
  (cd "$B/libplist"
   CC=$TC/bin/$T$API-clang CXX=$TC/bin/$T$API-clang++ AR=$TC/bin/llvm-ar RANLIB=$TC/bin/llvm-ranlib CFLAGS="-O2 -fPIC" \
     "$ROOT/third_party/libplist/configure" --host=$HOST --disable-shared --enable-static --without-cython --without-tools --without-tests >configure.log 2>&1
   make -j8 -C libcnary >make.log 2>&1
   make -j8 -C src libplist-2.0.la >>make.log 2>&1)
  "$ROOT/tv/native/soft/ffmpeg/apply.sh" "$ROOT/third_party/ffmpeg"
  mkdir -p "$B/ffmpeg"
  (cd "$B/ffmpeg"
   "$ROOT/third_party/ffmpeg/configure" --target-os=android "${FFA[@]}" --enable-cross-compile --cc="$TC/bin/$T$API-clang" --ar="$TC/bin/llvm-ar" --ranlib="$TC/bin/llvm-ranlib" \
     --nm="$TC/bin/llvm-nm" --strip="$TC/bin/llvm-strip" --disable-everything --disable-programs --disable-doc --disable-autodetect --disable-avformat --disable-avdevice --disable-avfilter \
     --disable-swresample --disable-swscale --disable-network --enable-pthreads --enable-decoder=hevc --enable-static --disable-shared --enable-pic >configure.log 2>&1
   # hevc.profdata tells the compiler which paths are used most, measured on a TV: 5 % faster
   make -j8 ECFLAGS="-fprofile-instr-use=$ROOT/tv/native/soft/ffmpeg/hevc.profdata -Wno-profile-instr-unprofiled -Wno-profile-instr-out-of-date" >make.log 2>&1)
  ls -l "$B/ffmpeg/libavcodec/libavcodec.a" "$B/openssl/libcrypto.a" "$B/libplist/src/.libs/libplist-2.0.a"
done
