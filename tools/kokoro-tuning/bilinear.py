"""Short fast algorithms for FIR filters: y = G @ ((A @ x) * (B @ w)).

y[j] = sum_i w[i] x[j + i] for j < m, i < r, from N = m + r - 1 inputs.
Transposed Toom-Cook: polynomial products evaluated at real points and at complex
pairs on the unit circle (three real products each), which keeps rounding error small.
"""
import functools

import numpy as np


def make(m, r, real, angles):
    """real: finite real points; one more at infinity is implied. angles: complex pairs."""
    n = m + r - 1
    if len(real) + 1 + 2 * len(angles) != n:
        raise ValueError("wrong number of points")

    def ev(k):
        rows = [np.power(float(p), np.arange(k)) for p in real]
        rows.append(np.eye(k)[-1])
        for t in angles:
            z = np.exp(1j * t * np.arange(k))
            rows += [z.real, z.imag]
        return np.array(rows)

    # E, F evaluate the two factors in products form, R recombines products into evaluations of g*h
    q = len(real) + 1
    np_ = q + 3 * len(angles)
    S, R = np.zeros((np_, n)), np.zeros((n, np_))
    S[:q, :q] = R[:q, :q] = np.eye(q)
    for i in range(len(angles)):
        a, b, p = q + 2 * i, q + 2 * i + 1, q + 3 * i
        S[p, a] = S[p + 1, b] = S[p + 2, a] = S[p + 2, b] = 1
        R[a, p], R[a, p + 1] = 1, -1
        R[b, p + 2], R[b, p], R[b, p + 1] = 1, -1, -1
    C = np.linalg.inv(ev(n)) @ R
    E, F = S @ ev(m), S @ ev(r)
    A, G, B = C.T, E.T, F
    s = np.sqrt(np.abs(A).max(1) / np.abs(G).max(0))
    A, G = A / s[:, None], G * s[None]
    t = np.abs(A).max(1)
    return A / t[:, None], G, B * t[:, None]


def error(alg, dt=np.float32, c=16):
    A, G, B = alg
    g = np.random.default_rng(0)
    x, w = g.standard_normal((A.shape[1], c, 200)), g.standard_normal((B.shape[1], c))
    n, r, m = A.shape[1], B.shape[1], G.shape[0]
    y = np.array([sum((w[i, :, None] * x[j + i]).sum(0) for i in range(r)) for j in range(m)])
    X = np.einsum("pn,nct->pct", A.astype(dt), x.astype(dt)).astype(dt)
    P = np.einsum("pct,pc->pt", X, (B @ w).astype(dt)).astype(dt)
    return float(np.sqrt(((np.einsum("mp,pt->mt", G.astype(dt), P) - y) ** 2).mean() / (y ** 2).mean()))


@functools.lru_cache(None)
def table(r, limit, dt="float32"):
    """Every algorithm for an r-tap filter whose rounding error stays under limit."""
    out = []
    for extra in ((0,), (0, 1, -1), (0, 1, -1, .5, -.5), (0, 1, -1, 2, -2, .5, -.5)):
        for k in range(0, 22):
            n = len(extra) + 1 + 2 * k
            m = n - r + 1
            if m < 2 or n > 40:
                continue
            # evenly spread pairs, leaving out +-1 when they are real points
            if len(extra) > 1:
                angles = tuple(np.pi * (i + 1) / (k + 1) for i in range(k))
            else:
                angles = tuple(np.pi * (i + .5) / k for i in range(k))
            alg = make(m, r, extra, angles)
            e = error(alg, np.dtype(dt).type)
            if e < limit:
                out.append((m, n, alg[0].shape[0], e, alg))
    return out


def best(r, ci, co, rate, per_byte, limit=1e-5, always=False):
    """Cheapest for a ci -> co layer at rate steps a second; a byte of weights costs per_byte multiply-adds a second."""
    def cost(t):
        m, n, q = t[:3]
        return rate * ((ci * co + ci * n) * q / m + co * q) + per_byte * 4 * q * ci * co
    t = min(table(r, limit), key=cost)
    return t if always or cost(t) < rate * ci * co * r + per_byte * 4 * r * ci * co else None


if __name__ == "__main__":
    for r in (2, 3, 5, 7, 11):
        for t in table(r, 1e-5):
            print("taps", r, "outputs", t[0], "inputs", t[1], "products", t[2], f"per output {t[2] / t[0]:.2f} rounding {t[3]:.1e}")
