#!/usr/bin/env bash
# What the workflow measures. usage: run.sh MODELS_DIR
set -euo pipefail
cd "$(dirname "$0")"
M=$1
F=$M/kokoro-multi-lang-v1_0
I=$M/kokoro-int8-multi-lang-v1_0
python capture.py "$F" ../engine-bench/page.txt 3 page.npz 2>/dev/null
for t in 1 4; do
  for m in "$I/model.int8.onnx" "$F/model.onnx"; do
    python ortbench.py "$m" $t page.npz
    python ortbench.py "$m" $t page.npz --profile --nodes
  done
done
python gemm.py
