# -*- coding: utf-8 -*-
"""用本机 ComfyUI（Qwen-Image-2.1）造漫画样图，补足 AI 上色的验证样本。

## 为什么需要造图

真黑白漫画页只有 `tools/real_samples` 里那 8 张，而且都是同几本书 ——
贴回方式（保亮度 / 暗部抑制）这种改动，8 张页面对"排线糊不糊""黑线染不染色"
的判断力太弱。造图能精确控制**压力条件**：

  · `bw_*`    —— 纯黑白，专挑排线密集 / 网点 / 大面积纯黑 / 小字，看线稿保不保得住；
  · `col_*`   —— 全彩，**先有真值再褪成黑白**：褪色后当输入、原彩图当基准，
                 可以量"上色准不准"（注意：项目已确认这个模型是自动上色滤镜、
                 不是色彩还原，所以这里只看"大体色相对不对"，不做像素级断言）；
  · `pastel_*` —— 低饱和粉彩，用来复现"彩度闸分不开彩页和黑白页"那个已知缺陷。

## 用法

  python tools/gen_manga_samples.py            # 全部（7 张，约 10~15 分钟）
  python tools/gen_manga_samples.py --only bw  # 只造名字含 bw 的
  python tools/gen_manga_samples.py --list     # 只列清单

前置：ComfyUI 已启动（`C:\\Users\\17003\\ComfyUI\\start_comfyui.bat`，端口 8188）。
产物落到 `tools/real_samples_gen/<name>.png`。
"""
import argparse
import json
import os
import shutil
import sys
import time
import urllib.error
import urllib.request

HOST = "http://127.0.0.1:8188"
COMFY_OUT = r"C:\Users\17003\ComfyUI\ComfyUI\output"
HERE = os.path.dirname(os.path.abspath(__file__))
DEST = os.path.join(HERE, "real_samples_gen")

W, H = 832, 1216          # 漫画单页比例（1:1.46），Qwen-Image 在 1MP 附近最稳

