package com.dsh.comic.translate

import org.json.JSONObject

/**
 * manifest 的导出 / 导入：让 PC 精修后的译文能回传手机。
 *
 * ## 为什么直接用 manifest.json 当交换格式
 *
 * 它本来就逐气泡存了 `{l,t,r,b,v,ja,zh}` + `schemaVersion`，PC 侧只要有这几个字段
 * 就能精修（字体/对齐/竖排/气泡位置）。**不另造一套格式**——多一套格式就多一处
 * 字段漂移，而漂移的后果是"PC 改好了，手机读不进去"。
 *
 * ## 导入的安全边界
 *
 * 文件来自外部（分享/网盘/陌生人），所以校验从严：
 * - schemaVersion 必须匹配（字段语义随版本变，读错版本会得到错位译文）；
 * - 页号、气泡数、文本长度都有上限（防止一个畸形文件撑爆内存或画裂屏幕）；
 * - 坐标必须是非负且 right>left / bottom>top（否则 BubbleRenderer 会算出负宽高的 Rect）。
 *
 * 这些校验全是纯函数，能用 JVM 单测钉住 —— 不依赖 Android IO。
 */
object ManifestIo {

    /** 目前接受的 manifest 版本；与 TranslateStore.SCHEMA_VERSION 保持一致。 */
    const val SUPPORTED_SCHEMA = 1

    /** 单本书最多导入多少页（一本超长漫画 500 页足够，再多大概率是错文件）。 */
    private const val MAX_PAGES = 2000

    /** 单页最多多少气泡（真机实测一页最多 ~30，留足余量）。 */
    private const val MAX_BUBBLES_PER_PAGE = 200

    /** 单句原文/译文最长多少字符（防超长串把渲染排版拖死）。 */
    private const val MAX_TEXT_LEN = 2000

    /** 坐标上限（页面像素，超过 20000 必然是错文件）。 */
    private const val MAX_COORD = 20_000

    /** 导入结果。 */
    data class Result(
        val pages: Map<Int, PageTranslation>,
        val skipped: Int,
    )

    /**
     * 解析外部 manifest。任何不合规都整份拒绝（返回 null），而不是"能读几条读几条" ——
     * 半份导入会让用户以为 PC 的修改生效了，实际只生效了一部分，比明确失败更难查。
     *
     * @param expectedKey 当前章 key；非空时必须与文件里的 bookKey 一致。
     * 防的是"导错书"——用户从网盘拿了别的书的 manifest，文件名改成自己的导进来，
     * 不校验就会把别人的译文覆盖到本书（且坐标/气泡全对不上，重渲出一片混乱）。
     */
    fun parse(text: String, expectedKey: String? = null): Result? {
        if (text.length > 40 * 1024 * 1024) return null // 40MB 上限，防 OOM
        val root = runCatching { JSONObject(text) }.getOrNull() ?: return null
        if (root.optInt("schemaVersion", -1) != SUPPORTED_SCHEMA) return null
        if (expectedKey != null && root.optString("bookKey") != expectedKey) return null

        val pagesObj = root.optJSONObject("pages") ?: return null
        if (pagesObj.length() > MAX_PAGES) return null

        val out = LinkedHashMap<Int, PageTranslation>()
        val keys = pagesObj.keys()
        var skipped = 0
        while (keys.hasNext()) {
            val k = keys.next()
            val idx = k.toIntOrNull() ?: return null
            // R21：只接受规范十进制页号（"3"，不接受 "03"/"+3"）：否则同一页可被两个键覆盖，且无法与导出格式互认
            if (idx < 0 || idx >= MAX_PAGES || k != idx.toString()) return null
            val obj = pagesObj.optJSONObject(k) ?: return null

            val bubblesArr = obj.optJSONArray("bubbles") ?: return null
            if (bubblesArr.length() > MAX_BUBBLES_PER_PAGE) return null
            val bubbles = ArrayList<Bubble>(bubblesArr.length())
            for (i in 0 until bubblesArr.length()) {
                val b = bubblesArr.optJSONObject(i) ?: return null
                val ja = b.optString("ja")
                if (ja.isEmpty() || ja.length > MAX_TEXT_LEN) return null
                val l = b.optInt("l", -1); val t = b.optInt("t", -1)
                val r = b.optInt("r", -1); val bm = b.optInt("b", -1)
                if (l < 0 || t < 0 || r <= l || bm <= t) return null
                if (r > MAX_COORD || bm > MAX_COORD) return null
                bubbles += Bubble(
                    rect = android.graphics.Rect(l, t, r, bm),
                    text = ja,
                    lines = listOf(ja),
                    vertical = b.optBoolean("v"),
                )
            }

            val zhObj = obj.optJSONObject("zh") ?: return null
            if (zhObj.length() > MAX_BUBBLES_PER_PAGE) return null
            val zh = LinkedHashMap<String, String>()
            val zk = zhObj.keys()
            while (zk.hasNext()) {
                val key = zk.next()
                val value = zhObj.optString(key)
                if (key.length > MAX_TEXT_LEN || value.length > MAX_TEXT_LEN) return null
                zh[key] = value
            }
            if (zh.isEmpty()) { skipped++; continue } // 没有译文的页不导入（避免清空已有译文）

            // rendered 一律不认：PC 回传的文件名在本机无意义，且 PC 改过气泡后旧图必然过期。
            // 真正的重渲由调用方按 bubbles+zh 现画（见 ReaderActivity 的导入流程）。
            out[idx] = PageTranslation(
                index = idx,
                bubbles = bubbles,
                zh = zh,
                rendered = null,
                updatedAt = obj.optLong("updatedAt", System.currentTimeMillis()),
            )
        }
        if (out.isEmpty()) return null
        return Result(out, skipped)
    }

    /**
     * 把导入页合并进现有 manifest：同页号以**导入方为准**（用户显式导入 PC 成果，是信任 PC 的意思），
     * 其余页原样保留。纯函数，不碰 IO。
     */
    fun merge(
        current: Map<Int, PageTranslation>,
        imported: Map<Int, PageTranslation>,
    ): Map<Int, PageTranslation> {
        val out = LinkedHashMap(current)
        for ((idx, page) in imported) {
            // 保留本机已有的 renderedName 是错的：PC 改过气泡/译文，旧图必须作废。
            // 这里置 null，调用方看到 null 会删 jpg 并重渲。
            out[idx] = page.copy(rendered = null, updatedAt = System.currentTimeMillis())
        }
        return out
    }
}
