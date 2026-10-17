package com.dsh.comic.source

import org.json.JSONArray
import org.json.JSONObject

/**
 * JSON 工具：把 JSON 文本解码成 Kotlin 原生容器（Map/List/String/Number/Boolean/null），
 * 语义对齐 Dart 的 `jsonDecode`，供 JSONPath 求值直接遍历。
 */
object Json {

    /** 解码为 Kotlin 容器；失败返回 null。 */
    fun decode(text: String): Any? = try {
        fromJsonOrg(JSONObject.wrap(org.json.JSONTokener(text).nextValue()))
    } catch (_: Throwable) {
        null
    }

    /**
     * 解码一个 **JSON 对象文本** 为 `Map`。
     *
     * 存在的意义是把"`decode` 对 JSON object 一定返回 `LinkedHashMap<String, Any?>`"
     * 这条不变量**收在一个地方**，调用方不必再写 `as? Map<String, Any?>`
     * （那样每个调用点都会产生一条 `Unchecked cast` 警告，且**每处都要自己记得判空**）。
     *
     * 不变量依据见本文件 [fromJsonOrg]：`JSONObject` 分支构造的就是
     * `LinkedHashMap<String, Any?>`。非对象（数组/标量）或解析失败 → 返回 null。
     */
    @Suppress("UNCHECKED_CAST")
    fun decodeMap(text: String): Map<String, Any?>? = decode(text) as? Map<String, Any?>

    private fun fromJsonOrg(v: Any?): Any? = when (v) {
        null, JSONObject.NULL -> null
        is JSONObject -> {
            val m = LinkedHashMap<String, Any?>()
            v.keys().forEach { k -> m[k] = fromJsonOrg(v.opt(k)) }
            m
        }
        is JSONArray -> {
            val l = ArrayList<Any?>(v.length())
            for (i in 0 until v.length()) l.add(fromJsonOrg(v.opt(i)))
            l
        }
        is Map<*, *> -> {
            val m = LinkedHashMap<String, Any?>()
            v.forEach { (k, value) -> if (k != null) m[k.toString()] = fromJsonOrg(value) }
            m
        }
        is List<*> -> v.map { fromJsonOrg(it) }
        else -> v
    }

    /** 编码为 JSON 文本（用于把 List/Map 命中字符串化）。 */
    fun encode(v: Any?): String {
        val sb = StringBuilder()
        write(sb, v)
        return sb.toString()
    }

    private fun write(sb: StringBuilder, v: Any?) {
        when (v) {
            null -> sb.append("null")
            is String -> writeString(sb, v)
            is Boolean -> sb.append(v.toString())
            is Number -> sb.append(numToString(v))
            is Map<*, *> -> {
                sb.append('{')
                var first = true
                v.forEach { (k, value) ->
                    if (!first) sb.append(',')
                    first = false
                    writeString(sb, k.toString())
                    sb.append(':')
                    write(sb, value)
                }
                sb.append('}')
            }
            is List<*> -> {
                sb.append('[')
                var first = true
                for (item in v) {
                    if (!first) sb.append(',')
                    first = false
                    write(sb, item)
                }
                sb.append(']')
            }
            else -> writeString(sb, v.toString())
        }
    }

    /** 整数型 Number 输出不带小数点（对齐 Dart 的 int.toString）。 */
    fun numToString(v: Number): String = when (v) {
        is Int, is Long, is Short, is Byte -> v.toString()
        is Double -> if (v == Math.floor(v) && !v.isInfinite() && Math.abs(v) < 1e15) {
            v.toLong().toString()
        } else {
            v.toString()
        }
        is Float -> numToString(v.toDouble())
        else -> v.toString()
    }

    private fun writeString(sb: StringBuilder, s: String) {
        sb.append('"')
        for (c in s) {
            when (c) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                else -> if (c < ' ') sb.append("\\u%04x".format(c.code)) else sb.append(c)
            }
        }
        sb.append('"')
    }
}
