package com.iptvapi.core

/**
 * Minimal JSON reader/writer used by the engine so it stays free of Android
 * classes (and therefore unit-testable on a plain JVM).
 *
 * The writer mirrors Python's `json.dumps(..., ensure_ascii=False)` closely
 * enough for the log/cache formats shared with the upstream project, including
 * the non-standard `Infinity` token the upstream emits for IPv6 default results.
 */
object Json {

    fun parse(text: String): Any? = Parser(text).parseRoot()

    fun write(value: Any?): String {
        val sb = StringBuilder()
        writeValue(value, sb)
        return sb.toString()
    }

    @Suppress("UNCHECKED_CAST")
    fun parseObject(text: String): Map<String, Any?> = when (val v = runCatching { parse(text) }.getOrNull()) {
        is Map<*, *> -> v as Map<String, Any?>
        else -> LinkedHashMap()
    }

    private class Parser(val s: String) {
        var i = 0

        fun parseRoot(): Any? = parseValue()

        fun ws() {
            while (i < s.length && s[i].let { it == ' ' || it == '\t' || it == '\n' || it == '\r' }) i++
        }

        fun expect(word: String) {
            if (!s.startsWith(word, i)) throw IllegalArgumentException("Invalid JSON at $i")
            i += word.length
        }

        fun parseValue(): Any? {
            ws()
            if (i >= s.length) throw IllegalArgumentException("Unexpected end of JSON")
            return when (s[i]) {
                '{' -> {
                    i++
                    obj()
                }
                '[' -> {
                    i++
                    arr()
                }
                '"' -> str()
                't' -> {
                    expect("true")
                    true
                }
                'f' -> {
                    expect("false")
                    false
                }
                'n' -> {
                    expect("null")
                    null
                }
                'N' -> {
                    expect("NaN")
                    Double.NaN
                }
                'I' -> {
                    expect("Infinity")
                    Double.POSITIVE_INFINITY
                }
                else -> num()
            }
        }

        fun obj(): Map<String, Any?> {
            val map = LinkedHashMap<String, Any?>()
            ws()
            if (i < s.length && s[i] == '}') {
                i++
                return map
            }
            while (true) {
                ws()
                val key = str()
                ws()
                if (i >= s.length || s[i] != ':') throw IllegalArgumentException("Expected ':' at $i")
                i++
                map[key] = parseValue()
                ws()
                if (i >= s.length) throw IllegalArgumentException("Unterminated object")
                when (s[i]) {
                    ',' -> i++
                    '}' -> {
                        i++
                        return map
                    }
                    else -> throw IllegalArgumentException("Expected ',' or '}' at $i")
                }
            }
        }

        fun arr(): List<Any?> {
            val list = ArrayList<Any?>()
            ws()
            if (i < s.length && s[i] == ']') {
                i++
                return list
            }
            while (true) {
                list.add(parseValue())
                ws()
                if (i >= s.length) throw IllegalArgumentException("Unterminated array")
                when (s[i]) {
                    ',' -> i++
                    ']' -> {
                        i++
                        return list
                    }
                    else -> throw IllegalArgumentException("Expected ',' or ']' at $i")
                }
            }
        }

        fun str(): String {
            if (i >= s.length || s[i] != '"') throw IllegalArgumentException("Expected string at $i")
            i++
            val sb = StringBuilder()
            while (true) {
                if (i >= s.length) throw IllegalArgumentException("Unterminated string")
                val c = s[i++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        val e = s[i++]
                        when (e) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append(12.toChar())
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                val code = s.substring(i, i + 4).toInt(16)
                                i += 4
                                sb.append(code.toChar())
                            }
                            else -> throw IllegalArgumentException("Bad escape \\$e")
                        }
                    }
                    else -> sb.append(c)
                }
            }
        }

        fun num(): Any? {
            val start = i
            if (s[i] == '-') i++
            if (s.startsWith("Infinity", i)) {
                i += 8
                return Double.NEGATIVE_INFINITY
            }
            while (i < s.length && (s[i].isDigit() || s[i] == '.' || s[i] == 'e' || s[i] == 'E' || s[i] == '+' || s[i] == '-')) i++
            val token = s.substring(start, i)
            if (token.isEmpty()) throw IllegalArgumentException("Invalid JSON number at $start")
            if (token.matches(Regex("-?\\d+"))) {
                val l = token.toLongOrNull()
                if (l != null) return l
            }
            return token.toDouble()
        }
    }

    private fun writeValue(v: Any?, sb: StringBuilder) {
        when (v) {
            null -> sb.append("null")
            is String -> quote(v, sb)
            is Boolean -> sb.append(v)
            is Int, is Long, is Short, is Byte -> sb.append(v.toString())
            is Double -> writeDouble(v, sb)
            is Float -> writeDouble(v.toDouble(), sb)
            is Map<*, *> -> {
                sb.append('{')
                var first = true
                for ((k, value) in v) {
                    if (!first) sb.append(',')
                    first = false
                    quote(k.toString(), sb)
                    sb.append(':')
                    writeValue(value, sb)
                }
                sb.append('}')
            }
            is Iterable<*> -> {
                sb.append('[')
                var first = true
                for (value in v) {
                    if (!first) sb.append(',')
                    first = false
                    writeValue(value, sb)
                }
                sb.append(']')
            }
            else -> quote(v.toString(), sb)
        }
    }

    private fun writeDouble(d: Double, sb: StringBuilder) {
        when {
            d.isNaN() -> sb.append("NaN")
            d == Double.POSITIVE_INFINITY -> sb.append("Infinity")
            d == Double.NEGATIVE_INFINITY -> sb.append("-Infinity")
            else -> sb.append(d.toString())
        }
    }

    private fun quote(s: String, sb: StringBuilder) {
        sb.append('"')
        for (c in s) {
            when {
                c == '"' -> sb.append("\\\"")
                c == '\\' -> sb.append("\\\\")
                c == '\b' -> sb.append("\\b")
                c.code == 12 -> sb.append("\\f")
                c == '\n' -> sb.append("\\n")
                c == '\r' -> sb.append("\\r")
                c == '\t' -> sb.append("\\t")
                c < ' ' -> sb.append("\\u").append(String.format("%04x", c.code))
                else -> sb.append(c)
            }
        }
        sb.append('"')
    }
}
