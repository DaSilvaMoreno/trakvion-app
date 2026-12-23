# Builds the Windows audio engine (trakvion.dll) and copies it to native-libs-root\windows-x64,
# where the Gradle packaging picks it up.
# Needs LLVM-MinGW and a JDK 21 (paths below; change them if installed elsewhere).
param(
    [string]$Mingw = "$env:USERPROFILE\tools\llvm-mingw-20261006-ucrt-x86_64",
    [string]$Jdk = "$env:USERPROFILE\tools\jdk-21.0.12.1+1"
)
$ErrorActionPreference = 'Stop'
$cmakeBin = "$env:LOCALAPPDATA\Android\Sdk\cmake\3.22.1\bin"
$env:PATH = "$Mingw\bin;$cmakeBin;$env:PATH"
$src = Join-Path $PSScriptRoot 'native'
$build = Join-Path $PSScriptRoot 'build\native'
& cmake -S $src -B $build -G Ninja -DCMAKE_BUILD_TYPE=Release `
    -DCMAKE_CXX_COMPILER=clang++ -DCMAKE_MAKE_PROGRAM="$cmakeBin\ninja.exe" "-DJDK_HOME=$($Jdk -replace '\\','/')"
if ($LASTEXITCODE -ne 0) { throw "cmake configure failed" }
& cmake --build $build
if ($LASTEXITCODE -ne 0) { throw "native build failed" }
$out = Join-Path $PSScriptRoot 'native-libs-root\windows-x64'
New-Item -ItemType Directory -Force $out | Out-Null
Copy-Item "$build\trakvion.dll" $out -Force
Write-Host "OK: $out\trakvion.dll"
