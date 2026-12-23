# Validação da análise de estrutura: o que está comprovado e o que não está

Data: 10/11/2026. Máquina: este PC (Windows 11, RTX 5060). Modelo: All-In-One "harmonix-all", 8 arquivos ONNX.

Resumo: está comprovado que o Trakvion roda **o mesmo modelo** do original, com a mesma saída. A **precisão
musical** (se as batidas, as fronteiras e os nomes das seções estão certos) **não foi medida contra marcações
humanas**: não há nenhuma música marcada à mão para comparar. O que existe é uma comparação de BPM com outro
método e uma inspeção visual que mostra erros nos nomes das seções.

## 1. Comprovado (medido)

### Fidelidade ao modelo original

| O quê | Comparado com | Resultado |
| --- | --- | --- |
| ONNX (arquivo único, CPU e DirectML), 4 músicas | PyTorch original | Batidas, tempos fortes, BPM e seções idênticos; rótulos iguais em 100 % do tempo; logits até 3,8e-6 |
| ONNX com comprimentos de 0,4 s a 102,4 s (inclui o limite de 10240 quadros) | PyTorch | Logits até 2,9e-6 |
| Média dos 8 arquivos | Ensemble num arquivo só | Diferença 0 (6 comprimentos aleatórios, 4 músicas) |
| Motor C++ do app (`analyzer_check`), GPU e CPU | PyTorch | Logits até 3,81e-6 |
| App do PC de ponta a ponta (`--analyze`, louvor 5:10) | PyTorch | 597 batidas, 150 tempos fortes, BPM 128: iguais. Repetido hoje depois das mudanças: mesmas 12 seções |
| Substituto da NATTEN | Tradução linha a linha do kernel | 107 casos, até 5,3e-15 |
| Espectrograma e DBN de batidas (C++/Kotlin) | Port em Python do madmom | Ver `analyzer/tools/LEIA-ME.md` |

### BPM contra um método independente

librosa (`beat_track` na mistura), sem gabarito humano: mostra concordância, não acerto.

| Música | Estilo | Trakvion | librosa | Diferença |
| --- | --- | --- | --- | --- |
| Louvor Igreja Nova | louvor BR ao vivo | 128 | 126,0 | 1,6 % |
| Timeless Jesus | gospel | 73 | 72,8 | 0,3 % |
| Welcome to the War | folk rock | 143 | 139,7 | 2,4 % |
| Sunday Spirit | gospel instrumental | 162 | 161,5 | 0,3 % |

Nenhum caso de BPM dobrado ou pela metade nessas 4.

### Regras do app (testes automáticos)

- Marcação manual nunca muda: campo a campo, depois de aplicar uma análise e de aplicar outra por cima.
- Sugestão a menos de 2 s de um marcador manual não entra, mesmo marcada ou movida para lá na revisão.
- Seção da análise corrigida pelo usuário passa a ser manual e sobrevive à análise seguinte. Isso vale para a
  correção na revisão (tipo, nome, início, fim) e na timeline (tipo, mover, ajuste fino).
- Início e fim na revisão: a vizinha acompanha; cada seção fica com pelo menos 1 s; tempo digitado inválido
  bloqueia o "Pronto".
- A tela de revisão foi testada de verdade (Compose sem janela, `AnalysisReviewDialogTest`):
  1. marcar e desmarcar;
  2. corrigir o tipo;
  3. digitar o início;
  4. cancelar;
  5. aplicar.
- Pré-refrão e interlúdio: as regras fazem o que está escrito (`StructurePostprocessorTest`). Se acertam na música
  real, não foi medido.

### Android (10/11/2026, Xiaomi 11 Lite 5G NE: Snapdragon 778G, 8 GB, Android 14, versão de teste `.debug`)

| O quê | Resultado |
| --- | --- |
| Os 8 modelos lidos do APK, motor nativo e pós-análise (`AnalysisOnDeviceTest`, stems da Welcome to the War) | Passou: BPM 143, 349 batidas, 88 tempos fortes e os mesmos 8 trechos do PyTorch |
| Tempo (abrir os 8 + rodar + pós-análise, processador) | 130 s no teste; 130 s e 144 s pelo botão no app |
| Pico de memória | 783 MB no processo do teste; 740 MB (PSS) no app, sem swap |
| Fluxo na tela (botão, revisão, correção, aplicar, timeline) | Funcionou; ver abaixo |

