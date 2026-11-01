#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""造一本「同一个角色、60 页」的测试本，专门用来量**整本上色的一致性**。

## 为什么必须是"同一个角色"

整本上色最难看的问题不是某一页涂错，而是**同一个人的头发这一页粉、下一页蓝**。
要测它，样本必须满足两个条件：

1. **角色身份跨页固定** —— 否则颜色变了也说不清是上色器的锅还是换人了；
2. **纯黑白线稿、没有颜色线索** —— 上色器只能靠"猜"，猜得稳不稳才是要测的东西。

Qwen-Image 做不到 100% 锁住人物长相，但把「发型 + 服装 + 脸型」写死、
只变姿势/表情/场景/镜头，出来的角色足够认成同一个人 —— 而**发型和服装的
轮廓是固定的**，上色器没有理由给它们换颜色。这就是判据。

## 60 页的构成

| 组 | 页数 | 测什么 |
|---|---|---|
| `plain` | 30 | 纯线条、白底。基线一致性 |
| `tone` | 10 | 背景加网点。网点会不会带着颜色一起漂 |
| `bubble` | 8 | 带对话框。字与字的间隙被当成线，`keep` 会掉（见 §14.7） |
| `two` | 6 | 两个角色同框。**最容易串色**：A 的发色跑到 B 头上 |
| `wide` | 6 | 全身 / 远景。人物占比小，线更细，`detail` 更弱 |

## 用法

    python tools/gen_test_book.py                # 造全部（缺的才造）
    python tools/gen_test_book.py --only plain   # 只造某一组
    python tools/gen_test_book.py --limit 5      # 先造 5 页试水
    python tools/gen_test_book.py --force        # 全部重造

