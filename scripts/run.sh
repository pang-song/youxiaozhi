#!/usr/bin/env bash
# 构建并以 CLI 方式运行。用法：
#   scripts/run.sh --stats
#   scripts/run.sh --ingest --limit=2000
#   scripts/run.sh --ask="How do I fix OOM command not allowed?"
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

if [[ -f .env ]]; then
  set -a
  # shellcheck disable=SC1091
  source .env
  set +a
fi

JAR="target/knowcache-0.1.0-SNAPSHOT.jar"
if [[ ! -f "$JAR" || pom.xml -nt "$JAR" ]]; then
  mvn -q -DskipTests package
fi

exec java -jar "$JAR" "$@"
