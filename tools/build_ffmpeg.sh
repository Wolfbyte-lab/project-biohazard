#!/bin/sh
# Build a minimal LGPL FFmpeg for arm64-v8a Android and install the static libraries into
# third_party/ffmpeg-android/. Used by the movie shim (runtime/src/mf_ffmpeg.c) to decode
# WMV/VC-1 video and WMA audio in software, because Android ships no WMV3/VC-1 decoder and
# some vendor decoders start and then produce zero frames.
#
# Only the ASF demuxer, the VC-1/WMV3 video decoders, the WMA audio decoders and
# libswresample are enabled. No GPL or nonfree component is compiled in.
set -e
ROOT=$(cd "$(dirname "$0")/.." && pwd)
FF_VER=7.1.1
# third_party is a symlink in this tree (to the maintainer's local scratch dir), so the build
# output goes under build/ instead and never touches it.
TP=$ROOT/build/ffmpeg-deps
OUT=$TP/ffmpeg-android
DL=$TP/dl
rm -rf "$TP" 2>/dev/null || true
mkdir -p "$DL" "$TP"

if [ -f "$OUT/lib/libavcodec.a" ] && [ -f "$OUT/include/libavcodec/avcodec.h" ]; then
  echo "ffmpeg $FF_VER already built ($OUT)"
  exit 0
fi

SDK=${ANDROID_SDK:-${ANDROID_SDK_ROOT:-/usr/local/lib/android/sdk}}
NDK=${ANDROID_NDK:-$SDK/ndk/27.3.13750724}
# the runner may ship a different NDK revision, or set ANDROID_NDK to a path that does not exist
[ -d "$NDK" ] || NDK=$(ls -d "$SDK"/ndk/* 2>/dev/null | sort -V | tail -n1)
[ -d "$NDK" ] || NDK=$(ls -d /usr/local/lib/android/sdk/ndk/* /sdk/ndk/* 2>/dev/null | sort -V | tail -n1)
[ -d "$NDK" ] || { echo "build_ffmpeg: no Android NDK (ANDROID_NDK=$ANDROID_NDK)" >&2; exit 1; }
TC=$NDK/toolchains/llvm/prebuilt/linux-x86_64
CC=$TC/bin/aarch64-linux-android29-clang
CXX=$TC/bin/aarch64-linux-android29-clang++
[ -x "$CC" ] || { echo "build_ffmpeg: missing $CC" >&2; exit 1; }

TARBALL=$DL/ffmpeg-$FF_VER.tar.xz
[ -s "$TARBALL" ] || curl -fsSL -o "$TARBALL" "https://ffmpeg.org/releases/ffmpeg-$FF_VER.tar.xz"
SRC=$TP/ffmpeg-$FF_VER
rm -rf "$SRC"
tar xf "$TARBALL" -C "$TP"

echo "== configure ffmpeg $FF_VER (LGPL, asf + vc1/wmv3 + wma only)"
cd "$SRC"
./configure \
  --prefix="$OUT" \
  --target-os=android --arch=aarch64 --cpu=armv8-a --enable-cross-compile \
  --sysroot="$TC/sysroot" \
  --cc="$CC" --cxx="$CXX" \
  --ar="$TC/bin/llvm-ar" --ranlib="$TC/bin/llvm-ranlib" \
  --nm="$TC/bin/llvm-nm" --strip="$TC/bin/llvm-strip" \
  --disable-everything --disable-programs --disable-doc --disable-network \
  --disable-autodetect --disable-avdevice --disable-avfilter --disable-postproc \
  --disable-swscale --disable-debug --disable-symver \
  --disable-gpl --disable-nonfree --disable-version3 \
  --enable-static --disable-shared --enable-pic --disable-asm \
  --enable-avcodec --enable-avformat --enable-avutil --enable-swresample \
  --enable-demuxer=asf \
  --enable-decoder=vc1,wmv3,wmav1,wmav2,wmapro \
  --enable-parser=vc1 \
  --extra-cflags="-O2 -fPIC -ffunction-sections -fdata-sections" \
  --extra-ldflags="-Wl,--gc-sections" \
  > "$TP/ffmpeg-configure.log" 2>&1 || { tail -30 "$TP/ffmpeg-configure.log"; exit 1; }

echo "== build ffmpeg"
make -j"${JOBS:-$(nproc)}" > "$TP/ffmpeg-make.log" 2>&1 || { tail -40 "$TP/ffmpeg-make.log"; exit 1; }
make install >> "$TP/ffmpeg-make.log" 2>&1 || { tail -20 "$TP/ffmpeg-make.log"; exit 1; }

echo "== ffmpeg ready: $(grep -E '^License:' "$TP/ffmpeg-configure.log" | tail -1)"
ls -l "$OUT/lib"
