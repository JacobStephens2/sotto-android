"""Rewrite Kokoro-82M's full-precision graph so it needs far fewer multiplications and repeats bit for bit.

usage: rewrite.py SRC/model.onnx DST.onnx   (tools/fetch-kokoro-fast.sh runs it)

Only standard ONNX operators come out, so any onnxruntime 1.24 build loads the result. What changes:
- the long dilated convolutions of the residual blocks become short fast FIR algorithms (bilinear.py)
  around MatMul, in time x channel order, where dilation is a free reshape;
- AdaIN and the Snake activation collapse to one Mul, one Add, one Sin and one Add;
- the vocoder's random noise becomes a stored table, so the same tokens always give the same samples;
- the vocoder's and energy predictor's weights are stored in 16 bits, and the large ones are widened only while in use.

The text encoders, BERT, and the duration and pitch predictors keep their exact arithmetic and 32-bit weights: with the
noise off, rounding there moved the sound by 0.44 dB (log-mel) from the original, and rounding in the vocoder by 0.003 dB.
"""
import math
import re
import sys

import numpy as np
import onnx
from onnx import TensorProto as TP, helper as h, numpy_helper as nh

import bilinear

G = "/decoder/generator"
PARTS = 4
NOISE = 10 * 24000  # samples before the stored noise repeats, longer than most sentences


class Graph:
    def __init__(self, model):
        self.m, self.g = model, model.graph
        self.init = {i.name: i for i in self.g.initializer}
        self.nodes, alias, outs = [], {}, {o.name for o in self.g.output}
        for n in self.g.node:
            for i, x in enumerate(n.input):
                n.input[i] = alias.get(x, x)
            if n.op_type == "Identity" and n.output[0] not in outs:
                alias[n.output[0]] = n.input[0]
            elif n.op_type == "Constant" and n.attribute[0].name == "value":
                t = n.attribute[0].t
                t.name = n.output[0]
                self.init[t.name] = t
            else:
                self.nodes.append(n)
        self.alias = alias
        for n in self.nodes:  # names used inside subgraphs
            for a in n.attribute:
                for sg in [a.g] if a.type == 5 else a.graphs:
                    self._sub(sg, alias)
        self.new, self.count, self.consts, self.shapes, self.zero = [], 0, {}, {}, None

    def _sub(self, sg, alias):
        for n in sg.node:
            for i, x in enumerate(n.input):
                n.input[i] = alias.get(x, x)
            for a in n.attribute:
                if a.type == 5:
                    self._sub(a.g, alias)
        for o in sg.output:
            if o.name in alias:
                n = sg.node.add()
                n.op_type = "Identity"
                n.input.append(alias[o.name])
                n.output.append(o.name)

    def node(self, name):
        return next(n for n in self.nodes if n.name == name)

    def value(self, name):
        return nh.to_array(self.init[name])

    def const(self, a, dt=None):
        a = np.asarray(a, dt) if dt else np.asarray(a)
        key = (a.dtype.str, a.shape, a.tobytes()) if a.size < 4096 else None
        if key in self.consts:
            return self.consts[key]
        name = f"kt_c{len(self.init)}"
        self.init[name] = nh.from_array(np.ascontiguousarray(a), name)
        if key:
            self.consts[key] = name
        return name

    def weight(self, a):
        return self.const(a, np.float32)

    def late(self, a):
        """A weight widened from 16 bits on every call, so that it takes no more memory than its file between calls."""
        a = np.asarray(a, np.float16)
        return self.op("Cast", self.shaped(self.const(a), *a.shape), to=TP.FLOAT)

    def shaped(self, x, *shape):
        """Reshape to a shape that is only known at run time, as its length comes from a graph input.

        So nothing is computed once and kept while loading, and the runtime does not know the rank of what
        follows. It then skips a search through every freed buffer that takes seconds in a graph of this size.
        """
        if shape not in self.shapes:
            if self.zero is None:
                self.zero = self.op("Cast", self.op("Mul", "speed", self.weight([0])), to=TP.INT64)
            end = self.op("Add", self.ints(len(shape)), self.zero)
            self.shapes[shape] = self.op("Slice", self.ints(*shape), self.ints(0), end, self.ints(0))
        return self.op("Reshape", x, self.shapes[shape])

    def ints(self, *v):
        return self.const(np.array(v, np.int64))

    def op(self, kind, *inputs, n=1, **attrs):
        self.count += 1
        outs = [f"kt_{self.count}_{kind}" + (f"_{i}" if i else "") for i in range(n)]
        self.new.append(h.make_node(kind, list(inputs), outs, name=f"kt_{self.count}_{kind}", **attrs))
        return outs[0] if n == 1 else outs

    def replace(self, old, new):
        for n in self.nodes:
            for i, x in enumerate(n.input):
                if x == old:
                    n.input[i] = new

    def finish(self):
        """Merge the new nodes, drop dead ones, sort."""
        nodes = self.nodes + self.new
        made = {o: n for n in nodes for o in n.output}

        def needs(n):
            r = list(n.input)
            for a in n.attribute:
                if a.type == 5:
                    for s in a.g.node:
                        r += needs(s)
                    r += [o.name for o in a.g.output]
            return r

        order, state = [], {}
        stack = [(made[o.name], False) for o in reversed(self.g.output)]
        while stack:
            n, done = stack.pop()
            k = n.output[0]
            if done:
                if state.get(k) != 2:
                    state[k] = 2
                    order.append(n)
                continue
            if state.get(k):
                continue
            state[k] = 1
            stack.append((n, True))
            for x in needs(n):
                if x in made and not state.get(made[x].output[0]):
                    stack.append((made[x], False))
        used = {x for n in order for x in needs(n)}
        del self.g.node[:], self.g.initializer[:], self.g.value_info[:]
        self.g.node.extend(order)
        self.g.initializer.extend(v for k, v in self.init.items() if k in used)


