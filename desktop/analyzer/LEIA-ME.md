# Análise de estrutura musical por IA

No editor da música, **Analisar estrutura** fica no cabeçalho "Faixas": escolhe-se as faixas numa lista (os 4 stems
de uma separação contam como uma) e elas são analisadas em fila, cada uma com a própria revisão. A IA acha BPM, batidas, tempos fortes,
compasso (3 ou 4 tempos) e seções; o resultado vira uma **revisão** (tipo, início-fim, confiança de cada seção, e
BPM/compasso à parte) e só entra na timeline quando o usuário aplica. Tudo no aparelho, sem internet nem serviço pago.

## Situação por plataforma

| Plataforma | Situação |
| --- | --- |
| Windows | Implementado e testado em um PC (RTX 5060, DirectML). |
| Android | Botão ligado onde a separação roda (64 bits, 4 GB ou mais) e os modelos estão no APK (`app/analyzer-model/analyzer/`, fora do Git, ~26 MB, sem compressão), pelo processador. Testado num Xiaomi 11 Lite 5G NE (Snapdragon 778G, 8 GB, Android 14): a análise em si leva ~130–145 s com pico de ~0,75–0,85 GB; a separação antes dela (quando a faixa ainda não foi separada) é o gargalo (ver `VALIDACAO.md`). |
| Mac, iOS/iPadOS | Não implementado (sem motor). |

## Como funciona

1. **Stems:** a análise usa os 4 stems do HT-Demucs. Se a faixa já foi separada (as faixas Bateria/Baixo/Outros/
   Vocais estão na música), usa esses; senão separa numa pasta temporária, sem criar faixas, e apaga no fim. Usa a
   separação existente sem mudar nada nela; a análise entra na mesma fila (as duas nunca rodam juntas) e espera
   enquanto a música toca.
2. **Espectrograma** (C++, `app/src/main/cpp/analyzer/StructureFeatures.cpp`): o do madmom que o All-In-One usa,
   81 bandas a 100 quadros/s por stem.
3. **Modelo** (C++, `analyzer/OnnxModel.cpp` + `analyzer_jni.cpp`): All-In-One "harmonix-all" em ONNX, no ONNX
   Runtime da separação. Os 8 modelos do ensemble vão em 8 arquivos (`allin1_dobra0..7.onnx`); cada um é aberto,
   rodado e fechado, um por vez, e a saída é a média dos 8 (a mesma conta do ensemble; ver "Limites atuais").
4. **Pós-processamento** (Kotlin comum, `analysis/StructurePostprocessor.kt` e `DownbeatTracker.kt`): a pós-análise
   do allin1 (fronteiras, rótulos, BPM) e o DBN de batidas do madmom, portados. Mais as regras do Trakvion:
   - **pré-refrão:** verso colado antes de um refrão, depois de outro verso, mais curto (até 3/4) e com até 16
     compassos;
   - **interlúdio:** trecho instrumental entre partes cantadas (fora da ponta e longe de intro/final);
   - regras saem marcadas como "regra" na revisão e com a confiança × 0,6.
   Rótulos do modelo: intro, verse, chorus, bridge, inst (Instrumental/Interlúdio), solo, break, outro.
5. **Revisão e aplicação** (`analysis/AnalysisReview.kt`, `AnalysisMerge.kt`): na revisão, cada sugestão pode ser
   desmarcada ou corrigida (tipo, nome livre, início e fim; mover uma fronteira move a vizinha, mínimo de 1 s).
   Marcações manuais nunca mudam; as de uma análise anterior são trocadas, menos as que o usuário corrigiu (na
   revisão ou depois na timeline), que viram manuais; sugestão a menos de 2 s de um marcador manual não entra
   (aparece desmarcada). Com "usar BPM", a
   música recebe BPM, compasso e a grade do metrônomo (BPM exato pela mediana das batidas, fase no 1º tempo forte).
   Seções novas guardam fim, origem ("Analysis") e confiança (setlist versão 12; as antigas abrem como manuais).

## Modelo substituível

O resto do app só conhece o contrato (`analysis/StructureModel.kt`): entrada `spec` [1, 4, T, 81] (baixo, bateria,
outros, vocais) e saídas `beat`, `downbeat`, `section` [1, T] e `function` [1, rótulos, T], em logits, mais
`StructureModelInfo` (quadros/s, nomes dos rótulos, limiar de tempo forte). Outro modelo com esse contrato entra
trocando os arquivos (um ou vários; vários = média) e o `StructureModelInfo` em `DesktopStructureAnalyzer.kt`, sem
mexer no resto.

