package com.dsh.comic.source

/**
 * 整数四则表达式求值（含括号、正负号、* / %）。
 *
 * 移植自 comic-forge `engine/lib/src/analyzer/rule_analyzer.dart` 的 `evalArithmetic`。
 * 表达式含任何非运算字符则返回 null（不抛错、不 eval）。
 */
object Arithmetic {

    /** 求值纯算术表达式，如 `48*(searchPage-1)` 代入后的 `48*(2-1)`。 */
    fun eval(expr: String): String? {
        val s = expr.replace(Regex("""\s+"""), "")
        if (s.isEmpty()) return null
        return ArithEval(s).parseAll()
    }

    private class ArithEval(private val s: String) {
        private var pos = 0

        fun parseAll(): String? {
            val v = parseExpr() ?: return null
            if (pos != s.length) return null
            return v.toString()
        }

        // expr := term (('+'|'-') term)*
        private fun parseExpr(): Int? {
            var v = parseTerm() ?: return null
            while (pos < s.length && (s[pos] == '+' || s[pos] == '-')) {
                val op = s[pos++]
                val r = parseTerm() ?: return null
                v = if (op == '+') v + r else v - r
            }
            return v
        }

        // term := unary (('*'|'/'|'%') unary)*
        private fun parseTerm(): Int? {
            var v = parseUnary() ?: return null
            while (pos < s.length && (s[pos] == '*' || s[pos] == '/' || s[pos] == '%')) {
                val op = s[pos++]
                val r = parseUnary() ?: return null
                if ((op == '/' || op == '%') && r == 0) return null
                v = when (op) {
                    '*' -> v * r
                    '/' -> v / r
                    else -> v % r
                }
            }
            return v
        }

        // unary := ('-'|'+')* atom
        private fun parseUnary(): Int? {
            if (pos < s.length && s[pos] == '-') {
                pos++
                val v = parseUnary() ?: return null
                return -v
            }
            if (pos < s.length && s[pos] == '+') {
                pos++
                return parseUnary()
            }
            return parseAtom()
        }

        // atom := '(' expr ')' | number
        private fun parseAtom(): Int? {
            if (pos < s.length && s[pos] == '(') {
                pos++
                val v = parseExpr() ?: return null
                if (pos >= s.length || s[pos] != ')') return null
                pos++
                return v
            }
            val start = pos
            while (pos < s.length && s[pos].isDigit()) pos++
            if (pos == start) return null
            return s.substring(start, pos).toIntOrNull()
        }
    }
}
