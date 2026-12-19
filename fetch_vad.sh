#!/usr/bin/env bash
# 下载随包的 Silero VAD 模型到 app/src/main/assets/vad/silero_vad.onnx
#
# 来源：https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/silero_vad.onnx
# （k2-fsa 导出的 16kHz 版本，约 629KB；见 docs/ai-local-design.md §4.1.1）
#
# 用法：
#   bash tools/native/fetch_vad.sh            下载（已存在则跳过）并打印 SHA-256
#   bash tools/native/fetch_vad.sh --check    只校验已有文件与 .sha256 记录是否一致
#   bash tools/native/fetch_vad.sh --force    强制重新下载
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
DEST_DIR="$ROOT/app/src/main/assets/vad"
DEST="$DEST_DIR/silero_vad.onnx"
SHA_FILE="$DEST.sha256"
URL="${VAD_URL:-https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/silero_vad.onnx}"

sha_of() {
  if command -v sha256sum >/dev/null 2>&1; then
    sha256sum "$1" | awk '{print $1}'
  else
    shasum -a 256 "$1" | awk '{print $1}'
  fi
}

MODE="${1:-download}"

if [ "$MODE" = "--check" ]; then
  [ -f "$DEST" ] || { echo "缺少 $DEST，请先运行：bash tools/native/fetch_vad.sh" >&2; exit 1; }
  [ -f "$SHA_FILE" ] || { echo "缺少校验记录 $SHA_FILE" >&2; exit 1; }
  actual="$(sha_of "$DEST")"
  expect="$(tr -d ' \r\n' < "$SHA_FILE")"
  if [ "$actual" != "$expect" ]; then
    echo "silero_vad.onnx 校验失败：期望 $expect，实际 $actual" >&2
    exit 1
  fi
  echo "OK silero_vad.onnx $actual"
  exit 0
fi

mkdir -p "$DEST_DIR"
if [ -f "$DEST" ] && [ "$MODE" != "--force" ]; then
  echo "已存在：$DEST"
else
  echo "下载 $URL"
  curl -fL --retry 3 -o "$DEST.part" "$URL"
  mv -f "$DEST.part" "$DEST"
fi

sha="$(sha_of "$DEST")"
size="$(wc -c < "$DEST" | tr -d ' ')"
echo "大小：$size 字节   SHA-256：$sha"
if [ -n "${VAD_SHA256:-}" ] && [ "$sha" != "$VAD_SHA256" ]; then
  echo "SHA-256 与 VAD_SHA256 不一致（期望 $VAD_SHA256）" >&2
  exit 1
fi
if [ ! -f "$SHA_FILE" ]; then
  printf '%s\n' "$sha" > "$SHA_FILE"
  echo "已记录 SHA-256 到 $SHA_FILE（M0 核对无误后请与来源说明一起提交）"
fi
