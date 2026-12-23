#!/bin/bash
# Builds the macOS version on a Mac (or on the GitHub Actions Mac): the audio engine
# (libtrakvion.dylib), the app (.app) and the disk image (.dmg) in desktop/build/mac.
# Needs Xcode command line tools, CMake and a JDK 21 with jpackage in JAVA_HOME.
# The app gets an ad-hoc signature (no Apple Developer account): on first launch macOS asks
# to confirm it (right-click > Open, or System Settings > Privacy & Security > Open Anyway).
set -euo pipefail
cd "$(dirname "$0")"
: "${JAVA_HOME:?Set JAVA_HOME to a JDK 21}"

case "$(uname -m)" in
  arm64) ARCH=arm64 ;;
  *) ARCH=x64 ;;
esac
VERSION=$(sed -n 's/.*versionName *= *"\([^"]*\)".*/\1/p' ../app/build.gradle.kts | head -n 1)

echo "== Motor de áudio (macos-$ARCH)"
cmake -S native -B build/native-mac -DCMAKE_BUILD_TYPE=Release -DJDK_HOME="$JAVA_HOME"
cmake --build build/native-mac
mkdir -p "native-libs-root/macos-$ARCH"
cp build/native-mac/libtrakvion.dylib "native-libs-root/macos-$ARCH/"

# IA (opcional): rode antes separator/prepare-ai-mac.sh.

echo "== Voz guia (opcional)"
# Só com o código do whisper.cpp e os modelos presentes (ficam fora do Git); sem eles o app sai sem a leitura.
if [ -f ../app/src/main/cpp/third_party/whisper.cpp/include/whisper.h ] && [ -f guide/modelos/ggml-base-q8_0.bin ] \
   && [ -f guide/modelos/ggml-silero-v6.2.0.bin ]; then
  bash guide/build-guide-mac.sh
else
  echo "whisper.cpp ou modelos ausentes: app sem a leitura da voz guia"
  rm -rf "native-libs-root/macos-$ARCH/guide"
fi

echo "== Ícone"
if [ ! -f icon.icns ]; then
  ICONSET=build/icon.iconset
  rm -rf "$ICONSET" && mkdir -p "$ICONSET"
  for size in 16 32 128 256 512; do
    sips -z $size $size src/main/resources/icon.png --out "$ICONSET/icon_${size}x${size}.png" >/dev/null
    sips -z $((size * 2)) $((size * 2)) src/main/resources/icon.png --out "$ICONSET/icon_${size}x${size}@2x.png" >/dev/null
  done
  iconutil -c icns "$ICONSET" -o icon.icns
fi

echo "== App"
chmod +x gradlew
./gradlew createDistributable "-Porg.gradle.java.installations.paths=$JAVA_HOME" --console=plain
APP="build/compose/binaries/main/app/Trakvion.app"
codesign --force --deep --sign - "$APP"
codesign --verify --deep "$APP"

echo "== Imagem de disco"
OUT=build/mac
STAGE=$OUT/dmg
rm -rf "$OUT" && mkdir -p "$STAGE"
cp -R "$APP" "$STAGE/"
ln -s /Applications "$STAGE/Applications"
DMG="$OUT/Trakvion-$VERSION-Mac-$ARCH.dmg"
hdiutil create -volname "Trakvion" -srcfolder "$STAGE" -ov -format UDZO "$DMG"
echo "OK: $DMG"
