# Trakvion

![Tela do Trakvion tocando ao vivo](loja/tablet/1-toque-ao-vivo.png)

Playback multitrack para tocar ao vivo: as faixas da música (click, guia, bateria, baixo...) tocam juntas e
sincronizadas, com mixer, seções, loop, salto, crossfade, transpose, metrônomo, setlist e pedal MIDI. Recursos de
IA, todos no próprio aparelho e sem internet: separação de instrumentos, análise de estrutura e leitura da voz
guia, sempre com revisão antes de mudar a música.

- **Pacote:** `com.matheus.trakvion` · **Versão:** 1.0.1 · Android 8.0+ · Kotlin, Compose, C++ (Oboe)
- **Windows e Mac:** a pasta `desktop/` (Compose para desktop, com o mesmo código Kotlin e o mesmo motor C++).

## Plataformas

| Plataforma | Situação |
| --- | --- |
| Android | Compila e é testado (testes de unidade e, num celular, os testes em `app/src/androidTest`). IA: separação e análise em aparelhos de 64 bits com 4 GB ou mais; voz guia onde o modelo está no APK. |
| Windows | Compila e é testado (instalador e zip portátil). IA: separação (DirectML ou processador), análise e voz guia. |
| Mac | Intel e Apple Silicon (`desktop/build-mac.sh`), com IA (`desktop/separator/prepare-ai-mac.sh`). |
| iOS | Não existe. |

## Organização

```
app/src/main/cpp/          Motor de áudio (mixer, streaming, metrônomo, transpose com Signalsmith Stretch)
  separator/               Separação por IA (HT-Demucs no ONNX Runtime)
  analyzer/                Análise de estrutura (All-In-One no ONNX Runtime)
  guide/                   Leitura da voz guia (whisper.cpp, biblioteca própria trakvion_guide)
app/src/main/java/...      App em Kotlin/Compose (playback, sessão, setlist, MIDI, waveform, telas, IA)
app/src/test/              Testes de unidade (JVM)
app/src/androidTest/       Testes no aparelho (análise e voz guia com os modelos do APK)
desktop/                   Versão Windows/Mac: LEIA-ME.md, motor (native/), IA (separator/, analyzer/, guide/)
separator/tools/           Exportação do modelo HT-Demucs para ONNX
analyzer/tools/            Exportação e conferência do modelo All-In-One
native-tests/              Testes do motor nativo no aparelho
docs/                      manual do usuário (manual/)
loja/                      Imagens da Play Store
```

Fora do Git (gerados ou baixados; ver os LEIA-ME de cada parte): `app/separator-model/`, `app/analyzer-model/`,
`app/guide-model/`, `app/src/main/cpp/third_party/whisper.cpp/`, `desktop/guide/modelos/` e
`desktop/native-libs-root/`. Sem eles o app compila e funciona igual, só sem a ação de IA correspondente.

## Compilar

```bash
./gradlew testDebugUnitTest assembleDebug     # Android, versão de teste ("Trakvion Teste", instala ao lado da oficial)
./gradlew assembleRelease bundleRelease        # Android, versão oficial (precisa da sua própria chave de assinatura)
```

Windows: ver `desktop/LEIA-ME.md` (`build-native.ps1`, depois `gradle-run.ps1 ... test createDistributable` ou
`packageExe`).

## Créditos e licenças

- Signalsmith Stretch e Signalsmith Linear (`app/src/main/cpp/third_party/signalsmith/`), Oboe (Google, Apache 2.0),
  minimp3 (CC0), miniaudio (PC).
- IA: HT-Demucs (MIT), ONNX Runtime (MIT) e DirectML (Microsoft), All-In-One (MIT), whisper.cpp e ggml (MIT),
  Whisper da OpenAI (MIT) e Silero VAD (MIT). Avisos em `desktop/separator`, `desktop/analyzer` e `desktop/guide`.

## Licença

Copyright (C) 2026 DaSilvaMoreno. [GNU AGPLv3](LICENSE): você pode usar, estudar, modificar e distribuir. Se distribuir
uma versão modificada, o código dela também precisa ser aberto pela mesma licença. As partes de terceiros continuam com
as licenças delas, listadas acima.

*Trakvion is a free and open source live multitrack playback app (Android, Windows, Mac). Interface in Brazilian
Portuguese.*
