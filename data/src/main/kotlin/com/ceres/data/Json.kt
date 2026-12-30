package com.ceres.data
import com.ceres.data.units.FastDouble


sealed class JsonValue {
    object Null : JsonValue() {
        override fun toString() = "null"
    }

    data class Bool(val value: Boolean) : JsonValue() {
        override fun toString() = value.toString()
    }

    /** A number kept as raw source text; parse on demand. */
    data class Num(val raw: String) : JsonValue() {
        val isInteger: Boolean get() = raw.indexOf('.') < 0 && raw.indexOf('e') < 0 && raw.indexOf('E') < 0
        fun toDoubleOr(default: Double): Double = FastDouble.parse(raw) ?: default
        fun toLongOr(default: Long): Long =
            FastDouble.parse(raw)?.toLong() ?: raw.toLongOrNull() ?: default
        override fun toString() = raw
    }

    data class Str(val value: String) : JsonValue() {
        override fun toString() = value
    }

    data class Arr(val items: List<JsonValue>) : JsonValue() {
        val size: Int get() = items.size
        override fun toString() = "[${items.size} items]"
    }

    data class Obj(val fields: Map<String, JsonValue>) : JsonValue() {
        val size: Int get() = fields.size
        override fun toString() = "{${fields.size} keys}"
    }

    // ---- generic accessors -------------------------------------------------

    private val obj: Obj? get() = this as? Obj
    private val arr: Arr? get() = this as? Arr

    /** `v["data"]` — null-safe. */
    operator fun get(key: String): JsonValue? = obj?.fields?.get(key)

    /** `v.path("data", "diff")` — walks nested objects, null as soon as a hop is missing. */
    fun path(vararg keys: String): JsonValue? {
        var cur: JsonValue? = this
        for (k in keys) {
            cur = cur?.get(k) ?: return null
            if (cur is Null) return null
        }
        return cur
    }

    fun asArray(): List<JsonValue> = arr?.items ?: emptyList()

    fun asObject(): Map<String, JsonValue> = obj?.fields ?: emptyMap()

    fun asStringOrNull(): String? = when (this) {
        is Str -> value
        is Num -> raw
        is Bool -> value.toString()
        else -> null
    }

    /** Eastmoney happily returns "-" for "not applicable"; treat any non-numeric as the default. */
    fun asDoubleOr(default: Double = 0.0): Double = when (this) {
        is Num -> toDoubleOr(default)
        is Str -> FastDouble.parse(value.trim()) ?: default
        else -> default
    }

    fun asLongOr(default: Long = 0L): Long = when (this) {
        is Num -> toLongOr(default)
        is Str -> FastDouble.parse(value.trim())?.toLong() ?: default
        else -> default
    }

    fun asIntOr(default: Int = 0): Int = asLongOr(default.toLong()).toInt()

    fun asBoolOr(default: Boolean = false): Boolean = when (this) {
        is Bool -> value
        is Str -> value == "true" || value == "1"
        is Num -> toDoubleOr(0.0) != 0.0
        else -> default
    }

    fun isNullOrMissing(): Boolean = this is Null

    /** Convenience: `json.num("f2")`, `json.str("f14")`, `json.arr("diff")`. */
    fun num(key: String, default: Double = 0.0): Double = get(key)?.asDoubleOr(default) ?: default
    fun str(key: String, default: String = ""): String = get(key)?.asStringOrNull() ?: default
    fun bool(key: String, default: Boolean = false): Boolean = get(key)?.asBoolOr(default) ?: default
    fun child(key: String): JsonValue? = get(key)
    fun list(key: String): List<JsonValue> = get(key)?.asArray() ?: emptyList()

    companion object {
        val EMPTY_OBJ: JsonValue = Obj(emptyMap())
    }
}

object Json {

    /** Throws [IllegalArgumentException] on malformed input. */
    fun parse(text: String): JsonValue {
        val p = Parser(text)
        p.skipWs()
        val v = p.readValue()
        p.skipWs()
        if (!p.eof()) throw IllegalArgumentException("trailing data at ${p.pos}")
        return v
    }

    /** Returns null instead of throwing — what network callers want. */
    fun tryParse(text: String): JsonValue? = try {
        parse(text)
    } catch (t: Throwable) {
        null
    }

