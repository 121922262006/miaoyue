# -*- coding: utf-8 -*-
"""本地 LLM 翻译 A/B 台架（离线，不依赖手机）。

为什么需要它：真机上 OCR 误读会污染译文质量评估（垃圾进垃圾出）。
这个台架喂**干净的日文原句**，只比模型本身的翻译能力与格式服从性。

用法（在 WSL 里跑，需要先编译 llama-server）：
    wsl -e python3 /mnt/c/.../tools/ab_bench.py

依赖：/tmp/lbuild/bin/llama-server 与 /root/models/{qw,sak}.gguf
"""
import json
import subprocess
import sys
import time
import urllib.request

BIN = "/tmp/lbuild/bin/llama-server"
MODELS = {
    "qwen": "/root/models/qw.gguf",
    "sakura": "/root/models/sak.gguf",
}

# 与 App 里 LlmPrompt.SYSTEM_PROMPT 完全一致
GENERIC_SYS = (
    "你是日文漫画对白的翻译器，把输入的日文对白翻译成简体中文。\n"
    "要求：\n"
    "1. 只输出译文本身。不要解释、不要注释、不要加引号、不要加「译文：」之类的前缀。\n"
    "2. 对白要口语化、简短，符合漫画气泡的篇幅；不要润色成书面语。\n"
    "3. 文本中形如 __T0__、__T1__（双下划线夹编号）的占位符必须原样保留："
    "不要翻译、不要改写、不要增删下划线、不要在两侧加空格或引号。\n"
    "4. 待译内容可能有多行，必须逐行翻译，输出行数与输入行数完全相同，"
    "不要合并行、不要拆分行、不要输出行号。"
)

# 与 LlmPrompt.SYSTEM_PROMPT_SAKURA 一致（官方人设 + 我们的硬规则）
SAKURA_SYS = (
    "你是一个轻小说翻译模型，能进行日常到二次元世界的翻译，"
    "请严格遵守翻译的准确性、流畅性原则，把输入的日文对白翻译成简体中文。\n"
    "要求：\n"
    "1. 只输出译文本身。不要解释、不要注释、不要加引号、不要加任何前缀。\n"
    "2. 对白要口语化、符合二次元语境，人称代词（僕/俺/私 等）按说话人性别与语气准确处理。\n"
    "3. 文本中形如 __T0__、__T1__（双下划线夹编号）的占位符必须原样保留："
    "不要翻译、不要改写、不要增删下划线、不要在两侧加空格或引号。\n"
    "4. 待译内容可能有多行，必须逐行翻译，输出行数与输入行数完全相同，"
    "不要合并行、不要拆分行、不要输出行号。"
)

PAGES = [
    ["佐藤さん、ちょっと来てくれないか。", "今日はいい天気だね。"],
    ["必勝だ！", "おはよう。どこへ行くの？", "それはひみつだよ。"],
    ["また負けた…くやしい。", "練習すれば勝てるようになるよ。"],
    # 附加：术语占位符 + 拟声词，检验硬规则服从性
    ["__T0__、そこにいたのか。", "ドドドド…", "まずい、見つかった。"],
]


def user_msg(lines, style):
    """style=ours: App 现有格式；style=official: Sakura 训练时的官方句式。"""
    if style == "official":
        return "将下面的日文文本翻译成中文：\n" + "\n".join(lines)
    return "【待译】逐行翻译，输出相同行数的简体中文：\n" + "\n".join(lines)


def start(model, port):
    p = subprocess.Popen(
        [BIN, "-m", MODELS[model], "-c", "4096", "-t", "8",
         "--port", str(port), "--host", "127.0.0.1"],
        cwd="/tmp/lbuild/bin",
        env={"LD_LIBRARY_PATH": "/tmp/lbuild/bin", "PATH": "/usr/bin:/bin"},
        stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
    )
    for _ in range(90):
        try:
            with urllib.request.urlopen(f"http://127.0.0.1:{port}/health", timeout=1) as r:
                if b"ok" in r.read():
                    return p
        except Exception:
            time.sleep(1)
    raise RuntimeError("server not ready")


def ask(port, system, user, n=200):
    body = json.dumps({
        "messages": [{"role": "system", "content": system},
                     {"role": "user", "content": user}],
        "temperature": 0.2, "top_p": 0.95, "top_k": 40,
        "max_tokens": n, "stream": False,
    }).encode()
    req = urllib.request.Request(
        f"http://127.0.0.1:{port}/v1/chat/completions",
        data=body, headers={"Content-Type": "application/json"})
    with urllib.request.urlopen(req, timeout=300) as r:
        return json.load(r)["choices"][0]["message"]["content"]


def main():
    runs = [
        ("qwen", GENERIC_SYS, "ours"),
        ("sakura", SAKURA_SYS, "ours"),
        ("sakura", SAKURA_SYS, "official"),
    ]
    port = 8091
    for model, system, style in runs:
        proc = start(model, port)
        print(f"\n{'=' * 20} {model} / prompt={style} {'=' * 20}")
        for i, page in enumerate(PAGES, 1):
            t0 = time.time()
            out = ask(port, system, user_msg(page, style))
            dt = time.time() - t0
            nlines = [ln for ln in out.splitlines() if ln.strip()]
            ok = "OK " if len(nlines) == len(page) else "BAD"
            print(f"--- P{i} [{ok}] in={len(page)} out={len(nlines)} {dt:.1f}s")
            print(f"  IN : {page}")
            print(f"  OUT: {nlines}")
        proc.terminate()
        proc.wait(timeout=30)
        port += 1


if __name__ == "__main__":
    sys.exit(main())
