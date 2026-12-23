# Trakvion para Windows

Versão para PC do Trakvion, em um build Gradle próprio (esta pasta). O app Android não depende de nada daqui.

## Como é feito

- **Telas e lógica:** o mesmo código Kotlin do app (`../app/src/main/java`), com o Compose para desktop. A lista
  `androidOnly` no `build.gradle.kts` diz quais arquivos ficam de fora (Bluetooth, MediaCodec, notificação etc.).
  A versão Windows de cada um está em `src/main/kotlin`.
- **Textos:** o `build.gradle.kts` gera o `R` a partir do `strings.xml` do app, então as telas não mudam.
- **Motor de áudio:** o mesmo C++ (`../app/src/main/cpp/engine` e `jni_bridge.cpp`), compilado como
  `trakvion.dll`. Só a saída de som (`native/AudioEngine.cpp`, miniaudio/WASAPI no lugar do Oboe) e a leitura de
  arquivo (`native/FdSourceWin.cpp`) são do Windows.
- **Dados do app no PC:** `%APPDATA%\Trakvion` (setlist, capas, formas de onda, preferências e `trakvion.log`).

## O que funciona e o que não

- Funciona: setlist, mixer, seções, loop, salto, crossfade, transpose, metrônomo (com contagem pela voz do
  Windows), formas de onda, capas, saídas de áudio (escolha da placa e modo dividido) e pedal MIDI **USB**
  (este ainda não foi testado com um pedal de verdade no PC).
- Formatos: WAV e MP3 (o MP3 toca direto, como a opção "tocar direto" do Android). FLAC/OGG/M4A ainda não.
- Não tem: MIDI Bluetooth e os controles na notificação.
- IA, tudo no próprio computador e sem internet. As três ações ficam no cabeçalho "Faixas" do editor: cada uma
  abre a lista de faixas da música, e as marcadas são processadas em fila, uma de cada vez, com o progresso
  abaixo do cabeçalho e o estado em cada faixa.
  - **Separar com IA** (HT-Demucs, pela placa de vídeo ou processador): os 4 stems entram no lugar da faixa, com
    as mesmas configurações; a original sai da lista (o arquivo fica). Ver `separator/LEIA-ME.md`.
  - **Analisar estrutura** (All-In-One: BPM, batidas, compasso e seções sugeridas para revisar antes de entrar na
    timeline). Ver `analyzer/LEIA-ME.md`, `analyzer/VALIDACAO.md` e `analyzer/AVALIACAO.md`.
  - **Ler voz guia** (whisper.cpp: partes pelos anúncios falados da faixa guia, para a mesma revisão). Ver
    `guide/LEIA-ME.md`.

## Compilar

Requisitos: LLVM-MinGW e JDK 21 em `%USERPROFILE%\tools` (caminhos em `build-native.ps1` e `gradle.properties`).

```powershell
.\build-native.ps1                                    # trakvion.dll
.\gradle-run.ps1 -Project . -Log build.log packageExe # instalador em build\compose\binaries\main\exe
```

`createDistributable` gera a pasta com o `Trakvion.exe` sem instalador. Teste rápido:
`Trakvion.exe --play musica.wav` toca a música e escreve o andamento no `trakvion.log`. `--separate musica.wav`
separa com IA e escreve o resultado no log (use `APPDATA` apontando para uma pasta de teste); `--analyze
musica.wav` analisa a estrutura, escreve as sugestões e aplica como na revisão; `--read-guide guia.mp3` e
`--guide-song <pasta da multitrack>` testam a leitura da voz guia; `--evaluate <pasta>` compara a análise com as
marcações manuais (`analyzer/AVALIACAO.md`).

Antes do Gradle, as partes de IA precisam dos modelos e bibliotecas em `native-libs-root\windows-x64` (fora do
Git): `separator\fetch-onnxruntime.ps1` e o modelo exportado (passos em `separator/LEIA-ME.md`),
`analyzer\prepare-analyzer.ps1` e `guide\fetch-whisper.ps1` + `guide\build-guide.ps1`. Sem elas o app sai igual,
só sem a ação correspondente. Depois de trocar uma DLL ou um modelo, use `createDistributable --rerun`.

## Mac

O mesmo projeto gera a versão Mac (`.dmg`). Só dá para compilar num Mac: `desktop/build-mac.sh`
faz o `.dmg` do tipo do seu Mac (Apple Silicon ou Intel).

- Motor: `libtrakvion.dylib`, com o CoreAudio no lugar do WASAPI e a leitura de arquivo do Android (pread).
- Vozes da contagem: geradas pelo comando `say` do Mac.
- Dados do app: `~/Library/Application Support/Trakvion`.
- IA no Mac: opcional, montada por `separator/prepare-ai-mac.sh` antes do build. Sem os modelos, as ações de IA ficam escondidas.
- Sem conta de desenvolvedor da Apple, o app tem assinatura própria ("ad-hoc"): na primeira vez, clique com o
  botão direito no app > Abrir (ou Ajustes do Sistema > Privacidade e Segurança > Abrir Mesmo Assim).

## Mudanças no app Android feitas para isto

Só organização, sem mudar comportamento: as classes Android que estavam no mesmo arquivo das interfaces comuns
foram para arquivos próprios (`AndroidAudioFocusGate`, `AndroidOutputMonitor`, `AndroidDirectTrackDecoder`,
`ContentAudioSourceOpener`, `AndroidTrackConverter`, `NativePeakSource`, `AudioOutputDirectory`, `MidiState`,
`PhoneScale`, `SessionViewModelFactory`), e `engine/StreamingSession.cpp` ganhou o `#include <system_error>` que
faltava.
