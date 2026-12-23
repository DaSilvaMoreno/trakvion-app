#!/bin/bash
# Prepara a IA do Mac (separação e análise de estrutura) para o build do .app (build-mac.sh leva o que estiver em
# native-libs-root/macos-<arch>):
#   - separator/: libonnxruntime.dylib + htdemucs.onnx + licenças;
#   - analyzer/: allin1_dobra0..7.onnx + licenças.
# ONNX Runtime: pacote NuGet oficial Microsoft.ML.OnnxRuntime 1.23.2, o último com a biblioteca para Mac Intel
# (osx-x64; a 1.24 só tem osx-arm64). Exige macOS 13.4+. O código pede a API 23 no Mac (native/CMakeLists.txt).
# Os modelos ficam fora do Git: gerados por separator/tools e analyzer/tools (ver os LEIA-ME).
#
#   desktop/separator/prepare-ai-mac.sh <pasta com htdemucs.onnx e allin1_dobra0..7.onnx>
set -euo pipefail
MODELS="${1:?Informe a pasta dos modelos (htdemucs.onnx e allin1_dobra0..7.onnx)}"
MODELS="$(cd "$MODELS" && pwd)"
cd "$(dirname "$0")/.."

case "$(uname -m)" in
  arm64) ARCH=arm64; RID=osx-arm64 ;;
  *) ARCH=x64; RID=osx-x64 ;;
esac
ORT_VERSION=1.23.2
ORT_SHA=25fe172f7fcdf34f2b5b02c8b997f6b88abc282956849d4af4335af23d0c4e4a

for f in htdemucs.onnx $(for i in 0 1 2 3 4 5 6 7; do echo "allin1_dobra$i.onnx"; done); do
  [ -f "$MODELS/$f" ] || { echo "Falta $MODELS/$f"; exit 1; }
done

CACHE="${HOME}/tools/onnxruntime-$ORT_VERSION"
PKG="$CACHE/microsoft.ml.onnxruntime.$ORT_VERSION.nupkg"
mkdir -p "$CACHE"
if [ ! -f "$PKG" ] || [ "$(shasum -a 256 "$PKG" | cut -d' ' -f1)" != "$ORT_SHA" ]; then
  echo "Baixando ONNX Runtime $ORT_VERSION..."
  curl -fsSL -o "$PKG" "https://api.nuget.org/v3-flatcontainer/microsoft.ml.onnxruntime/$ORT_VERSION/microsoft.ml.onnxruntime.$ORT_VERSION.nupkg"
fi
[ "$(shasum -a 256 "$PKG" | cut -d' ' -f1)" = "$ORT_SHA" ] || { echo "SHA-256 diferente: $PKG"; exit 1; }

SEP=native-libs-root/macos-$ARCH/separator
ANA=native-libs-root/macos-$ARCH/analyzer
rm -rf "$SEP" "$ANA" && mkdir -p "$SEP" "$ANA"
unzip -q -j -o "$PKG" "runtimes/$RID/native/libonnxruntime.dylib" -d "$SEP"
unzip -q -p "$PKG" LICENSE > "$SEP/LICENSE-onnxruntime.txt"
unzip -q -p "$PKG" ThirdPartyNotices.txt > "$SEP/ThirdPartyNotices-onnxruntime.txt"
cp "$MODELS/htdemucs.onnx" separator/LICENSE-*.txt "$SEP/"
for i in 0 1 2 3 4 5 6 7; do cp "$MODELS/allin1_dobra$i.onnx" "$ANA/"; done
cp analyzer/LICENSE-*.txt analyzer/NOTICE-*.txt "$ANA/"
echo "OK: $SEP e $ANA"
