"""Sentences side by side: one loaded model, several callers, each with its own few threads.

usage: parallel.py MODELS_DIR CALLERS THREADS [TEXTFILE]
Same text and pieces as tools/engine-bench/bench.py, whose engine() it uses.
"""
import json
import os
import resource
import sys
import time
from concurrent.futures import ThreadPoolExecutor

sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "engine-bench"))
import bench  # noqa: E402

root, callers, threads = sys.argv[1], int(sys.argv[2]), int(sys.argv[3])
path = sys.argv[4] if len(sys.argv) > 4 else f"{bench.HERE}/page.txt"
tts = bench.engine(root, "kokoro-fp32", threads)
text = [s.strip() + "." for s in open(path, encoding="utf-8").read().replace("\n", " ").split(".") if s.strip()] * 2
with ThreadPoolExecutor(callers) as pool:
    list(pool.map(lambda s: bench.speak(tts, "kokoro-fp32", s, 3), ["Warm up."] * callers))
    wall, cpu = time.time(), time.process_time()
    audio = sum(len(a.samples) for a in pool.map(lambda s: bench.speak(tts, "kokoro-fp32", s, 3), text)) / tts.sample_rate
    wall, cpu = time.time() - wall, time.process_time() - cpu
print(json.dumps({"callers": callers, "threads_each": threads, "audio_s": round(audio, 1), "times_real_time": round(audio / wall, 2),
                  "cpu_s_per_audio_s": round(cpu / audio, 3),
                  "memory_mb": round(resource.getrusage(resource.RUSAGE_SELF).ru_maxrss / 1024)}), flush=True)
