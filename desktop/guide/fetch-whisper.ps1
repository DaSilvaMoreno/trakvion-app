# Baixa o código do whisper.cpp na versão fixada e os modelos oficiais, conferindo o SHA-256 de cada arquivo.
# Código -> app\src\main\cpp\third_party\whisper.cpp (fora do Git); modelos -> desktop\guide\modelos (fora do Git).
$ErrorActionPreference = 'Stop'
$repo = Resolve-Path (Join-Path $PSScriptRoot '..\..')
$downloads = @(
    @{ Url = 'https://github.com/ggml-org/whisper.cpp/archive/refs/tags/v1.9.5.tar.gz'; File = 'whisper.cpp-1.9.5.tar.gz';
       Sha = 'ff1a9053feb509ff9d7729703355541ae9690073a6b1c40eb692c962e0dc1720' },
    @{ Url = 'https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-base-q8_0.bin'; File = 'ggml-base-q8_0.bin';
       Sha = 'c577b9a86e7e048a0b7eada054f4dd79a56bbfa911fbdacf900ac5b567cbb7d9' },
    @{ Url = 'https://huggingface.co/ggml-org/whisper-vad/resolve/main/ggml-silero-v6.2.0.bin'; File = 'ggml-silero-v6.2.0.bin';
       Sha = '2aa269b785eeb53a82983a20501ddf7c1d9c48e33ab63a41391ac6c9f7fb6987' }
)
$models = Join-Path $PSScriptRoot 'modelos'
New-Item -ItemType Directory -Force $models | Out-Null
$src = Join-Path $repo 'app\src\main\cpp\third_party\whisper.cpp'
$haveSource = Test-Path (Join-Path $src 'include\whisper.h')
foreach ($d in $downloads) {
    if ($haveSource -and $d.File -like '*.tar.gz') { continue }
    $target = Join-Path $models $d.File
    if (-not (Test-Path $target) -or (Get-FileHash $target -Algorithm SHA256).Hash -ne $d.Sha.ToUpper()) {
        Write-Host "Baixando $($d.File)..."
        Invoke-WebRequest $d.Url -OutFile $target -UseBasicParsing
    }
    if ((Get-FileHash $target -Algorithm SHA256).Hash -ne $d.Sha.ToUpper()) { throw "SHA-256 diferente: $($d.File)" }
}
if (-not $haveSource) {
    $tmp = Join-Path $env:TEMP 'trakvion-whisper-src'
    Remove-Item -Recurse -Force $tmp -ErrorAction SilentlyContinue
    New-Item -ItemType Directory -Force $tmp | Out-Null
    tar -xzf (Join-Path $models 'whisper.cpp-1.9.5.tar.gz') -C $tmp
    Move-Item (Join-Path $tmp 'whisper.cpp-1.9.5') $src
    Remove-Item (Join-Path $models 'whisper.cpp-1.9.5.tar.gz')
}
Write-Host "OK: código em $src; modelos em $models"
