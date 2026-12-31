"""Record the exact token ids, style row and speed sherpa-onnx feeds Kokoro for a text.

usage: capture.py KOKORO_DIR TEXTFILE SID OUT.npz
A stub model that returns its own inputs as audio stands in for the real one.
"""
import os
import re
import sys
import tempfile

import numpy as np
import onnx
import sherpa_onnx as so
from onnx import TensorProto as T, helper as h

d, text, sid, out = sys.argv[1], sys.argv[2], int(sys.argv[3]), sys.argv[4]
real = onnx.load([f"{d}/{n}" for n in ("model.onnx", "model.int8.onnx") if os.path.exists(f"{d}/{n}")][0])
g = h.make_graph(
    [h.make_node("Cast", ["tokens"], ["t"], to=1), h.make_node("Reshape", ["t", "m1"], ["t1"]),
     h.make_node("Reshape", ["style", "m1"], ["s1"]), h.make_node("Concat", ["mark", "s1", "speed", "t1"], ["c"], axis=0),
     h.make_node("Mul", ["c", "k"], ["audio"])],
    "stub",
    [h.make_tensor_value_info("tokens", T.INT64, [1, None]), h.make_tensor_value_info("style", T.FLOAT, [1, 256]),
     h.make_tensor_value_info("speed", T.FLOAT, [1])],
    [h.make_tensor_value_info("audio", T.FLOAT, [None])],
    [h.make_tensor("mark", T.FLOAT, [1], [-512]), h.make_tensor("m1", T.INT64, [1], [-1]), h.make_tensor("k", T.FLOAT, [1], [1 / 1024])])
stub = h.make_model(g, opset_imports=[h.make_opsetid("", 14)], ir_version=7)
for p in real.metadata_props:
    q = stub.metadata_props.add()
    q.key, q.value = p.key, p.value


def pieces(text, limit=400):
    o, cur = [], ""
    for s in re.split(r"(?<=[.!?])\s+", " ".join(text.split())):
        if cur and len(cur) + len(s) >= limit:
            o.append(cur)
            cur = ""
        cur = f"{cur} {s}".strip()
    return o + [cur]


with tempfile.TemporaryDirectory() as t:
    onnx.save(stub, f"{t}/stub.onnx")
    m = so.OfflineTtsModelConfig()
    k = m.kokoro
    k.model, k.voices, k.tokens = f"{t}/stub.onnx", f"{d}/voices.bin", f"{d}/tokens.txt"
    k.data_dir, k.lexicon = f"{d}/espeak-ng-data", f"{d}/lexicon-us-en.txt"
    c = so.OfflineTtsConfig(model=m)
    c.max_num_sentences = 1
    c.silence_scale = 1.0
    tts = so.OfflineTts(c)
    res, n = {}, 0
    for p in pieces(open(text, encoding="utf-8").read()):
        a = np.asarray(tts.generate(p, sid=sid, speed=1.0).samples, np.float64) * 1024
        # one model call per sentence: each starts with the mark, 256 style values and the speed
        at = [i for i in np.flatnonzero(a == -512)] + [len(a)]
        for i, j in zip(at, at[1:]):
            res[f"s{n}"], res[f"t{n}"] = a[i + 1:i + 257].astype(np.float32), np.round(a[i + 258:j]).astype(np.int64)
            print(n, len(res[f"t{n}"]), res[f"t{n}"][:6], res[f"t{n}"][-3:], float(a[i + 257]))
            n += 1
np.savez(out, n=n, **res)
