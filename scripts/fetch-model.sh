#!/usr/bin/env bash
# 下载 Qwen3-Embedding-0.6B 的 ONNX int8 模型与 tokenizer。
# 可用 HF_ENDPOINT=https://hf-mirror.com 切换镜像。
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
DEST="${EMBEDDING_MODEL_DIR:-$ROOT/data/models/qwen3-embedding-0.6b}"
BASE="${HF_ENDPOINT:-https://huggingface.co}/onnx-community/Qwen3-Embedding-0.6B-ONNX/resolve/main"

mkdir -p "$DEST/onnx"

fetch() {
  local rel="$1" out="$2"
  if [[ -s "$out" ]]; then
    echo "skip  $out"
    return
  fi
  echo "fetch $rel"
  curl -fL --retry 3 --retry-delay 2 -C - -o "$out" "$BASE/$rel"
}

fetch tokenizer.json       "$DEST/tokenizer.json"
fetch tokenizer_config.json "$DEST/tokenizer_config.json"
fetch config.json          "$DEST/config.json"
fetch onnx/model_int8.onnx "$DEST/onnx/model_int8.onnx"

echo "模型就绪：$DEST"
du -sh "$DEST"