## Limites atuais (medidos em um PC)

- **Tempo e memória** (música de 2:38, `analyzer_check`, mesmo caminho do app):

  | | Abrir os 8 | Rodar | Pico de RAM |
  | --- | --- | --- | --- |
  | Placa de vídeo (DirectML) | 23 s | 5,8 s | 0,4 GB |
  | Processador | 19 s | 28 s | 0,95 GB |

  Abrir se repete a cada análise: nada fica em cache, porque manter os 8 abertos esgota a memória da placa de vídeo
  e, pelo processador, passa de 8 GB.
- **Abrir o modelo (histórico):** no começo o ensemble ia num arquivo só, com ~84 mil nós, e abrir levava ~9 min
  pela placa de vídeo (mais de 6 min pelo processador). O tempo ia quase todo no planejador de memória do ONNX
  Runtime (o reaproveitamento de buffers cresce bem mais rápido que o tamanho do grafo; desligá-lo só existe na API
  em Python, não na API C que o app usa). Correção, sem mudar a conta: o substituto da NATTEN calcula os índices de
  vizinhança uma vez por eixo e dilatação, e cada membro do ensemble vai num arquivo (~9 mil nós, ~3 s para abrir).
  A média dos 8 é igual à saída do arquivo único (diferença 0 em 6 comprimentos aleatórios e 4 músicas, pelo
  processador; `analyzer/tools/same_outputs.py`).
- **Sem cancelamento no meio da rede:** dá para cancelar durante a separação; a rede, depois que começa, vai até o fim.
- **Grade do metrônomo de andamento fixo:** as batidas achadas não são guardadas uma a uma; em música com variação
  de andamento, o metrônomo pode se afastar delas.
- **Qualidade:** o modelo foi treinado com pop ocidental (Harmonix Set). Em 4 músicas de teste (louvor brasileiro ao
  vivo, gospel, folk, instrumental) o BPM bateu com outro método, mas os nomes das seções têm erros visíveis (ex.:
  folk quase todo como "verso"); falta medir com músicas marcadas pelo usuário. Pré-refrão e interlúdio são regras.
  O que está comprovado e o que não foi avaliado: `VALIDACAO.md`.
- **Validações pendentes:** o substituto da NATTEN foi conferido contra a tradução linha a linha do kernel (107
  casos), não contra a NATTEN compilada; o espectrograma e o DBN portados, contra o port em Python, não contra o
  madmom compilado.

## Medir a precisão

`AVALIACAO.md`: comparar a análise com as suas marcações manuais em 10 a 20 músicas (`avaliar-analise.ps1`).
`testar-pacote.ps1` testa o app empacotado (instalado ou portátil) fora da pasta de desenvolvimento.

## Montar

1. Modelo (uma vez, num Python com `torch`, `onnx` e o pacote `allin1` 1.1.0 sem dependências):
   `python analyzer/tools/export_onnx.py <pasta>/allin1_dobra.onnx 8` (usa `natten_shim.py` no lugar da NATTEN).
   `test_natten.py` confere o substituto; `compare.py`, o ONNX contra o PyTorch.
2. `desktop\analyzer\prepare-analyzer.ps1 -Models <pasta>`: põe os 8 arquivos e os avisos em
   `native-libs-root\windows-x64\analyzer` (fora do Git, ~26 MB). O ONNX Runtime é o da separação.
3. Android: copiar os mesmos 8 arquivos para `app/analyzer-model/analyzer/` (sem eles a ação não aparece).
   Teste no aparelho, sem a separação: `AnalysisOnDeviceTest` (ver o comentário no arquivo).
4. `build-native.ps1` e o Gradle normalmente.

Teste pela linha de comando (com uma pasta de dados de teste): `$env:APPDATA = "C:\teste"; Trakvion.exe --analyze
musica.wav` escreve no log os tempos, BPM, as seções sugeridas e aplica como na revisão.

## Licenças

Ver `NOTICE-modelo.txt` e `LICENSE-*.txt` nesta pasta: All-In-One (MIT), pesos (MIT, segundo o Hugging Face),
Harmonix Set (MIT; áudio de treino não distribuído), NATTEN (MIT, só a lógica reescrita), madmom (código BSD-3; os
modelos do madmom, não comerciais, não são usados), Transformers (Apache-2.0, na arquitetura do allin1), ONNX Runtime
e DirectML (os da separação). Antes de vender, vale confirmar por escrito com o autor a licença dos pesos.
