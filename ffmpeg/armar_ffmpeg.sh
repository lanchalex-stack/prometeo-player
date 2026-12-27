#!/usr/bin/env bash
# ================================================================
#  Prometeo · FFmpeg propio SOLO LGPL (nada GPL, nada nonfree)
#  Uso:  armar_ffmpeg.sh <abi>     abi = arm64-v8a | armeabi-v7a | host (prueba en PC)
#  Variables: NDK (ruta del Android NDK), API (mínimo Android, 24), TRABAJO (carpeta)
#  Lo usa .github/workflows/ffmpeg.yml. Sale en $TRABAJO/salida/<abi>/
# ================================================================
set -euo pipefail
ABI="${1:?Falta el ABI}"
FFMPEG_VER="${FFMPEG_VER:-n7.1}"
MBED_VER="${MBED_VER:-3.6.2}"
API="${API:-24}"
TRABAJO="${TRABAJO:-$PWD/trabajo}"
J="$(nproc 2>/dev/null || echo 2)"
mkdir -p "$TRABAJO"; cd "$TRABAJO"

# ---------- fuentes ----------
[ -d ffmpeg ] || git clone -q --depth 1 -b "$FFMPEG_VER" https://github.com/FFmpeg/FFmpeg.git ffmpeg
if [ ! -d "mbedtls-$MBED_VER" ]; then
  curl -sSLo mb.tar.bz2 "https://github.com/Mbed-TLS/mbedtls/releases/download/mbedtls-$MBED_VER/mbedtls-$MBED_VER.tar.bz2"
  tar xjf mb.tar.bz2
fi

# ---------- compilador ----------
CROSS=()
CMAKE_EXTRA=()
LDX="-Wl,-z,max-page-size=16384"          # 16 KB que pide Google Play
case "$ABI" in
  arm64-v8a)   TRIPLE=aarch64-linux-android;      ARCH=aarch64; CPU=armv8-a ;;
  armeabi-v7a) TRIPLE=armv7a-linux-androideabi;   ARCH=arm;     CPU=armv7-a ;;
  host)        TRIPLE=""; LDX="" ;;
  *) echo "ABI desconocido: $ABI"; exit 1 ;;
esac
if [ "$ABI" != host ]; then
  : "${NDK:?Falta NDK}"
  TC="$NDK/toolchains/llvm/prebuilt/linux-x86_64"
  CC="$TC/bin/${TRIPLE}${API}-clang"
  CROSS=(--enable-cross-compile --target-os=android --arch="$ARCH" --cpu="$CPU"
         --cc="$CC" --cxx="$CC++" --ld="$CC" --nm="$TC/bin/llvm-nm" --ar="$TC/bin/llvm-ar"
         --ranlib="$TC/bin/llvm-ranlib" --strip="$TC/bin/llvm-strip" --sysroot="$TC/sysroot")
  [ "$ABI" = armeabi-v7a ] && CROSS+=(--enable-neon)
  CMAKE_EXTRA=(-DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake"
               -DANDROID_ABI="$ABI" -DANDROID_PLATFORM="android-$API")
fi

# ---------- mbedTLS (para https; Apache-2.0 → FFmpeg queda LGPL v3) ----------
MB="$TRABAJO/mbed-$ABI"
if [ ! -f "$MB/lib/libmbedtls.a" ]; then
  cmake -S "mbedtls-$MBED_VER" -B "mbuild-$ABI" "${CMAKE_EXTRA[@]}" \
    -DCMAKE_BUILD_TYPE=Release -DCMAKE_INSTALL_PREFIX="$MB" -DCMAKE_POSITION_INDEPENDENT_CODE=ON \
    -DENABLE_TESTING=OFF -DENABLE_PROGRAMS=OFF -DUSE_SHARED_MBEDTLS_LIBRARY=OFF >/dev/null
  cmake --build "mbuild-$ABI" -j"$J" >/dev/null
  cmake --install "mbuild-$ABI" >/dev/null
fi

# ---------- FFmpeg: lo mínimo para Prometeo ----------
# Canales de TV para el Chromecast: video se copia tal cual, el audio (AAC-LATM, MP2, AC3…) se convierte a AAC.
# Radios .m3u8 (HLS): leer el audio y los títulos (ID3).
OUT="$TRABAJO/salida/$ABI"
rm -rf "build-$ABI" "$OUT"; mkdir -p "build-$ABI" "$OUT"
cd "build-$ABI"
../ffmpeg/configure --prefix="$OUT" "${CROSS[@]}" \
  --enable-version3 --disable-gpl --disable-nonfree \
  --enable-shared --disable-static --enable-pic \
  --disable-doc --disable-stripping --disable-ffplay --disable-avdevice --disable-swscale \
  --disable-autodetect --disable-everything \
  --enable-mbedtls \
  --enable-protocol=file,pipe,http,https,tcp,tls,hls,crypto,httpproxy,data \
  --enable-demuxer=hls,mpegts,mov,aac,mp3,loas,ac3,eac3,flv,ogg,matroska,wav \
  --enable-decoder=aac,aac_latm,mp3,mp3float,mp2,mp2float,ac3,eac3,opus,vorbis,pcm_s16le \
  --enable-encoder=aac \
  --enable-muxer=mpegts,hls,adts,mp4,null \
  --enable-parser=aac,aac_latm,mpegaudio,ac3,h264,hevc,opus,vorbis \
  --enable-bsf=h264_mp4toannexb,hevc_mp4toannexb,aac_adtstoasc,extract_extradata \
  --enable-filter=aresample,aformat,anull,null,format,asetpts,setpts,volume \
  --extra-cflags="-O2 -fPIC -I$MB/include" \
  --extra-ldflags="$LDX -L$MB/lib" \
  --extra-libs="-lmbedtls -lmbedx509 -lmbedcrypto" > configure.log || { tail -40 ffbuild/config.log; exit 1; }
grep -E "^License:" configure.log
grep -q "License: LGPL version 3" configure.log || { echo "❌ La licencia no es LGPL v3"; exit 1; }
make -j"$J" >/dev/null
make install >/dev/null
cd "$TRABAJO"
cp ffmpeg/COPYING.LGPLv3 ffmpeg/COPYING.LGPLv2.1 "$OUT/" 2>/dev/null || true
cp "mbedtls-$MBED_VER/LICENSE" "$OUT/LICENSE.mbedtls"
cp "build-$ABI/configure.log" "$OUT/configuracion.txt"
echo "✅ $ABI listo en $OUT"
