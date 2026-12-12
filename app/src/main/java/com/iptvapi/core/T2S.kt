package com.iptvapi.core

/**
 * Traditional → Simplified Chinese conversion, port of the `t2s` config of
 * opencc-python-reimplemented used by upstream `format_name()`.
 *
 * The two dictionary files (TSPhrases.txt, TSCharacters.txt, Apache-2.0,
 * from the OpenCC project) are loaded as `key<TAB>value` lines. Text is split
 * at punctuation separators and every remaining chunk is converted with a
 * longest-match lookup, phrases taking precedence over single characters.
 */
class T2S(phrases: String, chars: String) {
    private val map = HashMap<String, String>()
    private var maxLen = 1

    init {
        load(chars)
        load(phrases)
    }

    private fun load(text: String) {
        for (line in text.lineSequence()) {
            val trimmed = line.trimEnd('\r')
            if (trimmed.isEmpty()) continue
            val idx = trimmed.indexOf('\t')
            if (idx <= 0) continue
            val key = trimmed.substring(0, idx)
            // Entries with several candidates are space separated ("线 缐"); like
            // the reference implementation the first candidate is used.
            val value = trimmed.substring(idx + 1).trim().split(' ').firstOrNull { it.isNotEmpty() } ?: continue
            map[key] = value
            if (key.length > maxLen) maxLen = key.length
        }
    }

    fun convert(text: String): String {
        if (text.isEmpty()) return text
        val sb = StringBuilder(text.length)
        var last = 0
        for (m in SEPARATORS.findAll(text)) {
            if (m.range.first > last) sb.append(convertChunk(text.substring(last, m.range.first)))
            sb.append(m.value)
            last = m.range.last + 1
        }
        if (last < text.length) sb.append(convertChunk(text.substring(last)))
        return sb.toString()
    }

    /**
     * Same strategy as opencc-python-reimplemented: look for the longest key
     * anywhere in the chunk, replace its first occurrence and continue with the
     * text left and right of it.
     */
    private fun convertChunk(chunk: String): String {
        if (chunk.isEmpty()) return chunk
        var testLen = minOf(maxLen, chunk.length)
        while (testLen >= 1) {
            for (i in 0..chunk.length - testLen) {
                val value = map[chunk.substring(i, i + testLen)] ?: continue
                return convertChunk(chunk.substring(0, i)) + value + convertChunk(chunk.substring(i + testLen))
            }
            testLen--
        }
        return chunk
    }

    companion object {
        private val SEPARATORS = Regex(
            "(\\s+|-|,|\\.|\\?|!|\\*|\u3000|\uFF0C|\u3002|\u3001|\uFF1B|\uFF1A|\uFF1F|\uFF01|\u2026|" +
                "\u201C|\u201D|\u2018|\u2019|\u300E|\u300F|\u300C|\u300D|\uFE41|\uFE42|\u2014|\uFF0D|" +
                "\uFF08|\uFF09|\u300A|\u300B|\u3008|\u3009|\uFF5E|\uFF0E|\uFF0F|\uFF3C|\uFE52|\uFE51|" +
                "\uFE54|\uFE53|\uFE3F|\uFE40|\uFE39|\uFE3A|\uFE19|\uFE10|\uFF3B|\uFE47|\uFF3D|\uFE48|" +
                "\uFE15|\uFE16|\uFE30|\uFE33|\uFE34|\uFE3D|\uFE3E|\uFE35|\uFE36|\uFF5B|\uFE37|\uFF5D|" +
                "\uFE38|\uFE43|\uFE44|\u3010|\uFE3B|\u3011|\uFE3C)"
        )
    }
}
