# Leitura da voz guia (partes pelos anúncios falados)

Muitas multitracks têm uma faixa "guia", onde uma voz anuncia as partes ("Verso", "Refrão", "Ponte"…) antes de elas
começarem. Este módulo reconhece essa fala no próprio aparelho, sem internet, e transforma os anúncios em sugestões
de seção. As sugestões entram na mesma revisão da análise de estrutura, com a mesma proteção das marcações manuais.

## Situação

| Etapa | Situação |
| --- | --- |
| 1. Texto → anúncios → seções (`guide/GuideCueParser.kt`, `GuideCueTiming.kt`) | Pronta, com testes |
| 2. Reconhecimento no PC (whisper.cpp) e `Trakvion.exe --read-guide` | Pronta; testada numa guia real (ver "Medições") |
| 3. Botão "Ler voz guia" no editor e revisão (PC) | Pronta; testada no app do PC com a guia real |
| 4. Android | Testada num celular (Xiaomi 11 Lite 5G NE): mesmo resultado do PC, e o fluxo completo na tela |
| Mac, iOS | Sem suporte (não testado) |

## No app

No editor da música, **Ler voz guia** fica no cabeçalho "Faixas" (PC e Android): abre a lista de faixas, todas
marcadas (qualquer uma pode ter fala), e lê as escolhidas em fila. As faixas sem fala terminam com "nenhum anúncio
de parte"; as com anúncios ficam prontas para revisar, cada uma na própria linha.

1. **Ler:** o app escuta a faixa sem internet, na mesma fila da separação e da análise (nunca rodam juntas), e
   espera se a música estiver tocando.
2. **Revisão "Partes da voz guia":** é a mesma revisão da análise de estrutura.
   - **Cada parte:** traz o que foi ouvido (ex.: "ouvido: Refrão.") e "início estimado" quando o início saiu da
     batida ou do fim da fala.
   - **Edição:** dá para desmarcar e corrigir tipo, nome, início e fim.
   - **Metrônomo:** não há opção de BPM, porque a voz guia não mede tempo.
3. **Aplicar:** as partes entram com a origem "voz guia".
   - **Manuais:** nunca mudam, e um anúncio a menos de 2 s de uma marcação manual não entra.
   - **Corrigidas na revisão:** entram como manuais.
   - **Leitura ou análise anterior:** seções de uma leitura anterior, ou de uma análise de estrutura, são trocadas, e
     vice-versa.
4. **Início das partes:** se a música tem BPM medido (grade do metrônomo), a parte começa na batida seguinte à
   fala; senão, no fim da fala. A grade do Trakvion guarda uma batida qualquer, não o 1º tempo do compasso, então o
   início pode cair alguns tempos antes do começo real; confira na revisão.

## Como funciona

1. **Áudio** (`app/src/main/cpp/guide/GuideAudio.cpp`): leitor próprio de WAV e MP3 (minimp3), que converte para
   mono a 16 kHz. Não usa o motor de áudio.
2. **Trechos de fala:** o Silero VAD acha onde há voz. Cada trecho, com 0,2 s de margem, é reconhecido sozinho pelo
   Whisper "base". Assim o tempo de cada palavra fica certo na música, e um anúncio não se mistura com o seguinte.
   - **Por que não o VAD do próprio whisper.cpp:** ele junta todos os trechos de fala, e os tempos das palavras
     ficavam relativos a esse áudio juntado; na guia de 9:43, tudo caía nos primeiros 20 s.
3. **Reconhecimento** (`GuideReader.cpp`): whisper.cpp 1.9.5, carregado na hora do uso (LoadLibrary/dlopen) da
   pasta `guide`. As opções:
   - **Vocabulário:** um texto inicial com as palavras esperadas, em português e em inglês, orienta o
     reconhecimento.
   - **Idioma:** é o achado no primeiro trecho, e vale para os seguintes.
   - **Ruído:** marcações como "[música]" são suprimidas.
4. **Anúncios** (`GuideCueParser`): vocabulário fechado, em português e inglês.
   - **Número do verso:** "Verso 2", "segundo verso", "Verse two".
   - **Ignorados:** contagem, avisos de dinâmica e frases que o Whisper inventa no silêncio.
   - **Nome livre:** Tag, Vamp, Turnaround, A capela e Ministração.
