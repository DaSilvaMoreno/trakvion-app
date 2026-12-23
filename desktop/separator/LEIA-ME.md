# Separação de faixas por IA (Windows e Android)

No editor da música, **Separar com IA** fica no cabeçalho "Faixas": escolhe-se as faixas numa lista e elas são
separadas em fila, uma de cada vez. Cada uma vira 4 stems (bateria, baixo, outros e vocais), em WAV 24 bits /
44,1 kHz, alinhados desde o início, que entram **no lugar** dela, com as mesmas configurações (volume, mudo/solo,
pan, bus, L/R e tom fixo). A faixa original sai da lista; o arquivo dela não é apagado. As marcações da música
não mudam. Tudo roda no aparelho, sem internet.

## Como funciona

- **Modelo:** HT-Demucs v4 (`htdemucs`, Meta/Facebook Research), convertido para ONNX por
  `separator/tools/export_htdemucs_onnx.py` (só a rede; STFT e iSTFT ficam no C++). Os pesos são guardados em
  float16 (`separator/tools/compact_onnx.py`: ~90 MB em vez de 174 MB), mas a conta continua em float32 e o
  resultado é o mesmo (diferença abaixo de -47 dB).
- **C++ comum (PC e Android):** `app/src/main/cpp/separator/`. `StemSeparator.cpp` faz o mesmo processamento do
  Demucs (`apply_model` com `shifts=0`, `overlap=0.25`): normalização, trechos de 7,8 s, STFT/iSTFT e soma com
  peso triangular, sem saber qual motor roda a rede (interface `Backend`). `OrtBackend.cpp` roda a rede no ONNX
  Runtime, aberto na hora do uso (API C; cabeçalhos em `third_party/onnxruntime`). `separator_jni.cpp` é a ponte
  com o Kotlin (`separation/NativeStemSeparator.kt`, também comum).
- **Windows:** placa de vídeo pelo DirectML (qualquer placa com DirectX 12) ou, se não der, o processador.
  `onnxruntime.dll`, `DirectML.dll` e o modelo vão em `resources\separator` (`DesktopStemSeparator.kt`).
- **Android:** processador, com o ONNX Runtime do AAR `com.microsoft.onnxruntime:onnxruntime-android` (só arm64 e
  x86_64 vão no APK). O botão só aparece em aparelhos de 64 bits com 4 GB de memória ou mais
  (`AndroidStemSeparator.kt`), porque a separação usa ~1,7 GB. O modelo vai no APK sem compressão e é lido direto
  de lá. Deixe o app aberto durante a separação.
- **Stems:** em `%APPDATA%\Trakvion\stems` no PC e na pasta do app no Android. São apagados quando a faixa sai da
  música.

Tempo medido no PC (RTX 5060): ~1,3 s pela placa e ~11 s pelo processador para cada 20 s de música. O resultado é
igual ao do Demucs em Python.

## Montar o motor

O motor não vai para o Git (~100 MB).

1. `.\separator\fetch-onnxruntime.ps1`: baixa o ONNX Runtime 1.24.4 com DirectML (NuGet da Microsoft) e põe as
   DLLs e licenças em `native-libs-root\windows-x64\separator`.
2. Modelo: num Python com `torch`, `demucs` e `onnx`:
   `python separator/tools/export_htdemucs_onnx.py --model htdemucs --out htdemucs-full.onnx`, depois
   `python separator/tools/compact_onnx.py htdemucs-full.onnx htdemucs.onnx`. `separator/tools/check_onnx.py`
   compara o ONNX com o Demucs original.
3. Copie o `htdemucs.onnx` para `native-libs-root\windows-x64\separator` (PC) e para
   `app/separator-model/separator/htdemucs.onnx` (Android; o ONNX Runtime vem pelo Gradle).
4. `.\build-native.ps1` e o Gradle normalmente.

Sem o modelo, o app sai igual, só sem a ação "Separar com IA".

Teste pela linha de comando no PC (use uma pasta de dados de teste, não a sua):
`$env:APPDATA = "C:\teste"; Trakvion.exe --separate musica.wav` escreve no `C:\teste\Trakvion\trakvion.log`
o progresso, o tempo e as faixas criadas.

## Licenças

| Peça | Licença | Uso comercial |
| --- | --- | --- |
| Demucs / HT-Demucs (código e pesos) | MIT (Meta Platforms) | Sim, mantendo o aviso |
| ONNX Runtime (PC e Android) | MIT (Microsoft) | Sim, mantendo o aviso (`LICENSE-onnxruntime.txt`, `ThirdPartyNotices-onnxruntime.txt`) |
| DirectML.dll (só PC) | Licença de redistribuição da Microsoft (`LICENSE-DirectML.txt`) | Sim, redistribuída sem alterações |
| signalsmith-linear (FFT) | MIT | Sim |

Observação: os pesos do HT-Demucs foram treinados com o MUSDB18-HQ e dados internos da Meta. O repositório os
publica sob MIT, mas o MUSDB é para pesquisa; quem quiser zero dúvida para venda deve consultar um advogado.

Aviso do Demucs (MIT), também em `LICENSE-Demucs.txt`:

```
Copyright (c) Meta Platforms, Inc. and affiliates.
Permission is hereby granted, free of charge, to any person obtaining a copy of this software and associated
documentation files (the "Software"), to deal in the Software without restriction, including without limitation
the rights to use, copy, modify, merge, publish, distribute, sublicense, and/or sell copies of the Software, and
to permit persons to whom the Software is furnished to do so, subject to the following conditions:
The above copyright notice and this permission notice shall be included in all copies or substantial portions of
the Software.
THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR IMPLIED.
```

## Próximas fases

- Mac: o mesmo código com o ONNX Runtime (CoreML EP) ou Core ML.
- Modo qualidade máxima: `htdemucs_ft` (4 modelos, ~4× mais lento).
