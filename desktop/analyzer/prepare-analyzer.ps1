# Monta a pasta do modelo de estrutura (native-libs-root\windows-x64\analyzer), que vai junto no instalador:
# os 8 membros do ensemble, allin1_dobra0..7.onnx (analyzer\tools\export_onnx.py <pasta>\allin1_dobra.onnx 8), e os
# avisos de licença. O ONNX Runtime é o da separação (separator\fetch-onnxruntime.ps1). Sem esta pasta o app sai
# igual, só sem "Analisar estrutura".
param(
    [Parameter(Mandatory = $true)][string]$Models  # pasta com allin1_dobra0.onnx ... allin1_dobra7.onnx
)
$ErrorActionPreference = 'Stop'
$files = 0..7 | ForEach-Object { Join-Path $Models "allin1_dobra$_.onnx" }
$missing = $files | Where-Object { -not (Test-Path $_) }
if ($missing) { throw "Faltam: $($missing -join ', ')" }
$out = Join-Path $PSScriptRoot "..\native-libs-root\windows-x64\analyzer"
New-Item -ItemType Directory -Force $out | Out-Null
Remove-Item (Join-Path $out "allin1.onnx") -ErrorAction SilentlyContinue  # formato antigo (arquivo único)
$files | ForEach-Object { Copy-Item $_ $out -Force }
Copy-Item (Join-Path $PSScriptRoot "LICENSE-*.txt") $out -Force
Copy-Item (Join-Path $PSScriptRoot "NOTICE-*.txt") $out -Force
Write-Host "OK: $out"
