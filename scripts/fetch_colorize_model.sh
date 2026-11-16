#!/usr/bin/env bash
# 下载 AI 上色模型（61.6 MB）到 app/src/main/assets/models/
#
# 模型**不入版本库**（见 .gitignore 第 20 行 `app/src/main/assets/models/*.onnx`），
# 新克隆的仓库里没有它。不跑这个脚本也能编译、能读漫画，只是「AI 上色」不可用
# （ColorizeBackend.available() 会返回 false，设置页显示「模型不可用」）。
#
# 用法：./scripts/fetch_colorize_model.sh
# 校验：sha256 与上游 release 一致才落盘，防止半截文件 / 镜像投毒。

set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
DEST_DIR="$ROOT/app/src/main/assets/models"
DEST="$DEST_DIR/manga-colorize-fp16.onnx"

# 来源：Nyora-Manga/manga-colorization-v2-onnx v1.0.0（MIT，上游 qweasdd/manga-colorization-v2）
SHA256="39660d0047ea6f1a0ddee6aa89054997f95ea566f4d56ff762f66dbcf1a1a7ef"
UPSTREAM="https://github.com/Nyora-Manga/manga-colorization-v2-onnx/releases/download/v1.0.0/manga-colorize-fp16.onnx"

# 国内直连 GitHub release 经常不通，先走加速镜像
URLS=(
  "https://ghfast.top/$UPSTREAM"
  "$UPSTREAM"
)

sha_ok() {
  if command -v sha256sum >/dev/null 2>&1; then
    echo "$SHA256  $1" | sha256sum -c - >/dev/null 2>&1
  else
    # macOS 没有 sha256sum
    [ "$(shasum -a 256 "$1" | awk '{print $1}')" = "$SHA256" ]
  fi
}

if [ -f "$DEST" ]; then
  if sha_ok "$DEST"; then
    echo "已存在且校验通过，跳过：$DEST"
    exit 0
  fi
  echo "已存在但 sha256 不符，重新下载"
  rm -f "$DEST"
fi

mkdir -p "$DEST_DIR"

for u in "${URLS[@]}"; do
  echo "尝试：$u"
  if curl -L --fail --retry 3 --connect-timeout 20 -o "$DEST.part" "$u"; then
    if sha_ok "$DEST.part"; then
      mv "$DEST.part" "$DEST"
      echo "OK：$DEST"
      exit 0
    fi
    echo "校验失败，换下一个源"
  else
    echo "下载失败，换下一个源"
  fi
done

rm -f "$DEST.part"
echo "" >&2
echo "全部源都失败。手动下载后放到：" >&2
echo "  $DEST" >&2
echo "地址：$UPSTREAM" >&2
exit 1
