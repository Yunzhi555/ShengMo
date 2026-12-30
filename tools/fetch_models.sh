#!/usr/bin/env bash
# 声墨（ShengMo）模型下载脚本：把默认三件套（+ 可选 Whisper small）下载到
# app/src/main/assets/models/ 并逐个校验 sha256。
#
# 为什么需要这个脚本：默认模型共约 340MB，其中 SenseVoice 单文件 239MB，
# 超过 GitHub 普通仓库的单文件 100MB 限制，所以仓库里不提交 .onnx 二进制，
# 克隆后先跑本脚本（或直接从交付包里的 app/src/main/assets/models 拷贝）。
#
# 用法：
#   bash tools/fetch_models.sh                 # 只下载默认三件套（SenseVoice + Silero VAD + LID）
#   bash tools/fetch_models.sh --with-whisper  # 额外下载可选 Whisper small int8（约 358MB）
#   MODELS_DIR=/path bash tools/fetch_models.sh # 指定输出目录
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
MODELS_DIR="${MODELS_DIR:-$ROOT/app/src/main/assets/models}"
WITH_WHISPER=0
for arg in "$@"; do
  case "$arg" in
    --with-whisper) WITH_WHISPER=1 ;;
    *) echo "未知参数：$arg" >&2; exit 2 ;;
  esac
done

mkdir -p "$MODELS_DIR/sensevoice" "$MODELS_DIR/vad" "$MODELS_DIR/lid"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

sha256_of() {
  if command -v sha256sum >/dev/null 2>&1; then sha256sum "$1" | awk '{print $1}';
  else shasum -a 256 "$1" | awk '{print $1}'; fi
}

# fetch <url> <目标文件> <sha256>
fetch() {
  local url="$1" dest="$2" want="$3"
  if [ -f "$dest" ] && [ "$(sha256_of "$dest")" = "$want" ]; then
    echo "  [跳过] $(basename "$dest") 已存在且校验通过"
    return 0
  fi
  echo "  [下载] $url"
  curl -fL --retry 3 --retry-delay 2 -C - -o "$dest.part" "$url"
  local got; got="$(sha256_of "$dest.part")"
  if [ "$got" != "$want" ]; then
    echo "  [失败] $(basename "$dest") sha256 不匹配：期望 $want，实际 $got" >&2
    rm -f "$dest.part"; exit 1
  fi
  mv "$dest.part" "$dest"
  echo "  [完成] $(basename "$dest") 校验通过"
}

echo "==> 输出目录：$MODELS_DIR"

echo "==> 1/3 SenseVoice-Small int8（2024-07-17 版）"
SV_TAR="$TMP/sensevoice.tar.bz2"
echo "  [下载] SenseVoice 压缩包（约 156MB）"
curl -fL --retry 3 --retry-delay 2 -C - -o "$SV_TAR" "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-int8-2024-07-17.tar.bz2"
mkdir -p "$TMP/sv" && tar -xjf "$SV_TAR" -C "$TMP/sv"
SV_DIR="$(dirname "$(find "$TMP/sv" -name 'model.int8.onnx' -print -quit)")"
check_and_copy() {
  local src="$1" dest="$2" want="$3"
  local got; got="$(sha256_of "$src")"
  if [ "$got" != "$want" ]; then echo "  [失败] $(basename "$dest") sha256 不匹配：$got" >&2; exit 1; fi
  cp -f "$src" "$dest"; echo "  [完成] $(basename "$dest") 校验通过"
}
check_and_copy "$SV_DIR/model.int8.onnx" "$MODELS_DIR/sensevoice/model.int8.onnx" "c71f0ce00bec95b07744e116345e33d8cbbe08cef896382cf907bf4b51a2cd51"
check_and_copy "$SV_DIR/tokens.txt" "$MODELS_DIR/sensevoice/tokens.txt" "f449eb28dc567533d7fa59be34e2abca8784f771850c78a47fb731a31429a1dc"

echo "==> 2/3 Silero VAD"
fetch "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/silero_vad.onnx" "$MODELS_DIR/vad/silero_vad.onnx" "9e2449e1087496d8d4caba907f23e0bd3f78d91fa552479bb9c23ac09cbb1fd6"

echo "==> 3/3 语种识别（Whisper tiny int8，sherpa-onnx SLI 官方最小模型）"
fetch "https://huggingface.co/csukuangfj/sherpa-onnx-whisper-tiny/resolve/main/tiny-encoder.int8.onnx" "$MODELS_DIR/lid/encoder.int8.onnx" "d24fb083ae3b1041fc24e97971d60e280c9342201fbb67b0ab428a8b4a51a434"
fetch "https://huggingface.co/csukuangfj/sherpa-onnx-whisper-tiny/resolve/main/tiny-decoder.int8.onnx" "$MODELS_DIR/lid/decoder.int8.onnx" "d2fece8dd42771f1df975c6c0445770d0c292bf7547c2cae04a6c0cc57540925"

if [ "$WITH_WHISPER" = "1" ]; then
  echo "==> 附加：Whisper small int8（可选引擎，App 内也可直接下载）"
  mkdir -p "$MODELS_DIR/whisper-small"
  fetch "https://huggingface.co/csukuangfj/sherpa-onnx-whisper-small/resolve/main/small-encoder.int8.onnx" "$MODELS_DIR/whisper-small/encoder.int8.onnx" "4cbe7b22fa9026b843b60a68640c747de05bafb1a11b57edc0e66c232d9f33a9"
  fetch "https://huggingface.co/csukuangfj/sherpa-onnx-whisper-small/resolve/main/small-decoder.int8.onnx" "$MODELS_DIR/whisper-small/decoder.int8.onnx" "acad50b5c782696e91b55914cc5ab4f756f1532f76e22aa6fc615f39fb69a8ee"
  fetch "https://huggingface.co/csukuangfj/sherpa-onnx-whisper-small/resolve/main/small-tokens.txt" "$MODELS_DIR/whisper-small/tokens.txt" "b34b360dbb493e781e479794586d661700670d65564001f23024971d1f2fa126"
fi

echo "==> 全部完成。当前模型目录："
du -sh "$MODELS_DIR"/* 2>/dev/null || true
