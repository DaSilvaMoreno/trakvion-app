# Ferramentas do modelo de estrutura (All-In-One)

Vêm da prova de conceito (`tools\allin1-poc` no PC de desenvolvimento) e servem para gerar e conferir o
modelo (`allin1_dobra0..7.onnx`, um arquivo por membro do ensemble). Não vão no app.

Preparação: um Python com `torch`, `onnx`, `onnxruntime`, `numpy`, `scipy`, `librosa`, `soundfile`,
`huggingface-hub`, `omegaconf`; o pacote `allin1` 1.1.0 (wheel do PyPI) descompactado em `pkgs/allin1src/` ao lado
destes scripts. Não precisa da NATTEN nem do madmom compilados.

| Script | O que faz |
| --- | --- |
| `natten_shim.py` | NATTEN 0.14 (atenção de vizinhança) em PyTorch puro, exportável para ONNX; na exportação, os índices de vizinhança são calculados uma vez e reaproveitados. |
| `test_natten.py` | Confere o substituto contra a tradução literal dos kernels de CPU da NATTEN 0.14.6. |
| `madmom_port.py` | Espectrograma e DBN de batidas do madmom em numpy (referência do C++ e do Kotlin). |
| `allin1_env.py` | Carrega o allin1 com o substituto e os pesos (`weights_only`), e a pós-análise. |
| `export_onnx.py` | Exporta o ensemble "harmonix-all" (T dinâmico): `python export_onnx.py allin1_dobra.onnx 8` gera um arquivo por membro (o que o app usa); sem o `8`, um `allin1.onnx` só (abre devagar, ver `desktop/analyzer/LEIA-ME.md`). |
| `same_outputs.py` | Confere que dois `.onnx` dão os mesmos logits (comprimentos variados e músicas salvas). |
| `compare.py` | ONNX (CPU e DirectML) x PyTorch em músicas separadas: saídas e resultado final. |
| `dump_fixture.py` | Gera a referência do teste em Kotlin (`app/src/test/resources/analysis`). |