class Vocoder:
    def __init__(self, gr):
        self.gr = gr
        self.style = gr.node(f"{G}/resblocks.0/adain1.0/fc/Gemm").input[0]
        self.shapes = {}

    def length(self, x, axis=0):
        return self.gr.op("Slice", self.gr.op("Shape", x), self.gr.ints(axis), self.gr.ints(axis + 1))

    def framing(self, T, d, m, n, parts):
        """Shape arithmetic shared by every layer with the same dilation and tile. T: output length.

        Returns the padded length and the even and odd input rows of the tiles in each part."""
        key = (T, d, m, n, parts)
        if key not in self.shapes:
            g = self.gr
            i = g.ints
            each = g.op("Div", g.op("Add", T, i(m * d * parts - 1)), i(m * d * parts))  # tiles in a part
            k = g.op("Mul", each, i(parts))
            steps = g.op("Range", g.const(0, np.int64), g.op("Squeeze", k, i(0)), g.const(1, np.int64))
            steps = g.op("Mul", g.op("Unsqueeze", steps, i(1)), i(m))
            # one more input row per tile: the last padded row, which is always outside the signal
            rows = g.op("Add", g.op("Mul", k, i(m)), i(n - m))
            last = g.op("Expand", g.op("Unsqueeze", g.op("Sub", rows, i(1)), i(0)), g.op("Concat", k, i(1), axis=0))
            at = [g.op("Concat", g.op("Add", steps, g.const(np.arange(o, n, 2), np.int64)), last, axis=1) for o in (0, 1)]
            if parts > 1:
                cuts = [g.op("Mul", each, i(p)) for p in range(parts + 1)]
                at = [[g.op("Slice", a, lo, hi, i(0)) for a in at] for lo, hi in zip(cuts, cuts[1:])]
            else:
                at = [at]
            self.shapes[key] = g.op("Mul", rows, i(d)), at
        return self.shapes[key]

    def transformed(self, B, W, ci, co):
        """The two halves of B @ W as [products / 2, ci, co].

        Multiplied out on every call: that costs a few per cent and saves the memory of the longer weights.
        """
        g = self.gr
        q, r = B.shape
        w = g.late(W.transpose(2, 1, 0).reshape(r, -1))
        return [g.shaped(g.op("MatMul", g.const(b, np.float32), w), -1, ci, co) for b in (B[:q // 2], B[q // 2:])]

    def conv(self, x, T, W, rate, d=1, left=None, pad=0.0, Tin=None):
        """x [Tin, C] -> [T, C'] with W [C', C, r], no bias.

        rate: steps a second. left: samples of padding before x. pad: value outside."""
        g = self.gr
        co, ci, r = W.shape
        left = (r - 1) // 2 * d if left is None else left
        m, n, _, (Ae, Ao, Ge, Go, B) = bilinear.best(r, ci, co, rate, (r + 8) / 4, always=True)
        # the last stage is long enough to set the peak memory, so it runs a part at a time
        rows, at = self.framing(T, d, m, n, PARTS if rate == 4800 else 1)
        back = g.op("Sub", g.op("Sub", rows, Tin or T), g.ints(left))
        x = g.op("Pad", x, g.op("Concat", g.ints(left, 0), back, g.ints(0), axis=0), g.const(pad, np.float32))
        x = g.shaped(x, -1, d * ci)
        ws = self.transformed(B, W, ci, co)
        x = g.op("Concat", *[self.tiles(x, a, d, ci, co, ws, Ae, Ao, Ge, Go) for a in at], axis=0)
        return g.op("Slice", g.shaped(x, -1, co), g.ints(0), T, g.ints(0))

    def tiles(self, x, at, d, ci, co, ws, Ae, Ao, Ge, Go):
        """The output of the tiles whose even and odd input rows are listed in at: [k, m, d * co]."""
        g = self.gr
        h, p = len(Ae), []
        # the extra row carries pad, so the transform subtracts it exactly
        u, v = [g.op("MatMul", g.const(np.concatenate([A, -A.sum(1, keepdims=True)], 1), np.float32),
                     g.op("Gather", x, i, axis=0))
                for A, i in zip((Ae, Ao), at)]
        for kind, w in zip(("Add", "Sub"), ws):
            y = g.op("Transpose", g.op(kind, u, v), perm=[1, 0, 2])
            p.append(g.op("MatMul", g.shaped(y, h, -1, ci), w))
        y = []
        for kind, Gm in (("Add", Ge), ("Sub", Go)):
            z = g.shaped(g.op(kind, *p), h, -1, d * co)
            z = g.op("Transpose", z, perm=[1, 0, 2])
            y.append(g.op("MatMul", g.const(Gm, np.float32), z))
        return g.shaped(g.op("Concat", *y, axis=2), -1, 2 * len(Ge), d * co)

    def upsample(self, x, name, rate, scale=1.0):
        """x [T, C] -> [T * s, C'] for a ConvTranspose with kernel 2 s: a two-tap filter with s * C' outputs."""
        g = self.gr
        n = g.node(name)
        W, a = g.value(n.input[1]) * scale, {k.name: h.get_attribute_value(k) for k in n.attribute}
        s, p, (ci, co, k) = a["strides"][0], a["pads"][0], W.shape
        assert k == 2 * s and a["pads"] == [p, p] and not a.get("output_padding", [0])[0]
        W2 = np.stack([W[:, :, s:], W[:, :, :s], 0 * W[:, :, :s]], -1).transpose(2, 1, 0, 3).reshape(s * co, ci, 3)
        Tin = self.length(x)
        y = self.conv(x, g.op("Add", Tin, g.ints(1)), W2, rate, left=1, Tin=Tin)
        y = g.shaped(y, -1, co)
        y = g.op("Slice", y, g.ints(p), g.ints(-p), g.ints(0))
        return g.op("Add", y, g.const(g.value(n.input[2]), np.float32))

    def generic(self, name, rate):
        """Replace one ordinary channels-first Conv, transposing around it."""
        g = self.gr
        n = g.node(name)
        W = g.value(n.input[1])
        if not bilinear.best(W.shape[2], W.shape[1], W.shape[0], rate, 3):
            return
        x = g.op("Transpose", g.op("Squeeze", n.input[0], g.ints(0)), perm=[1, 0])
        x = self.conv(x, self.length(n.input[0], 2), W, rate)
        if len(n.input) > 2:
            x = g.op("Add", x, g.const(g.value(n.input[2]), np.float32))
        g.replace(n.output[0], g.op("Unsqueeze", g.op("Transpose", x, perm=[1, 0]), g.ints(0)))

    def affine(self, x, fc, alpha):
        """AdaIN then Snake. Returns v with snake(adain(x)) = (v + 1 + pi/2) / (2 alpha)."""
        g = self.gr
        n = g.node(f"{fc}/fc/Gemm")
        W, b = g.value(n.input[1]).astype(np.float64), g.value(n.input[2]).astype(np.float64)
        c = W.shape[0] // 2
        two = 2 * alpha.reshape(-1).astype(np.float64)
        # style -> [gamma + 1, beta], both scaled by 2 alpha, beta also shifted by -pi/2
        W = np.concatenate([W[:c] * two[:, None], W[c:] * two[:, None]])
        b = np.concatenate([(b[:c] + 1) * two, b[c:] * two - np.pi / 2])
        s = g.op("Gemm", self.style, g.const(W, np.float32), g.const(b, np.float32), transB=1)
        ga, be = g.op("Split", s, g.ints(c, c), n=2, axis=1)
        mu = g.op("ReduceMean", x, axes=[0], keepdims=1)
        sq = g.op("ReduceMean", g.op("Mul", x, x), axes=[0], keepdims=1)
        var = g.op("Max", g.op("Sub", sq, g.op("Mul", mu, mu)), g.const(0, np.float32))
        a = g.op("Div", ga, g.op("Sqrt", g.op("Add", var, g.const(1e-5, np.float32))))
        off = g.op("Sub", be, g.op("Mul", mu, a))
        w = g.op("Add", g.op("Mul", x, a), off)
        return g.op("Add", w, g.op("Sin", w))

    def resblock(self, x, T, base, rate):
        """x [T, C] in, same out."""
        g = self.gr
        c0, bias = 1 + np.pi / 2, 0
        for i in range(3):
            y = x
            for j in (1, 2):
                n = g.node(f"{base}/convs{j}.{i}/Conv")
                W = g.value(n.input[1]).astype(np.float64)
                d = [a.ints[0] for a in n.attribute if a.name == "dilations"][0]
                mul = [k for k in g.nodes if k.name.startswith(base + "/Mul") and f"{base}/adain{j}.{i}/Add_2_output_0" in k.input]
                alpha = next(g.value(v) for k in mul for v in k.input if v in g.init)
                y = self.affine(y, f"{base}/adain{j}.{i}", alpha)
                W = W / (2 * alpha.reshape(1, -1, 1).astype(np.float64))
                y = self.conv(y, T, W, rate, d, pad=-c0)
            # later normalisations remove the biases, the final sum does not
            bias = bias + g.value(n.input[2])
            x = g.op("Add", x, y)
        return x, bias

    def generator(self):
        g = self.gr
        i0 = g.ints(0)
        x = g.node(f"{G}/ups.0/ConvTranspose").input[0]
        x = g.op("Transpose", g.op("Squeeze", x, i0), perm=[1, 0])
        for s in (0, 1):
            # the mean of three blocks: a leaky ReLU passes the factor 1/3 on to the next weights
            x = self.upsample(x, f"{G}/ups.{s}/ConvTranspose", (80, 800)[s], 1 / 3 if s else 1)
            rate = (800, 4800)[s]
            if s:
                x = g.op("Pad", x, g.ints(1, 0, 0, 0), mode="reflect")
            nz = g.op("Transpose", g.op("Squeeze", g.node(f"{G}/noise_convs.{s}/Conv").output[0], i0), perm=[1, 0])
            T = self.length(nz)
            nz, nbias = self.resblock(nz, T, f"{G}/noise_res.{s}", rate)
            x = g.op("Add", x, nz)
            outs = [self.resblock(x, T, f"{G}/resblocks.{b}", rate) for b in range(3 * s, 3 * s + 3)]
            x = g.op("Add", g.op("Add", outs[0][0], outs[1][0]), outs[2][0])
            x = g.op("Add", x, g.const(sum(o[1] for o in outs) + 3 * nbias, np.float32))
            slope = next(k for k in g.nodes if k.op_type == "LeakyRelu" and k.input[0] == f"{G}/Div_{s + 1}_output_0").attribute[0].f
            x = g.op("LeakyRelu", x, alpha=slope)
        n = g.node(f"{G}/conv_post/Conv")
        x = self.conv(x, T, g.value(n.input[1]) / 3, rate)
        x = g.op("Add", x, g.const(g.value(n.input[2]), np.float32))
        g.replace(n.output[0], g.op("Unsqueeze", g.op("Transpose", x, perm=[1, 0]), i0))

    def others(self):
        """The other wide convolutions whose rounding is harmless: decoder and energy predictor."""
        for n in list(self.gr.nodes):
            if n.op_type != "Conv" or not n.input[1] in self.gr.init or n.name.startswith(G):
                continue
            a = {k.name: h.get_attribute_value(k) for k in n.attribute}
            co, ci, k = self.gr.value(n.input[1]).shape
            if a.get("group", 1) == 1 and a["strides"] == [1] and a["dilations"] == [1] and k > 2 and min(co, ci) >= 64:
                if exact(n.name):
                    continue
                self.generic(n.name, 80 if re.search(r"decode.3|/N\.[12]/", n.name) else 40)


def exact(node):
    """Is this a node of the original graph whose rounding can be heard in timing or pitch?"""
    return not node.startswith(("/decoder/", "/N.", "/N_proj/"))


def halve(graph, keep):
    """Weights of 1024 values or more, except those in keep, as fp16 with a Cast. The runtime folds it away while loading."""
    first = []
    for i, t in enumerate(graph.initializer):
        if t.data_type == TP.FLOAT and np.prod(t.dims) >= 1024 and t.name not in keep:
            a = nh.to_array(t)
            if np.abs(a).max() < 6e4:
                name = t.name
                graph.initializer[i].CopyFrom(nh.from_array(a.astype(np.float16), name + "_half"))
                first.append(h.make_node("Cast", [name + "_half"], [name], name=name + "_widen", to=TP.FLOAT))
    nodes = list(graph.node)
    del graph.node[:]
    graph.node.extend(first + nodes)


def fix_noise(g):
    """Replace both random operators by stored numbers from the same distributions.

    A seed would not do: the runtime's generator moves on from one call to the next. The harmonics each got
    their own normal noise and were then summed with weights w, which is one normal noise of size |w|.
    """
    rng = np.random.default_rng(82)
    src = f"{G}/m_source/"
    phase = next(n for n in g.nodes if n.op_type == "RandomUniformLike")
    linear = g.node(src + "l_linear/MatMul")
    w = g.value(linear.input[1])
    g.replace(phase.output[0], g.weight(rng.random((1, len(w)))))
    size, _ = g.node(src + "l_sin_gen/Mul_13").input  # [1, samples, 1]
    harmonics, _ = g.node(src + "l_sin_gen/Add_5").input
    T = g.op("Slice", g.op("Shape", size), g.ints(1), g.ints(2))
    times = g.op("Div", g.op("Add", T, g.ints(NOISE - 1)), g.ints(NOISE))
    table = g.op("Tile", g.weight(rng.standard_normal(NOISE) * math.sqrt(math.fsum(w.astype(np.float64).ravel() ** 2))), times)
    noise = g.shaped(g.op("Slice", table, g.ints(0), T), 1, -1, 1)
    out = linear.output[0]
    linear.input[0] = harmonics
    linear.output[0] = out + "_quiet"
    g.replace(out, g.op("Add", linear.output[0], g.op("Mul", size, noise)))


def main():
    src, dst = sys.argv[1:]
    g = Graph(onnx.load(src))
    keep = {x for n in g.nodes if exact(n.name) for x in n.input if x in g.init}
    fix_noise(g)
    v = Vocoder(g)
    v.generator()
    v.others()
    for n in g.nodes:  # the other large weights that are used once a call
        if n.op_type == "Conv" and not exact(n.name):
            for i, x in enumerate(n.input):
                if x in g.init and np.prod(g.init[x].dims) >= 1 << 18:
                    n.input[i] = g.late(g.value(x))
    g.finish()
    assert not any(n.op_type.startswith("Random") for n in g.g.node)
    halve(g.g, keep)
    onnx.save(g.m, dst)


if __name__ == "__main__":
    main()
