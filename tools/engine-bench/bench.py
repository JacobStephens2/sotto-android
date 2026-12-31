"""Compare on-device voice engines on one machine, one engine and thread count per process.

usage: bench.py MODELS_DIR ENGINE THREADS [TEXTFILE] [OUT.wav]
Prints one JSON line: audio seconds, times real time, processor seconds per second of audio.
Every engine reads the same sentence-sized pieces, one at a time, as the app does.
"""
import glob
import json
import os
import re
import resource
import sys
import time

import numpy as np
import sherpa_onnx as so

HERE = os.path.dirname(os.path.abspath(__file__))
KITTEN = {
    "kitten-nano": "kitten-nano-en-v0_8-fp32",
    "kitten-micro": "kitten-micro-en-v0_8",
    "kitten-mini": "kitten-mini-en-v0_8",
}
SUPERTONIC = {
    "supertonic2": "sherpa-onnx-supertonic-tts-int8-2026-03-06",
    "supertonic3": "sherpa-onnx-supertonic-3-tts-int8-2026-05-11",
}


def engine(root, name, threads):
    base = name.split("@")[0]

    def f(folder, pattern):
        return sorted(glob.glob(f"{root}/{folder}/{pattern}"))[0]

    m = so.OfflineTtsModelConfig()
    m.num_threads = threads
    m.provider = "cpu"
    if base.startswith("kokoro"):
        d = "kokoro-multi-lang-v1_0" if base == "kokoro-fp32" else "kokoro-int8-multi-lang-v1_0"
        k = m.kokoro
        k.model, k.voices, k.tokens = f(d, "model*.onnx"), f(d, "voices.bin"), f(d, "tokens.txt")
        k.data_dir, k.lexicon = f(d, "espeak-ng-data"), f(d, "lexicon-us-en.txt")
    elif base in KITTEN:
        d, k = KITTEN[base], m.kitten
        k.model, k.voices, k.tokens = f(d, "*.onnx"), f(d, "voices.bin"), f(d, "tokens.txt")
        k.data_dir = f(d, "espeak-ng-data")
    else:
        d, k = SUPERTONIC[base], m.supertonic
        k.duration_predictor, k.text_encoder = f(d, "duration_predictor*"), f(d, "text_encoder*")
        k.vector_estimator, k.vocoder = f(d, "vector_estimator*"), f(d, "vocoder*")
        k.tts_json, k.unicode_indexer = f(d, "tts.json"), f(d, "unicode_indexer.bin")
        k.voice_style = f(d, "voice.bin")
    c = so.OfflineTtsConfig(model=m)
    c.max_num_sentences = 1
    if not c.validate():
        sys.exit(f"bad config for {name}")
    return so.OfflineTts(c)


def speak(tts, name, text, sid):
    base, _, steps = name.partition("@")
    g = so.GenerationConfig()
    g.sid, g.speed = sid, 1.0
    if base in SUPERTONIC:
        g.num_steps = int(steps or 5)
        g.extra = {"lang": "en"}
    return tts.generate(text, g)


def pieces(text, limit=400):
    out, cur = [], ""
    for s in re.split(r"(?<=[.!?])\s+", " ".join(text.split())):
        if cur and len(cur) + len(s) >= limit:
            out.append(cur)
            cur = ""
        cur = f"{cur} {s}".strip()
    return out + [cur]


def main():
    root, name, threads = sys.argv[1], sys.argv[2], int(sys.argv[3])
    path = sys.argv[4] if len(sys.argv) > 4 else f"{HERE}/page.txt"
    sid = int(os.environ.get("SID", 3 if name.startswith("kokoro") else 0))
    tts = engine(root, name, threads)
    speak(tts, name, "Warm up.", sid)
    wall, cpu, audio = time.time(), time.process_time(), []
    for p in pieces(open(path, encoding="utf-8").read()):
        a = speak(tts, name, p, sid)
        audio.append(np.asarray(a.samples, np.float32))
    wall, cpu = time.time() - wall, time.process_time() - cpu
    x = np.concatenate(audio)
    seconds = len(x) / tts.sample_rate
    if len(sys.argv) > 5:
        import soundfile

        soundfile.write(sys.argv[5], np.clip(x, -1, 1), tts.sample_rate)
    print(json.dumps({
        "engine": name, "threads": threads, "audio_s": round(seconds, 1),
        "times_real_time": round(seconds / wall, 2), "cpu_s_per_audio_s": round(cpu / seconds, 3),
        "memory_mb": round(resource.getrusage(resource.RUSAGE_SELF).ru_maxrss / 1024),
        "runtime": so.__version__ if hasattr(so, "__version__") else "",
    }), flush=True)


if __name__ == "__main__":
    main()
