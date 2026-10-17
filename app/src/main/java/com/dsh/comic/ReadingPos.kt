package com.dsh.comic

/**
 * 书级「读到哪里」（P0-9 S3 进度双写的第二层）。
 *
 * 跨章连续滚动之后，一本书的进度不再是"第几页"——用户可能停在第 2 章的第 5 页。
 * [Prefs.lastPage] 记的是"**某一章**读到哪里"（键是章 key），这一层记的是"**这本书**
 * 读到哪里"（键是书 key）：「继续阅读」靠它直接进对的章。
 *
 * 为什么存成一个字符串而不是三个 int：SharedPreferences 原生支持 String，
 * 老版本没有这个键时 [parse] 自然返回 null（无缝迁移），也不用为此加一张表。
 * 格式 `"chIndex:pageIndex:ratio"`，见 [format]。
 */
data class ReadingPos(val chIndex: Int, val pageIndex: Int, val ratio: Float) {

    /** 序列化成存储用的字符串。 */
    fun format(): String = "$chIndex:$pageIndex:$ratio"

    companion object {
        /**
         * 解析存储值；**任何脏值都返回 null**（调用方据此退回旧行为，绝不抛）。
         *
         * - 段数不对 / 数字解析不了 → null（老数据、被手改坏的配置）
         * - chIndex 或 pageIndex 为负 → null（不可能是合法进度）
         * - ratio 越界 → **夹回 [0,1]**，比例失点真没关系，把章丢了用户才会真的回到第一页
         * - ratio 是 NaN / Infinity → null：这两种值穿得过 `coerceIn`
         *   （`NaN < 0f` 为 false，会被原样留下），写进盘里下次读出来还是 NaN
         */
        fun parse(s: String?): ReadingPos? {
            if (s.isNullOrBlank()) return null
            val p = s.split(':')
            if (p.size != 3) return null
            val ch = p[0].trim().toIntOrNull() ?: return null
            val pg = p[1].trim().toIntOrNull() ?: return null
            val r = p[2].trim().toFloatOrNull() ?: return null
            if (r.isNaN() || r.isInfinite()) return null
            if (ch < 0 || pg < 0) return null
            return ReadingPos(ch, pg, r.coerceIn(0f, 1f))
        }
    }
}
