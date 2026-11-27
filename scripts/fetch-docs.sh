#!/usr/bin/env bash
# 下载 Redis 官方文档 NDJSON feed（RAG 语料，不是 Redis 服务）。
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
OUT="${1:-$ROOT/data/corpus/docs.ndjson.gz}"
URL="${DOCS_FEED_URL:-https://redis.io/docs/latest/docs.ndjson.gz}"

mkdir -p "$(dirname "$OUT")"
if [[ -s "$OUT" ]]; then
  echo "已存在：$OUT"
else
  echo "下载 $URL"
  curl -fL --retry 3 --retry-delay 2 -C - -o "$OUT" "$URL"
fi
ls -lh "$OUT"
