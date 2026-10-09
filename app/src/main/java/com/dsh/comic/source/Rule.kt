package com.dsh.comic.source

/**
 * 单条选段规则：从上一步结果（节点/字符串）中继续提取。
 *
 * type: css | xpath | json | shorthand(id./class./tag.) | attr | self | jstemplate
 */
data class Seg(
    val type: String? = null,
    val value: String = "",
    val attr: String? = null,
    val funName: String? = null,
    val param: String? = null,
    val regex: String? = null,
    val replacement: String? = null,
) {
    override fun toString(): String =
        "Seg($type, $value" + (attr?.let { ", @$it" } ?: "") + ")"
}

/**
 * 一条完整规则 = 若干 Seg 组成的管道；管道内多段依次执行，`||` 分隔的
 * 备选规则按序尝试直到非空，`&&` 分隔的规则结果合并。
 *
 * branches: 备选分支（`||`）；每个分支是合并组（`&&`），每组是一条 Seg 管道。
 */
class Rule(val branches: List<List<List<Seg>>>) {
    val isEmpty: Boolean get() = branches.isEmpty()

    /** 正则后处理（取首个分支末段 regex/replacement，H-Viewer 语义）。 */
    val lastRegex: String?
        get() {
            for (group in branches) {
                for (pipe in group) {
                    pipe.lastOrNull()?.regex?.let { return it }
                }
            }
            return null
        }

    val lastReplacement: String?
        get() {
            for (group in branches) {
                for (pipe in group) {
                    pipe.lastOrNull()?.replacement?.let { return it }
                }
            }
            return null
        }

    companion object {
        val EMPTY = Rule(emptyList())
    }
}
