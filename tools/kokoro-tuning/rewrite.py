"""Rewrite Kokoro-82M's vocoder graph so it does the same arithmetic with far fewer multiplications.

usage: rewrite.py SRC/model.onnx DST.onnx [--seed N]
Only standard ONNX operators come out, so any onnxruntime 1.24 build loads the result. What changes:
- the long dilated convolutions of the residual blocks become short fast FIR algorithms (bilinear.py)
  around MatMul, in time x channel order, where dilation is a free reshape;
- AdaIN and the Snake activation collapse to one Mul, one Add, one Sin and one Add.
"""
import argparse
import re

import numpy as np
import onnx
from onnx import TensorProto as TP, helper as h, numpy_helper as nh

import bilinear

G = "/decoder/generator"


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
        self.new, self.count, self.consts, self.contrib = [], 0, {}, False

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
    def __init__(self, gr, expand):
        self.gr, self.expand, self.zero = gr, expand, None
        self.style = gr.node(f"{G}/resblocks.0/adain1.0/fc/Gemm").input[0]
        self.shapes = {}

    def nbits(self, x, W, block=32):
        """x @ W with 8-bit weights scaled per block and x rounded to 8 bits row by row at run time."""
        g = self.gr
        k, n = W.shape
        nb = -(-k // block)
        w = np.zeros((n, nb * block))
        w[:, :k] = W.T
        w = w.reshape(n, nb, block)
        s = np.maximum(np.abs(w).max(2, keepdims=True) / 127, 1e-12)
        q = (np.clip(np.round(w / s), -127, 127) + 128).astype(np.uint8)
        g.contrib = True
        return g.op("MatMulNBits", x, g.const(q), g.const(s.reshape(-1), np.float32), domain="com.microsoft",
                    K=k, N=n, bits=8, block_size=block, accuracy_level=4)

    def length(self, x, axis=0):
        return self.gr.op("Slice", self.gr.op("Shape", x), self.gr.ints(axis), self.gr.ints(axis + 1))

    def framing(self, T, d, m, n):
        """Shape arithmetic shared by every layer with the same dilation and tile. T: output length."""
        key = (T, d, m, n)
        if key not in self.shapes:
            g = self.gr
            i = g.ints
            md = m * d
            k = g.op("Div", g.op("Add", T, i(md - 1)), i(md))  # tiles
            steps = g.op("Range", g.const(0, np.int64), g.op("Squeeze", k, i(0)), g.const(1, np.int64))
            steps = g.op("Mul", g.op("Unsqueeze", steps, i(1)), i(m))
            # one more input row per tile: the last padded row, which is always outside the signal
            rows = g.op("Add", g.op("Mul", k, i(m)), i(n - m))
            last = g.op("Expand", g.op("Unsqueeze", g.op("Sub", rows, i(1)), i(0)), g.op("Concat", k, i(1), axis=0))
            at = [g.op("Concat", g.op("Add", steps, g.const(np.arange(o, n, 2), np.int64)), last, axis=1) for o in (0, 1)]
            self.shapes[key] = g.op("Mul", rows, i(d)), at
        return self.shapes[key]

    def transformed(self, B, W, ci, co):
        """The two halves of B @ W as [products / 2, ci, co]: stored, or multiplied out on every call.

        Multiplying out costs a few per cent and saves the memory of the longer weights.
        """
        g = self.gr
        q, r = B.shape
        W = W.transpose(2, 1, 0).reshape(r, -1)
        if self.expand:
            return [g.const((b @ W).reshape(-1, ci, co), np.float32) for b in (B[:q // 2], B[q // 2:])]
        if self.zero is None:  # keeps the runtime from folding the product into a constant at load
            self.zero = g.op("Mul", "speed", g.const([0], np.float32))
        w = g.op("MatMul", g.op("Add", g.const(B, np.float32), self.zero), g.weight(W))
        return g.op("Split", g.op("Reshape", w, g.ints(-1, ci, co)), g.ints(q // 2, q // 2), n=2, axis=0)

    def conv(self, x, T, W, rate, d=1, left=None, pad=0.0, Tin=None):
        """x [Tin, C] -> [T, C'] with W [C', C, r], no bias.

        rate: steps a second. left: samples of padding before x. pad: value outside."""
        g = self.gr
        co, ci, r = W.shape
        left = (r - 1) // 2 * d if left is None else left
        m, n, q, _, (Ae, Ao, Ge, Go, B) = bilinear.best(r, ci, co, rate, 2 if self.expand else (r + 8) / 4, always=True)
        rows, at = self.framing(T, d, m, n)
        back = g.op("Sub", g.op("Sub", rows, Tin or T), g.ints(left))
        x = g.op("Pad", x, g.op("Concat", g.ints(left, 0), back, g.ints(0), axis=0), g.const(pad, np.float32))
        x = g.op("Reshape", x, g.ints(-1, d * ci))
        # the extra row carries pad, so the transform subtracts it exactly
        u, v = [g.op("MatMul", g.const(np.concatenate([A, -A.sum(1, keepdims=True)], 1), np.float32), g.op("Gather", x, i, axis=0))
                for A, i in zip((Ae, Ao), at)]  # [k, q/2, d*ci]
        h, p = q // 2, []
        for kind, w in zip(("Add", "Sub"), self.transformed(B, W, ci, co)):
            x = g.op("Reshape", g.op("Transpose", g.op(kind, u, v), perm=[1, 0, 2]), g.ints(h, -1, ci))
            p.append(g.op("MatMul", x, w))  # [q/2, k*d, co]
        y = []
        for kind, Gm in (("Add", Ge), ("Sub", Go)):
            x = g.op("Transpose", g.op("Reshape", g.op(kind, *p), g.ints(h, -1, d * co)), perm=[1, 0, 2])
            y.append(g.op("MatMul", g.const(Gm, np.float32), x))  # [k, m/2, d*co]
        x = g.op("Reshape", g.op("Concat", *y, axis=2), g.ints(-1, co))
        return g.op("Slice", x, g.ints(0), T, g.ints(0))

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
        y = g.op("Reshape", y, g.ints(-1, co))
        y = g.op("Slice", y, g.ints(p), g.ints(-p), g.ints(0))
        return g.op("Add", y, g.const(g.value(n.input[2]), np.float32))

    def generic(self, name, rate):
        """Replace one ordinary channels-first Conv, transposing around it."""
        g = self.gr
        n = g.node(name)
        W = g.value(n.input[1])
        if not bilinear.best(W.shape[2], W.shape[1], W.shape[0], rate, 2 if self.expand else 3):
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

    def attention(self):
        for n in self.gr.nodes:
            if n.op_type == "MatMul" and n.input[1] in self.gr.init and "bert" in n.name.lower() + n.input[1]:
                W = self.gr.value(n.input[1])
                if min(W.shape) >= 128:
                    self.gr.replace(n.output[0], self.nbits(n.input[0], W))

    def others(self):
        """Every other wide convolution: decoder, pitch and energy predictor, text encoder."""
        for n in list(self.gr.nodes):
            if n.op_type != "Conv" or not n.input[1] in self.gr.init or n.name.startswith(G):
                continue
            a = {k.name: h.get_attribute_value(k) for k in n.attribute}
            co, ci, k = self.gr.value(n.input[1]).shape
            if a.get("group", 1) == 1 and a["strides"] == [1] and a["dilations"] == [1] and k > 2 and min(co, ci) >= 64:
                doubled = re.search(r"decode.3|/(F0|N)\.[12]/", n.name)
                self.generic(n.name, 15 if "text_encoder" in n.name else 80 if doubled else 40)


def halve(graph):
    """Weights of 1024 values or more as fp16 with a Cast, which the runtime folds away while loading."""
    first = []
    for i, t in enumerate(graph.initializer):
        if t.data_type == TP.FLOAT and np.prod(t.dims) >= 1024:
            a = nh.to_array(t)
            if np.abs(a).max() < 6e4:
                name = t.name
                graph.initializer[i].CopyFrom(nh.from_array(a.astype(np.float16), name + "_half"))
                first.append(h.make_node("Cast", [name + "_half"], [name], name=name + "_widen", to=TP.FLOAT))
    nodes = list(graph.node)
    del graph.node[:]
    graph.node.extend(first + nodes)


def main():
    p = argparse.ArgumentParser()
    p.add_argument("src")
    p.add_argument("dst")
    p.add_argument("--seed", type=int, help="fix the noise, for comparisons")
    p.add_argument("--plain", action="store_true", help="only clean up (and seed)")
    p.add_argument("--expand", action="store_true", help="store transformed weights: larger file and memory, about 1%% faster")
    p.add_argument("--half", action="store_true", help="store weights in 16 bits, widened once at load: half the file")
    p.add_argument("--q8-bert", action="store_true", help="8-bit matrices in the text transformer")
    a = p.parse_args()
    g = Graph(onnx.load(a.src))
    if a.seed is not None:
        for i, n in enumerate(n for n in g.nodes if n.op_type.startswith("Random")):
            n.attribute.append(h.make_attribute("seed", float(a.seed + i)))
    if not a.plain:
        v = Vocoder(g, a.expand)
        v.generator()
        v.others()
        if a.q8_bert:
            v.attention()
    g.finish()
    if a.half:
        halve(g.g)
    if g.contrib:
        g.m.opset_import.append(h.make_opsetid("com.microsoft", 1))
    onnx.save(g.m, a.dst)


if __name__ == "__main__":
    main()
