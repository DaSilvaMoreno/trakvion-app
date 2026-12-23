# Testa a leitura da voz guia num celular Android pelo cabo (adb), sem usar a tela:
#   1. confere o aparelho e que a versão de teste instalada (com.matheus.trakvion.debug) tem a mesma assinatura;
#   2. instala o app de teste e o pacote do teste (não mexe no Trakvion normal, com.matheus.trakvion);
#   3. copia a guia para a pasta do app de teste e roda GuideOnDeviceTest;
#   4. mostra o tempo, a memória e as partes achadas.
#   powershell -ExecutionPolicy Bypass -File testar-android.ps1 -Guia "<pasta>\Guide.mp3" [-Serial <aparelho>]
param(
    [Parameter(Mandatory = $true)][string]$Guia,
    [string]$Serial = ""
)
# Continue: o adb escreve o progresso na saída de erro, e o PowerShell 5.1 trataria isso como falha. Os erros de
# verdade param o script pelos throw abaixo.
$ErrorActionPreference = 'Continue'
$repo = Resolve-Path (Join-Path $PSScriptRoot '..\..')
$adb = "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe"
$a = if ($Serial) { @('-s', $Serial) } else { @() }
$devices = & $adb devices | Select-String "`tdevice$"
if (-not $devices) { throw "Nenhum aparelho conectado (cabo USB e depuração USB ligados)." }
"Aparelho: " + (& $adb @a shell getprop ro.product.model) + " | ABIs " + (& $adb @a shell getprop ro.product.cpu.abilist)
$apk = Join-Path $repo 'app\build\outputs\apk\debug\app-debug.apk'
$testApk = Join-Path $repo 'app\build\outputs\apk\androidTest\debug\app-debug-androidTest.apk'
foreach ($f in $apk, $testApk) { if (-not (Test-Path $f)) { throw "Falta $f (rode :app:assembleDebug :app:assembleDebugAndroidTest)" } }
# Só instala por cima de uma versão de teste com a mesma assinatura (a de depuração deste PC).
$installed = & $adb @a shell pm path com.matheus.trakvion.debug
if ($installed) {
    $tmp = Join-Path $env:TEMP 'trakvion-debug-instalado.apk'
    & $adb @a pull (($installed | Select-Object -First 1) -replace '^package:', '') $tmp | Out-Null
    $apksigner = Get-ChildItem "$env:LOCALAPPDATA\Android\Sdk\build-tools\*\lib\apksigner.jar" | Select-Object -Last 1
    $java = 'C:\Program Files\Android\Android Studio\jbr\bin\java.exe'
    $old = & $java -jar $apksigner.FullName verify --print-certs $tmp | Select-String 'SHA-256'
    $new = & $java -jar $apksigner.FullName verify --print-certs $apk | Select-String 'SHA-256'
    if ("$old" -ne "$new") { throw "A versão de teste instalada tem outra assinatura: não instalo por cima." }
}
& $adb @a install -r $apk
& $adb @a install -r $testApk
$dir = '/sdcard/Android/data/com.matheus.trakvion.debug/files/guide-test'
& $adb @a shell mkdir -p $dir
& $adb @a push $Guia "$dir/Guide.mp3"
& $adb @a logcat -c
& $adb @a shell am instrument -w -e class com.matheus.trakvion.guide.GuideOnDeviceTest `
    com.matheus.trakvion.debug.test/androidx.test.runner.AndroidJUnitRunner
& $adb @a logcat -d -s TrakvionDeviceTest TrakvionGuide | Select-String -NotMatch 'Palavra:'
