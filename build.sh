#!/bin/bash
# 使用标准 Gradle 构建并打包 ai-tags 插件（含前端构建与单元测试）。
set -euo pipefail

ROOT="$(cd "$(dirname "$0")" && pwd)"
cd "$ROOT"

if [ ! -d "$ROOT/ui/node_modules" ]; then
  echo "[1/2] 安装前端依赖..."
  (cd "$ROOT/ui" && npm install --legacy-peer-deps)
fi

echo "[2/2] 执行 Gradle 构建与测试..."
"$ROOT/gradlew" clean build
echo "完成: $ROOT/build/libs/"
