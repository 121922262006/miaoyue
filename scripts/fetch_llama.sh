#!/usr/bin/env bash
# 拉取 vendored llama.cpp（app/src/main/cpp/llama.cpp，.gitignore 排除，不入库）。
#
# 版本策略：钉在克隆时的 master 快照，不追上游 —— JNI 贴的是 C API，
# 上游改 API 头文件会直接编译失败，升版必须重验（记进交接文档）。
# 可选参数 $1 = 上游 commit：给了就 checkout 到该 commit（CI 云端构建用这个来钉版本）。
#
# ★ 2026-12-13：加超时 + 按环境选源（v0.13.346 发版实测踩到）。
#   原来按「国内镜像 → 加速镜像 → 官方」顺序裸 clone，**没有超时**：
#   海外 CI runner 访问 gitclone.com 会挂死（不是报错，是一直等），
#   `||` 后面的源永远轮不到 → release 构建卡在第一步 20 分钟零进展。
#   现在：每个源最多等 CLONE_TIMEOUT 秒，失败就清掉半截目录换下一个；
#   CI（GITHUB_ACTIONS=true）官方源优先（海外 runner 直连最快），本地仍镜像优先。
set -euo pipefail
cd "$(dirname "$0")/.."

DEST=app/src/main/cpp/llama.cpp
# 100 MB 级仓库，海外 180s 足够；国内慢时可调大：CLONE_TIMEOUT=600 ./scripts/fetch_llama.sh
CLONE_TIMEOUT="${CLONE_TIMEOUT:-180}"

if [ -d "$DEST" ]; then
    echo "llama.cpp 已存在：$DEST（如需重拉先删目录）"
    exit 0
fi

if [ "${GITHUB_ACTIONS:-}" = "true" ]; then
    # 海外 runner：官方源最快，镜像只作兜底
    URLS=(
        "https://github.com/ggml-org/llama.cpp.git"
        "https://ghfast.top/https://github.com/ggml-org/llama.cpp.git"
        "https://gitclone.com/github.com/ggml-org/llama.cpp.git"
    )
else
    # 国内本地：镜像优先，官方源兜底
    URLS=(
        "https://gitclone.com/github.com/ggml-org/llama.cpp.git"
        "https://ghfast.top/https://github.com/ggml-org/llama.cpp.git"
        "https://github.com/ggml-org/llama.cpp.git"
    )
fi

ok=0
for u in "${URLS[@]}"; do
    echo "尝试：$u（超时 ${CLONE_TIMEOUT}s）"
    # 上一次超时/失败可能留下半截目录，不清理的话下一次 clone 会直接报「目录已存在」
    rm -rf "$DEST"
    if timeout "$CLONE_TIMEOUT" git clone --depth 1 "$u" "$DEST"; then
        ok=1
        break
    fi
    echo "失败或超时：$u"
done

if [ "$ok" -ne 1 ]; then
    echo "llama.cpp 拉取失败：所有源都不可用" >&2
    exit 1
fi

if [ $# -ge 1 ]; then
    echo "checkout 到钉定的上游 commit：$1"
    if ! timeout "$CLONE_TIMEOUT" git -C "$DEST" fetch --depth 1 origin "$1"; then
        echo "拉取指定 commit 失败或超时：$1" >&2
        exit 1
    fi
    git -C "$DEST" checkout --detach "$1"
fi

echo "llama.cpp 拉取完成：$(git -C "$DEST" log -1 --format='%h %cs')"
