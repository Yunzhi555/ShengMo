#!/usr/bin/env bash
# 构建「空壳版」APK：不打包 app/src/main/assets/models 下的约 340MB 内置模型，
# 用户安装后在「引擎与模型 → 模型」里按需下载（地址来自 models.json 的 url，指向
# 本仓库 models-v1 Release 的模型文件），安装后即可正常离线转写。
#
# 用法：
#   bash tools/build_shell_apk.sh
#   OUT_APK=/path/ShengMo-shell.apk bash tools/build_shell_apk.sh
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
MODELS="$ROOT/app/src/main/assets/models"
BACKUP="$ROOT/.models-backup"

if [ ! -d "$MODELS" ]; then
  echo "未找到内置模型目录：$MODELS（可先执行 bash tools/fetch_models.sh）" >&2
  exit 1
fi

restore() {
  if [ -d "$BACKUP" ] && [ ! -d "$MODELS" ]; then
    mv "$BACKUP" "$MODELS"
  fi
}
trap restore EXIT

echo "==> 暂时移出内置模型（构建后自动还原）"
mv "$MODELS" "$BACKUP"

echo "==> 构建空壳版 Release APK"
( cd "$ROOT" && ./gradlew :app:assembleRelease -PshengmoShell=true "$@" )

APK="$ROOT/app/build/outputs/apk/release/app-release.apk"
echo "==> 空壳版 APK：$APK"
ls -lh "$APK"
if [ -n "${OUT_APK:-}" ]; then
  cp -f "$APK" "$OUT_APK"
  echo "==> 已复制到：$OUT_APK"
fi
