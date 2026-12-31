"""Does the same chunk give the same samples, and how fast? (constitution rule 8)

repeat.py LIBPTTS_FFI CHECKPOINT TEXT THREADS [VOICE]

Speaks every paragraph of TEXT, then all of them again in reverse order, each seeded
from its own text the way PhononSynthesizer.kt does it, and compares the two passes bit
for bit. The digest covers every sample, so runs at other thread counts can be compared.
Speeds are a guide only: numbers for docs/_state.md come from the phone (rule 12).
"""
import ctypes, hashlib, os, resource, sys, time

lib_path, checkpoint, text_path, threads = sys.argv[1:5]
voice = sys.argv[5] if len(sys.argv) > 5 else "Harper"
os.environ["RAYON_NUM_THREADS"] = threads  # read once per process, at the first ptts_new

FRAME = ctypes.CFUNCTYPE(ctypes.c_bool, ctypes.POINTER(ctypes.c_float), ctypes.c_size_t, ctypes.c_void_p)


class Result(ctypes.Structure):
    _fields_ = [("frames", ctypes.c_uint32), ("samples", ctypes.c_size_t),
                ("ttfa_ms", ctypes.c_double), ("total_ms", ctypes.c_double)]


lib = ctypes.CDLL(lib_path)
lib.ptts_new.restype = ctypes.c_void_p
lib.ptts_new.argtypes = [ctypes.c_char_p, ctypes.c_uint32, ctypes.c_char_p]
lib.ptts_speak.restype = ctypes.c_bool
lib.ptts_speak.argtypes = [ctypes.c_void_p, ctypes.c_char_p, FRAME, ctypes.c_void_p, ctypes.POINTER(Result)]
lib.ptts_set_voice.restype = ctypes.c_bool
lib.ptts_set_voice.argtypes = [ctypes.c_void_p, ctypes.c_char_p]
lib.ptts_set_seed.argtypes = [ctypes.c_void_p, ctypes.c_uint64]
lib.ptts_last_error.restype = ctypes.c_char_p
lib.ptts_last_error.argtypes = [ctypes.c_void_p]
lib.ptts_free.argtypes = [ctypes.c_void_p]


def seed_of(text):
    """FNV-1a, 64 bits, over the UTF-8 text: PhononVoices.seedFor in the app."""
    h = 0xCBF29CE484222325
    for byte in text.encode():
        h = ((h ^ byte) * 0x100000001B3) & 0xFFFFFFFFFFFFFFFF
    return h


handle = lib.ptts_new(checkpoint.encode(), 0, b"en")
if not handle:
    sys.exit(f"FAIL: {lib.ptts_last_error(None)}")
if not lib.ptts_set_voice(handle, voice.encode()):
    sys.exit(f"FAIL: {lib.ptts_last_error(handle)}")


def speak(text):
    pcm = bytearray()

    def frame(data, n, _):
        pcm.extend(ctypes.string_at(data, n * 4))
        return True

    lib.ptts_set_seed(handle, seed_of(text))
    if not lib.ptts_speak(handle, text.encode(), FRAME(frame), None, ctypes.byref(Result())):
        sys.exit(f"FAIL: {lib.ptts_last_error(handle)}")
    return bytes(pcm)


chunks = [p.strip() for p in open(text_path, encoding="utf-8").read().split("\n\n") if p.strip()]
cpu = lambda: sum(resource.getrusage(resource.RUSAGE_SELF)[:2])
wall0, cpu0 = time.time(), cpu()
first = [speak(c) for c in chunks]
second = [speak(c) for c in reversed(chunks)][::-1]
wall, used = time.time() - wall0, cpu() - cpu0
lib.ptts_free(handle)
seconds = sum(len(p) for p in first + second) / 4 / 24000
same = sum(a == b for a, b in zip(first, second))
digest = hashlib.sha256(b"".join(first)).hexdigest()[:16]
print(f"REPEAT threads={threads} chunks={len(chunks)} same={same}/{len(chunks)} digest={digest} "
      f"audio={seconds:.1f}s x={seconds / wall:.2f} cpu_per_audio={used / seconds:.3f}")
sys.exit(0 if same == len(chunks) else 1)
