package com.iptvapi.core

/** Device resources used by the performance modes. */
data class ResourceInfo(val cpuCount: Double, val memoryGb: Double) {
    companion object {
        val JVM: ResourceInfo by lazy {
            ResourceInfo(
                Runtime.getRuntime().availableProcessors().toDouble(),
                Runtime.getRuntime().maxMemory() / 1024.0 / 1024.0 / 1024.0
            )
        }
    }
}

data class PerformanceSettings(
    val requestedMode: String,
    val resolvedMode: String,
    val cpuCount: Double,
    val memoryGb: Double,
    val speedTestConcurrency: Int,
    val probeConcurrency: Int,
    val fetchWorkers: Int,
    val epgFetchConcurrency: Int,
    val epgParseConcurrency: Int
)

object Performance {
    const val MODES = "auto, powersave, balance, fast"

    fun settings(mode: String, speedTestLimit: Int, resources: ResourceInfo): PerformanceSettings {
        val requested = mode.lowercase().let { if (it in MODES.split(", ")) it else "auto" }
        val cpuCount = resources.cpuCount.coerceAtLeast(0.25)
        val memoryGb = resources.memoryGb
        val resolved = when {
            requested != "auto" -> requested
            cpuCount <= 1.5 || memoryGb <= 1.5 -> "powersave"
            cpuCount >= 6 && memoryGb >= 6 -> "fast"
            else -> "balance"
        }

        fun bounded(value: Double, lower: Int, upper: Int) = value.toInt().coerceIn(lower, upper).coerceAtLeast(lower)

        val memoryHttpLimit = bounded(memoryGb * 3, 2, 16)
        val memoryProbeLimit = bounded(memoryGb / 1.5, 1, 4)
        val memoryFetchLimit = bounded(memoryGb * 2, 2, 16)
        val cpuProbeLimit = bounded(cpuCount / 2, 1, 4)

        var http: Int
        var probe: Int
        var fetch: Int
        when (resolved) {
            "powersave" -> {
                http = 3; probe = 1; fetch = 4
            }
            "fast" -> {
                http = bounded(cpuCount * 2.5, 8, 16)
                probe = bounded(cpuCount / 2, 1, 4)
                fetch = bounded(cpuCount * 2, 8, 16)
            }
            else -> {
                http = bounded(cpuCount * 2, 5, 10)
                probe = bounded(cpuCount / 2, 1, 2)
                fetch = bounded(cpuCount * 2, 6, 10)
            }
        }
        http = minOf(http, memoryHttpLimit)
        probe = minOf(probe, memoryProbeLimit, cpuProbeLimit)
        fetch = minOf(fetch, memoryFetchLimit)

        var epgFetch = when {
            resolved == "powersave" -> 1
            resolved == "fast" && memoryGb >= 8 -> 4
            else -> 2
        }
        epgFetch = minOf(epgFetch, fetch)
        val epgParse = if (resolved == "fast" && memoryGb >= 8) 2 else 1

        if (speedTestLimit > 0) http = speedTestLimit.coerceIn(1, 64)

        return PerformanceSettings(
            requestedMode = requested,
            resolvedMode = resolved,
            cpuCount = Math.round(cpuCount * 100) / 100.0,
            memoryGb = Math.round(memoryGb * 100) / 100.0,
            speedTestConcurrency = maxOf(1, http),
            probeConcurrency = maxOf(1, probe),
            fetchWorkers = maxOf(1, fetch),
            epgFetchConcurrency = maxOf(1, epgFetch),
            epgParseConcurrency = maxOf(1, epgParse)
        )
    }
}

data class ConfigIssue(
    val source: String,
    val section: String?,
    val key: String?,
    val value: String?,
    val message: String
) {
    override fun toString(): String {
        var location = source
        if (section != null) location += ": [$section]"
        if (key != null) location += " $key"
        if (value != null) location += " = '${if (value.length <= 80) value else value.take(77) + "..."}'"
        return "$location：$message"
    }
}

/**
 * INI parser matching the subset of `configparser` semantics the upstream
 * project relies on: `[section]` headers, `#`/`;` full-line comments,
 * `key = value` (or `key: value`), case-insensitive keys, no inline comments.
 */