    /**
     * Some eastmoney endpoints answer with `var ajaxResult={...};` or a jsonp wrapper.
     * Strip everything up to the first `{` or `[` and the trailing `;`/`)`.
     */
    fun parseLoose(text: String): JsonValue? {
        val trimmed = text.trim()
        val objStart = trimmed.indexOf('{')
        val arrStart = trimmed.indexOf('[')
        val start = when {
            objStart < 0 -> arrStart
            arrStart < 0 -> objStart
            else -> minOf(objStart, arrStart)
        }
        if (start < 0) return null
        var end = trimmed.length
        val lastObj = trimmed.lastIndexOf('}')
        val lastArr = trimmed.lastIndexOf(']')
        val stop = maxOf(lastObj, lastArr)
        if (stop >= 0) end = stop + 1
        return tryParse(trimmed.substring(start, end))
    }

    private class Parser(private val s: String) {
        var pos = 0

        fun eof() = pos >= s.length

        fun skipWs() {
            while (pos < s.length) {
                val c = s[pos]
                if (c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == '\uFEFF') pos++ else break
            }
        }

        fun readValue(): JsonValue {
            if (eof()) throw IllegalArgumentException("unexpected end of input")
            return when (val c = s[pos]) {
                '{' -> readObject()
                '[' -> readArray()
                '"' -> JsonValue.Str(readString())
                't' -> readLiteral("true", JsonValue.Bool(true))
                'f' -> readLiteral("false", JsonValue.Bool(false))
                'n' -> readLiteral("null", JsonValue.Null)
                else -> {
                    if (c == '-' || c == '+' || (c in '0'..'9') || c == '.') readNumber()
                    else throw IllegalArgumentException("unexpected char '$c' at $pos")
                }
            }
        }

        private fun readLiteral(lit: String, value: JsonValue): JsonValue {
            if (pos + lit.length > s.length || s.regionMatches(pos, lit, 0, lit.length).not()) {
                throw IllegalArgumentException("bad literal at $pos")
            }
            pos += lit.length
            return value
        }

        private fun readObject(): JsonValue {
            pos++ // {
            val map = LinkedHashMap<String, JsonValue>()
            skipWs()
            if (!eof() && s[pos] == '}') {
                pos++
                return JsonValue.Obj(map)
            }
            while (true) {
                skipWs()
                if (eof() || s[pos] != '"') throw IllegalArgumentException("expected key at $pos")
                val key = readString()
                skipWs()
                if (eof() || s[pos] != ':') throw IllegalArgumentException("expected ':' at $pos")
                pos++
                skipWs()
                map[key] = readValue()
                skipWs()
                if (eof()) throw IllegalArgumentException("unterminated object")
                when (s[pos]) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return JsonValue.Obj(map)
                    }
                    else -> throw IllegalArgumentException("expected ',' or '}' at $pos")
                }
            }
        }

        private fun readArray(): JsonValue {
            pos++ // [
            val items = ArrayList<JsonValue>()
            skipWs()
            if (!eof() && s[pos] == ']') {
                pos++
                return JsonValue.Arr(items)
            }
            while (true) {
                skipWs()
                items.add(readValue())
                skipWs()
                if (eof()) throw IllegalArgumentException("unterminated array")
                when (s[pos]) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return JsonValue.Arr(items)
                    }
                    else -> throw IllegalArgumentException("expected ',' or ']' at $pos")
                }
            }
        }

        private fun readString(): String {
            pos++ // opening quote
            val sb = StringBuilder()
            while (true) {
                if (eof()) throw IllegalArgumentException("unterminated string")
                val c = s[pos++]
                when {
                    c == '"' -> return sb.toString()
                    c == '\\' -> {
                        if (eof()) throw IllegalArgumentException("bad escape")
                        when (val e = s[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (pos + 4 > s.length) throw IllegalArgumentException("bad \\u escape")
                                val code = s.substring(pos, pos + 4).toIntOrNull(16)
                                    ?: throw IllegalArgumentException("bad \\u escape")
                                pos += 4
                                sb.append(code.toChar())
                            }
                            else -> throw IllegalArgumentException("bad escape '\\$e' at $pos")
                        }
                    }
                    else -> sb.append(c)
                }
            }
        }

        private fun readNumber(): JsonValue {
            val start = pos
            if (pos < s.length && (s[pos] == '-' || s[pos] == '+')) pos++
            while (pos < s.length) {
                val c = s[pos]
                if (c in '0'..'9' || c == '.' || c == 'e' || c == 'E' ||
                    ((c == '-' || c == '+') && (s[pos - 1] == 'e' || s[pos - 1] == 'E'))
                ) pos++ else break
            }
            if (pos == start) throw IllegalArgumentException("bad number at $start")
            return JsonValue.Num(s.substring(start, pos))
        }
    }
}
