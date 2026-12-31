"""Time one model file directly in onnxruntime on captured token ids.

usage: ortbench.py MODEL THREADS TOKENS.npz [OUT.npz] [--profile] [--opt key=value]...
Prints one JSON line; with --profile also the time per operator type.
"""
import collections
import json
import os
import resource
import sys
import time

import numpy as np
import onnxruntime as ort

args = [a for a in sys.argv[1:] if not a.startswith("--") and "=" not in a]
model, threads, tokens = args[0], int(args[1]), np.load(args[2])
so = ort.SessionOptions()
so.intra_op_num_threads, so.inter_op_num_threads = threads, 1
so.log_severity_level = 3
for a in sys.argv[1:]:
    if "=" in a:
        so.add_session_config_entry(*a.split("=", 1))
profile = "--profile" in sys.argv
if profile:
    so.enable_profiling, so.profile_file_prefix = True, f"/tmp/prof{os.getpid()}"
t = time.time()
s = ort.InferenceSession(model, so, providers=["CPUExecutionProvider"])
load = time.time() - t


def rss():
    return round(int(open("/proc/self/statm").read().split()[1]) * os.sysconf("SC_PAGE_SIZE") / 1e6)


loaded = rss()


def run(i):
    return s.run(["audio"], {"tokens": tokens[f"t{i}"][None], "style": tokens[f"s{i}"][None], "speed": np.ones(1, np.float32)})[0]


run(6)
wall, cpu = time.time(), time.process_time()
audio = [run(i) for i in range(int(tokens["n"]))]
wall, cpu = time.time() - wall, time.process_time() - cpu
sec = sum(len(a) for a in audio) / 24000
print(json.dumps({"model": os.path.basename(model), "threads": threads, "audio_s": round(sec, 1),
                  "times_real_time": round(sec / wall, 2), "cpu_s_per_audio_s": round(cpu / sec, 3),
                  "peak_mb": round(resource.getrusage(resource.RUSAGE_SELF).ru_maxrss / 1024),
                  "loaded_mb": loaded, "end_mb": rss(),
                  "load_s": round(load, 2), "file_mb": round(os.path.getsize(model) / 1e6), "ort": ort.__version__,
                  "bad_sentences": [i for i, a in enumerate(audio) if not np.isfinite(a).all()]}), flush=True)
if len(args) > 3:
    np.savez(args[3], *audio)
if profile:
    f = s.end_profiling()
    ev = json.load(open(f))
    os.remove(f)
    by, cnt, names = collections.Counter(), collections.Counter(), collections.Counter()
    for e in ev:
        if e.get("cat") == "Node" and e["name"].endswith("_kernel_time"):
            by[e["args"]["op_name"]] += e["dur"]
            cnt[e["args"]["op_name"]] += 1
            names[e["name"][:-12]] += e["dur"]
    tot = sum(by.values())  # includes one short warm-up sentence
    print(f"  kernels {tot / 1e6 / sec:.3f} s per audio s")
    for k, v in by.most_common(18):
        print(f"  {k:28s} {v / tot * 100:5.1f}%  {v / 1e3 / sec:8.2f} ms per audio s  x{cnt[k]}")
    if "--nodes" in sys.argv:
        for k, v in names.most_common(40):
            print(f"    {k:70s} {v / 1e3 / sec:8.2f}")
