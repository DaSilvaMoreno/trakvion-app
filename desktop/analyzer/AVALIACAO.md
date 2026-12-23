# Como medir a precisão da análise com as suas marcações (10 a 20 músicas)

A análise é comparada com o que **você** marcou à mão. Ela roda numa cópia dos dados e não muda nada nas suas
músicas.

## 1. Escolher as músicas

- **Quantidade:** 10 a 20 músicas do repertório real.
- **Variedade, se der:** pelo menos 2 em 3/4 ou 6/8, 2 com variação de andamento e 2 só instrumentais ou ao vivo.
- **Faixa da música inteira:** cada música precisa dela (a mixagem). Se a música tiver várias faixas (click, guia,
  stems), deixe a música inteira como **primeira faixa**. Stems criados pela separação por IA são pulados.

## 2. Marcar à mão no Trakvion do PC

Marque cada música como você faria para tocar: as seções começam onde a parte começa de verdade.

- **Tipos:** use os botões (Intro, Verso, Refrão, Ponte, Pré-refrão, Instrumental, Interlúdio, Solo, Break, Final).
  Nome livre ("Tag", "Vamp") também serve, mas fica fora da conta de tipo certo.
- **BPM:** se você souber, digite. O relatório compara com o da IA.
- **Antes da análise:** não use "Analisar estrutura" nessas músicas antes. Seções que vieram da análise e que você
  não corrigiu não contam como marcação sua.

## 3. Rodar a comparação

Feche o Trakvion e rode no PowerShell:

```
powershell -ExecutionPolicy Bypass -File "<pasta do Trakvion no Git>\desktop\analyzer\avaliar-analise.ps1"
```

- **O que o script faz:**
  1. copia os dados para uma pasta temporária;
  2. analisa cada música que tem 2 ou mais marcações manuais;
  3. grava o resultado em `Documentos\Trakvion-avaliacao`;
  4. apaga a cópia.
- **Opções:** `-Saida <pasta>` muda onde o resultado fica; `-Exe <Trakvion.exe>` serve se o app não estiver
  instalado em `C:\Program Files\Trakvion`.
- **Tempo:** cerca de 1 minuto por música com placa de vídeo, ou alguns minutos só com o processador.

## 4. Ler o resultado

`relatorio.md`:

- **Fronteiras:** quantos dos seus inícios de seção a IA achou, a ±0,5 s e a ±3 s, e quantos inícios da IA batem
  com algum seu. O início da música não conta. Cada fronteira casa uma vez só.
- **Tipo certo:**
  - por seção: o tipo que a IA deu à maior parte do seu trecho;
  - por tempo: quanto da música ficou com o tipo igual ao seu.
- **Distância:** a mediana e o 90º percentil da distância até o início sugerido mais perto.
- **Por música:** as mesmas contas por música, mais o BPM (seu e da IA) e o tempo da análise.
- **Erros de tipo:** cada troca, por exemplo "Chorus → Verse: 7 vezes".

`secoes.csv` (abre no Excel) tem uma linha por seção sua:

- seu tipo e início;
- o tipo que a IA deu;
- o início sugerido mais perto;
- o erro em segundos (positivo = a IA marcou depois);
- se o tipo está certo.

## Limites da conta

- **Tipos:** a comparação é exata. Instrumental, Interlúdio e Solo contam como tipos diferentes; Verso 1 e
  Verso 2 contam como o mesmo tipo.
- **Fim das seções:** a timeline só guarda o início de cada seção; o fim é o início da seguinte, e só isso é
  comparado.
- **Sugestões cruas:** a conta usa as sugestões como vieram, com as regras de pré-refrão e interlúdio, antes de
  qualquer correção na revisão.
- **Músicas separadas antes:** na cópia de dados, os stems não vão junto, então essas músicas são separadas de
  novo, numa pasta temporária.
