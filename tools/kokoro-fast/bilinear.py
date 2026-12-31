"""Short fast algorithms for FIR filters: y = G @ ((A @ x) * (B @ w)).

y[j] = sum_i w[i] x[j + i] for j < m, i < r, from n = m + r - 1 inputs with q products.
Transposed Toom-Cook: polynomial products evaluated at a few real points (one product each) and
at complex pairs on the unit circle (three real products each), which keeps rounding error small.
Points come in pairs z, -z, so A and G split into even and odd halves:
  u = Ae @ x[0::2], v = Ao @ x[1::2], products of u + v and u - v,
  y[0::2] = Ge @ (p + p'), y[1::2] = Go @ (p - p').
"""
import functools

import numpy as np
from mpmath import mp

# Worked out in 50 digits and rounded once, so that every machine builds the same model, byte for byte.
# In double precision the result depends on the linear algebra library's choice of kernels.
mp.dps = 50


def _evaluate(k, real, angles):
    rows = [[p ** i for i in range(k)] for p in real]
    for t in angles:
        rows += [[mp.cos(t * i) for i in range(k)], [mp.sin(t * i) for i in range(k)]]
    return mp.matrix(rows)


def _double(m):
    return np.array([[float(x) for x in row] for row in m.tolist()])


def make(r, real, angles):
    """real: positive points p, used as p and -p. angles in (0, pi/2), used as t and pi - t."""
    pts = [s * p for s in (1, -1) for p in real]
    ang = list(angles) + [mp.pi - t for t in angles]
    n = len(pts) + 2 * len(ang)
    m = n - r + 1
    nr, na = len(real), len(angles)
    h = nr + 3 * na
    # S: products from evaluations. R: evaluations of the product polynomial from the products.
    S, R = np.zeros((2 * h, n)), np.zeros((n, 2 * h))
    for i in range(2 * nr):
        row = i % nr + (h if i >= nr else 0)
        S[row, i] = R[i, row] = 1
    for i in range(2 * na):
        a = 2 * nr + 2 * i
        b, far = a + 1, i >= na
        p = nr + 3 * (i % na) + (h if far else 0)
        s = -1 if far else 1  # the partner of a + b is a - b
        S[p, a] = S[p + 1, b] = S[p + 2, a] = 1
        S[p + 2, b] = s
        R[a, p], R[a, p + 1] = 1, -1
        R[b, p + 2], R[b, p], R[b, p + 1] = s, -s, -s
    S = mp.matrix(S.tolist())
    A = _double((mp.inverse(_evaluate(n, pts, ang)) * mp.matrix(R.tolist())).T)
    G, B = _double((S * _evaluate(m, pts, ang)).T), _double(S * _evaluate(r, pts, ang))
    # normalise, moving every factor into B
    s = np.abs(A).max(1)
    A, B = A / s[:, None], B * s[:, None]
    s = np.abs(G).max(0)
    G, B = G / s, B * s[:, None]
    alt_n, alt_m = (-1.0) ** np.arange(n), (-1.0) ** np.arange(m)
    for i in range(h):
        s = np.sign((A[i] * A[h + i] * alt_n).sum())
        A[h + i] *= s
        B[h + i] *= s
        s = np.sign((G[:, i] * G[:, h + i] * alt_m).sum())
        G[:, h + i] *= s
        B[h + i] *= s
    assert np.abs(A[h:] - A[:h] * alt_n).max() < 1e-9 and np.abs(G[:, h:] - G[:, :h] * alt_m[:, None]).max() < 1e-9
    return A[:h, 0::2], A[:h, 1::2], G[0::2, :h], G[1::2, :h], B


def error(alg, c=16):
    """Relative rounding error in single precision."""
    Ae, Ao, Ge, Go, B = [a.astype(np.float32) for a in alg]
    r, n, m = B.shape[1], 2 * Ae.shape[1], 2 * Ge.shape[0]
    g = np.random.default_rng(0)
    x, w = g.standard_normal((n, c, 200)), g.standard_normal((r, c))
    y = np.array([sum((w[i, :, None] * x[j + i]).sum(0) for i in range(r)) for j in range(m)])
    x, w = x.astype(np.float32), B @ w.astype(np.float32)
    u, v = np.einsum("pn,nct->pct", Ae, x[0::2]), np.einsum("pn,nct->pct", Ao, x[1::2])
    h = len(Ae)
    p, q = np.einsum("pct,pc->pt", u + v, w[:h]), np.einsum("pct,pc->pt", u - v, w[h:])
    z = np.empty_like(y)
    z[0::2], z[1::2] = Ge @ (p + q), Go @ (p - q)
    return float(np.sqrt(((z - y) ** 2).mean() / (y ** 2).mean()))


# Point sets found by a numeric search for the least rounding: (real, complex, spacing, growth, gap) per filter length.
POINTS = {
    3: ((3, 0, 1.2321, 1.1751, -1.0438),
        (4, 0, 0.4959, 3.1561, -3.6789),
        (5, 0, 0.2052, 6.8447, -5.8091),
        (6, 0, 0.1640, 6.7618, 1.6001)),
    5: ((4, 0, 0.5218, 2.9497, 3.0081),
        (5, 0, 0.2077, 6.9500, -9.4267),
        (6, 0, 0.1858, 5.8967, -3.1117)),
    7: ((5, 0, 0.2189, 6.3904, -19.4230),
        (6, 0, 0.1896, 5.7563, -2.8509),
        (6, 4, 0.1346, 3.4412, 1.7677),
        (7, 1, 0.1243, 5.8128, 1.6285)),
    11: ((5, 7, 0.2494, 0.8210, 1.9672),
        (6, 1, 0.1249, 7.5642, 1.5163),
        (6, 4, 0.1427, 3.1452, 1.6601),
        (7, 2, 0.1623, 2.8891, 2.0896)),
}


def points(real, pairs, spacing, growth, gap):
    spacing, growth, gap = mp.mpf(str(spacing)), mp.mpf(str(growth)), mp.mpf(str(gap))
    odd = real % 2
    v = []
    for i in range(real // 2):
        e = i + (mp.mpf(1) if odd else mp.mpf(1) / 2)
        v.append((mp.mpf("1.02") + abs(spacing)) ** (e * (1 + growth * e / real)))
    first = abs(gap) + mp.mpf("0.3")
    step = mp.pi / (2 * pairs - 1 + 2 * first) if pairs else 0
    return ([mp.mpf(1)] if odd else []) + v + [1 / x for x in v], [step * (first + i) for i in range(pairs)]


@functools.lru_cache(None)
def table(r):
    out = []
    for p in POINTS[r]:
        alg = make(r, *points(*p))
        Ae, Ao, Ge, Go, B = alg
        out.append((2 * len(Ge), 2 * Ae.shape[1], len(B), alg))
    return out


def best(r, ci, co, rate, weights, always=False):
    """Cheapest algorithm for a ci -> co layer at rate steps a second, in multiply-adds a second.

    weights: what one transformed weight costs, in multiply-adds a second.
    """
    def cost(t):
        m, n, q = t[:3]
        return rate * ((ci * co + ci * n / 2) * q / m + co * q / 2 + 15 * (ci + co)) + weights * q * ci * co
    t = min(table(r), key=cost)
    return t if always or cost(t) < rate * ci * co * r else None


if __name__ == "__main__":
    for r in POINTS:
        for m, n, q, a in table(r):
            print(f"{r:2d} taps: {m:2d} outputs from {n:2d} inputs with {q:2d} products, {q / m:.2f} per output, rounding {error(a):.1e}")
