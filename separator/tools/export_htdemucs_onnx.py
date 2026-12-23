"""Exporta a rede do HT-Demucs v4 para ONNX, sem a STFT/iSTFT (que ficam no C++ do separador).

Uso (no ambiente com torch + demucs):
    python export_htdemucs_onnx.py --model htdemucs --out htdemucs.onnx
    python export_htdemucs_onnx.py --model htdemucs_ft --out-dir modelos/   # 4 especialistas

Entradas do ONNX (tamanho fixo: um trecho de treino, 7,8 s a 44,1 kHz):
    mix  float32 [1, 2, 343980]          áudio estéreo do trecho
    spec float32 [1, 4, 2048, 336]       STFT do trecho, real/imag como canais (L.re, L.im, R.re, R.im)
Saídas:
    spec_out float32 [1, 4, 4, 2048, 336]  espectro de cada fonte (drums, bass, other, vocals), já sem a normalização
    wave_out float32 [1, 4, 2, 343980]     ramo do tempo de cada fonte, já sem a normalização
O separador soma wave_out + iSTFT(spec_out) para cada fonte.
"""
import argparse
import os

import torch
from torch import nn
from einops import rearrange
from demucs.pretrained import get_model


class HTDemucsCore(nn.Module):
    """O forward do HTDemucs (demucs 4.x) do ponto em que a STFT já existe até antes da iSTFT."""

    def __init__(self, m):
        super().__init__()
        self.m = m

    def forward(self, mix, mag):
        m = self.m
        x = mag
        B, C, Fq, T = x.shape
        mean = x.mean(dim=(1, 2, 3), keepdim=True)
        std = x.std(dim=(1, 2, 3), keepdim=True)
        x = (x - mean) / (1e-5 + std)
        xt = mix
        meant = xt.mean(dim=(1, 2), keepdim=True)
        stdt = xt.std(dim=(1, 2), keepdim=True)
        xt = (xt - meant) / (1e-5 + stdt)

        saved, saved_t, lengths, lengths_t = [], [], [], []
        for idx, encode in enumerate(m.encoder):
            lengths.append(x.shape[-1])
            inject = None
            if idx < len(m.tencoder):
                lengths_t.append(xt.shape[-1])
                tenc = m.tencoder[idx]
                xt = tenc(xt)
                if not tenc.empty:
                    saved_t.append(xt)
                else:
                    inject = xt
            x = encode(x, inject)
            if idx == 0 and m.freq_emb is not None:
                frs = torch.arange(x.shape[-2], device=x.device)
                emb = m.freq_emb(frs).t()[None, :, :, None].expand_as(x)
                x = x + m.freq_emb_scale * emb
            saved.append(x)
        if m.crosstransformer:
            if m.bottom_channels:
                b, c, f, t = x.shape
                x = rearrange(x, "b c f t-> b c (f t)")
                x = m.channel_upsampler(x)
                x = rearrange(x, "b c (f t)-> b c f t", f=f)
                xt = m.channel_upsampler_t(xt)
            x, xt = m.crosstransformer(x, xt)
            if m.bottom_channels:
                x = rearrange(x, "b c f t-> b c (f t)")
                x = m.channel_downsampler(x)
                x = rearrange(x, "b c (f t)-> b c f t", f=f)
                xt = m.channel_downsampler_t(xt)
        for idx, decode in enumerate(m.decoder):
            skip = saved.pop(-1)
            x, pre = decode(x, skip, lengths.pop(-1))
            offset = m.depth - len(m.tdecoder)
            if idx >= offset:
                tdec = m.tdecoder[idx - offset]
                length_t = lengths_t.pop(-1)
                if tdec.empty:
                    pre = pre[:, :, 0]
                    xt, _ = tdec(pre, None, length_t)
                else:
                    skip = saved_t.pop(-1)
                    xt, _ = tdec(xt, skip, length_t)
        S = len(m.sources)
        x = x.view(B, S, -1, Fq, T)
        x = x * std[:, None] + mean[:, None]
        xt = xt.view(B, S, -1, mix.shape[-1])
        xt = xt * stdt[:, None] + meant[:, None]
        return x, xt


def segment_length(m):
    return int(m.segment * m.samplerate)


def export(m, path):
    m.eval()
    length = segment_length(m)
    frames = (length + m.hop_length - 1) // m.hop_length
    mix = torch.randn(1, 2, length) * 0.1
    spec = torch.randn(1, 4, m.nfft // 2, frames) * 0.1
    core = HTDemucsCore(m).eval()
    # O atalho interno do MultiheadAttention (aten::_native_multi_head_attention) não existe no ONNX;
    # sem ele o PyTorch usa as operações comuns, com o mesmo resultado.
    torch.backends.mha.set_fastpath_enabled(False)
    with torch.no_grad():
        torch.onnx.export(core, (mix, spec), path, input_names=["mix", "spec"],
                          output_names=["spec_out", "wave_out"], opset_version=17, dynamo=False)
    print("OK", path, length, frames)


def main():
    p = argparse.ArgumentParser()
    p.add_argument("--model", default="htdemucs")
    p.add_argument("--out", default=None)
    p.add_argument("--out-dir", default=".")
    a = p.parse_args()
    bag = get_model(a.model)
    if len(bag.models) == 1:
        export(bag.models[0], a.out or os.path.join(a.out_dir, a.model + ".onnx"))
    else:
        # htdemucs_ft: um modelo por fonte; o peso diz de qual modelo vem cada fonte.
        for i, sub in enumerate(bag.models):
            export(sub, os.path.join(a.out_dir, f"{a.model}_{i}.onnx"))
        print("weights", bag.weights)


if __name__ == "__main__":
    main()
