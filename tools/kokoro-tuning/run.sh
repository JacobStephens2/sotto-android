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
python rewrite.py "$F/model.onnx" s.onnx
python rewrite.py "$F/model.onnx" sx.onnx --expand
python rewrite.py "$F/model.onnx" sq.onnx --q8-bert
for m in s sx sq; do
  for t in 1 2 4; do sherpa $m $m.onnx $t; done
  python ortbench.py $m.onnx 4 page.npz 2>/dev/null
done
for c in "1 1" "2 1" "3 1" "4 1" "2 2"; do echo "side by side $(python parallel.py "$M/s" $c 2>/dev/null)"; done
for t in 1 4; do python ortbench.py s.onnx $t page.npz --profile --nodes 2>/dev/null; done
