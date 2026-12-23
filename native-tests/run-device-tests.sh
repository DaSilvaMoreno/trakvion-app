#!/usr/bin/env bash
# Compila os testes do núcleo do motor com o NDK e executa no aparelho conectado via adb.
# Não há compilador C++ para o PC neste ambiente, então os testes rodam no próprio Android.
#
# Variáveis opcionais: ANDROID_SDK (padrão: $LOCALAPPDATA/Android/Sdk), ABI (padrão: ABI do aparelho).
set -euo pipefail

export MSYS_NO_PATHCONV=1
SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
SDK="${ANDROID_SDK:-$LOCALAPPDATA/Android/Sdk}"
NDK="$SDK/ndk/28.2.13676358"
CMAKE_BIN="$SDK/cmake/3.22.1/bin"
ADB="$SDK/platform-tools/adb"
ABI="${ABI:-$("$ADB" shell getprop ro.product.cpu.abi | tr -d '\r')}"
BUILD_DIR="$SCRIPT_DIR/../build/native-tests/$ABI"

# O cmake.exe do SDK no Windows não entende caminhos POSIX do Git Bash.
if command -v cygpath > /dev/null; then
    SCRIPT_DIR="$(cygpath -m "$SCRIPT_DIR")"
    NDK="$(cygpath -m "$NDK")"
    CMAKE_BIN="$(cygpath -m "$CMAKE_BIN")"
    BUILD_DIR="$(cygpath -m "$BUILD_DIR")"
fi

"$CMAKE_BIN/cmake" -G Ninja \
    -DCMAKE_MAKE_PROGRAM="$CMAKE_BIN/ninja" \
    -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" \
    -DANDROID_ABI="$ABI" \
    -DANDROID_PLATFORM=26 \
    -DANDROID_STL=c++_static \
    -DCMAKE_BUILD_TYPE=Release \
    -S "$SCRIPT_DIR" -B "$BUILD_DIR" > /dev/null
"$CMAKE_BIN/cmake" --build "$BUILD_DIR"

"$ADB" push "$BUILD_DIR/trakvion_native_tests" /data/local/tmp/trakvion_native_tests > /dev/null
"$ADB" shell chmod 755 /data/local/tmp/trakvion_native_tests
"$ADB" shell /data/local/tmp/trakvion_native_tests