# (名字, 提示词, seed)
SPECS = [
    ("bw_hatch", (
        "black and white manga page, single large panel, a muscular man shouting angrily, "
        "very dense cross-hatching on his arms and face, bold solid black shadows, "
        "screentone dots in the background, thin clean ink outlines, "
        "a speech bubble with small text, high contrast grayscale ink drawing, no color"
    ), 11001),
    ("bw_city", (
        "black and white manga page, detailed city street background drawn with fine "
        "parallel hatching and halftone screentone dots, one small figure walking away, "
        "dramatic perspective, thin ink linework, grayscale, no color"
    ), 11002),
    ("bw_face", (
        "black and white manga page, close-up of a girl's face, large expressive eyes, "
        "screentone shading on the hair, fine thin line art, soft hatching on the cheeks, "
        "a black speech bubble with white text, grayscale ink drawing, no color"
    ), 11003),
    ("col_school", (
        "full-color manga page, a schoolgirl with long black hair sitting by a classroom "
        "window, warm afternoon sunlight, clean thin black outlines, flat cel shading, "
        "one speech bubble, japanese manga panel layout, vivid but natural colors"
    ), 12001),
    ("col_street", (
        "full-color manga panel, a young man in a red jacket running through a rainy neon "
        "city street at night, wet reflections, cel shading, thin ink outlines, "
        "manga style, rich saturated colors"
    ), 12002),
    ("col_park", (
        "full-color manga illustration, two characters talking in a park under cherry "
        "blossoms, pink petals, spring palette, fine line art, screentone texture on the "
        "clothes, japanese manga style"
    ), 12003),
    ("pastel_room", (
        "pastel color manga page, a girl reading a book in a soft cream and pale pink "
        "bedroom, very muted low-saturation palette, thin delicate line art, "
        "gentle watercolor wash, japanese manga style"
    ), 13001),

    # ── 0.13.49 追加：线条去色要看"多种线"，所以补一批**画风/题材差异大**的页 ──
    #    重点不是"好不好看"，而是线宽、线色、线密度的分布要不一样：
    #    · bw_action  —— 粗黑墨 + 速度线（线很黑、很粗）
    #    · bw_shoujo  —— 极细的线 + 大片网点（线很浅、很细）
    #    · bw_mecha   —— 海量细密机械线（线密度最高）
    #    · bw_night   —— 大面积涂黑 + 高光白线（**反相线稿**，判据天然抓不到）
    #    · bw_4koma   —— 四格 + 大量对白（线短、碎）
    #    · bw_body    —— 全身 + 排线阴影（线宽中等）
    #    · bw_scenery —— 远景细密线（线极密、对比低）
    #    · col_*      —— 彩色页用来确认"彩色页的线也会被去掉"这个已知副作用
    ("bw_action", (
        "black and white manga page, dynamic action scene, a fighter throwing a punch, "
        "bold thick black ink strokes, radial speed lines filling the background, "
        "large solid black shadow areas, sharp high contrast, no screentone, no color"
    ), 21001),
    ("bw_shoujo", (
        "black and white shoujo manga page, delicate close-up of a girl with very thin "
        "fine line art, huge sparkling eyes with tiny highlight lines, soft flower "
        "petals, large areas of light halftone screentone, minimal black, airy and pale, "
        "no color"
    ), 21002),
    ("bw_mecha", (
        "black and white manga page, a giant robot standing in a ruined city, extremely "
        "detailed mechanical line art, hundreds of thin panel lines and rivets, "
        "dense parallel hatching for metal shading, one pilot figure, grayscale ink, "
        "no color"
    ), 21003),
    ("bw_night", (
        "black and white manga page, night scene, a lone figure silhouetted against a "
        "bright window, most of the page filled with solid black ink, thin white "
        "highlight lines drawn on the black areas, heavy contrast, no color"
    ), 21004),
    ("bw_4koma", (
        "black and white four-panel comic strip, simple clean thin outlines, two cute "
        "characters talking, many small speech bubbles with dense japanese text, "
        "white background, minimal shading, no color"
    ), 21005),
    ("bw_body", (
        "black and white manga page, full body shot of a standing swordsman, medium "
        "weight ink outlines, parallel hatching on the clothes, screentone gradient on "
        "the background, one vertical panel border, grayscale, no color"
    ), 21006),
    ("bw_scenery", (
        "black and white manga page, wide landscape of a mountain village, extremely "
        "dense fine line work for trees and roofs, low contrast soft pencil-like lines, "
        "almost no solid black, delicate texture, no color"
    ), 21007),
    ("col_shoujo", (
        "full-color shoujo manga page, a girl with flowing hair surrounded by roses, "
        "sparkling highlights, very thin delicate outlines, pastel pink and lavender "
        "palette, flat cel shading, japanese manga style"
    ), 22001),
    ("col_action", (
        "full-color manga page, two characters clashing swords in mid air, bold black "
        "outlines, saturated red and blue rim light, speed lines, dramatic perspective, "
        "cel shading, japanese manga style"
    ), 22002),
    ("col_water", (
        "full-color watercolor style manga page, a girl standing on a seaside pier at "
        "sunset, soft wet-on-wet washes, gentle bleeding edges, thin ink outlines, "
        "warm orange and teal palette, painterly"
    ), 22003),
    ("col_dark", (
        "full-color manga page, dark moody interior, a detective in a dim room lit by a "
        "single lamp, deep shadows, muted desaturated browns and greens, thin ink "
        "outlines, film-noir lighting"
    ), 22004),
    ("col_flat", (
        "full-color manga page, super flat cel shading with very saturated primary "
        "colors, a group of three characters in school uniforms, thick clean black "
        "outlines, no gradients, pop art look, japanese manga style"
    ), 22005),
]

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
    g["8"] = {"class_type": "SaveImage", "inputs": {"images": ["7", 0],
                                                    "filename_prefix": prefix}}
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
                                              ensure_ascii=False)[:1500])
            imgs = [i for o in h[pid]["outputs"].values() for i in o.get("images", [])]
            return imgs, time.time() - t0
        if time.time() - t0 > limit_s:
            raise TimeoutError("超过 %ds 还没出图" % limit_s)
        print("   ...%.0fs" % (time.time() - t0), flush=True)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--only", default="", help="只造名字含该串的")
    ap.add_argument("--list", action="store_true")
    ap.add_argument("--force", action="store_true", help="已存在也重造")
    args = ap.parse_args()

    specs = [s for s in SPECS if args.only in s[0]] if args.only else SPECS
    if args.list:
        for n, p, s in specs:
            print("%-12s seed=%-6d %s" % (n, s, p[:70] + "..."))
        return

    os.environ.setdefault("no_proxy", "127.0.0.1,localhost")
    try:
        api("/system_stats", timeout=5)
    except Exception as e:
        print("ComfyUI 没起来（%s）。先跑 C:\\Users\\17003\\ComfyUI\\start_comfyui.bat" % e)
        sys.exit(1)
    os.makedirs(DEST, exist_ok=True)

    for name, prompt, seed in specs:
        dst = os.path.join(DEST, name + ".png")
        if os.path.exists(dst) and not args.force:
            print("[%s] 已存在，跳过（要重造加 --force）" % name, flush=True)
            continue
        print("[%s] 排队…" % name, flush=True)
        pid = api("/prompt", {"prompt": build(prompt, seed, "gen_" + name)})["prompt_id"]
        imgs, dt = wait(pid)
        if not imgs:
            print("  !! 没有输出图")
            continue
        src = os.path.join(COMFY_OUT, imgs[0]["subfolder"], imgs[0]["filename"])
        shutil.copyfile(src, dst)
        print("  -> %s（%.0fs）" % (dst, dt), flush=True)

    print("\n完成。产物在 %s" % DEST)


if __name__ == "__main__":
    main()
