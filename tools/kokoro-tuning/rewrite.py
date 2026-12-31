"""Rewrite Kokoro-82M's vocoder graph so it does the same arithmetic with far fewer multiplications.

usage: rewrite.py SRC/model.onnx DST.onnx [--fp16] [--seed N]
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
        self.nodes, alias = [], {}
        for n in self.g.node:
            for i, x in enumerate(n.input):
                n.input[i] = alias.get(x, x)
            if n.op_type == "Identity":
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
        self.new, self.count, self.consts = [], 0, {}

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
    def __init__(self, gr, fp16=False, limit=1e-5, wide=0.0):
        self.gr, self.fp16, self.limit, self.wide = gr, fp16, limit, wide
        self.style = gr.node(f"{G}/resblocks.0/adain1.0/fc/Gemm").input[0]
        self.shapes = {}

    def framing(self, T, d, m, n, r):
        """Shape arithmetic shared by every layer with the same dilation and tile."""
        key = (T, d, m, n, r)
        if key not in self.shapes:
            g, p = self.gr, (r - 1) // 2
            i = g.ints
            md = m * d
            k = g.op("Div", g.op("Add", T, i(md - 1)), i(md))  # tiles
            total = g.op("Mul", k, i(md))
            back = g.op("Add", g.op("Sub", total, T), i(p * d))
            pads = g.op("Concat", i(p * d, 0), back, i(0), axis=0)
            steps = g.op("Range", g.const(0, np.int64), g.op("Squeeze", k, i(0)), g.const(1, np.int64))
            at = g.op("Add", g.op("Mul", g.op("Unsqueeze", steps, i(1)), i(m)), g.const(np.arange(n), np.int64))
            # one more input row per tile: the last padded row, which is always outside the signal
            last = g.op("Sub", g.op("Shape", g.op("ConstantOfShape", g.op("Add", g.op("Mul", k, i(m)), i(r - 1)))), i(1))
            at = g.op("Concat", at, g.op("Expand", g.op("Unsqueeze", last, i(0)), g.op("Concat", k, i(1), axis=0)), axis=1)
            self.shapes[key] = k, pads, at
        return self.shapes[key]

    def conv(self, x, T, W, d, pad):
        """x [T, C] -> [T, C'] with W [C', C, r], same length, without bias. pad: value outside."""
        g = self.gr
        co, ci, r = W.shape
        _, m, n, q, _, err, (A, Gm, B) = bilinear.best(r, ci, self.limit, "float32", self.wide)
        k, pads, at = self.framing(T, d, m, n, r)
        f = np.float16 if self.fp16 else np.float32
        # snake(y) = (v - pad) / (2 alpha): the extra row carries pad, so A subtracts it exactly
        A = np.concatenate([A, -A.sum(1, keepdims=True)], 1)
        x = g.op("Pad", x, pads, g.const(pad, np.float32))
        x = g.op("Reshape", x, g.ints(-1, d * ci))
        x = g.op("Gather", x, at, axis=0)  # [k, n + 1, d*ci]
        if self.fp16:
            x = g.op("Cast", x, to=TP.FLOAT16)
        x = g.op("MatMul", g.const(A, f), x)  # [k, q, d*ci]
        x = g.op("Transpose", x, perm=[1, 0, 2])
        x = g.op("Reshape", x, g.ints(q, -1, ci))
        # flip-free: ONNX Conv is already a correlation
        w = np.einsum("pr,ocr->pco", B, W.astype(np.float64))
        x = g.op("MatMul", x, g.const(w, f))  # [q, k*d, co]
        x = g.op("Reshape", x, g.ints(q, -1, d * co))
        x = g.op("Transpose", x, perm=[1, 0, 2])
        x = g.op("MatMul", g.const(Gm, f), x)  # [k, m, d*co]
        if self.fp16:
            x = g.op("Cast", x, to=TP.FLOAT)
        x = g.op("Reshape", x, g.ints(-1, co))
        return g.op("Slice", x, g.ints(0), T, g.ints(0))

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

    def resblock(self, x, T, base):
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
                y = self.conv(y, T, W, d, -c0)
            # later normalisations remove the biases, the final sum does not
            bias = bias + g.value(n.input[2])
            x = g.op("Add", x, y)
        return x, bias

    def stage(self, blocks, noise_in, noise_block, up_add, out_div, tail):
        """One upsampling stage: noise branch, sum with the upsampled signal, mean of three blocks."""
        g = self.gr
        add = g.node(up_add)
        nb = noise_block + "/"
        ups = [x for x in add.input if nb not in x][0]
        i0 = g.ints(0)
        nz = g.op("Transpose", g.op("Squeeze", noise_in, i0), perm=[1, 0])
        T = g.op("Slice", g.op("Shape", nz), g.ints(0), g.ints(1))
        nz, nbias = self.resblock(nz, T, noise_block)
        x = g.op("Transpose", g.op("Squeeze", ups, i0), perm=[1, 0])
        x = g.op("Add", x, nz)  # nbias is constant over time: carried to the end
        outs = [self.resblock(x, T, b) for b in blocks]
        s = g.op("Add", g.op("Add", outs[0][0], outs[1][0]), outs[2][0])
        s = g.op("Add", s, g.const(sum(o[1] for o in outs) + 3 * nbias, np.float32))
        s = g.op("Unsqueeze", g.op("Transpose", s, perm=[1, 0]), i0)
        g.replace(g.node(out_div).input[0], s)


def main():
    p = argparse.ArgumentParser()
    p.add_argument("src")
    p.add_argument("dst")
    p.add_argument("--fp16", action="store_true")
    p.add_argument("--seed", type=int, help="fix the noise, for comparisons")
    p.add_argument("--plain", action="store_true", help="only clean up (and seed)")
    a = p.parse_args()
    g = Graph(onnx.load(a.src))
    if a.seed is not None:
        for i, n in enumerate(n for n in g.nodes if n.op_type.startswith("Random")):
            n.attribute.append(h.make_attribute("seed", float(a.seed + i)))
    if not a.plain:
        v = Vocoder(g, a.fp16)
        v.stage([f"{G}/resblocks.{i}" for i in (0, 1, 2)], g.node(f"{G}/noise_convs.0/Conv").output[0], f"{G}/noise_res.0",
                f"{G}/Add_3", f"{G}/Div_1", None)
        v.stage([f"{G}/resblocks.{i}" for i in (3, 4, 5)], g.node(f"{G}/noise_convs.1/Conv").output[0], f"{G}/noise_res.1",
                f"{G}/Add_6", f"{G}/Div_2", None)
    g.finish()
    onnx.save(g.m, a.dst)


if __name__ == "__main__":
    main()
