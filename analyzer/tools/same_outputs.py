"""Confere que dois .onnx dão os mesmos logits (CPU, sem otimização do grafo e com a padrão), em vários comprimentos
e nas músicas com espectrograma salvo.

    python same_outputs.py allin1_v1.onnx allin1.onnx
"""
import sys
from pathlib import Path

import numpy as np
import onnxruntime as ort


def session(path, level):
    opts = ort.SessionOptions()
    opts.graph_optimization_level = level
    opts.enable_mem_reuse = False
    return ort.InferenceSession(path, opts, providers=["CPUExecutionProvider"])


def main(ref_path, new_path):
    rng = np.random.default_rng(0)
    inputs = {f"aleatório T={t}": rng.standard_normal((1, 4, t, 81)).astype(np.float32)
              for t in (40, 333, 1024, 2047, 3000, 4801)}
    for p in sorted(Path("results").glob("*.spec.npy")):
        inputs[p.name.split(".")[0]] = np.load(p)[None]
    worst = 0.0
    for level in (ort.GraphOptimizationLevel.ORT_DISABLE_ALL, ort.GraphOptimizationLevel.ORT_ENABLE_ALL):
        ref, new = session(ref_path, level), session(new_path, level)
        for name, x in inputs.items():
            a, b = ref.run(None, {"spec": x}), new.run(None, {"spec": x})
            diff = max(float(np.abs(u - v).max()) for u, v in zip(a, b))
            worst = max(worst, diff)
            print(f"{level.name} {name}: maior diferença {diff:.2e}", flush=True)
    print(f"OK: maior diferença {worst:.2e}" if worst < 1e-4 else f"DIFERENTE: {worst:.2e}")


if __name__ == "__main__":
    main(*sys.argv[1:3])
