"""Compara o allin1 original (PyTorch, maybe_pad original, NATTEN -> natten_shim) com o ONNX (ONNX Runtime CPU e
DirectML), nas saídas da rede e no resultado final (batidas, tempos fortes, BPM, seções).

    python compare.py allin1.onnx songs/stems results
"""
import json
import sys
import time
from pathlib import Path

import numpy as np
import onnxruntime as ort
import torch

import allin1_env
import madmom_port

KEYS = ("logits_beat", "logits_downbeat", "logits_section", "logits_function")


def torch_logits(model, spec):
    with torch.no_grad():
        out = model(torch.from_numpy(spec)[None])
    return {k: getattr(out, k).numpy() for k in KEYS}


def onnx_session(path, provider):
    opts = ort.SessionOptions()
    if provider == "DmlExecutionProvider":
        opts.enable_mem_pattern = False
        opts.execution_mode = ort.ExecutionMode.ORT_SEQUENTIAL
        opts.add_session_config_entry("ep.dml.disable_graph_fusion", "1")
    return ort.InferenceSession(path, opts, providers=[provider])


def onnx_logits(session, spec):
    outs = session.run(None, {"spec": spec[None]})
    return dict(zip(KEYS, outs))


def f_measure(ref, est, window):
    """F de eventos com tolerância (como mir_eval, casamento guloso 1 para 1)."""
    ref, est = np.asarray(ref), np.asarray(est)
    if len(ref) == 0 and len(est) == 0:
        return 1.0
    if len(ref) == 0 or len(est) == 0:
        return 0.0
    used = np.zeros(len(est), bool)
    hits = 0
    for r in ref:
        d = np.abs(est - r)
        d[used] = np.inf
        j = int(np.argmin(d))
        if d[j] <= window:
            used[j] = True
            hits += 1
    p, r = hits / len(est), hits / len(ref)
    return 0.0 if hits == 0 else 2 * p * r / (p + r)


def frame_labels(segments, duration, fps=100):
    n = int(round(duration * fps))
    out = np.empty(n, dtype=object)
    for s in segments:
        out[int(round(s["start"] * fps)):int(round(s["end"] * fps))] = s["label"]
    return out


def agreement(a, b):
    sa, sb = a["segments"], b["segments"]
    dur = max(sa[-1]["end"], sb[-1]["end"])
    la, lb = frame_labels(sa, dur), frame_labels(sb, dur)
    n = min(len(la), len(lb))
    bounds = lambda s: [x["start"] for x in s[1:]]
    return {
        "beats_f70ms": f_measure(a["beats"], b["beats"], 0.07),
        "beats_iguais": a["beats"] == b["beats"],
        "downbeats_f70ms": f_measure(a["downbeats"], b["downbeats"], 0.07),
        "bpm": (a["bpm"], b["bpm"]),
        "fronteiras_f05s": f_measure(bounds(sa), bounds(sb), 0.5),
        "rotulos_frames_iguais": float(np.mean(la[:n] == lb[:n])),
        "secoes_iguais": sa == sb,
    }


def main(onnx_path, stems_dir, out_dir):
    out_dir = Path(out_dir)
    out_dir.mkdir(exist_ok=True)
    model = allin1_env.load_ensemble().eval()
    cfg = model.cfg
    sessions = {"cpu": onnx_session(onnx_path, "CPUExecutionProvider")}
    if "DmlExecutionProvider" in ort.get_available_providers():
        sessions["dml"] = onnx_session(onnx_path, "DmlExecutionProvider")

    # 1) Comprimentos aleatórios: confere o T dinâmico (com e sem o preenchimento até a janela de 10240 frames).
    rng = np.random.default_rng(0)
    print("== Entradas aleatórias (T dinâmico)")
    for T in (500, 2999, 10239, 10240, 15000):
        spec = rng.standard_normal((4, T, 81), dtype=np.float32)
        ref = torch_logits(model, spec)
        for name, s in sessions.items():
            got = onnx_logits(s, spec)
            err = max(float(np.abs(got[k] - ref[k]).max()) for k in KEYS)
            print(f"  T={T:6d} {name}: maior diferença nos logits {err:.2e}")

    # 2) Músicas: espectrograma (madmom portado), rede, pós-análise.
    report = {}
    for stem_dir in sorted(Path(stems_dir).iterdir()):
        name = stem_dir.name
        spec_path = out_dir / f"{name}.spec.npy"
        if not spec_path.is_file():
            np.save(spec_path, madmom_port.song_spectrogram(stem_dir))
        spec = np.load(spec_path)
        print(f"== {name}: {spec.shape[1] / 100:.1f} s")
        t = time.perf_counter()
        ref = torch_logits(model, spec)
        times = {"pytorch_cpu": time.perf_counter() - t}
        result_ref = allin1_env.postprocess(ref, cfg)
        entry = {"duracao_s": spec.shape[1] / 100, "pytorch": result_ref}
        for sname, s in sessions.items():
            onnx_logits(s, spec[:, :1000])  # aquece
            t = time.perf_counter()
            got = onnx_logits(s, spec)
            times[f"onnx_{sname}"] = time.perf_counter() - t
            diff = {k: float(np.abs(got[k] - ref[k]).max()) for k in KEYS}
            prob = max(float(np.abs(1 / (1 + np.exp(-got[k])) - 1 / (1 + np.exp(-ref[k]))).max()) for k in KEYS[:3])
            result = allin1_env.postprocess(got, cfg)
            entry[f"onnx_{sname}"] = {"diferenca_logits": diff, "diferenca_prob": prob,
                                      "comparacao": agreement(result_ref, result), "resultado": result}
            c = entry[f"onnx_{sname}"]["comparacao"]
            print(f"  {sname}: logits {max(diff.values()):.2e}, prob {prob:.2e} | batidas F={c['beats_f70ms']:.3f} "
                  f"iguais={c['beats_iguais']} | t.fortes F={c['downbeats_f70ms']:.3f} | BPM {c['bpm']} | "
                  f"fronteiras F={c['fronteiras_f05s']:.3f} | rótulos {c['rotulos_frames_iguais']:.4f} | "
                  f"seções iguais={c['secoes_iguais']}")
        entry["tempos_s"] = times
        print("  tempos:", {k: round(v, 2) for k, v in times.items()})
        print("  seções (PyTorch):", " | ".join(f"{s['label']} {s['start']:.1f}-{s['end']:.1f}" for s in result_ref["segments"]))
        print(f"  BPM {result_ref['bpm']}, {len(result_ref['beats'])} batidas, {len(result_ref['downbeats'])} tempos fortes")
        report[name] = entry
    (out_dir / "report.json").write_text(json.dumps(report, indent=1, ensure_ascii=False, default=str), encoding="utf-8")


if __name__ == "__main__":
    main(*sys.argv[1:4])