5. **Início das partes** (`GuideCueTiming`): a voz anuncia **antes** da parte. O início é o 1º tempo forte depois da
   fala, quando há tempos fortes medidos. Sem eles, é a 1ª batida da grade ou o fim da fala, marcados como estimados
   para a revisão.

A ponte JNI é uma biblioteca separada (`trakvion_guide`), que não depende de nada além do sistema. A `trakvion.dll`,
o analisador de estrutura, os 8 modelos ONNX e a separação não mudam.

## Android

- **Biblioteca:** o whisper.cpp é compilado pelo Gradle junto do app (`app/src/main/cpp/guide/CMakeLists.txt`) e
  ligado dentro da `libtrakvion_guide.so` (~2 MB por ABI). A biblioteca é carregada só quando a leitura é usada, e
  fica sempre otimizada (`-O3`), mesmo na versão de depuração.
  - **Por que ligado dentro:** o Android não extrai as `.so` do APK para uma pasta, então os módulos do ggml não
    seriam achados por pasta.
- **Modelos:** `app/guide-model/guide/` (cópia de `desktop/guide/modelos`, fora do Git) vai para o APK sem
  compressão. A ponte lê os modelos direto do APK, por descritor e posição, com o carregador da API do whisper.cpp,
  sem copiar 82 MB para o armazenamento.
- **Faixa:** é lida pelo descritor do arquivo (`ContentAudioSourceOpener`).
- **Threads:** até 4, para ficar nos núcleos grandes.
- **Disponibilidade:** não depende da separação. Aparece onde a biblioteca e os modelos estão no APK, inclusive em
  aparelhos de 32 bits; ainda não foi medido se cabe em 2 GB.
- **Tamanho:** o APK de teste passa de ~217 MB para ~306 MB, por causa do modelo de 82 MB e das bibliotecas.
  Publicar na Play Store exige mover os modelos para um pacote de recursos (Play Asset Delivery).
- **Medido** (10/11/2026, Xiaomi 11 Lite 5G NE: Snapdragon 778G, 8 GB, Android 14, versão de teste `.debug`, pelo
  `GuideOnDeviceTest` com a mesma guia de 9:43):

  | Item | Resultado |
  | --- | --- |
  | Partes | 26, as mesmas do PC (mesma sequência e mesmos inícios) |
  | Tempo | 76 s: abrir 0,1 s, ler o MP3 1,4 s, reconhecer 74,6 s (30 trechos, 4 threads) |
  | Memória | Pico de 627 MB no processo (196 MB antes da leitura) |

  - **Na tela do celular** (música de teste com a guia, o baixo e uma "Tag" manual em 1:10):
    1. **Botão:** "Ler voz guia" aparece nas faixas e abre a confirmação.
    2. **Leitura:** a linha mostra "Voz guia: ouvindo os anúncios…" e termina em 73 s, com pico de 726 MB no app
       inteiro e sem swap.
    3. **Revisão:** abre "Partes da voz guia", com "ouvido: …" e "início estimado". O refrão em 1:09 vem em
       vermelho e travado, por causa da "Tag" manual.
    4. **Aplicar:** 26 seções salvas; as 25 da voz guia com a origem "Guide", e a "Tag" manual igual.
    5. **Timeline:** mostra todos os marcadores.
  - **BPM não medido nessa música:** o app não mediu o BPM em ~1 minuto, só com guia e baixo em MP3. Por isso os
    inícios foram o fim da fala. Esse é o medidor de BPM que já existia, e não foi mexido.
  - **Corrigido depois do teste:** a linha de status dizia "Análise pronta"; agora diz "Voz guia pronta". Esse texto
    não foi revisto no celular.
  - **Ainda não testado:** o tablet de 32 bits com 2 GB.
  - **Achado no teste:** a 1ª versão procurava a biblioteca na pasta de bibliotecas do app, onde ela não está,
    porque fica dentro do APK; o botão não aparecia. A versão corrigida procura dentro do APK.
- **Teste no aparelho:** `desktop\guide\testar-android.ps1 -Guia <Guide.mp3>`. Ele instala a versão de teste só
  se a assinatura for a mesma, roda `GuideOnDeviceTest` e mostra o tempo, a memória e as partes achadas.

## Arquivos no instalador (`resources\guide`, ~115 MB)

