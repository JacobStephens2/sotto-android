"""Check a Kokoro model file through sherpa-onnx, the way the app runs it.

check.py repeat DATA MODEL TEXT THREADS [plain]   does the same chunk give the same samples? Also speed and memory.
check.py sound DATA MODEL TEXT REFERENCE          is MODEL as close to REFERENCE as REFERENCE is to itself?

DATA: a folder with voices.bin, tokens.txt and the rest. plain: silence the graph's random operators first,
to show whether they alone make a model differ from call to call. Needs numpy and sherpa_onnx (onnx for plain).
"""
import hashlib
import json
import os
import re
import sys
import tempfile
import time

import numpy as np
import sherpa_onnx


def load(data, model, threads, silence=0.2):  # 0.2: the app's setting, sherpa-onnx's default
    c = sherpa_onnx.OfflineTtsConfig()
    k = c.model.kokoro
    k.model, k.voices, k.tokens = model, f"{data}/voices.bin", f"{data}/tokens.txt"
    k.data_dir, k.dict_dir = f"{data}/espeak-ng-data", f"{data}/dict"
    k.lexicon = f"{data}/lexicon-us-en.txt,{data}/lexicon-zh.txt"
    c.model.num_threads, c.silence_scale = threads, silence
    tts = sherpa_onnx.OfflineTts(c)
    return lambda text: np.asarray(tts.generate(text, sid=3, speed=1.0).samples, np.float32)  # 3: af_heart


def chunks(path, limit=300):
    out = [""]
    for s in re.split(r"(?<=[.!?])\s+", " ".join(open(path, encoding="utf-8").read().split())):
        if out[-1] and len(out[-1]) + len(s) >= limit:
            out.append("")
        out[-1] = f"{out[-1]} {s}".strip()
    return out


def without_noise(model):
    import onnx
    m = onnx.load(model)
    for n in m.graph.node:
        if n.op_type.startswith("Random"):  # x - x: zeros of the same shape
            x = n.input[0]
            n.op_type = "Sub"
            del n.input[:], n.attribute[:]
            n.input.extend([x, x])
    f = tempfile.NamedTemporaryFile(suffix=".onnx", delete=False).name
    onnx.save(m, f)
    return f


# One sentence of about 22 seconds: the longest sentence sets the peak, not the length of the text.
LONG = ("The committee met on the second evening of the month to hear from the builders, who had measured the north "
        "wall and the roof above it, and from the treasurer, who had asked three firms for a price, and from the "
        "members who use the hall in winter, who wanted only to know when it would be warm, dry and open to them again.")


def memory(reset=False):
    """Peak memory in MB since the last reset."""
    if reset:
        open("/proc/self/clear_refs", "w").write("5")
    return int(re.search(r"VmHWM:\s+(\d+)", open("/proc/self/status").read())[1]) // 1024


def repeat(data, model, text, threads, plain=None):
    path = without_noise(model) if plain else model
    speak = load(data, path, int(threads))
    if plain:
        os.remove(path)
    loading = memory()
    memory(reset=True)
    parts = chunks(text)
    speak("Ready.")
    wall, cpu = time.time(), time.process_time()
    first = [speak(t) for t in parts]
    wall, cpu = time.time() - wall, time.process_time() - cpu
    seconds = sum(map(len, first)) / 24000
    same = sum(np.array_equal(a, speak(t)) for a, t in zip(first, parts))
    print("REPEAT", json.dumps({
        "model": os.path.basename(model) + (" without noise" if plain else ""), "threads": int(threads), "same": f"{same}/{len(parts)}",
        "digest": hashlib.sha256(b"".join(a.tobytes() for a in first)).hexdigest()[:16],
        "audio_s": round(seconds, 1), "speed": round(seconds / wall, 2), "cpu_per_audio_s": round(cpu / seconds, 3),
        "peak_loading_mb": loading, "peak_speaking_mb": memory(),
        "long_sentence_s": round(len(speak(LONG)) / 24000, 1), "peak_long_sentence_mb": memory()}), flush=True)


def log_mel(x, n=1024, hop=256, bands=80):
    x = np.lib.stride_tricks.sliding_window_view(np.pad(x.astype(float), (n // 2, n)), n)[::hop] * np.hanning(n)
    power, hz = np.abs(np.fft.rfft(x)) ** 2, np.fft.rfftfreq(n, 1 / 24000)

    def mel(f):
        return 2595 * np.log10(1 + f / 700)

    e = np.linspace(0, mel(12000), bands + 2)
    b = mel(hz)[None]
    lo, mid, hi = e[:-2, None], e[1:-1, None], e[2:, None]
    return 10 * np.log10(power @ np.maximum(0, np.minimum((b - lo) / (mid - lo), (hi - b) / (hi - mid))).T + 1e-6)


def distance(a, b):
    """Mean log-mel difference in dB over speech frames, and the difference in length in samples."""
    n = min(len(a), len(b))
    a, b, extra = log_mel(a[:n]), log_mel(b[:n]), len(b) - len(a)
    speech = a.max(1) > a.max() - 50
    return np.abs(a[speech] - b[speech]).mean(), extra


def sound(data, model, text, reference):
    parts = chunks(text)
    # Full pauses: shortening them trims by loudness, which shifts everything after by a few samples.
    speak = load(data, reference, 4, 1.0)
    takes = [[speak(t) for t in parts] for _ in range(3)]
    speak = load(data, model, 4, 1.0)
    new = [speak(t) for t in parts]
    itself = [distance(a, b) for one, other in ((0, 1), (0, 2), (1, 2)) for a, b in zip(takes[one], takes[other])]
    other = [distance(a, b) for take in takes for a, b in zip(take, new)]
    itself_db, other_db = np.mean([d for d, _ in itself]), np.mean([d for d, _ in other])
    lengths = max(abs(x) for _, x in other)
    print(f"SOUND log-mel distance: reference to itself {itself_db:.3f} dB, new to reference {other_db:.3f} dB; "
          f"length differs by at most {lengths} samples", flush=True)
    assert all(np.isfinite(a).all() for a in new)
    assert other_db <= itself_db * 1.05 and lengths == 0, "the new model does not sound like the reference"


if __name__ == "__main__":
    {"repeat": repeat, "sound": sound}[sys.argv[1]](*sys.argv[2:])
