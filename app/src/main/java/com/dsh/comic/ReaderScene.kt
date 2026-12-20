package com.dsh.comic

/**
 * 阅读器进程重建时临时挂在 Bundle 上的现场（不落盘，存活不过 Activity 重建）。
 *
 * 进程在翻页/拖动间隙被杀、`onPause` 兜底写还没跑到时，SharedPreferences 里仍是上一保存点；
 * 这一层把内存里当前书 key / 章 / 页 / 页内比例带到重建后的 onCreate。落盘格式与 `Prefs.lastPage`
 * / `Prefs.lastPos` 都不动，Bundle 只是比落盘更接近当下的一层兜底。
 *
 * @property bookKey 书级键，与 ReaderActivity.bookKeyOf 同源；重建后书 key 不一致就拒绝采用。
 * @property chIndex 视口所在章下标；-1 表示无章目录（书架直接打开的单文件）。
 * @property pageIndex 章内当前页下标。
 * @property ratio 页内滚动比例 [0,1]，条漫定位用；页漫恒为 0。
 */
internal data class ReaderScene(
    val bookKey: String,
    val chIndex: Int,
    val pageIndex: Int,
    val ratio: Float,
) {

    /** 序列化成 Bundle 字符串；字段间用单元分隔符（US），避开书 key 里可能出现的 `|` `:`。 */
    fun encode(): String = buildString {
        append(bookKey); append(US)
        append(chIndex); append(US)
        append(pageIndex); append(US)
        append(ratio)
    }

    companion object {
        private const val US = '\u001F'

        /**
         * 解析 Bundle 值；任何脏值都返回 null（调用方据此退回旧的落盘恢复路径，绝不抛）。
         *
         * - 段数不对 / 数字解析不了 → null
         * - 书 key 为空、页下标为负 → null；章下标允许 -1（无章目录）
         * - ratio 为 NaN / Infinity → null；越界夹回 [0,1]
         */
        fun decode(raw: String?): ReaderScene? {
            if (raw.isNullOrBlank()) return null
            val p = raw.split(US)
            if (p.size != 4) return null
            val book = p[0].trim()
            val ch = p[1].trim().toIntOrNull() ?: return null
            val pg = p[2].trim().toIntOrNull() ?: return null
            val r = p[3].trim().toFloatOrNull() ?: return null
            if (book.isEmpty() || ch < -1 || pg < 0) return null
            if (r.isNaN() || r.isInfinite()) return null
            return ReaderScene(book, ch, pg, r.coerceIn(0f, 1f))
        }

        /** 重建后书 key 一致（且非空）才允许采用这份现场。 */
        fun matches(scene: ReaderScene, bookKey: String): Boolean =
            bookKey.isNotEmpty() && scene.bookKey == bookKey
    }
}
