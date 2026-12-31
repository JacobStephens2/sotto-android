#!/usr/bin/env bash
# What the workflow measures. usage: run.sh MODELS_DIR
set -euo pipefail
cd "$(dirname "$0")"
M=$1
F=$M/kokoro-multi-lang-v1_0
python capture.py "$F" ../engine-bench/page.txt 3 page.npz 2>/dev/null
python rewrite.py "$F/model.onnx" a32.onnx
for t in 1 4; do
  python ortbench.py a32.onnx $t page.npz
  python ortbench.py a32.onnx $t page.npz --profile --nodes
done
python gemm.py
