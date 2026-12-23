#!/bin/bash
# Testa a IA dentro do Trakvion.app já montado (no GitHub Actions): --analyze numa música sintética de 40 s a 120 BPM
# passa pela separação e pela análise. Não interrompe o build; escreve "TESTE DA IA: OK" ou um erro no resumo.
#   desktop/separator/testar-ia-mac.sh <Trakvion.app>
set -uo pipefail
APP="$(cd "$1" && pwd)"
TMP="${RUNNER_TEMP:-${TMPDIR:-/tmp}}"
cd "$TMP"   # longe de native-libs-root: só vale o que está dentro do .app
python3 - teste-ia.wav <<'PY'
import array, math, random, sys, wave
R = 44100; random.seed(1); out = array.array('h')
chords = [(130.8, 164.8, 196.0), (110.0, 130.8, 164.8), (87.3, 110.0, 130.8), (98.0, 123.5, 146.8)]
for n in range(R * 40):
    t = n / R; beat = t % 0.5; k = int(t / 0.5)
    v = sum(math.sin(2 * math.pi * f * t) for f in chords[int(t / 2) % 4]) * 0.08
    if k % 2 == 0: v += 0.5 * math.sin(2 * math.pi * 55 * beat) * math.exp(-beat * 18)
    else: v += 0.25 * random.uniform(-1, 1) * math.exp(-beat * 25)
    s = int(max(-1, min(1, v)) * 30000); out.append(s); out.append(s)
w = wave.open(sys.argv[1], 'wb'); w.setnchannels(2); w.setsampwidth(2); w.setframerate(R); w.writeframes(out.tobytes())
PY
"$APP/Contents/MacOS/Trakvion" --console --analyze "$TMP/teste-ia.wav" > teste-ia.log 2>&1 &
PID=$!
for _ in $(seq 1 300); do kill -0 $PID 2>/dev/null || break; sleep 1; done
kill $PID 2>/dev/null
grep -E "Trakvion(SelfTest|Analyzer|Separator|Guide)" teste-ia.log | grep -v "Modelo:" | head -n 40
if grep -q "Aplicado:" teste-ia.log && grep -qE "BPM (119|120|121) " teste-ia.log; then
  echo "TESTE DA IA: OK"
else
  echo "::error::TESTE DA IA: FALHOU"
  tail -n 60 teste-ia.log
fi
exit 0
