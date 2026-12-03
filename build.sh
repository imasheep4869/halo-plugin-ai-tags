#!/bin/bash
# 编译并打包 ai-tags 插件。
set -euo pipefail

ROOT="$(cd "$(dirname "$0")" && pwd)"
BASE="/Users/carrot/Documents/软件开发/halo/theme-clear"
JAR="$BASE/dev/.cache/halo.jar"
FOUNDATION="$BASE/dev/workdir/plugins/ai-foundation-1.4.0.jar"
VERSION="0.6.0"
OUT="$ROOT/out"
CP="$ROOT/build/cp/classes:$ROOT/build/cp/lib/*"

# 首次解压 Halo 依赖
if [ ! -d "$ROOT/build/cp/classes/run" ]; then
  echo "[1/4] 解压 Halo 依赖..."
  mkdir -p "$ROOT/build/cp/classes" "$ROOT/build/cp/lib"
  unzip -o -q "$JAR" "BOOT-INF/classes/*" -d "$ROOT/build/cp/classes-tmp"
  cp -R "$ROOT/build/cp/classes-tmp/BOOT-INF/classes/." "$ROOT/build/cp/classes/"
  unzip -o -q "$JAR" "BOOT-INF/lib/*.jar" -d "$ROOT/build/cp/lib-tmp"
  cp "$ROOT/build/cp/lib-tmp/BOOT-INF/lib/."*.jar "$ROOT/build/cp/lib/"
  cp "$FOUNDATION" "$ROOT/build/cp/lib/"
fi

if [ ! -f "$ROOT/ui/build/dist/ui-plugin.json" ]; then
  echo "✗ 缺少前端产物：请先在 ui/ 目录执行 npm install 与 npm run build"
  exit 1
fi

echo "[2/4] 编译..."
rm -rf "$OUT"
mkdir -p "$OUT"
find "$ROOT/src/main/java" -name '*.java' > "$ROOT/build/sources.txt"
javac --release 21 -encoding UTF-8 -cp "$CP" -d "$OUT" @"$ROOT/build/sources.txt"

echo "[3/4] 拷贝插件清单、配置与前端产物..."
cp "$ROOT/plugin.yaml" "$OUT/"
cp "$ROOT/icon.png" "$OUT/"
cp -R "$ROOT/extensions" "$OUT/"
mkdir -p "$OUT/META-INF"
cp -R "$ROOT/manifest/META-INF/." "$OUT/META-INF/"
if [ -d "$ROOT/ui/build/dist" ]; then
  mkdir -p "$OUT/ui"
  cp -R "$ROOT/ui/build/dist/." "$OUT/ui/"
fi

echo "[4/4] 打包..."
cd "$OUT"
jar cfm "$ROOT/ai-tags-$VERSION.jar" "$ROOT/manifest/META-INF/MANIFEST.MF" .
echo "完成: $ROOT/ai-tags-$VERSION.jar"
