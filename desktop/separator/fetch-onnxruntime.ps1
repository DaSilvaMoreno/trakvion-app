# Baixa o ONNX Runtime com DirectML (NuGet oficial da Microsoft) para a separação de faixas por IA.
# - onnxruntime.dll, onnxruntime_providers_shared.dll e DirectML.dll em native-libs-root\windows-x64\separator,
#   que vão junto no instalador. O modelo (htdemucs.onnx) vai na mesma pasta: ver separator\LEIA-ME.md.
param(
    [string]$OrtVersion = "1.24.4",
    [string]$DmlVersion = "1.15.4"
)
$ErrorActionPreference = 'Stop'
$cache = Join-Path $env:USERPROFILE "tools\onnxruntime-dml-$OrtVersion"
New-Item -ItemType Directory -Force $cache | Out-Null

function Get-Nupkg([string]$id, [string]$version) {
    $dir = Join-Path $cache $id
    if (-not (Test-Path $dir)) {
        $zip = Join-Path $cache "$id.$version.zip"
        $url = "https://api.nuget.org/v3-flatcontainer/$($id.ToLower())/$version/$($id.ToLower()).$version.nupkg"
        Invoke-WebRequest $url -OutFile $zip -UseBasicParsing
        Expand-Archive $zip $dir -Force
        Remove-Item $zip
    }
    return $dir
}

$ort = Get-Nupkg "Microsoft.ML.OnnxRuntime.DirectML" $OrtVersion
$dml = Get-Nupkg "Microsoft.AI.DirectML" $DmlVersion

$include = Join-Path $cache "include"
New-Item -ItemType Directory -Force $include | Out-Null
Copy-Item "$ort\build\native\include\*.h" $include -Force

$out = Join-Path $PSScriptRoot "..\native-libs-root\windows-x64\separator"
New-Item -ItemType Directory -Force $out | Out-Null
Copy-Item "$ort\runtimes\win-x64\native\onnxruntime.dll" $out -Force
if (Test-Path "$ort\runtimes\win-x64\native\onnxruntime_providers_shared.dll") {
    Copy-Item "$ort\runtimes\win-x64\native\onnxruntime_providers_shared.dll" $out -Force
}
Copy-Item "$dml\bin\x64-win\DirectML.dll" $out -Force
Copy-Item "$ort\LICENSE*" (Join-Path $out "LICENSE-onnxruntime.txt") -Force -ErrorAction SilentlyContinue
Copy-Item "$ort\ThirdPartyNotices.txt" (Join-Path $out "ThirdPartyNotices-onnxruntime.txt") -Force -ErrorAction SilentlyContinue
Copy-Item "$dml\LICENSE*" (Join-Path $out "LICENSE-DirectML.txt") -Force -ErrorAction SilentlyContinue
Copy-Item (Join-Path $PSScriptRoot "LICENSE-Demucs.txt") $out -Force
Write-Host "OK: cabeçalhos em $include; DLLs em $out"
