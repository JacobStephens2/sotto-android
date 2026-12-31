"""How fast the runtime multiplies matrices here in each number format, in billions of multiply-adds per second."""
import time

import numpy as np
import onnx
import onnxruntime as ort
from onnx import TensorProto as TP, helper as h, numpy_helper as nh

r = np.random.default_rng(0)
N, C = 4096, 128


def bench(name, nodes, inits, x, out, macs, entries=()):
    g = h.make_graph(nodes, "g", [h.make_tensor_value_info("x", h.np_dtype_to_tensor_dtype(x.dtype), x.shape)],
                     [h.make_tensor_value_info("y", out, None)], inits)
    m = h.make_model(g, opset_imports=[h.make_opsetid("", 17), h.make_opsetid("com.microsoft", 1)], ir_version=8)
    for threads in (1, 4):
        o = ort.SessionOptions()
        o.intra_op_num_threads = threads
        for k, v in entries:
            o.add_session_config_entry(k, v)
        try:
            s = ort.InferenceSession(m.SerializeToString(), o)
            ref = s.run(None, {"x": x})[0]
            t, c, z = time.time(), time.process_time(), 0
            while time.time() - t < .7:
                s.run(None, {"x": x})
                z += 1
            t, c = time.time() - t, time.process_time() - c
            print(f"{name:34s} threads {threads}: {z * macs / t / 1e9:6.1f} G/s {z * macs / c / 1e9:6.1f} G per cpu s", ref.shape, flush=True)
        except Exception as e:
            print(name, "failed", str(e)[:160])


W = r.standard_normal((C, C)).astype(np.float32)
x = r.standard_normal((N, C)).astype(np.float32)
macs = N * C * C
bench("fp32 MatMul 2d", [h.make_node("MatMul", ["x", "w"], ["y"])], [nh.from_array(W, "w")], x, TP.FLOAT, macs)
bench("fp32 MatMul 2d bf16 fastmath", [h.make_node("MatMul", ["x", "w"], ["y"])], [nh.from_array(W, "w")], x, TP.FLOAT, macs,
      [("mlas.enable_gemm_fastmath_arm64_bfloat16", "1")])
W3 = np.stack([W] * 16)
x3 = r.standard_normal((16, N // 16, C)).astype(np.float32)
bench("fp32 MatMul 16 batches", [h.make_node("MatMul", ["x", "w"], ["y"])], [nh.from_array(W3, "w")], x3, TP.FLOAT, macs)
bench("fp32 MatMul 16 b bf16 fastmath", [h.make_node("MatMul", ["x", "w"], ["y"])], [nh.from_array(W3, "w")], x3, TP.FLOAT, macs,
      [("mlas.enable_gemm_fastmath_arm64_bfloat16", "1")])
f = np.float16
bench("fp16 Gemm", [h.make_node("Gemm", ["x", "w"], ["y"])], [nh.from_array(W.astype(f), "w")], x.astype(f), TP.FLOAT16, macs)
bench("fp16 MatMul 2d", [h.make_node("MatMul", ["x", "w"], ["y"])], [nh.from_array(W.astype(f), "w")], x.astype(f), TP.FLOAT16, macs)
bench("fp16 Conv 1x1", [h.make_node("Conv", ["x", "w"], ["y"])], [nh.from_array(W.T.astype(f)[:, :, None, None], "w")],
      x.T.astype(f)[None, :, :, None], TP.FLOAT16, macs)
bench("fp32 Conv 1x1", [h.make_node("Conv", ["x", "w"], ["y"])], [nh.from_array(W.T[:, :, None, None], "w")],
      x.T[None, :, :, None], TP.FLOAT, macs)
Wg = np.concatenate([W.T] * 4)[:, :, None, None]
bench("fp16 Conv 1x1 4 groups", [h.make_node("Conv", ["x", "w"], ["y"], group=4)], [nh.from_array(Wg.astype(f), "w")],
      np.concatenate([x.T] * 4).astype(f)[None, :, :, None], TP.FLOAT16, macs * 4)
for dt, lab in ((np.uint8, "u8"), (np.int8, "s8")):
    q = np.clip(np.round(W / 4 * 127), -127, 127).astype(np.int8)
    q = q if dt == np.int8 else (q.astype(np.int16) + 128).astype(np.uint8)
    bench(f"DynamicQuantizeMatMul {lab}", [h.make_node("DynamicQuantizeMatMul", ["x", "w", "s", "z"], ["y"], domain="com.microsoft")],
          [nh.from_array(q, "w"), nh.from_array(np.float32(4 / 127), "s"), nh.from_array(np.array(0 if dt == np.int8 else 128, dt), "z")], x, TP.FLOAT, macs)
for bits in (4, 8):
    for blk in (32, 128):
        for acc in (1, 4):
            nb = C // blk
            B = r.integers(0, 256, (C, nb, blk * bits // 8)).astype(np.uint8)
            S = np.full((C * nb,), .01, np.float32)
            bench(f"MatMulNBits {bits} bit block {blk} acc {acc}", [h.make_node("MatMulNBits", ["x", "w", "s"], ["y"], domain="com.microsoft",
                  K=C, N=C, bits=bits, block_size=blk, accuracy_level=acc)], [nh.from_array(B, "w"), nh.from_array(S, "s")], x, TP.FLOAT, macs)
