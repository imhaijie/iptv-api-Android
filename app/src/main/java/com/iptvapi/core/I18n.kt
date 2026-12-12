package com.iptvapi.core

/**
 * Lightweight i18n port of upstream `utils/i18n.py`.
 *
 * The upstream locale files (`locales/zh_CN.json`, `locales/en.json`) are flat
 * JSON dictionaries, so the engine log/summary wording stays identical to the
 * Python project in both languages.
 */
class I18n(locales: Map<String, Any?>, fallbackLocales: Map<String, Any?> = emptyMap()) {
    private val fallback: Map<String, String> = toStringMap(fallbackLocales)
    var current: Map<String, String> = toStringMap(locales)
        private set
    var language: String = "zh_CN"
        private set

    private fun toStringMap(map: Map<String, Any?>): Map<String, String> {
        val result = LinkedHashMap<String, String>()
        for ((key, value) in map) result[key] = value?.toString() ?: ""
        return result
    }

    fun setLanguage(lang: String, dict: Map<String, Any?>) {
        language = lang
        val converted = toStringMap(dict)
        current = if (converted.isEmpty()) fallback else converted
    }

    fun t(key: String, default: String? = null): String = current[key]?.takeIf { it.isNotEmpty() } ?: default ?: key

    companion object {
        /** `{name}` placeholder formatting compatible with `str.format(**kwargs)`. */
        fun fmt(template: String, vararg pairs: Pair<String, Any?>): String {
            var result = template
            for ((key, value) in pairs) {
                result = result.replace("{$key}", value?.toString() ?: "None")
            }
            return result
        }
    }
}
