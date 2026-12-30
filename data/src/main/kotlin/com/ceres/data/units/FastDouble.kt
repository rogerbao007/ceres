package com.ceres.data.units

/**
 * 手写 Java/Kotlin 浮点字符串文法校验后的数值解析。
 *
 * `String.toDoubleOrNull()` / `toFloatOrNull()` 会为每次调用构造 ICU 正则的
 * Pattern/Matcher；行情解析路径每秒调用数千次，既烧 CPU 又把 Matcher 堆到
 * native 内存里。这里只做一次线性字符扫描（不建 Pattern/Matcher），校验通过
 * 后再交给 JDK 的 `parseDouble`/`parseFloat`（仍走 try/catch → null）。
 *
 * 文法与 `Double.valueOf` / Kotlin `toDoubleOrNull()` 对齐：
 * - 首尾只裁剪 `c <= ' '` 的字符（不能用 `String.trim()`，它按 Char.isWhitespace
 *   会吞掉 NBSP/全角空格）；
 * - 可选正负号；`NaN` / `Infinity` 大小写敏感，可带符号；
 * - 十进制：`digits[.digits][eE[+-]digits][fFdD]`，`digits.`、`.digits` 也合法；
 * - 十六进制：`0x`/`0X` + 至少一位十六进制数字（小数点左右均可），必须带
 *   `p`/`P` 指数与可选 `[fFdD]`；
 * - 不做十六进制回落到 `toDoubleOrNull()`，非法串一律返回 null。
 */
object FastDouble {

    /** 等价于 `String.toDoubleOrNull()`，但不构造正则 Matcher。 */
    fun parse(s: String?): Double? {
        if (s == null) return null
        val start = leftTrim(s)
        if (start >= s.length) return null
        val end = rightTrim(s, start)
        if (!valid(s, start, end)) return null
        return try {
            java.lang.Double.parseDouble(s.substring(start, end))
        } catch (_: NumberFormatException) {
            null
        }
    }

    /** 等价于 `String.toFloatOrNull()`，但不构造正则 Matcher。 */
    fun parseFloat(s: String?): Float? {
        if (s == null) return null
        val start = leftTrim(s)
        if (start >= s.length) return null
        val end = rightTrim(s, start)
        if (!valid(s, start, end)) return null
        return try {
            java.lang.Float.parseFloat(s.substring(start, end))
        } catch (_: NumberFormatException) {
            null
        }
    }

    private fun leftTrim(s: String): Int {
        var i = 0
        val n = s.length
        while (i < n && s[i] <= ' ') i++
        return i
    }

    private fun rightTrim(s: String, start: Int): Int {
        var i = s.length
        while (i > start && s[i - 1] <= ' ') i--
        return i
    }

    private fun isDigit(c: Char): Boolean = c in '0'..'9'

    private fun isHexDigit(c: Char): Boolean =
        c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F'

    private fun isFloatSuffix(c: Char): Boolean = c == 'f' || c == 'F' || c == 'd' || c == 'D'

    private fun matches(s: String, at: Int, end: Int, literal: String): Boolean {
        if (end - at != literal.length) return false
        for (k in literal.indices) if (s[at + k] != literal[k]) return false
        return true
    }

    private fun valid(s: String, start: Int, end: Int): Boolean {
        var i = start
        if (s[i] == '+' || s[i] == '-') {
            i++
            if (i >= end) return false
        }
        if (matches(s, i, end, "NaN") || matches(s, i, end, "Infinity")) return true
        if (i + 1 < end && s[i] == '0' && (s[i + 1] == 'x' || s[i + 1] == 'X')) {
            return validHex(s, i + 2, end)
        }
        return validDecimal(s, i, end)
    }

    private fun validHex(s: String, from: Int, end: Int): Boolean {
        var i = from
        var digits = 0
        var dot = false
        while (i < end) {
            val c = s[i]
            if (isHexDigit(c)) {
                digits++
                i++
            } else if (c == '.' && !dot) {
                dot = true
                i++
            } else {
                break
            }
        }
        if (digits == 0) return false
        if (i >= end || (s[i] != 'p' && s[i] != 'P')) return false
        i++
        if (i < end && (s[i] == '+' || s[i] == '-')) i++
        var expDigits = 0
        while (i < end && isDigit(s[i])) {
            expDigits++
            i++
        }
        if (expDigits == 0) return false
        if (i < end && isFloatSuffix(s[i])) i++
        return i == end
    }

    private fun validDecimal(s: String, from: Int, end: Int): Boolean {
        var i = from
        var digits = 0
        while (i < end && isDigit(s[i])) {
            digits++
            i++
        }
        if (i < end && s[i] == '.') {
            i++
            while (i < end && isDigit(s[i])) {
                digits++
                i++
            }
        }
        if (digits == 0) return false
        if (i < end && (s[i] == 'e' || s[i] == 'E')) {
            i++
            if (i < end && (s[i] == '+' || s[i] == '-')) i++
            var expDigits = 0
            while (i < end && isDigit(s[i])) {
                expDigits++
                i++
            }
            if (expDigits == 0) return false
        }
        if (i < end && isFloatSuffix(s[i])) i++
        return i == end
    }
}
