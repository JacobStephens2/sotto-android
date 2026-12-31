#!/usr/bin/env bash
# run.sh PTTS MODEL_DIR QUANT CORES THREADS TEXT -> one line: audio s, x real time, cpu s per audio s, MB
set -euo pipefail
out=$(mktemp -u).wav
args=(); [ "$3" = q8 ] && args+=(--weights model.q8.gguf)
/usr/bin/time -f '%e %U %S %M' -o t.txt taskset -c "$4" "$1" -m "$2" --lang en --threads "$5" "${args[@]}" -f "$6" -o "$out" >/dev/null 2>log.txt || { cat log.txt; exit 1; }
python3 - "$out" "$3" "$4" "$5" <<'P'
import sys,os
n=(os.path.getsize(sys.argv[1])-44)
import struct
h=open(sys.argv[1],'rb').read(44); bits=struct.unpack('<H',h[34:36])[0]; sr=struct.unpack('<I',h[24:28])[0]
a=n/(bits/8)/sr; w,u,s,m=map(float,open('t.txt').read().split())
print(f"PHONON {sys.argv[2]} cores={sys.argv[3]} threads={sys.argv[4]} audio={a:.1f} x={a/w:.2f} cpu_per_audio={(u+s)/a:.3f} mb={m/1024:.0f} (load included)")
P
