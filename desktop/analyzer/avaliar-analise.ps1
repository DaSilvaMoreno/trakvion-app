# Compara a análise de estrutura com as suas marcações manuais (ver AVALIACAO.md).
# Trabalha numa CÓPIA dos dados do Trakvion: a pasta %APPDATA%\Trakvion não é alterada.
#   powershell -ExecutionPolicy Bypass -File avaliar-analise.ps1 [-Saida <pasta>] [-Exe <Trakvion.exe>]
param(
    [string]$Saida = (Join-Path ([Environment]::GetFolderPath('MyDocuments')) "Trakvion-avaliacao"),
    [string]$Exe = "C:\Program Files\Trakvion\Trakvion.exe"
)
$ErrorActionPreference = 'Stop'
$dados = Join-Path $env:APPDATA "Trakvion"
if (-not (Test-Path $dados)) { throw "Não achei os dados do Trakvion em $dados" }
if (-not (Test-Path $Exe)) { throw "Não achei o Trakvion em $Exe (use -Exe)" }
$copia = Join-Path $env:TEMP "trakvion-avaliacao-dados"
Remove-Item -Recurse -Force $copia -ErrorAction SilentlyContinue
New-Item -ItemType Directory -Force $copia | Out-Null
# Sem a pasta stems (pode ter GBs): faixas separadas viram faixas comuns na cópia, e a análise separa de novo.
New-Item -ItemType Directory -Force (Join-Path $copia "Trakvion") | Out-Null
Get-ChildItem $dados | Where-Object { $_.Name -ne 'stems' } | Copy-Item -Destination (Join-Path $copia "Trakvion") -Recurse
New-Item -ItemType Directory -Force $Saida | Out-Null
Write-Host "Analisando as músicas com marcação manual (pode levar alguns minutos por música)..."
$env:APPDATA = $copia
$p = Start-Process $Exe -ArgumentList '--evaluate', "`"$Saida`"" -PassThru
$p.WaitForExit()
Get-Content (Join-Path $copia "Trakvion\trakvion.log") -ErrorAction SilentlyContinue |
    Select-String 'TrakvionSelfTest' | Out-File (Join-Path $Saida "log.txt") -Encoding utf8
Remove-Item -Recurse -Force $copia -ErrorAction SilentlyContinue
if (Test-Path (Join-Path $Saida "relatorio.md")) {
    Write-Host "Pronto: $Saida\relatorio.md e secoes.csv"
} else {
    Write-Host "Não gerou o relatório; veja $Saida\log.txt"
}
