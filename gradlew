#!/bin/sh
set -e
ROOT=$(cd "$(dirname "$0")" && pwd)
. "$ROOT/tools/env.sh"

if [ -z "${GRADLE_BIN:-}" ] || [ ! -x "$GRADLE_BIN" ]; then
  echo "[gradlew] 找不到可执行的 Gradle 8.9（GRADLE_BIN='${GRADLE_BIN:-}'）" >&2
  echo "[gradlew] 本机：把 Gradle 8.9 解到 tools/gradle（软链接也可）；标准环境：装 8.9 并放进 PATH。" >&2
  exit 3
fi

exec "$GRADLE_BIN" $CERES_GRADLE_EXTRA "$@"
