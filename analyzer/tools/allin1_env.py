"""Carrega o allin1 1.1.0 (PyPI) sem a NATTEN e sem o madmom compilado:
- natten.functional vem de natten_shim (PyTorch puro, conferido contra os kernels da NATTEN 0.14.6);
- madmom: só os nomes que os módulos importam; o que é usado de fato está em madmom_port.
Também traz a pós-análise do allin1 (seções, tempo) e a de batidas com o DBN portado.
"""
import sys
import types
from pathlib import Path

import numpy as np
import torch

import madmom_port
import natten_shim

ALLIN1_DIR = Path(__file__).parent / "pkgs" / "allin1src" / "allin1"


def _stub_madmom() -> None:
    names = {
        "madmom.features.downbeats": ["DBNDownBeatTrackingProcessor"],
        "madmom.audio.signal": ["FramedSignalProcessor", "Signal"],
        "madmom.audio.stft": ["ShortTimeFourierTransformProcessor"],
        "madmom.processors": ["SequentialProcessor"],
        "madmom.audio.spectrogram": ["FilteredSpectrogramProcessor", "LogarithmicSpectrogramProcessor"],
        "madmom.evaluation.beats": ["BeatEvaluation"],
    }
    for full, attrs in names.items():
        parts = full.split(".")
        for i in range(1, len(parts) + 1):
            name = ".".join(parts[:i])
            sys.modules.setdefault(name, types.ModuleType(name))
        for a in attrs:
            setattr(sys.modules[full], a, None)


def setup() -> None:
    natten_shim.install()
    _stub_madmom()
    pkg = types.ModuleType("allin1")  # sem o __init__ do allin1 (que puxa demucs.separate, matplotlib...)
    pkg.__path__ = [str(ALLIN1_DIR)]
    sys.modules["allin1"] = pkg


setup()

from allin1.config import HARMONIX_LABELS  # noqa: E402
from allin1.models.loaders import load_pretrained_model  # noqa: E402
from allin1.postprocessing.functional import postprocess_functional_structure  # noqa: E402
from allin1.postprocessing.tempo import estimate_tempo_from_beats  # noqa: E402
from allin1.typings import AllInOneOutput  # noqa: E402


def load_ensemble():
    _orig = torch.load
    torch.load = lambda *a, **k: _orig(*a, **{**k, "weights_only": True})  # só tensores e dicts, sem código
    try:
        return load_pretrained_model("harmonix-all", cache_dir=str(Path(__file__).parent / "hf-cache"), device="cpu")
    finally:
        torch.load = _orig


def postprocess(logits: dict, cfg) -> dict:
    """Mesmo resultado de allin1.helpers.run_inference, com o DBN do madmom portado."""
    out = AllInOneOutput(**{k: torch.from_numpy(v) for k, v in logits.items()}, embeddings=None)
    beat = torch.sigmoid(out.logits_beat[0])
    down = torch.sigmoid(out.logits_downbeat[0])
    no = ((1.0 - beat) + (1.0 - down)) / 2.0
    xbeat = torch.maximum(torch.tensor(1e-8), beat - down)
    comb = torch.stack([xbeat, down, no], dim=-1)
    comb /= comb.sum(dim=-1, keepdim=True)
    pred = madmom_port.dbn_downbeats(comb.numpy()[:, :2].astype(np.float64), threshold=cfg.best_threshold_downbeat)
    beats = pred[:, 0].tolist()
    downbeats = pred[pred[:, 1] == 1.0, 0].tolist()
    segments = postprocess_functional_structure(out, cfg)
    return {
        "bpm": estimate_tempo_from_beats(beats),
        "beats": beats,
        "downbeats": downbeats,
        "beat_positions": pred[:, 1].astype(int).tolist(),
        "segments": [{"start": float(s.start), "end": float(s.end), "label": s.label} for s in segments],
    }
