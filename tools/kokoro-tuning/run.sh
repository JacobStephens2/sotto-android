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
python rewrite.py "$F/model.onnx" fast.onnx --half
for t in 1 2 4; do
  echo "int8 $(python ../engine-bench/bench.py "$M" kokoro-int8 $t 2>/dev/null)"
  echo "fp32 $(python ../engine-bench/bench.py "$M" kokoro-fp32 $t 2>/dev/null)"
  sherpa fast fast.onnx $t
done
for c in "1 1" "2 1" "3 1" "4 1"; do echo "side by side $(python parallel.py "$M/fast" $c 2>/dev/null)"; done
for m in fast.onnx "$F/model.onnx" "$M/kokoro-int8-multi-lang-v1_0/model.int8.onnx"; do python ortbench.py "$m" 4 page.npz 2>/dev/null; done
