"""Confere a receita do separador (a mesma do C++) contra o Demucs oficial em PyTorch.

    python check_onnx.py --onnx htdemucs.onnx --audio musica.wav [--provider dml|cpu] [--seconds 30]

A receita: normaliza a música, corta em trechos de 7,8 s com 25 % de sobreposição (peso em triângulo),
STFT de cada trecho (n_fft 4096, hop 1024, Hann, normalizada), rede ONNX, iSTFT + ramo do tempo, soma
ponderada dos trechos. Imprime o SDR de cada fonte contra o PyTorch (acima de ~40 dB = praticamente igual).
"""
import argparse
import time

import numpy as np
import onnxruntime as ort
import soundfile as sf

NFFT = 4096
HOP = 1024
SEGMENT = 343980          # int(39/5 * 44100)
FRAMES = 336              # ceil(SEGMENT / HOP)
OVERLAP = 0.25
SOURCES = ["drums", "bass", "other", "vocals"]
WINDOW = (0.5 - 0.5 * np.cos(2 * np.pi * np.arange(NFFT) / NFFT)).astype(np.float64)  # Hann periódica


def stft_segment(x):
    """HTDemucs._spec de um trecho [2, SEGMENT] -> complexo [2, 2048, 336]."""
    le = FRAMES
    pad = HOP // 2 * 3
    x = np.pad(x, ((0, 0), (pad, pad + le * HOP - x.shape[-1])), mode="reflect")
    x = np.pad(x, ((0, 0), (NFFT // 2, NFFT // 2)), mode="reflect")  # center=True do torch.stft
    n = 1 + (x.shape[-1] - NFFT) // HOP
    out = np.empty((2, NFFT // 2 + 1, n), np.complex128)
    for t in range(n):
        frame = x[:, t * HOP:t * HOP + NFFT] * WINDOW
        out[:, :, t] = np.fft.rfft(frame, axis=-1) / np.sqrt(NFFT)
    return out[:, :-1, 2:2 + le]


def istft_segment(z, length=SEGMENT):
    """HTDemucs._ispec: complexo [..., 2048, 336] -> [..., length]."""
    lead = z.shape[:-2]
    z = np.concatenate([z, np.zeros(lead + (1, z.shape[-1]), z.dtype)], axis=-2)        # +1 freq.
    z = np.concatenate([np.zeros(lead + (z.shape[-2], 2), z.dtype), z,
                        np.zeros(lead + (z.shape[-2], 2), z.dtype)], axis=-1)              # 2 quadros de cada lado
    pad = HOP // 2 * 3
    le = HOP * int(np.ceil(length / HOP)) + 2 * pad
    n = z.shape[-1]
    total = NFFT + HOP * (n - 1)
    y = np.zeros(lead + (total,))
    env = np.zeros(total)
    for t in range(n):
        frame = np.fft.irfft(z[..., t], n=NFFT, axis=-1) * np.sqrt(NFFT)
        y[..., t * HOP:t * HOP + NFFT] += frame * WINDOW
        env[t * HOP:t * HOP + NFFT] += WINDOW ** 2
    y = y / np.where(env > 1e-11, env, 1.0)
    y = y[..., NFFT // 2:NFFT // 2 + le]
    return y[..., pad:pad + length]


def run_segment(sess, chunk):
    z = stft_segment(chunk)
    spec = np.stack([z[0].real, z[0].imag, z[1].real, z[1].imag]).astype(np.float32)[None]
    spec_out, wave_out = sess.run(None, {"mix": chunk[None].astype(np.float32), "spec": spec})
    s = spec_out[0].astype(np.float64)                       # [4 fontes, 4, 2048, 336]
    zc = s[:, 0::2] + 1j * s[:, 1::2]                        # [4, 2, 2048, 336]
    return istft_segment(zc) + wave_out[0]                   # [4, 2, SEGMENT]


def separate(sess, mix):
    """apply_model(split=True, overlap=0.25, shifts=0) do Demucs, com a normalização do separate.py."""
    ref = mix.mean(0)
    mean, std = ref.mean(), ref.std()
    mix = (mix - mean) / std
    n = mix.shape[-1]
    stride = int((1 - OVERLAP) * SEGMENT)
    weight = np.concatenate([np.arange(1, SEGMENT // 2 + 1), np.arange(SEGMENT - SEGMENT // 2, 0, -1)]).astype(np.float64)
    weight /= weight.max()
    out = np.zeros((4, 2, n))
    sum_w = np.zeros(n)
    for offset in range(0, n, stride):
        chunk_len = min(SEGMENT, n - offset)
        delta = SEGMENT - chunk_len
        start = offset - delta // 2
        end = start + SEGMENT
        cs, ce = max(0, start), min(n, end)
        chunk = np.pad(mix[:, cs:ce], ((0, 0), (cs - start, end - ce)))
        res = run_segment(sess, chunk)[..., delta // 2:delta // 2 + chunk_len]
        out[..., offset:offset + chunk_len] += weight[:chunk_len] * res
        sum_w[offset:offset + chunk_len] += weight[:chunk_len]
    return out / sum_w * std + mean


def sdr(ref, est):
    return 10 * np.log10(np.sum(ref ** 2) / max(1e-20, np.sum((ref - est) ** 2)))


def main():
    p = argparse.ArgumentParser()
    p.add_argument("--onnx", required=True)
    p.add_argument("--audio", required=True)
    p.add_argument("--provider", default="cpu")
    p.add_argument("--seconds", type=float, default=0)
    p.add_argument("--save", default=None)
    a = p.parse_args()
    audio, sr = sf.read(a.audio, always_2d=True)
    assert sr == 44100, sr
    mix = audio.T.astype(np.float64)
    if a.seconds:
        mix = mix[:, :int(a.seconds * sr)]
    providers = ["DmlExecutionProvider", "CPUExecutionProvider"] if a.provider == "dml" else ["CPUExecutionProvider"]
    so = ort.SessionOptions()
    if a.provider == "dml":
        # A fusão de grafo do DirectML calcula esta rede errado (visto numa RTX 5060, ORT 1.24): desligada.
        so.enable_mem_pattern = False
        so.execution_mode = ort.ExecutionMode.ORT_SEQUENTIAL
        so.add_session_config_entry("ep.dml.disable_graph_fusion", "1")
    sess = ort.InferenceSession(a.onnx, so, providers=providers)
    t = time.time()
    mine = separate(sess, mix)
    print(f"ONNX ({a.provider}): {time.time() - t:.1f} s para {mix.shape[-1] / sr:.1f} s de áudio")

    import torch
    from demucs.apply import apply_model
    from demucs.pretrained import get_model
    bag = get_model("htdemucs")
    ref = torch.from_numpy(mix).float()
    r = ref.mean(0)
    x = (ref - r.mean()) / r.std()
    t = time.time()
    with torch.no_grad():
        official = apply_model(bag, x[None], shifts=0, split=True, overlap=OVERLAP, progress=False)[0]
    official = (official * r.std() + r.mean()).numpy()
    print(f"PyTorch: {time.time() - t:.1f} s")
    for i, name in enumerate(SOURCES):
        print(f"  {name:7s} SDR contra o PyTorch: {sdr(official[i], mine[i]):6.1f} dB")
    if a.save:
        for i, name in enumerate(SOURCES):
            sf.write(f"{a.save}_{name}.wav", mine[i].T, sr, subtype="FLOAT")


if __name__ == "__main__":
    main()
