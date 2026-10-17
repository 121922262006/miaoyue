"""双语模型对照探针（T2 补充）：同一页分别用 CH / JA 识别模型跑，比"谁更像本页语言"。

背景：只用 rec_ja 识别时，**中文页会被日文模型硬译成一片假名乱码**
（实测：中文页 → 'メモ一吉聖町井ホ十公公言宗古ヨE古...'，假名占比 0.28 → 被 LangGate 误判生肉）。
所以语言判定不能只看"rec_ja 的输出里假名多不多"，而要比**两个模型谁更自信**：

  - 中文页：rec_ch 置信高、输出是通顺汉字；rec_ja 置信低、输出是乱码
  - 日文页：rec_ja 置信高；rec_ch 低

用法: python lang_probe2.py <图片...>
"""
import sys
import pathlib
import numpy as np
import onnxruntime as ort
from PIL import Image

ort.set_default_logger_severity(3)
HERE = pathlib.Path(__file__).parent
DET = HERE / "det.onnx"
REC_JA = HERE / "rec_ja_v3.onnx"
DICT_JA = HERE / "japan_v3_dict.txt"
REC_CH = HERE / "rec_ch.onnx"
DICT_CH = HERE / "ch_dict.txt"


def load_chars(dict_path):
    lines = [l for l in dict_path.read_text(encoding="utf-8").split("\n") if l != ""]
    return ["<blank>"] + lines + [" "]


def is_kana(c):
    o = ord(c)
    return (0x3041 <= o <= 0x309F) or (0x30A0 <= o <= 0x30FF) or \
        (0x31F0 <= o <= 0x31FF) or (0xFF66 <= o <= 0xFF9D)


def is_meaningful(c):
    o = ord(c)
    return is_kana(c) or (0x4E00 <= o <= 0x9FFF) or (0x3400 <= o <= 0x4DBF) or c.isalnum()


def kana_ratio(text):
    k = t = 0
    for c in text:
        if not is_meaningful(c):
            continue
        t += 1
        if is_kana(c):
            k += 1
    return (k / t if t else 0.0)


# 复用 raw_ratio_probe 的 det / 合并 / 裁剪，只换 rec
import raw_ratio_probe as P


def rec_full(sess, img, box, chars, rec_h=48, max_w=1200):
    """返回 (文本, 平均置信)。"""
    x0, y0, x1, y1 = box
    crop = img[max(0, y0):y1, max(0, x0):x1]
    if crop.size == 0:
        return "", 0.0
    vertical = (y1 - y0) > (x1 - x0) * 1.2
    pil = Image.fromarray(crop)
    if vertical:
        pil = pil.rotate(-90, expand=True)
    cw, ch = pil.size
    tw = max(16, min(max_w, int(round(rec_h * cw / max(1, ch)))))
    pil = pil.resize((tw, rec_h), Image.BILINEAR)
    arr = (np.array(pil, dtype=np.float32) / 255.0 - 0.5) / 0.5
    arr = arr.transpose(2, 0, 1)[None].astype(np.float32)
    out = sess.run(None, {sess.get_inputs()[0].name: arr})[0][0]
    idx = out.argmax(axis=1)
    probs = out.max(axis=1)
    res, confs, prev = [], [], -1
    for i, k in enumerate(idx):
        if k != 0 and k != prev and k < len(chars):
            res.append(chars[k])
            confs.append(float(probs[i]))
        prev = k
    return "".join(res), (float(np.mean(confs)) if confs else 0.0)


def run_model(sess, chars, det, img):
    prob, sx, sy = P.det_map(det, img)
    raw = P.components((prob > 0.3).astype(np.uint8), prob)
    merged = P.merge_boxes(raw)
    boxes = [[int(b[0] * sx), int(b[1] * sy), int(b[2] * sx), int(b[3] * sy)] for b in merged]
    boxes = [b for b in boxes if (b[2] - b[0]) > 8 and (b[3] - b[1]) > 8]
    texts, confs = [], []
    for b in boxes:
        t, c = rec_full(sess, img, b, chars)
        if t.strip():
            texts.append(t)
            confs.append(c)
    joined = "".join(texts)
    return joined, (float(np.mean(confs)) if confs else 0.0), len(boxes)


CONF_MARGIN = 0.02   # 与 LangGate.CONF_MARGIN 一致


def decide(ch_conf, ja_conf, ja_text):
    """与 Kotlin 侧 LangGate.decide 完全同口径的判定（三例实测数据正是这样定出来的）。"""
    if ja_conf > ch_conf + CONF_MARGIN:
        return True
    if ch_conf > ja_conf + CONF_MARGIN:
        return False
    return kana_ratio(ja_text) >= P.KANA_RATIO_THRESHOLD


def main():
    args = [a for a in sys.argv[1:] if not a.startswith("--")]
    mode = next((a for a in sys.argv[1:] if a.startswith("--")), None)
    cja = load_chars(DICT_JA)
    cch = load_chars(DICT_CH)
    det = ort.InferenceSession(str(DET), providers=["CPUExecutionProvider"])
    ja = ort.InferenceSession(str(REC_JA), providers=["CPUExecutionProvider"])
    ch = ort.InferenceSession(str(REC_CH), providers=["CPUExecutionProvider"])

    if mode == "--cbz":
        srcs = P.iter_cbz(args[0])
    elif mode == "--dir":
        srcs = P.iter_images(args[:1])
    else:
        srcs = P.iter_images(args)

    rows = []
    for name, loader in srcs:
        try:
            img = loader()
        except Exception as e:
            print(f"  跳过 {name}: {e}")
            continue
        t_ja, c_ja, nb = run_model(ja, cja, det, img)
        t_ch, c_ch, _ = run_model(ch, cch, det, img)
        raw = decide(c_ch, c_ja, t_ja)
        rows.append((name, c_ch, c_ja, kana_ratio(t_ja), raw))
        print(f"\n=== {name}  框 {nb} ===")
        print(f"  JA  conf={c_ja:.3f} kana={kana_ratio(t_ja):.3f}  {t_ja[:60]}")
        print(f"  CH  conf={c_ch:.3f} kana={kana_ratio(t_ch):.3f}  {t_ch[:60]}")
        print(f"  → {'生肉（值得翻译）' if raw else '非生肉（跳过翻译）'}   "
              f"(CH {c_ch:.3f} vs JA {c_ja:.3f})")

    if not rows:
        print("没有可处理的图片")
        return
    raw_cnt = sum(1 for r in rows if r[4])
    print("\n===== 汇总（双模型置信判定，与 LangGate 同口径）=====")
    print(f"总页数 {len(rows)}，判为生肉 {raw_cnt} 页，生肉占比 {raw_cnt / len(rows):.1%}")
    if raw_cnt / len(rows) < 0.10:
        print("结论：生肉占比 < 10% → 按 09 文档 §3.4，翻译功能**暂不立项**。")
    else:
        print("结论：生肉占比 ≥ 10% → 可考虑立项（仍需确认识别置信与检测器可用性）。")


if __name__ == "__main__":
    main()