| Arquivo | O quê |
| --- | --- |
| `trakvion_guide.dll` | Ponte JNI |
| `libwhisper.dll`, `ggml.dll`, `ggml-base.dll` | whisper.cpp 1.9.5 |
| `ggml-cpu-*.dll` (14) | Um por geração de processador (de só SSE a AVX-512); o ggml carrega o melhor. ~30 MB; dá para enxugar |
| `ggml-base-q8_0.bin` | Whisper base multilíngue, quantizado (82 MB) |
| `ggml-silero-v6.2.0.bin` | Silero VAD (0,9 MB) |
| `LICENSE-whisper.cpp.txt`, `NOTICE-voz-guia.txt` | Licenças |

## Montar

1. `desktop\guide\fetch-whisper.ps1` baixa e confere o SHA-256 de cada arquivo:
   - o código do whisper.cpp v1.9.5 (GitHub), para `app\src\main\cpp\third_party\whisper.cpp`;
   - o modelo base q8_0 e o Silero VAD (Hugging Face, `ggerganov/whisper.cpp` e `ggml-org/whisper-vad`), para
     `desktop\guide\modelos`. No Android, copiar os dois para `app\guide-model\guide`.

   As duas pastas ficam fora do Git.
2. `desktop\guide\build-guide.ps1` compila o whisper.cpp e a ponte com LLVM-MinGW (libc++ embutido) e monta
   `native-libs-root\windows-x64\guide`.
3. O Gradle normalmente: a pasta vai junto no instalador. Depois de recompilar a ponte, use `createDistributable --rerun`;
   numa das rodadas o Gradle considerou a cópia em dia e manteve a DLL antiga.

Testes pela linha de comando, com uma pasta de dados de teste:

```
$env:APPDATA = "C:\teste"; Trakvion.exe --read-guide Guide.mp3 [--language pt|en|auto]
$env:APPDATA = "C:\teste"; Trakvion.exe --guide-song "<pasta da multitrack>"
```

- **`--read-guide`:** só a leitura; escreve no log as palavras, os anúncios e as seções sugeridas.
- **`--guide-song`:** o caminho do botão.
  1. cria a música com as faixas da pasta;
  2. espera o BPM;
  3. lê a faixa "guide"/"guia" pelo controlador;
  4. aplica tudo e confere as seções.

## Licenças

whisper.cpp e ggml (MIT), pesos do Whisper da OpenAI (MIT) e Silero VAD (MIT): ver `NOTICE-voz-guia.txt`. Nada é
usado do Trilha (binários, modelos ou código): os arquivos vêm das fontes oficiais.

## Medições (10/11/2026, este PC: Ryzen 5 5500, 16 GB)

Primeira guia real: "Pode Morar Aqui", `Guide.mp3` de uma multitrack de louvor brasileira. Arquivo do usuário, só lido
localmente e fora do repositório. MP3 de 9:43, 134 BPM pelo nome da pasta.

| Item | Resultado |
| --- | --- |
| Idioma | Português, achado sozinho |
| Trechos de fala (VAD) | 30 |
| Tempo | Abrir o modelo 0,1 s, ler o MP3 1,0 s, reconhecer 24 s; ~27 s com o app abrindo |
| Memória | Pico de ~580 MB no app inteiro (Java, interface, modelo e áudio) |
| Anúncios achados | 26 seções. Sequência: V1 V1, PR PR, R, V2 V2, PR PR, R R, Ponte ×5, Solo ×2, R R, Ponte ×2, Ministração ×3, Final |
| Tempos | Os anúncios caem a cada ~14,3 s, que são 8 compassos a 134 BPM: coerente com a música |

### O que foi testado e descartado (na mesma guia)

| Tentativa | Resultado |
| --- | --- |
| VAD do whisper.cpp (`vad = true`) | Texto bom, mas os tempos das palavras ficaram relativos ao áudio juntado: tudo em 0:00–0:20 |
| Contexto de áudio curto (`audio_ctx` do tamanho do trecho) | Pior e mais lento: "Refrão" virou "Lua", "Ponte" virou "PONTI"; 47 s |
| Vários trechos numa janela, com tempos remapeados | Mais rápido (16 s), mas perdeu 10 de 32 palavras e errou os tempos das palavras |

### O que ainda não foi medido

- **Outras guias:** guias em inglês, guias junto com o click e outras produtoras.
- **Momento do anúncio:** a distância entre o anúncio e o começo real da parte; sem tempos fortes, o início
  sugerido é o fim da fala.
- **Android e processadores antigos:** o Android não foi testado (etapa 4), e o ggml escolhe o módulo do
  processador sozinho, mas só foi testado num com AVX2.
