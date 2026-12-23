# Compila a leitura da voz guia no Windows e monta native-libs-root\windows-x64\guide, que vai no instalador:
#   - whisper.cpp 1.9.5 (libwhisper.dll, ggml*.dll e os módulos ggml-cpu-* de cada geração de processador);
#   - trakvion_guide.dll (a ponte JNI, app\src\main\cpp\guide);
#   - os modelos (desktop\guide\modelos, de fetch-whisper.ps1) e as licenças.
# A trakvion.dll, o analisador e a separação não mudam. Precisa de LLVM-MinGW, JDK 21 e o CMake do SDK Android.
param(
    [string]$Mingw = "$env:USERPROFILE\tools\llvm-mingw-20261006-ucrt-x86_64",
    [string]$Jdk = "$env:USERPROFILE\tools\jdk-21.0.12.1+1",
    [string]$WhisperSrc = (Join-Path $PSScriptRoot '..\..\app\src\main\cpp\third_party\whisper.cpp')
)
$ErrorActionPreference = 'Stop'
$cmakeBin = "$env:LOCALAPPDATA\Android\Sdk\cmake\3.22.1\bin"
$env:PATH = "$Mingw\bin;$cmakeBin;$env:PATH"
$WhisperSrc = (Resolve-Path $WhisperSrc).Path
if (-not (Test-Path (Join-Path $WhisperSrc 'include\whisper.h'))) { throw "whisper.cpp não encontrado em $WhisperSrc (rode fetch-whisper.ps1)" }
$build = Join-Path $PSScriptRoot '..\build\guide'
$ninja = "$cmakeBin\ninja.exe" -replace '\\', '/'
$static = '-static'  # libc++ embutido: nenhuma DLL do compilador vai junto

# 1. whisper.cpp como bibliotecas compartilhadas; um módulo do ggml para cada geração de processador.
& cmake -S $WhisperSrc -B "$build\whisper" -G Ninja -DCMAKE_BUILD_TYPE=Release -DCMAKE_C_COMPILER=clang `
    -DCMAKE_CXX_COMPILER=clang++ "-DCMAKE_MAKE_PROGRAM=$ninja" -DBUILD_SHARED_LIBS=ON -DGGML_BACKEND_DL=ON `
    -DGGML_CPU_ALL_VARIANTS=ON -DGGML_NATIVE=OFF -DGGML_OPENMP=OFF -DWHISPER_BUILD_TESTS=OFF `
    -DWHISPER_BUILD_EXAMPLES=OFF -DWHISPER_BUILD_SERVER=OFF -DWHISPER_SDL2=OFF -DWHISPER_CURL=OFF `
    "-DCMAKE_SHARED_LINKER_FLAGS=$static" "-DCMAKE_MODULE_LINKER_FLAGS=$static"
if ($LASTEXITCODE -ne 0) { throw "cmake (whisper.cpp) falhou" }
& cmake --build "$build\whisper"
if ($LASTEXITCODE -ne 0) { throw "build do whisper.cpp falhou" }

# 2. A ponte.
$guideSrc = Join-Path $PSScriptRoot '..\..\app\src\main\cpp\guide'
& cmake -S $guideSrc -B "$build\bridge" -G Ninja -DCMAKE_BUILD_TYPE=Release -DCMAKE_CXX_COMPILER=clang++ `
    "-DCMAKE_MAKE_PROGRAM=$ninja" "-DWHISPER_DIR=$($WhisperSrc -replace '\\','/')" "-DJDK_HOME=$($Jdk -replace '\\','/')"
if ($LASTEXITCODE -ne 0) { throw "cmake (ponte) falhou" }
& cmake --build "$build\bridge"
if ($LASTEXITCODE -ne 0) { throw "build da ponte falhou" }

# 3. A pasta que vai no instalador.
$out = Join-Path $PSScriptRoot '..\native-libs-root\windows-x64\guide'
New-Item -ItemType Directory -Force $out | Out-Null
Remove-Item (Join-Path $out 'libparakeet.dll') -ErrorAction SilentlyContinue  # outro modelo do pacote, não usado
Copy-Item "$build\whisper\bin\libwhisper.dll", "$build\whisper\bin\ggml*.dll" $out -Force
Copy-Item "$build\bridge\libtrakvion_guide.dll" (Join-Path $out 'trakvion_guide.dll') -Force
$models = Join-Path $PSScriptRoot 'modelos'
foreach ($m in 'ggml-base-q8_0.bin', 'ggml-silero-v6.2.0.bin') {
    if (-not (Test-Path (Join-Path $models $m))) { throw "Falta $m (rode fetch-whisper.ps1)" }
    Copy-Item (Join-Path $models $m) $out -Force
}
Copy-Item (Join-Path $WhisperSrc 'LICENSE') (Join-Path $out 'LICENSE-whisper.cpp.txt') -Force
Copy-Item (Join-Path $PSScriptRoot 'NOTICE-*.txt') $out -Force
Write-Host "OK: $out"