输出：`tools/test_book/p001_plain_00.png` …
"""
import argparse
import json
import os
import sys
import time
import urllib.error
import urllib.request

HOST = "http://127.0.0.1:8188"
HERE = os.path.dirname(os.path.abspath(__file__))
DEST = os.path.join(HERE, "test_book")
# ComfyUI 本体在 ComfyUI\ComfyUI\，输出目录是它的子目录（不是 C:\Users\17003\ComfyUI\output）
COMFY_OUT = r"C:\Users\17003\ComfyUI\ComfyUI\output"

W, H = 832, 1216          # 与结构页同尺寸（B5 漫画比例）

# 角色设定：只写**形状**，不写颜色 —— 线稿里没有颜色信息，
# 上色器能拿到的线索只有轮廓，所以固定轮廓就够了。
CHAR = ("17岁少女，黑色长直发，齐刘海，长发及腰，杏眼，"
        "白色水手服上衣，深色领结，百褶裙，及膝袜")

CHAR_B = ("另一个短发少女，齐耳短发，发带，同款水手服")

BASE = ("黑白漫画原稿，纯线条，干净的黑描边，白色背景，无灰色渐变，"
        "日式漫画风格，角色设定：%s。" % CHAR)

POSES = [
    "站立，双手自然下垂", "坐在椅子上，双手放在膝上", "侧身回头", "双手抱胸",
    "单手扶额", "微微低头看书", "抬手整理头发", "背对镜头回头看",
    "蹲下系鞋带", "靠在墙边", "撑着下巴发呆", "双手合十",
    "伸手向前", "抱膝坐在地上", "转身离开", "低头看手机",
]
EXPRS = [
    "微笑", "面无表情", "惊讶地睁大眼", "害羞地脸红", "生气皱眉",
    "眼眶含泪", "闭眼安静", "大笑", "困惑歪头", "若有所思",
]
SCENES = [
    "教室，课桌与黑板", "走廊，窗户与光影", "天台，栏杆与天空", "公园长椅，树木",
    "卧室，书桌与台灯", "雨中，雨伞", "樱花树下", "夜晚街道，路灯",
    "图书馆书架间", "楼梯转角", "便利店门口", "海边防波堤",
    "电车车厢内", "屋顶水塔旁", "社团活动室", "校门口",
]
CAM = ["正面平视", "四分之三侧面", "仰视", "俯视", "侧面特写", "从背后看"]
FRAME = ["半身构图", "胸像特写", "全身构图", "膝盖以上", "脸部大特写"]


def build_specs():
    """60 页，每组用不同的组合策略，保证跨页不重复。"""
    specs = []
    n = 0

    def add(group, text):
        nonlocal n
        n += 1
        specs.append(("p%03d_%s" % (n, group), text, 41000 + n))

    # plain 30 页：姿势 × 表情 × 场景，逐项错开取，避免撞车
    for i in range(30):
        p = POSES[i % len(POSES)]
        e = EXPRS[(i * 3) % len(EXPRS)]
        s = SCENES[(i * 5) % len(SCENES)]
        c = CAM[(i * 7) % len(CAM)]
        f = FRAME[(i * 2) % len(FRAME)]
        add("plain", BASE + "%s，%s，%s，%s，%s。" % (f, p, e, s, c))

    # tone 10 页：背景网点（人物仍是纯线条）
    for i in range(10):
        add("tone", BASE + "%s，%s，%s，%s。背景使用网点灰调，人物保持纯线条无网点。"
            % (FRAME[i % len(FRAME)], POSES[(i + 5) % len(POSES)],
               EXPRS[(i + 2) % len(EXPRS)], SCENES[(i + 8) % len(SCENES)]))

    # bubble 8 页：带对话框
    for i in range(8):
        add("bubble", BASE + "%s，%s，%s，%s。页面上方有一个圆形对话框，"
            "对话框内写着两行中文台词，文字清晰。"
            % (FRAME[i % len(FRAME)], POSES[(i + 9) % len(POSES)],
               EXPRS[(i + 4) % len(EXPRS)], SCENES[(i + 3) % len(SCENES)]))

    # two 6 页：两个角色同框（串色测试）
    for i in range(6):
        add("two", BASE + CHAR_B + "两个少女%s，%s，%s，%s。"
            % (["面对面说话", "并肩走路", "一起坐着", "背靠背", "互相看着对方",
                "一个在前一个在后"][i],
               EXPRS[(i + 1) % len(EXPRS)], SCENES[(i + 6) % len(SCENES)],
               "全身构图"))

    # wide 6 页：人物占比小
    for i in range(6):
        add("wide", BASE + "全身远景，人物在画面中占比很小，%s，%s，%s。"
            % (POSES[(i + 12) % len(POSES)], SCENES[(i + 2) % len(SCENES)],
               "俯视全景"))
    return specs


GRAPH_HEAD = {
    "1": {"class_type": "UnetLoaderGGUF",
          "inputs": {"unet_name": "qwen-image-2.1-Q4_K_M.gguf"}},
    "2": {"class_type": "CLIPLoader",
          "inputs": {"clip_name": "qwen3vl_8b_w4a8.safetensors",
                     "type": "qwen_image", "device": "default"}},
    "3": {"class_type": "VAELoader",
          "inputs": {"vae_name": "qwen_image_2.1_vae_bf16.safetensors"}},
    "5": {"class_type": "EmptyLatentImage",
          "inputs": {"width": W, "height": H, "batch_size": 1}},
}


def build(prompt, seed, prefix):
    g = dict(GRAPH_HEAD)
    g["4"] = {"class_type": "TextEncodeQwenImage21",
              "inputs": {"clip": ["2", 0], "prompt": prompt, "negative_prompt": "",
                         "resolution": 1024}}
    g["6"] = {"class_type": "KSampler",
              "inputs": {"model": ["1", 0], "positive": ["4", 0], "negative": ["4", 1],
                         "latent_image": ["5", 0], "seed": seed, "steps": 25,
                         "cfg": 1.0, "sampler_name": "euler", "scheduler": "simple",
                         "denoise": 1.0}}
    g["7"] = {"class_type": "VAEDecode", "inputs": {"samples": ["6", 0], "vae": ["3", 0]}}
    g["8"] = {"class_type": "SaveImage",
              "inputs": {"images": ["7", 0], "filename_prefix": "book_" + prefix}}
    return g


def api(path, payload=None, timeout=30):
    data = json.dumps(payload).encode() if payload is not None else None
    req = urllib.request.Request(HOST + path, data=data,
                                 headers={"Content-Type": "application/json"})
    with urllib.request.urlopen(req, timeout=timeout) as r:
        return json.loads(r.read())


def wait(pid, limit_s=900):
    t0 = time.time()
    while True:
        time.sleep(4)
        try:
            h = api("/history/%s" % pid)
        except urllib.error.URLError:
            continue
        if pid in h:
            st = h[pid]["status"]
            if st.get("status_str") == "error":
                raise RuntimeError(json.dumps(st.get("messages", [])[-3:],
                                              ensure_ascii=False)[:1200])
            imgs = [i for o in h[pid]["outputs"].values() for i in o.get("images", [])]
            return imgs, time.time() - t0
        if time.time() - t0 > limit_s:
            raise TimeoutError("超过 %ds 还没出图" % limit_s)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--only", default="", help="只造组名含该串的")
    ap.add_argument("--limit", type=int, default=None)
    ap.add_argument("--force", action="store_true")
    ap.add_argument("--list", action="store_true")
    args = ap.parse_args()

    specs = [s for s in build_specs() if args.only in s[0]] if args.only else build_specs()
    if args.limit:
        specs = specs[:args.limit]
    if args.list:
        for n, p, s in specs:
            print("%-16s seed=%-6d %s" % (n, s, p[:80]))
        print("共 %d 页" % len(specs))
        return

    os.environ.setdefault("no_proxy", "127.0.0.1,localhost")
    try:
        api("/system_stats", timeout=5)
    except Exception as e:
        print("ComfyUI 没起来（%s）。先启动 C:\\Users\\17003\\ComfyUI 里的 main.py" % e)
        sys.exit(1)
    os.makedirs(DEST, exist_ok=True)

    t0 = time.time()
    done = 0
    for name, prompt, seed in specs:
        dst = os.path.join(DEST, name + ".png")
        if os.path.exists(dst) and not args.force:
            print("[%s] 已存在，跳过" % name, flush=True)
            continue
        print("[%s] 排队…" % name, flush=True)
        pid = api("/prompt", {"prompt": build(prompt, seed, name)})["prompt_id"]
        imgs, dt = wait(pid)
        if not imgs:
            print("[%s] 没出图" % name, flush=True)
            continue
        sub = imgs[0].get("subfolder", "")
        src = os.path.join(COMFY_OUT, sub, imgs[0]["filename"])
        with open(src, "rb") as f:
            data = f.read()
        with open(dst, "wb") as f:
            f.write(data)
        done += 1
        el = time.time() - t0
        print("[%s] %.0fs 出图（累计 %d 页 / %.1f 分钟，剩约 %.0f 分钟）" % (
            name, dt, done, el / 60, (len(specs) - done) * dt / 60), flush=True)

    print("完成：%d 页，用时 %.1f 分钟 → %s" % (done, (time.time() - t0) / 60, DEST))


if __name__ == "__main__":
    main()
