"""Gera a referência para o teste do pós-processamento em Kotlin: as saídas da rede (logits) de uma música e o
resultado final do allin1 (pós-análise do allin1 + DBN portado do madmom).

Binário (little-endian): int32 T, depois float32 beat[T], downbeat[T], section[T], function[10][T].

    python dump_fixture.py welcome_to_the_war out_dir
"""
import json
import struct
import sys
from pathlib import Path

import numpy as np

import allin1_env
import compare


def main(name, out_dir):
    out = Path(out_dir)
    out.mkdir(parents=True, exist_ok=True)
    spec = np.load(f"results/{name}.spec.npy")
    model = allin1_env.load_ensemble().eval()
    logits = compare.torch_logits(model, spec)
    T = logits["logits_beat"].shape[1]
    with open(out / f"{name}.logits.bin", "wb") as f:
        f.write(struct.pack("<i", T))
        for k in ("logits_beat", "logits_downbeat", "logits_section"):
            f.write(logits[k][0].astype("<f4").tobytes())
        f.write(logits["logits_function"][0].astype("<f4").tobytes())
    result = allin1_env.postprocess(logits, model.cfg)
    (out / f"{name}.expected.json").write_text(json.dumps(result, indent=1), encoding="utf-8")
    print(T, "frames;", len(result["beats"]), "batidas;", len(result["segments"]), "seções")


if __name__ == "__main__":
    main(*sys.argv[1:3])