O fluxo foi feito no próprio celular, numa música de teste com os stems já separados e duas marcações manuais
(Intro em 0:00 e "Tag" em 2:25):

1. **Revisão:** as 2 sugestões em cima das marcações manuais vieram em vermelho, desmarcadas e travadas.
2. **Correção:** um verso virou refrão, com o início 1 s depois e o fim digitado. Os vizinhos acompanharam a
   fronteira.
3. **Aplicar:** uma sugestão desmarcada não entrou, e as marcações manuais ficaram iguais no arquivo. As corrigidas
   foram salvas como manuais, e a única não corrigida como análise.
4. **Timeline:** mostrou I, V1, R, V1, V1 e Tag.
5. **Segunda análise:** as seções corrigidas bloquearam as sugestões em cima delas, e "Descartar" não mudou nada.

Achado e corrigido no teste: o teclado numérico do celular não tem ":", então não dava para digitar "1:40". O
campo agora usa o teclado de texto, cuja página de símbolos tem os números e o ":".

### Pacote do PC fora da pasta de desenvolvimento

Pelo `testar-pacote.ps1`, com o portátil `.zip` extraído numa pasta temporária e uma pasta de dados de teste, a
análise do louvor ficou igual à do ambiente de desenvolvimento:

- **Tempo:** 48,9 s;
- **Pico de RAM:** 752 MB;
- **Resultado:** BPM 128, 597 batidas e as mesmas 12 seções.

O `.exe` instalador tem o mesmo conteúdo, mas instalar pede administrador e não foi feito aqui.

## 2. Observado, sem gabarito (inspeção)

Os nomes das seções têm erros visíveis nas 4 músicas de teste:

- **Louvor:**
  - um "Final" em 1:40 e uma "Intro" em 1:55, no meio da música;
  - dois "Verso 1" seguidos.
- **Timeless Jesus:** três "Intro" seguidas (0:00 a 0:54).
- **Welcome to the War:** 6 trechos seguidos como "Verso" (0:00 a 2:23), um só refrão no fim.
- **Confiança baixa:** no louvor, a média por seção fica entre 0,14 e 0,54 (de 0 a 1), e só a intro passa de
  0,8. Por isso a revisão é obrigatória e editável.

Se as fronteiras caem nas mudanças reais da música também não foi conferido.

## 3. Ainda não avaliado

| Item | Por quê | Como avaliar |
| --- | --- | --- |
| Acerto de batidas, tempos fortes, fronteiras e nomes | Nenhuma música com marcação humana | Ver seção 4 |
| Repertório do usuário (louvor/gospel ao vivo BR) | Só 1 música do estilo nos testes | Idem |
| Compasso 3/4 e 6/8, mudança de andamento, rubato | Nenhuma música assim nos testes | Incluir no conjunto da seção 4 |
| Pré-refrão e interlúdio (regras do Trakvion) | Sem gabarito | Idem |
| Android: a separação antes da análise | Num Xiaomi 11 Lite 5G NE, a separação usou ~4,7 GB (quase tudo em swap) e andou ~14 % em 3 min; o app foi encerrado pelo sistema quando outro app veio para a frente (problema conhecido de segundo plano, fora desta etapa) | Corrigir a memória e o segundo plano da separação no Android, e medir de novo |
| Android: outros aparelhos | Só 1 celular testado | Testar num aparelho de 4–6 GB |
| NATTEN e madmom compilados | Conferidos só contra traduções em Python | Opcional; a saída final já bate com o PyTorch |
| Mac, iOS e iPadOS | Sem motor | Não há suporte |

Os autores do All-In-One publicaram resultados no próprio conjunto de treino (Harmonix Set). Eles não foram
reproduzidos aqui e não valem para o repertório do Trakvion.

## 4. Como medir a precisão

Passo a passo em `AVALIACAO.md`:

1. marcar 10 a 20 músicas à mão no Trakvion do PC;
2. rodar `avaliar-analise.ps1`.

O script compara as sugestões, do jeito que vieram, com as marcações e grava:

- `relatorio.md`:
  - fronteiras acertadas a ±0,5 s e ±3 s;
  - tipo certo, por seção e por tempo;
  - distância até o início sugerido mais perto;
  - BPM;
  - quais tipos a IA troca;
- `secoes.csv`: uma linha por seção, com o tipo e o erro em segundos.

Foi testado de ponta a ponta numa música com marcações sintéticas. O resultado real só existe depois que você
marcar as músicas.
