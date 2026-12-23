#!/bin/bash
# Compila a leitura da voz guia no Mac e monta native-libs-root/macos-<arch>/guide, que vai dentro do Trakvion.app:
#   - libtrakvion_guide.dylib: a ponte JNI (app/src/main/cpp/guide) com o whisper.cpp 1.9.5 ligado dentro
#     (Accelerate, sem Metal), como no Android;
#   - os modelos (desktop/guide/modelos) e as licenças.
# Precisa do código do whisper.cpp e dos modelos (fetch-whisper.ps1 no Windows, ou o mesmo download com SHA-256),
# CMake e um JDK 21 em JAVA_HOME. Uso: desktop/guide/build-guide-mac.sh
set -euo pipefail
cd "$(dirname "$0")/.."
: "${JAVA_HOME:?Set JAVA_HOME to a JDK 21}"

case "$(uname -m)" in
  arm64) ARCH=arm64; OSX_ARCH=arm64 ;;
  *) ARCH=x64; OSX_ARCH=x86_64 ;;
esac
WHISPER_SRC="$(cd .. && pwd)/app/src/main/cpp/third_party/whisper.cpp"
MODELS=guide/modelos
[ -f "$WHISPER_SRC/include/whisper.h" ] || { echo "whisper.cpp não encontrado em $WHISPER_SRC"; exit 1; }
for m in ggml-base-q8_0.bin ggml-silero-v6.2.0.bin; do
  [ -f "$MODELS/$m" ] || { echo "Falta $MODELS/$m"; exit 1; }
done

BUILD=build/guide-mac-$ARCH
cmake -S ../app/src/main/cpp/guide -B "$BUILD" -DCMAKE_BUILD_TYPE=Release -DCMAKE_OSX_ARCHITECTURES=$OSX_ARCH \
  -DCMAKE_OSX_DEPLOYMENT_TARGET=11.0 -DWHISPER_DIR="$WHISPER_SRC" -DJDK_HOME="$JAVA_HOME"
cmake --build "$BUILD" -j "$(sysctl -n hw.ncpu)"

OUT=native-libs-root/macos-$ARCH/guide
mkdir -p "$OUT"
cp "$BUILD/libtrakvion_guide.dylib" "$OUT/"
cp "$MODELS/ggml-base-q8_0.bin" "$MODELS/ggml-silero-v6.2.0.bin" "$OUT/"
cp "$WHISPER_SRC/LICENSE" "$OUT/LICENSE-whisper.cpp.txt"
cp guide/NOTICE-*.txt "$OUT/"
echo "OK: $OUT"
