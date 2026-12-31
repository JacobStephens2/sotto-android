#!/usr/bin/env bash
# What the workflow measures. usage: run.sh MODELS_DIR
set -euo pipefail
cd "$(dirname "$0")"
M=$1
F=$M/kokoro-multi-lang-v1_0
python capture.py "$F" ../engine-bench/page.txt 3 page.npz 2>/dev/null

# the same measurement as tools/engine-bench, through sherpa-onnx: sherpa NAME MODEL THREADS
sherpa() {
  mkdir -p "$M/$1" && cp -rs "$F" "$M/$1/" 2>/dev/null || true
  ln -sf "$(realpath "$2")" "$M/$1/kokoro-multi-lang-v1_0/model.onnx"
  echo "$1 $(python ../engine-bench/bench.py "$M/$1" kokoro-fp32 "$3" 2>/dev/null)"
}
for b in 0 2 6; do
  python rewrite.py "$F/model.onnx" c$b.onnx --per-byte $b
  for t in 1 2 4; do sherpa c$b c$b.onnx $t; done
  python ortbench.py c$b.onnx 4 page.npz 2>/dev/null
done
for t in 1 4; do python ortbench.py c2.onnx $t page.npz --profile --nodes 2>/dev/null; done
