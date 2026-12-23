"""Guarda os pesos do htdemucs.onnx em float16 (metade do tamanho), mas a conta continua em float32.

Cada peso float32 grande vira um float16 + um nó Cast para float32 com o nome original; o ONNX Runtime desfaz os
Casts ao abrir a sessão (constant folding), então a rede roda igual, só com os pesos arredondados para 16 bits.
Usado no app Android, onde o tamanho do APK pesa.

    python compact_onnx.py htdemucs.onnx htdemucs-f16w.onnx
"""
import sys

import numpy as np
import onnx
from onnx import TensorProto, helper, numpy_helper


def compact(src: str, dst: str, min_elements: int = 1024) -> None:
    model = onnx.load(src)
    graph = model.graph
    casts = []
    kept = []
    for init in graph.initializer:
        if init.data_type != TensorProto.FLOAT or np.prod(init.dims) < min_elements:
            kept.append(init)
            continue
        half = numpy_helper.from_array(numpy_helper.to_array(init).astype(np.float16), init.name + "__f16")
        kept.append(half)
        casts.append(helper.make_node("Cast", [half.name], [init.name], to=TensorProto.FLOAT, name=init.name + "__cast"))
    del graph.initializer[:]
    graph.initializer.extend(kept)
    nodes = casts + list(graph.node)
    del graph.node[:]
    graph.node.extend(nodes)
    onnx.checker.check_model(model)
    onnx.save(model, dst)
    print(f"{len(casts)} pesos em float16 -> {dst}")


if __name__ == "__main__":
    compact(sys.argv[1], sys.argv[2])
