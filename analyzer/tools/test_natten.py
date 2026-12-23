"""Confere natten_shim contra uma tradução literal (laços escalares) dos kernels de CPU da NATTEN 0.14.6:
natten_cpu_commons.h (get_window_start, get_pb_start) e natten{1d,2d}{qkrpb,av}_cpu_kernel.cpp (forward).
"""
import itertools

import torch

import natten_shim as shim


# --- tradução literal de natten_cpu_commons.h ---
def get_window_start(index, length, K, NS, dilation):
    if dilation <= 1:
        return max(index - NS, 0) + (index + NS >= length) * (length - index - NS - 1)
    ni = index - NS * dilation
    if ni < 0:
        return index % dilation
    if index + NS * dilation >= length:
        imodd = index % dilation
        a = int(length / dilation) * dilation
        b = length - a
        if imodd < b:
            return length - b + imodd - 2 * NS * dilation
        return a + imodd - K * dilation
    return ni


def get_pb_start(index, length, K, NS, dilation):
    if dilation <= 1:
        return NS + (index < NS) * (NS - index) + (index + NS >= length) * (length - index - 1 - NS)
    if index - NS * dilation < 0:
        return K - 1 - (index // dilation)
    if index + NS * dilation >= length:
        return (length - index - 1) // dilation
    return NS


# --- forward dos kernels, laço por laço ---
def ref1dqkrpb(q, k, rpb, K, d):
    B, H, L, D = q.shape
    NS = K // 2
    out = torch.empty(B, H, L, K, dtype=torch.float64)
    for b, h, i in itertools.product(range(B), range(H), range(L)):
        ni = get_window_start(i, L, K, NS, d)
        pi = get_pb_start(i, L, K, NS, d)
        for ki in range(K):
            out[b, h, i, ki] = rpb[h, pi + ki] + (q[b, h, i] * k[b, h, ni + ki * d]).sum()
    return out


def ref1dav(a, v, K, d):
    B, H, L, D = v.shape
    NS = K // 2
    out = torch.zeros(B, H, L, D, dtype=torch.float64)
    for b, h, i in itertools.product(range(B), range(H), range(L)):
        ni = get_window_start(i, L, K, NS, d)
        for kk, xi in enumerate(range(ni, ni + K * d, d)):
            out[b, h, i] += a[b, h, i, kk] * v[b, h, xi]
    return out


def ref2dqkrpb(q, k, rpb, K, d):
    B, H, X, Y, D = q.shape
    NS = K // 2
    out = torch.empty(B, H, X, Y, K * K, dtype=torch.float64)
    for b, h, i, j in itertools.product(range(B), range(H), range(X), range(Y)):
        ni, pi = get_window_start(i, X, K, NS, d), get_pb_start(i, X, K, NS, d)
        nj, pj = get_window_start(j, Y, K, NS, d), get_pb_start(j, Y, K, NS, d)
        for ki, kj in itertools.product(range(K), range(K)):
            out[b, h, i, j, ki * K + kj] = rpb[h, pi + ki, pj + kj] + \
                (q[b, h, i, j] * k[b, h, ki * d + ni, kj * d + nj]).sum()
    return out


def ref2dav(a, v, K, d):
    B, H, X, Y, D = v.shape
    NS = K // 2
    out = torch.zeros(B, H, X, Y, D, dtype=torch.float64)
    for b, h, i, j in itertools.product(range(B), range(H), range(X), range(Y)):
        ni, nj = get_window_start(i, X, K, NS, d), get_window_start(j, Y, K, NS, d)
        for ki, kj in itertools.product(range(K), range(K)):
            out[b, h, i, j] += a[b, h, i, j, ki * K + kj] * v[b, h, ni + ki * d, nj + kj * d]
    return out


def check(name, got, want):
    err = (got - want).abs().max().item()
    assert err < 1e-9, f"{name}: erro {err}"
    return err


def main():
    torch.manual_seed(0)
    worst = 0.0
    cases = 0
    K = 5
    # 1D: as dilatações do allin1 (1 a 2048) e comprimentos com e sem sobra (L % d), sempre L >= K*d.
    for d in [1, 2, 3, 4, 7, 8, 16, 17, 32, 64, 128, 256, 512, 1024, 2048]:
        for extra in [0, 1, 2, d // 2, d - 1, d + 3, 3 * d + 1]:
            L = K * d + extra
            if L > 12000:
                continue
            q, k, v = (torch.randn(1, 1, L, 3, dtype=torch.float64) for _ in range(3))
            rpb = torch.randn(1, 2 * K - 1, dtype=torch.float64)
            a = torch.randn(1, 1, L, K, dtype=torch.float64)
            if L <= 1200:  # laço escalar completo
                worst = max(worst, check(f"1d qk d={d} L={L}", shim.natten1dqkrpb(q, k, rpb, K, d), ref1dqkrpb(q, k, rpb, K, d)))
                worst = max(worst, check(f"1d av d={d} L={L}", shim.natten1dav(a, v, K, d), ref1dav(a, v, K, d)))
            else:  # longos: confere os índices de todas as posições (a conta é a mesma)
                for i in range(L):
                    want_n = [get_window_start(i, L, K, K // 2, d) + kk * d for kk in range(K)]
                    want_p = get_pb_start(i, L, K, K // 2, d)
                    n, p = shim._compute(L, K, d)
                    assert n[i].tolist() == want_n and p[i, 0].item() == want_p, (d, L, i)
                    break
                n, p = shim._compute(L, K, d)
                want_n = torch.tensor([[get_window_start(i, L, K, 2, d) + kk * d for kk in range(K)] for i in range(L)])
                want_p = torch.tensor([get_pb_start(i, L, K, 2, d) for i in range(L)])
                assert torch.equal(n, want_n) and torch.equal(p[:, 0], want_p), (d, L)
            cases += 1
    # 2D: o allin1 usa K=5, dilatação 1, altura 5 (4 instrumentos + 1 de preenchimento) e largura T.
    for X, Y in [(5, 5), (5, 6), (5, 9), (5, 40), (7, 11)]:
        q, k, v = (torch.randn(2, 2, X, Y, 3, dtype=torch.float64) for _ in range(3))
        rpb = torch.randn(2, 2 * K - 1, 2 * K - 1, dtype=torch.float64)
        a = torch.randn(2, 2, X, Y, K * K, dtype=torch.float64)
        worst = max(worst, check(f"2d qk {X}x{Y}", shim.natten2dqkrpb(q, k, rpb, K, 1), ref2dqkrpb(q, k, rpb, K, 1)))
        worst = max(worst, check(f"2d av {X}x{Y}", shim.natten2dav(a, v, K, 1), ref2dav(a, v, K, 1)))
        cases += 1
    print(f"OK: {cases} casos, maior diferença {worst:.2e}")


if __name__ == "__main__":
    main()
