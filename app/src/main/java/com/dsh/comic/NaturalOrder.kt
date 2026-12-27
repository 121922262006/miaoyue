package com.dsh.comic

/**
 * 自然排序：让 page2 排在 page10 前面（漫画页序几乎都是 1,2,3...10，字典序会排错）。
 */
object NaturalOrder : Comparator<String> {
    override fun compare(a: String, b: String): Int {
        var i = 0
        var j = 0
        while (i < a.length && j < b.length) {
            val ca = a[i]
            val cb = b[j]
            if (ca.isDigit() && cb.isDigit()) {
                var x = i
                while (x < a.length && a[x].isDigit()) x++
                var y = j
                while (y < b.length && b[y].isDigit()) y++
                val na = a.substring(i, x).trimStart('0')
                val nb = b.substring(j, y).trimStart('0')
                val c = if (na.length != nb.length) na.length - nb.length else na.compareTo(nb)
                if (c != 0) return c
                i = x
                j = y
            } else {
                val c = ca.lowercaseChar().compareTo(cb.lowercaseChar())
                if (c != 0) return c
                i++
                j++
            }
        }
        // R33：旧实现直接 `a.length - b.length` 收尾。数字段相等但一侧已结束、另一侧还有非数字
        // 后缀时（如 "a01" vs "a1x" 长度相同）会返回 0，等价关系不具传递性，可能触发
        // TimSort "Comparison method violates its general contract"；改成先看哪边还有剩余字符，
        // 两边同时结束才用长度差（保留 "a01" > "a1" 的既有排序语义）。
        return when {
            i < a.length -> 1
            j < b.length -> -1
            else -> a.length - b.length
        }
    }
}
