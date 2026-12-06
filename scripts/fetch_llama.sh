#!/usr/bin/env bash
# 拉取 vendored llama.cpp（app/src/main/cpp/llama.cpp，.gitignore 排除，不入库）。
#
# 版本策略：钉在克隆时的 master 快照，不追上游 —— JNI 贴的是 C API，
# 上游改 API 头文件会直接编译失败，升版必须重验（记进交接文档）。
# 可选参数 $1 = 上游 commit：给了就 checkout 到该 commit（CI 云端构建用这个来钉版本）。
# 国内网络直连 GitHub 不稳，优先 gitclone.com 镜像，失败再试 ghfast.top，
# 最后直连官方源（海外 CI / runner 环境走这条最快）。
set -euo pipefail
cd "$(dirname "$0")/.."

DEST=app/src/main/cpp/llama.cpp
if [ -d "$DEST" ]; then
    echo "llama.cpp 已存在：$DEST（如需重拉先删目录）"
    exit 0
fi

git clone --depth 1 https://gitclone.com/github.com/ggml-org/llama.cpp.git "$DEST" \
    || git clone --depth 1 https://ghfast.top/https://github.com/ggml-org/llama.cpp.git "$DEST" \
    || git clone https://github.com/ggml-org/llama.cpp.git "$DEST"

if [ $# -ge 1 ]; then
    echo "checkout 到钉定的上游 commit：$1"
    git -C "$DEST" fetch --depth 1 origin "$1"
    git -C "$DEST" checkout --detach "$1"
fi

echo "llama.cpp 拉取完成：$(git -C "$DEST" log -1 --format='%h %cs')"
