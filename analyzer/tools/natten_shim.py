"""Substituto da NATTEN 0.14 (natten1dqkrpb, natten1dav, natten2dqkrpb, natten2dav) em PyTorch puro, exportável para
ONNX (só gather, matmul e aritmética de índices), com comprimento dinâmico.

As vizinhanças seguem exatamente o kernel de CPU da NATTEN 0.14.6 (csrc/cpu/natten_cpu_commons.h): get_window_start
e get_pb_start, inclusive as bordas com dilatação. A conferência está em test_natten.py, contra uma tradução literal
desses kernels (laços escalares).

No 1D, cada vizinhança é um único gather (index_select). Na exportação (share_indices), os índices
dependem só do comprimento do eixo, do kernel e da dilatação: são calculados uma vez e reaproveitados por todas as
camadas e pelos 8 modelos do ensemble, em vez de repetidos a cada chamada (o que deixava o grafo com 84 mil nós).
"""
import sys
import types

import torch


def _window_start(i: torch.Tensor, length: torch.Tensor, kernel: int, dilation: int) -> torch.Tensor:
    ns = kernel // 2
    if dilation <= 1:
        return torch.clamp(i - ns, min=0) + (i + ns >= length).long() * (length - i - ns - 1)
    ni = i - ns * dilation
    imodd = i % dilation
    a = (length // dilation) * dilation
    b = length - a
    end = torch.where(imodd < b, length - b + imodd - 2 * ns * dilation, a + imodd - kernel * dilation)
    return torch.where(ni < 0, imodd, torch.where(i + ns * dilation >= length, end, ni))


def _pb_start(i: torch.Tensor, length: torch.Tensor, kernel: int, dilation: int) -> torch.Tensor:
    ns = kernel // 2
    if dilation <= 1:
        return ns + (i < ns).long() * (ns - i) + (i + ns >= length).long() * (length - i - 1 - ns)
    start = kernel - 1 - torch.div(i, dilation, rounding_mode="floor")
    end = torch.div(length - i - 1, dilation, rounding_mode="floor")
    return torch.where(i - ns * dilation < 0, start, torch.where(i + ns * dilation >= length, end, torch.full_like(i, ns)))


def _compute(length, kernel: int, dilation: int):
    """(vizinhos [L, K], início do viés + k [L, K]) para um eixo de comprimento length (int ou tensor escalar)."""
    if not isinstance(length, torch.Tensor):
        length = torch.tensor(length)
    i = torch.arange(length)
    k = torch.arange(kernel)
    nbr = _window_start(i, length, kernel, dilation)[:, None] + k[None, :] * dilation
    pb = _pb_start(i, length, kernel, dilation)[:, None] + k[None, :]
    return nbr, pb


# Exportação: comprimentos dos eixos (por nome) e índices já calculados. None fora da exportação.
_shared = None


def share_indices(lengths: dict) -> None:
    """Liga o reaproveitamento de índices. lengths: nome do eixo -> comprimento (tensor do grafo ou int)."""
    global _shared
    _shared = {"lengths": lengths, "axes": None, "cache": {}}


def stop_sharing() -> None:
    global _shared
    _shared = None


def set_axes(*names) -> None:
    """Na exportação, diz quais eixos (nomes de share_indices) valem para as próximas atenções."""
    if _shared is not None:
        _shared["axes"] = names


def _cached(key, make):
    if _shared is None:
        return make()
    if key not in _shared["cache"]:
        _shared["cache"][key] = make()
    return _shared["cache"][key]


def _axis_length(x: torch.Tensor, dim: int, axis: int):
    return x.shape[dim] if _shared is None else _shared["lengths"][_shared["axes"][axis]]


def _gather(x: torch.Tensor, dim: int, index: torch.Tensor, sizes: tuple) -> torch.Tensor:
    """x indexado no eixo dim pelos valores de index; o eixo vira sizes (index.numel() elementos)."""
    return x.index_select(dim, index.reshape(-1)).unflatten(dim, sizes)


def _1d(x: torch.Tensor, kernel: int, dilation: int):
    length = _axis_length(x, 2, 0)
    key = ("1d", None if _shared is None else _shared["axes"][0], kernel, dilation)
    return _cached(key, lambda: _compute(length, kernel, dilation))


def natten1dqkrpb(query, key, rpb, kernel_size, dilation):
    # query, key: [B, H, L, D]; rpb: [H, 2K-1] -> [B, H, L, K]
    nbr, pb = _1d(query, kernel_size, dilation)
    keys = _gather(key, 2, nbr, (key.shape[2], kernel_size))                       # [B, H, L, K, D]
    attn = (query.unsqueeze(3) * keys).sum(-1)                           # [B, H, L, K]
    return attn + _gather(rpb, 1, pb, (query.shape[2], kernel_size)).unsqueeze(0)    # rpb[:, pb]: [H, L, K]


def natten1dav(attn, value, kernel_size, dilation):
    # attn: [B, H, L, K]; value: [B, H, L, D] -> [B, H, L, D]
    nbr, _ = _1d(value, kernel_size, dilation)
    return (attn.unsqueeze(-1) * _gather(value, 2, nbr, (value.shape[2], kernel_size))).sum(3)


def _2d(x: torch.Tensor, kernel: int, dilation: int):
    """Vizinhos e viés por eixo: (nx [X, K], px [X, K]), (ny [Y, K], py [Y, K])."""
    x_len, y_len = _axis_length(x, 2, 0), _axis_length(x, 3, 1)
    key = None if _shared is None else _shared["axes"]
    return (_cached(("2dx", key, kernel, dilation), lambda: _compute(x_len, kernel, dilation)),
            _cached(("2dy", key, kernel, dilation), lambda: _compute(y_len, kernel, dilation)))


# No 2D, indexação avançada (como antes): achatar o plano X*Y e usar index_select fazia a exportação congelar o T do
# exemplo no reshape do contexto do allin1.
def natten2dqkrpb(query, key, rpb, kernel_size, dilation):
    # query, key: [B, H, X, Y, D]; rpb: [H, 2K-1, 2K-1] -> [B, H, X, Y, K*K] (ki maior, kj menor)
    (nx, px), (ny, py) = _2d(query, kernel_size, dilation)
    keys = key[:, :, nx[:, None, :, None], ny[None, :, None, :]]          # [B, H, X, Y, K, K, D]
    attn = (query[:, :, :, :, None, None, :] * keys).sum(-1)              # [B, H, X, Y, K, K]
    bias = rpb[:, px[:, None, :, None], py[None, :, None, :]]             # [H, X, Y, K, K]
    attn = attn + bias.unsqueeze(0)
    return attn.flatten(-2)


def natten2dav(attn, value, kernel_size, dilation):
    # attn: [B, H, X, Y, K*K]; value: [B, H, X, Y, D] -> [B, H, X, Y, D]
    (nx, _), (ny, _) = _2d(value, kernel_size, dilation)
    vals = value[:, :, nx[:, None, :, None], ny[None, :, None, :]]        # [B, H, X, Y, K, K, D]
    a = attn.unflatten(-1, (kernel_size, kernel_size))
    return (a.unsqueeze(-1) * vals).sum((4, 5))


def install() -> None:
    """Registra este módulo como natten.functional, para o allin1 importar sem a NATTEN."""
    pkg = types.ModuleType("natten")
    functional = types.ModuleType("natten.functional")
    for name in ("natten1dqkrpb", "natten1dav", "natten2dqkrpb", "natten2dav"):
        setattr(functional, name, globals()[name])
    pkg.functional = functional
    sys.modules["natten"] = pkg
    sys.modules["natten.functional"] = functional
