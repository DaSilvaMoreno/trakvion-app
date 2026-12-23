# Testa a análise de estrutura no Trakvion empacotado, fora da pasta de desenvolvimento: o instalado
# (C:\Program Files\Trakvion) ou o portátil (.zip, extraído numa pasta temporária). Usa uma pasta de dados de
# teste (os dados de %APPDATA%\Trakvion não são tocados). Escreve o resultado do --analyze na tela.
#   powershell -ExecutionPolicy Bypass -File testar-pacote.ps1 -Musica <arquivo> [-Zip <portatil.zip> | -Exe <Trakvion.exe>]
param(
    [Parameter(Mandatory = $true)][string]$Musica,
    [string]$Zip,
    [string]$Exe = "C:\Program Files\Trakvion\Trakvion.exe"
)
$ErrorActionPreference = 'Stop'
$base = Join-Path $env:TEMP "trakvion-teste-pacote"
Remove-Item -Recurse -Force $base -ErrorAction SilentlyContinue
New-Item -ItemType Directory -Force "$base\dados" | Out-Null
if ($Zip) {
    Expand-Archive $Zip "$base\app"
    $Exe = Join-Path $base "app\Trakvion\Trakvion.exe"
}
if (-not (Test-Path $Exe)) { throw "Não achei $Exe" }
$env:APPDATA = "$base\dados"
Push-Location $base  # longe de native-libs-root (a pasta de desenvolvimento)
$start = Get-Date
$p = Start-Process $Exe -ArgumentList '--analyze', "`"$Musica`"" -PassThru
$peak = 0
while (-not $p.HasExited) {
    $now = (Get-Process Trakvion -ErrorAction SilentlyContinue | Where-Object { $_.StartTime -ge $start.AddSeconds(-2) } | Measure-Object WorkingSet64 -Sum).Sum
    if ($now) { $peak = [math]::Max($peak, $now) }
    Start-Sleep -Seconds 1
    if ((Get-Date) - $start -gt [TimeSpan]::FromMinutes(30)) { $p.Kill() }
}
Pop-Location
"Programa: $Exe"
"Pico de RAM (amostrado a cada 1 s): {0:N0} MB" -f ($peak / 1MB)
Get-Content "$base\dados\Trakvion\trakvion.log" | Select-String 'Trakvion(SelfTest|Analyzer|Separator)' |
    ForEach-Object { $_.Line } | Where-Object { $_ -notmatch 'Modelo:' }
Remove-Item -Recurse -Force $base -ErrorAction SilentlyContinue