object Ini {
    fun parse(text: String): LinkedHashMap<String, LinkedHashMap<String, String>> {
        val result = LinkedHashMap<String, LinkedHashMap<String, String>>()
        var current: LinkedHashMap<String, String>? = null
        for (rawLine in text.replace("\r\n", "\n").replace('\r', '\n').split('\n')) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#") || line.startsWith(";")) continue
            if (line.startsWith("[") && line.endsWith("]")) {
                val name = line.substring(1, line.length - 1).trim()
                current = result.getOrPut(name) { LinkedHashMap() }
                continue
            }
            val target = current ?: continue
            // First '=' or ':' acts as the delimiter (as configparser does).
            var delimiter = -1
            for (i in line.indices) {
                val c = line[i]
                if (c == '=' || c == ':') {
                    delimiter = i
                    break
                }
            }
            if (delimiter <= 0) continue
            val key = line.substring(0, delimiter).trim().lowercase()
            val value = line.substring(delimiter + 1).trim()
            if (key.isNotEmpty()) target[key] = value
        }
        return result
    }

    fun render(sections: Map<String, Map<String, String>>): String {
        val sb = StringBuilder()
        for ((section, entries) in sections) {
            sb.append('[').append(section).append("]\n")
            for ((key, value) in entries) {
                sb.append(key).append(" = ").append(value).append('\n')
            }
            sb.append('\n')
        }
        return sb.toString()
    }
}

/**
 * Port of upstream `utils/config.py` (ConfigManager).
 *
 * Values are loaded from the default `config.ini`, overridden by
 * `user_config.ini` and finally by runtime overrides. The upstream rejects an
 * invalid config at startup; here the problems are reported through [issues]
 * so a typo can never brick the app, and safe fallbacks are used instead.
 */
