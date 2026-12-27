#!/bin/bash
# Builds libaircast.so from UxPlay's protocol code and native/. Run ../build-deps.sh once before.
set -euo pipefail
cd "$(dirname "$0")"
ROOT=$(cd .. && pwd)
NDK=${ANDROID_NDK_ROOT:-$ROOT/third_party/ndk/android-ndk-r27d}
TC=$NDK/toolchains/llvm/prebuilt/darwin-x86_64/bin
[ $# -gt 0 ] || set -- armeabi-v7a
for ABI in "$@"; do
  case $ABI in armeabi-v7a) T=armv7a-linux-androideabi26 ;; arm64-v8a) T=aarch64-linux-android26 ;; *) exit 1 ;; esac
  B=$ROOT/.build/$ABI; O=$B/obj
  mkdir -p "$O" "$B/lib/$ABI"
  jobs=()
  UX=$ROOT/third_party/uxplay/lib
  FLAGS=(-O2 -fPIC -fvisibility=hidden -DSTANDALONE -DTARGET_POSIX -D_LINUX -D_REENTRANT -DNOHOLD -DPLIST_210 -DPLIST_230 -DOPENSSL_API_COMPAT=0x10101000L
    -Inative -I"$UX" -I"$UX/playfair" -I"$UX/llhttp" -I"$ROOT/third_party/libplist/include" -I"$ROOT/third_party/openssl/include" -I"$B/openssl/include")
  for f in "$UX"/*.c "$UX"/playfair/*.c "$UX"/llhttp/*.c native/*.c; do
    o=$O/$(basename "$(dirname "$f")")-$(basename "$f" .c).o
    W=-w; case $f in native/*) W="-Wall -Wextra" ;; esac
    # shellcheck disable=SC2086
    "$TC/$T-clang" $W "${FLAGS[@]}" -c "$f" -o "$o" &
    jobs+=($!)
  done
  for j in "${jobs[@]}"; do wait "$j"; done
  "$TC/$T-clang++" -shared -static-libstdc++ -Wl,-z,max-page-size=16384 -Wl,--gc-sections -Wl,--no-undefined -o "$B/lib/$ABI/libaircast.so" "$O"/*.o \
    "$B/libplist/src/.libs/libplist-2.0.a" "$B/openssl/libcrypto.a" -llog -lm
  "$TC/llvm-strip" "$B/lib/$ABI/libaircast.so"
  # its own library, so that FFmpeg (LGPL) stays apart and can be replaced
  FF=$ROOT/third_party/ffmpeg
  "$TC/$T-clang" -shared -O3 -Wall -Wextra -fPIC -fvisibility=hidden -Wl,-z,max-page-size=16384 -Wl,--gc-sections -Wl,--no-undefined -Wl,--exclude-libs,ALL -Wl,-Bsymbolic -isystem "$FF" -isystem "$B/ffmpeg" \
    -o "$B/lib/$ABI/libsoftvideo.so" native/soft/softvideo_jni.c "$B/ffmpeg/libavcodec/libavcodec.a" "$B/ffmpeg/libavutil/libavutil.a" -landroid -lEGL -lGLESv2 -llog -lm
  "$TC/llvm-strip" "$B/lib/$ABI/libsoftvideo.so"
  ls -l "$B/lib/$ABI/"*.so
done
