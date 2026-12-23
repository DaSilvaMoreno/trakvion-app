#!/usr/bin/env bash
# Instala o APK otimizado, abre o Trakvion pelo ícone (como o usuário faz) e procura falhas.
# As linhas da falha vão para o resumo da compilação como erro (::error::), para dar para ler
# sem baixar nada.
set -u
APK=app/build/outputs/apk/release/app-release.apk
PKG=com.matheus.trakvion
API=$(adb shell getprop ro.build.version.sdk | tr -d '\r')
OUT="emulador-api${API}.txt"

adb install -r "$APK" > "$OUT" 2>&1 || { echo "::error::API $API: falha ao instalar: $(tail -3 "$OUT" | tr '\n' ' ')"; exit 1; }
adb logcat -c

open_and_check() {
  local label=$1
  adb shell monkey -p "$PKG" -c android.intent.category.LAUNCHER 1 >> "$OUT" 2>&1
  sleep 20
  local pid
  pid=$(adb shell pidof "$PKG" | tr -d '\r')
  echo "== $label: pid=[$pid]" >> "$OUT"
  if [ -z "$pid" ]; then
    echo "::error::API $API ($label): o app FECHOU sozinho"
    return 1
  fi
  echo "::notice::API $API ($label): o app continua aberto (pid $pid)"
  return 0
}

ok=0
open_and_check "1a abertura" || ok=1
adb shell am force-stop "$PKG"
sleep 2
open_and_check "2a abertura" || ok=1

{
  echo "===== FALHAS (buffer crash) ====="
  adb logcat -d -b crash
  echo "===== ERROS ====="
  adb logcat -d '*:E'
  echo "===== ANUNCIOS ====="
  adb logcat -d -s TrakvionAds:* Ads:*
} >> "$OUT" 2>&1

# Primeira falha fatal, resumida, no resumo da compilação (uma anotação por bloco de ~40 linhas)
crash=$(adb logcat -d -b crash | grep -A 40 -m 1 "FATAL EXCEPTION" | sed 's/^.*E AndroidRuntime: //')
if [ -n "$crash" ]; then
  msg=$(printf '%s' "$crash" | head -40 | sed ':a;N;$!ba;s/%/%25/g;s/\r//g;s/\n/%0A/g')
  echo "::error title=Falha API $API::$msg"
  ok=1
fi
ads=$(adb logcat -d -s TrakvionAds:* | tail -12 | sed ':a;N;$!ba;s/\n/ | /g')
[ -n "$ads" ] && echo "::notice title=Anuncio API $API::$ads"
exit $ok