class Config private constructor(
    private val values: LinkedHashMap<String, String>,
    private val sources: MutableMap<String, String>,
    val issues: List<ConfigIssue>,
    private val resources: ResourceInfo,
    private val ipv4Provider: () -> String?
) {
    companion object {
        const val DEFAULT = "default"
        const val USER = "user"
        const val ENV = "env"
        const val RUNTIME = "runtime"

        val BOOLEAN_KEYS = setOf(
            "ipv6_support", "open_auto_disable_source", "open_empty_category", "open_epg", "open_filter_ad",
            "open_filter_resolution", "open_filter_speed", "open_full_speed_test", "open_headers", "open_history",
            "open_local", "open_m3u_result", "open_request", "open_realtime_write", "open_rtmp", "open_service",
            "open_speed_test", "open_stream_screenshot", "open_subscribe", "open_subscribe_epg",
            "open_subscribe_logo", "open_supply", "open_unmatch_category", "open_update", "open_update_time",
            "open_url_info", "open_use_cache", "speed_test_filter_host", "update_startup"
        )

        private data class Rule(
            val kind: String = "string",
            val choices: List<String> = emptyList(),
            val minimum: Double? = null,
            val maximum: Double? = null,
            val allowEmpty: Boolean = false
        )

        private val SCHEMA: Map<String, Rule> = buildMap {
            for (key in BOOLEAN_KEYS) put(key, Rule("boolean"))
            put("urls_limit", Rule("integer", minimum = 1.0))
            put("output_urls_limit", Rule("integer", minimum = 1.0))
            put("speed_test_target", Rule("integer", minimum = 0.0))
            put("quick_test_target", Rule("integer", minimum = 0.0))
            put("speed_test_mode", Rule("enum", listOf("quick", "full", "manual")))
            put("app_port", Rule("integer", minimum = 1.0, maximum = 65535.0))
            put("service_port", Rule("integer", minimum = 1.0, maximum = 65535.0))
            put("nginx_http_port", Rule("integer", minimum = 1.0, maximum = 65535.0))
            put("nginx_rtmp_port", Rule("integer", minimum = 1.0, maximum = 65535.0))
            put("local_num", Rule("integer", minimum = 0.0))
            put("subscribe_num", Rule("integer", minimum = 0.0))
            put("speed_test_limit", Rule("integer", minimum = 0.0))
            put("speed_test_timeout", Rule("integer", minimum = 1.0))
            put("stream_screenshot_timeout", Rule("integer", minimum = 1.0, maximum = 60.0))
            put("stream_screenshot_width", Rule("integer", minimum = 160.0, maximum = 3840.0))
            put("request_timeout", Rule("integer", minimum = 1.0))
            put("rtmp_idle_timeout", Rule("integer", minimum = 0.0))
            put("rtmp_max_streams", Rule("integer", minimum = 1.0))
            put("min_speed", Rule("float", minimum = 0.0))
            put("update_interval", Rule("float", minimum = 0.0, allowEmpty = true))
            put("update_time_position", Rule("enum", listOf("top", "bottom")))
            put("language", Rule("enum", listOf("zh_CN", "en")))
            put("update_mode", Rule("enum", listOf("interval", "time")))
            put("public_scheme", Rule("enum", listOf("http", "https")))
            put("performance_mode", Rule("enum", listOf("auto", "powersave", "balance", "fast")))
            put("ipv_type", Rule("enum", listOf("ipv4", "ipv6", "all")))
            put("logo_type", Rule("enum", listOf("png", "jpg", "jpeg")))
            put("rtmp_transcode_mode", Rule("enum", listOf("copy", "auto")))
            put("ipv_type_prefer", Rule("list", listOf("ipv4", "ipv6", "auto")))
            put("origin_type_prefer", Rule("list", listOf("local", "subscribe"), allowEmpty = true))
            put("sort_by", Rule("list", listOf("speed", "delay", "resolution")))
            put("source_file", Rule())
            put("final_file", Rule())
            put("update_times", Rule("times", allowEmpty = true))
            put("time_zone", Rule("timezone"))
            put("public_domain", Rule())
            put("public_url", Rule("public_url", allowEmpty = true))
            put("cdn_url", Rule(allowEmpty = true))
            put("http_proxy", Rule(allowEmpty = true))
            put("user_agent", Rule(allowEmpty = true))
            put("min_resolution", Rule("resolution"))
            put("max_resolution", Rule("resolution"))
            put("resolution_speed_map", Rule("resolution_speed_map", allowEmpty = true))
            put("location", Rule(allowEmpty = true))
            put("isp", Rule(allowEmpty = true))
            put("logo_url", Rule(allowEmpty = true))
        }

        fun getResolutionValue(resolution: String?): Int {
            if (resolution.isNullOrEmpty()) return 0
            val m = Regex("(\\d+)[xX*](\\d+)").find(resolution) ?: return 0
            return (m.groupValues[1].toIntOrNull() ?: 0) * (m.groupValues[2].toIntOrNull() ?: 0)
        }

        fun load(
            defaultIni: String?,
            userIni: String?,
            env: Map<String, String> = emptyMap(),
            resources: ResourceInfo = ResourceInfo.JVM,
            ipv4Provider: () -> String? = { null },
            extraIni: String? = null
        ): Config {
            val values = LinkedHashMap<String, String>()
            val sources = LinkedHashMap<String, String>()
            val issues = ArrayList<ConfigIssue>()

            fun readIni(text: String, origin: String, originLabel: String) {
                for ((_, entries) in Ini.parse(text)) {
                    for ((key, value) in entries) {
                        values[key] = value
                        sources[key] = origin
                    }
                }
            }
            if (defaultIni != null) readIni(defaultIni, DEFAULT, "config.ini")
            if (userIni != null) readIni(userIni, USER, "user_config.ini")
            if (extraIni != null) readIni(extraIni, USER, "user_config.ini")
            for ((name, value) in env) {
                for (key in SCHEMA.keys) {
                    val candidates = listOf(key, key.uppercase(), "Settings_$key", "SETTINGS_${key.uppercase()}")
                    if (name in candidates) {
                        // Empty Compose placeholders must not clear saved values.
                        if (key == "public_url" || key == "http_proxy") {
                            if (value.isBlank()) continue
                        }
                        values[key] = value
                        sources[key] = ENV
                        break
                    }
                }
            }

            val cfg = Config(values, sources, issues, resources, ipv4Provider)
            issues.addAll(cfg.validate())
            return cfg
        }
    }

    // ---------- raw access ----------

    fun raw(key: String, default: String = ""): String = values[key] ?: default

    fun has(key: String): Boolean = values.containsKey(key)

    fun source(key: String): String = sources[key] ?: "配置"

    fun set(key: String, value: String) {
        values[key] = value
        sources[key] = RUNTIME
    }

    fun all(): Map<String, String> = LinkedHashMap(values)

    private fun getBoolean(key: String, default: Boolean): Boolean {
        val value = values[key] ?: return default
        return when (value.trim().lowercase()) {
            "true", "1", "yes", "on", "y" -> true
            "false", "0", "no", "off", "n" -> false
            else -> default
        }
    }

    private fun getInt(key: String, default: Int): Int = values[key]?.trim()?.toIntOrNull() ?: default

    private fun getFloat(key: String, default: Double): Double = values[key]?.trim()?.toDoubleOrNull() ?: default

    private fun getList(key: String): List<String> =
        (values[key] ?: "").split(",").map { it.trim().lowercase() }.filter { it.isNotEmpty() }

    // ---------- switches ----------

    val openService: Boolean get() = getBoolean("open_service", true)
    val openUpdate: Boolean get() = getBoolean("open_update", true)
    val openUseCache: Boolean get() = getBoolean("open_use_cache", true)
    val openRequest: Boolean get() = getBoolean("open_request", false)
    val openFilterSpeed: Boolean get() = getBoolean("open_filter_speed", true)
    val openFilterResolution: Boolean get() = getBoolean("open_filter_resolution", true)
    val openFilterAd: Boolean get() = getBoolean("open_filter_ad", true)
    val ipvType: String get() = raw("ipv_type", "all").lowercase()
    val openIpv6: Boolean get() = "ipv6" in ipvType || "all" in ipvType
    val ipvTypePrefer: List<String> get() = getList("ipv_type_prefer")
    val ipv6Support: Boolean get() = getBoolean("ipv6_support", false)
    val originTypePrefer: List<String> get() = getList("origin_type_prefer")
    val subscribeNum: Int get() = getInt("subscribe_num", 10)
    val localNum: Int get() = getInt("local_num", 10)
    val minSpeed: Double get() = getFloat("min_speed", 0.5)
    val minResolution: String get() = raw("min_resolution", "1920x1080")
    val minResolutionValue: Int get() = getResolutionValue(minResolution)
    val maxResolution: String get() = raw("max_resolution", "1920x1080")
    val maxResolutionValue: Int get() = getResolutionValue(maxResolution)
    val openUrlInfo: Boolean get() = getBoolean("open_url_info", true)
    val sourceFile: String get() = raw("source_file", "config/demo.txt")
    val finalFile: String get() = raw("final_file", "output/result.txt")
    val openM3uResult: Boolean get() = getBoolean("open_m3u_result", true)
    val openSubscribe: Boolean get() = getBoolean("open_subscribe", true)
    val openEpg: Boolean get() = getBoolean("open_epg", true)
    val openHistory: Boolean get() = getBoolean("open_history", true)
    val openSpeedTest: Boolean get() = getBoolean("open_speed_test", true)
    val openStreamScreenshot: Boolean get() = getBoolean("open_stream_screenshot", false)
    val streamScreenshotTimeout: Int get() = getInt("stream_screenshot_timeout", 5)
    val streamScreenshotWidth: Int get() = getInt("stream_screenshot_width", 640)
    val openUpdateTime: Boolean get() = getBoolean("open_update_time", true)
    val requestTimeout: Int get() = getInt("request_timeout", 10)
    val speedTestTimeout: Int get() = getInt("speed_test_timeout", 10)
    val openEmptyCategory: Boolean get() = getBoolean("open_empty_category", false)
    val appPort: Int get() = getInt("app_port", 5180)
    val openSupply: Boolean get() = getBoolean("open_supply", false)
    val updateTimePosition: String get() = raw("update_time_position", "top")
    val timeZone: String get() = raw("time_zone", "Asia/Shanghai")
    val openLocal: Boolean get() = getBoolean("open_local", true)
    val speedTestFilterHost: Boolean get() = getBoolean("speed_test_filter_host", false)
    val openHeaders: Boolean get() = getBoolean("open_headers", true)
    val userAgent: String get() = raw("user_agent").trim()
    val openSubscribeEpg: Boolean get() = getBoolean("open_subscribe_epg", false)
    val speedTestLimit: Int get() = getInt("speed_test_limit", 0)
    val logoUrl: String get() = raw("logo_url")
    val logoType: String get() = raw("logo_type", "png")
    val openSubscribeLogo: Boolean get() = getBoolean("open_subscribe_logo", true)
    val rtmpIdleTimeout: Int get() = getInt("rtmp_idle_timeout", 300)
    val rtmpMaxStreams: Int get() = getInt("rtmp_max_streams", 10)
    val rtmpTranscodeMode: String get() = (raw("rtmp_transcode_mode", "copy").ifEmpty { "copy" }).lowercase()
    val publicScheme: String get() = raw("public_scheme", "http").ifEmpty { "http" }
    val publicUrl: String get() = raw("public_url").trim().trimEnd('/')
    val language: String get() = raw("language", "zh_CN")
    val httpProxy: String get() = raw("http_proxy").trim()
    val openRealtimeWrite: Boolean get() = getBoolean("open_realtime_write", true)
    val openFullSpeedTest: Boolean get() = getBoolean("open_full_speed_test", false)
    val openUnmatchCategory: Boolean get() = getBoolean("open_unmatch_category", false)
    val openAutoDisableSource: Boolean get() = getBoolean("open_auto_disable_source", false)
    val updateMode: String get() = raw("update_mode", "interval")
    val updateTimesRaw: String get() = raw("update_times")
    val updateStartup: Boolean get() = getBoolean("update_startup", true)
    val openRtmp: Boolean get() = getBoolean("open_rtmp", true)

    /** On Android the relay replaces nginx-rtmp, so it is available whenever enabled. */
    val rtmpAvailable: Boolean get() = openRtmp

    val cdnUrls: List<String> get() = Regex("[,\\n]").split(raw("cdn_url")).map { it.trim() }.filter { it.isNotEmpty() }
    val cdnUrl: String get() = cdnUrls.firstOrNull() ?: ""
    val sort_by: List<String> get() = raw("sort_by", "speed").split(",").map { it.trim().lowercase() }
        .filter { it in setOf("speed", "delay", "resolution") }.ifEmpty { listOf("speed") }
    val location: List<String> get() = raw("location").split(",").map { it.trim() }.filter { it.isNotEmpty() }
    val isp: List<String> get() = raw("isp").split(",").map { it.trim() }.filter { it.isNotEmpty() }

    val updateInterval: Double?
        get() {
            val rawValue = raw("update_interval", "12")
            if (rawValue.isBlank()) return null
            return rawValue.trim().toDoubleOrNull() ?: 12.0
        }

    val resolutionSpeedMap: Map<String, Double>
        get() {
            val mapping = LinkedHashMap<String, Double>()
            for (item in raw("resolution_speed_map").split(",")) {
                if (":" !in item) continue
                val (resolution, speed) = item.split(":", limit = 2)
                speed.trim().toDoubleOrNull()?.let { mapping[resolution.trim()] = it }
            }
            return mapping
        }

    val sourceLimits: Map<String, Int>
        get() = mapOf("all" to outputUrlsLimit, "local" to localNum, "subscribe" to subscribeNum)

    val outputUrlsLimit: Int
        get() {
            val configured = raw("output_urls_limit").trim()
            val legacy = sources["urls_limit"]
            val outputSource = sources["output_urls_limit"]
            // A legacy value from the user file keeps overriding the shipped default.
            if (legacy != null && legacy != DEFAULT && outputSource == DEFAULT) return getInt("urls_limit", 10)
            if (configured.isNotEmpty()) return maxOf(1, configured.toIntOrNull() ?: getInt("urls_limit", 10))
            return getInt("urls_limit", 10)
        }

    val urlsLimit: Int get() = outputUrlsLimit

    val speedTestTarget: Int
        get() {
            val quick = getInt("quick_test_target", 0)
            val value = if (quick != 0) quick else getInt("speed_test_target", 0)
            return if (value <= 0) outputUrlsLimit else value
        }

    val speedTestMode: String
        get() {
            val mode = raw("speed_test_mode").trim().lowercase()
            val modeSource = sources["speed_test_mode"]
            val legacySource = sources["open_speed_test"]
            val fullSource = sources["open_full_speed_test"]
            if (modeSource == DEFAULT &&
                ((legacySource != null && legacySource != DEFAULT) || (fullSource != null && fullSource != DEFAULT))
            ) {
                if (!getBoolean("open_speed_test", true)) return "manual"
                return if (getBoolean("open_full_speed_test", false)) "full" else "quick"
            }
            if (mode in setOf("quick", "full", "manual")) return mode
            if (!getBoolean("open_speed_test", true)) return "manual"
            return if (openFullSpeedTest) "full" else "quick"
        }

    val servicePort: Int
        get() {
            val legacyPort = getInt("nginx_http_port", 8080)
            if (!has("service_port")) return legacyPort
            val serviceSource = sources["service_port"]
            val legacySource = sources["nginx_http_port"]
            if (serviceSource == DEFAULT && legacySource != null && legacySource != DEFAULT) return legacyPort
            return getInt("service_port", legacyPort)
        }

    val nginxHttpPort: Int get() = servicePort
    val nginxRtmpPort: Int get() = getInt("nginx_rtmp_port", 1935)

    val openMethod: Map<String, Boolean>
        get() = mapOf("epg" to openEpg, "local" to openLocal, "subscribe" to openSubscribe)

    val performanceMode: String
        get() = raw("performance_mode", "auto").lowercase().let { if (it in setOf("auto", "powersave", "balance", "fast")) it else "auto" }

    val performanceSettings: PerformanceSettings
        get() = Performance.settings(performanceMode, speedTestLimit, resources)

    private val detectedPublicDomain: String? by lazy { ipv4Provider() }

    val publicDomain: String
        get() {
            val configured = raw("public_domain", "127.0.0.1")
            if (configured.isNotEmpty() && configured != "127.0.0.1") return configured
            return detectedPublicDomain ?: configured.ifEmpty { "127.0.0.1" }
        }

    val publicPort: Int get() = if (rtmpAvailable) servicePort else appPort

    fun getPublicUrl(port: Int? = null): String {
        if (port == null && publicUrl.isNotEmpty()) return publicUrl
        val effectivePort = port ?: publicPort
        val defaultPort = if (publicScheme == "http") 80 else 443
        val portPart = if (effectivePort != defaultPort) ":$effectivePort" else ""
        return "${publicScheme}://${publicDomain}$portPart"
    }

    /** Persist the effective configuration as user_config.ini. */
    fun save(): String = Ini.render(mapOf("Settings" to values))

    // ---------- validation ----------

    private fun suggest(value: String, choices: List<String>): String? {
        val lower = value.lowercase()
        var best: String? = null
        var bestScore = 0.0
        for (choice in choices) {
            val score = similarity(lower, choice.lowercase())
            if (score >= 0.6 && score > bestScore) {
                bestScore = score
                best = choice
            }
        }
        return best
    }

    private fun similarity(a: String, b: String): Double {
        if (a == b) return 1.0
        val shorter = if (a.length > b.length) b else a
        val longer = if (a.length > b.length) a else b
        if (longer.isEmpty()) return 0.0
        // Longest common subsequence (single row DP).
        val row = IntArray(longer.length + 1)
        var best = 0
        for (i in 1..shorter.length) {
            var diagonal = 0
            for (j in 1..longer.length) {
                val tmp = row[j]
                row[j] = if (shorter[i - 1] == longer[j - 1]) diagonal + 1 else maxOf(row[j], row[j - 1])
                if (row[j] > best) best = row[j]
                diagonal = tmp
            }
        }
        return 2.0 * best / (a.length + b.length)
    }

    private fun issue(key: String, value: String?, message: String) =
        ConfigIssue(source(key), "Settings", key, value, message)

    private fun validateValue(key: String, value: String, rule: Rule): List<ConfigIssue> {
        val r = rule
        val trimmed = value.trim()
        if (trimmed.isEmpty()) {
            return if (r.allowEmpty) emptyList() else listOf(issue(key, trimmed, "值不能为空"))
        }
        when (r.kind) {
            "boolean" -> {
                if (trimmed.lowercase() !in setOf("true", "false")) {
                    return listOf(issue(key, trimmed, "可选值为 True, False"))
                }
            }
            "integer", "float" -> {
                val number: Double? = if (r.kind == "integer") trimmed.toLongOrNull()?.toDouble() else trimmed.toDoubleOrNull()
                if (number == null) return listOf(issue(key, trimmed, if (r.kind == "integer") "应为整数" else "应为数字"))
                if (number.isNaN() || number.isInfinite()) return listOf(issue(key, trimmed, "应为有限数字"))
                if (r.minimum != null && number < r.minimum) return listOf(issue(key, trimmed, "不能小于 ${r.minimum}"))
                if (r.maximum != null && number > r.maximum) return listOf(issue(key, trimmed, "不能大于 ${r.maximum}"))
            }
            "enum" -> if (trimmed !in r.choices) {
                return listOf(issue(key, trimmed, "可选值为 ${r.choices.joinToString("，")}"))
            }
            "list" -> {
                val items = trimmed.split(",").map { it.trim() }.filter { it.isNotEmpty() }
                val invalid = items.filter { it !in r.choices }
                if (items.isEmpty()) return listOf(issue(key, trimmed, "至少需要填写一个值"))
                if (invalid.isNotEmpty()) {
                    return listOf(issue(key, trimmed, "\"${invalid[0]}\" 无效；可选值为 ${r.choices.joinToString("，")}"))
                }
                if (items.toSet().size != items.size) return listOf(issue(key, trimmed, "不能包含重复值"))
            }
            "times" -> {
                val invalid = trimmed.split(",").map { it.trim() }.filter { it.isNotEmpty() && !Regex("(?:[01]\\d|2[0-3]):[0-5]\\d").matches(it) }
                if (invalid.isNotEmpty()) {
                    return listOf(issue(key, trimmed, "\"${invalid[0]}\" 格式错误，应为 HH:MM，多个时间用英文逗号分隔"))
                }
            }
            "timezone" -> if (!TimeZoneIds.isValid(trimmed)) {
                return listOf(issue(key, trimmed, "不是有效的 IANA 时区，例如 Asia/Shanghai"))
            }
            "public_url" -> {
                val ok = runCatching {
                    val uri = java.net.URI(trimmed)
                    uri.scheme in setOf("http", "https") && !uri.host.isNullOrEmpty() && uri.userInfo == null &&
                        uri.query == null && uri.fragment == null && (uri.port == -1 || uri.port in 1..65535)
                }.getOrDefault(false)
                if (!ok) return listOf(issue(key, trimmed, "应为完整的 HTTP(S) 地址，例如 https://iptv.example.com"))
            }
            "resolution" -> {
                val m = Regex("(\\d+)[xX*](\\d+)").matches(trimmed)
                val parts = Regex("(\\d+)[xX*](\\d+)").find(trimmed)
                if (!m || parts == null || parts.groupValues.drop(1).any { (it.toLongOrNull() ?: 0L) <= 0L }) {
                    return listOf(issue(key, trimmed, "应为有效分辨率，例如 1920x1080"))
                }
            }
            "resolution_speed_map" -> {
                val issues = ArrayList<ConfigIssue>()
                for (item in trimmed.split(",")) {
                    val parts = item.split(":", limit = 2)
                    if (parts.size != 2 || !Regex("\\d+[xX*]\\d+").matches(parts[0].trim())) {
                        issues.add(issue(key, trimmed, "\"${item.trim()}\" 格式错误，应为 分辨率:速率"))
                        continue
                    }
                    val speed = parts[1].trim().toDoubleOrNull()
                    if (speed == null || speed < 0 || speed.isInfinite()) {
                        issues.add(issue(key, trimmed, "\"${item.trim()}\" 的速率应为不小于 0 的数字"))
                    }
                }
                return issues
            }
        }
        return emptyList()
    }

    fun validate(): List<ConfigIssue> {
        val issues = ArrayList<ConfigIssue>()
        for ((key, value) in values) {
            val rule = SCHEMA[key]
            if (rule == null) {
                val suggestion = suggest(key, SCHEMA.keys.toList())
                issues.add(issue(key, null, "未知配置项" + (suggestion?.let { "；是否想填写 \"$it\"？" } ?: "")))
                continue
            }
            issues.addAll(validateValue(key, value, rule))
        }
        val minValue = getResolutionValue(raw("min_resolution"))
        val maxValue = getResolutionValue(raw("max_resolution"))
        if (minValue != 0 && maxValue != 0 && minValue > maxValue) {
            issues.add(issue("max_resolution", raw("max_resolution"), "不能小于 min_resolution"))
        }
        return issues
    }
}

object TimeZoneIds {
    private val valid: Set<String> by lazy {
        java.util.TimeZone.getAvailableIDs().toSet()
    }

    fun isValid(id: String): Boolean = id in valid
}
