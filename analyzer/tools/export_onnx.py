"""Exporta o ensemble harmonix-all do allin1 (8 modelos, média dos logits) para ONNX, com T (frames) dinâmico.

Mudanças só para a exportação, sem mudar a conta:
- NATTEN -> natten_shim (gather + soma);
- DinatLayer1d.maybe_pad: o original decide em Python se completa com zeros até kernel x dilatação (o que a
  exportação congelaria no T do exemplo); aqui completa sempre até max(T, janela) com operações do grafo. O forward
  original já corta a saída de volta para T. Resultado igual ao original (conferido em compare.py).
- Índices das vizinhanças compartilhados (natten_shim.share_indices): o comprimento de cada eixo sai uma vez do T da
  entrada, e cada combinação (eixo, kernel, dilatação) é calculada uma vez para as 11 camadas dos 8 modelos. Sem isso
  o grafo tinha 84 mil nós e o ONNX Runtime levava ~9 min só para abrir a sessão.

    python export_onnx.py allin1.onnx            (ensemble num arquivo só)
    python export_onnx.py allin1_dobra.onnx 8    (um arquivo por modelo: allin1_dobra0.onnx ... allin1_dobra7.onnx;
                                                  quem usa tira a média dos logits, que é o que o ensemble faz)
"""
import sys

import torch

import allin1_env
import natten_shim
from allin1.models import dinat

_original_pad_2d = dinat.DinatLayer2d.maybe_pad
_lengths = {}  # nome do eixo -> comprimento; preenchido em Wrapper.forward e nos maybe_pad
_pads = {}     # janela -> posições [max(T, janela)] usadas no corte do preenchimento


def _maybe_pad_dynamic(self, hidden_states, frames):
    window = self.window_size
    axis = f"tempo{window}"
    if axis not in _lengths:
        _lengths[axis] = torch.clamp(_lengths["tempo"], min=window)
        _pads[window] = torch.arange(_lengths[axis])
    natten_shim.set_axes(axis)
    zeros = hidden_states.new_zeros(hidden_states.shape[0], window, hidden_states.shape[2])
    extended = torch.cat([hidden_states, zeros], dim=1)
    return extended.index_select(1, _pads[window]), (0, 0, 0, 1)  # (.., 1): o forward corta para T


def _maybe_pad_2d(self, hidden_states, height, width):
    out = _original_pad_2d(self, hidden_states, height, width)
    natten_shim.set_axes("instrumentos", "tempo")
    return out


class Wrapper(torch.nn.Module):
    def __init__(self, ensemble):
        super().__init__()
        self.models = torch.nn.ModuleList(ensemble.models)

    def forward(self, spec):
        _lengths.clear()
        _pads.clear()
        _lengths["tempo"] = torch._shape_as_tensor(spec)[2]
        _lengths["instrumentos"] = 5  # 4 stems, completados até o kernel 5 pelo maybe_pad 2D (fixo)
        natten_shim.share_indices(_lengths)
        try:
            outs = [m(spec) for m in self.models]
        finally:
            natten_shim.stop_sharing()
        mean = lambda k: torch.stack([getattr(o, k) for o in outs]).mean(0)
        return mean("logits_beat"), mean("logits_downbeat"), mean("logits_section"), mean("logits_function")


def _export(model, out_path: str) -> None:
    example = torch.randn(1, 4, 3000, 81)
    torch.onnx.export(
        model, (example,), out_path, opset_version=17, dynamo=False,
        input_names=["spec"], output_names=["beat", "downbeat", "section", "function"],
        dynamic_axes={"spec": {2: "frames"}, "beat": {1: "frames"}, "downbeat": {1: "frames"},
                      "section": {1: "frames"}, "function": {2: "frames"}},
    )
    print("OK", out_path)


class _One:
    def __init__(self, model):
        self.models = [model]


def main(out_path: str, folds: str | None = None) -> None:
    dinat.DinatLayer1d.maybe_pad = _maybe_pad_dynamic
    dinat.DinatLayer2d.maybe_pad = _maybe_pad_2d
    ensemble = allin1_env.load_ensemble()
    if folds is None:
        _export(Wrapper(ensemble).eval(), out_path)
        return
    assert int(folds) == len(ensemble.models)
    stem = out_path.removesuffix(".onnx")
    for i, m in enumerate(ensemble.models):
        _export(Wrapper(_One(m)).eval(), f"{stem}{i}.onnx")


if __name__ == "__main__":
    main(*sys.argv[1:3])
