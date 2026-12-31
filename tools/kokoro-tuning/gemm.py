"""How fast the runtime's own MatMul is here, in billions of multiply-adds per second."""
import os
import time

import numpy as np
import onnx
import onnxruntime as ort
from onnx import helper as h, numpy_helper as nh

for dt, name in ((np.float32, "fp32"), (np.float16, "fp16")):
    for threads in (1, 4):
        for n, k, m, b in ((1000, 128, 128, 48), (1000, 256, 256, 24), (47, 32, 100000, 0)):
            e = onnx.TensorProto.FLOAT if dt == np.float32 else onnx.TensorProto.FLOAT16
            r = np.random.default_rng(0)
            W = r.standard_normal(([b] if b else []) + [k, m]).astype(dt)
            x = r.standard_normal(([b] if b else []) + [n, k]).astype(dt)
            if b:
                g = h.make_graph([h.make_node("MatMul", ["x", "w"], ["y"])], "g",
                                 [h.make_tensor_value_info("x", e, x.shape)], [h.make_tensor_value_info("y", e, None)], [nh.from_array(W, "w")])
                feed = {"x": x}
            else:
                g = h.make_graph([h.make_node("MatMul", ["w", "x"], ["y"])], "g",
                                 [h.make_tensor_value_info("x", e, W.shape)], [h.make_tensor_value_info("y", e, None)], [nh.from_array(x, "w")])
                feed = {"x": W}
            o = ort.SessionOptions()
            o.intra_op_num_threads = threads
            try:
                s = ort.InferenceSession(h.make_model(g, opset_imports=[h.make_opsetid("", 14)], ir_version=7).SerializeToString(), o)
                s.run(None, feed)
                t, c, z = time.time(), time.process_time(), 0
                while time.time() - t < 1:
                    s.run(None, feed)
                    z += 1
                t, c = time.time() - t, time.process_time() - c
                macs = z * n * k * m * max(b, 1) / 1e9
                print(f"{name} threads {threads} [{b}x{n}x{k}]x{m}: {macs / t:.1f} G/s, {macs / c:.1f} G per cpu s", flush=True)
            except Exception as err:
                print(name, "failed", str(err)[:200])
