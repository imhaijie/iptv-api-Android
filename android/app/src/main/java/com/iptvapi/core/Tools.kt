package com.iptvapi.core

import java.io.File
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.max

/**
 * Port of upstream `utils/constants.py`, `utils/types.py`, `utils/identity.py`
 * and `utils/tools.py`.
 */

object Patterns {
    /** `url_host_pattern` */
    val URL_HOST = Regex("((https?|rtmp|rtsp)://)?([^:@/]+(:[^:@/]*)?@)?(\\[[0-9a-fA-F:]+]|([\\w-]+\\.)+[\\w-]+)")

    /** `url_pattern` */
    val URL = Regex("(?:${URL_HOST.pattern})\\S*")

    val RT_URL = Regex("^(rtmp|rtsp)://.*$")

    val DEMO_TXT = Regex("^(?<name>[^,，]+)[,，]?(?!#genre#)(?<value>.+)?$")
    val TXT = Regex("^(?<name>[^,，]+)[,，](?!#genre#)(?<value>.+)$")
    val MULTILINE_TXT = Regex("^(?<name>[^,，]+)[,，](?!#genre#)(?<value>.+)$", RegexOption.MULTILINE)

    val KEY_VALUE = Regex("(?<key>[\\w-]+)=(?<value>\"[^\"]*\"|'[^']*'|\\S+)")

    val SUB = Regex("-|_|\\((.*?)\\)|（(.*?)）|\\[(.*?)]|「(.*?)」| |｜|频道|普清|标清|高清|HD|hd|超清|超高|超高清|4K|4k|中央|央视|电视台|台|电信|联通|移动")

    val REPLACE = listOf("plus" to "+", "PLUS" to "+", "＋" to "+")
}

const val IPV6_PROXY = "http://www.ipv6proxy.net/go.php?u="

val RETAIN_ORIGIN = setOf("whitelist", "hls")

/** Origins that bypass URL normalization / freezing / blacklists (upstream `retain_origin`). */

object Env {
    lateinit var config: Config
    lateinit var i18n: I18n
    lateinit var t2s: T2S
    lateinit var paths: AppPaths

    val ready: Boolean get() = ::config.isInitialized && ::i18n.isInitialized && ::t2s.isInitialized && ::paths.isInitialized

    fun t(key: String, default: String? = null): String = if (::i18n.isInitialized) i18n.t(key, default) else (default ?: key)

    /** `origin_map`: origin → label used as default `extra_info`. */
    fun originMap(): Map<String, String> = mapOf(
        "subscribe" to t("name.subscribe"),
        "whitelist" to t("name.whitelist"),
        "local" to t("name.local")
    )

    val unmatchCategory: String get() = t("content.unmatch_channel")
}

class AppPaths(val baseDir: File, val bundledDir: File) {
    val configDir: File get() = File(baseDir, "config")
    val outputDir: File get() = File(baseDir, "output")

    fun config(name: String): File = File(configDir, name)
    fun output(name: String): File = File(outputDir, name)

    /** Resolve a config-relative path such as `config/demo.txt` or `output/result.txt`. */
    fun resolve(relative: String): File {
        val file = File(relative)
        return if (file.isAbsolute) file else File(baseDir, relative)
    }

    /** Prefer a user override named `user_<file>` next to the original (upstream `get_real_path`). */
    fun real(file: File): File {
        val userFile = File(file.parentFile, "user_" + file.name)
        return if (userFile.isFile) userFile else file
    }

    fun bundled(name: String): File = File(bundledDir, name)

    val localDirPath: File get() = config("local")
    val localPath: File get() = config("local.txt")
    val channelLogoPath: File get() = config("logo")
    val aliasPath: File get() = config("alias.txt")
    val epgPath: File get() = config("epg.txt")
    val whitelistPath: File get() = config("whitelist.txt")
    val blacklistPath: File get() = config("blacklist.txt")
    val subscribePath: File get() = config("subscribe.txt")
    val hlsPath: File get() = config("hls")

    val epgResultPath: File get() = output("epg/epg.xml")
    val epgGzResultPath: File get() = output("epg/epg.gz")
    val ipv4ResultPath: File get() = output("ipv4/result.txt")
    val ipv6ResultPath: File get() = output("ipv6/result.txt")
    val rtmpDataPath: File get() = output("data/rtmp.db")
    val channelResultsPath: File get() = output("data/channel_results.db")
    val screenshotDir: File get() = output("screenshots")
    val hlsResultPath: File get() = output("hls.txt")
    val hlsIpv4ResultPath: File get() = output("ipv4/hls.txt")
    val hlsIpv6ResultPath: File get() = output("ipv6/hls.txt")
    val cachePath: File get() = output("data/cache.gz")
    val frozenPath: File get() = output("data/frozen.gz")
    val runStatePath: File get() = output("data/run_state.json")
    val speedTestLogPath: File get() = output("log/speed_test.log")
    val resultLogPath: File get() = output("log/result.log")
    val statisticLogPath: File get() = output("log/statistic.log")
    val unmatchLogPath: File get() = output("log/unmatch.log")
    val logPath: File get() = output("log/log.log")
    val runtimeJsonlPath: File get() = output("log/runtime.jsonl")
    val speedTestJsonlPath: File get() = output("log/speed_test.jsonl")
    val resultJsonlPath: File get() = output("log/result.jsonl")
    val statisticJsonlPath: File get() = output("log/statistic.jsonl")
    val unmatchJsonlPath: File get() = output("log/unmatch.jsonl")
}

object Ids {
    private fun sha256(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder()
        for (b in digest) sb.append(String.format("%02x", b.toInt() and 0xff))
        return sb.toString()
    }

    fun stableResultId(url: String?, headers: Map<String, String>?): String {
        val normalized = LinkedHashMap<String, String>()
        (headers ?: emptyMap()).entries
            .filter { it.value != null }
            .sortedBy { it.key.lowercase() }
            .forEach { normalized[it.key.trim().lowercase()] = it.value.trim() }
        val payload = LinkedHashMap<String, Any?>()
        payload["headers"] = normalized
        payload["url"] = (url ?: "").trim()
        return sha256(Json.write(payload)).take(24)
    }

    fun stableChannelId(category: String?, name: String?): String =
        sha256("${(category ?: "").trim()}${31.toChar()}${(name ?: "").trim()}").take(24)
}

object Urls {
    fun host(url: String?): String? {
        if (url.isNullOrEmpty()) return null
        return Patterns.URL_HOST.find(url)?.value
    }

    /** `urllib.parse.quote(url, safe=...)` */
    fun quote(url: String, safe: String = ":/?$&=@[]%"): String {
        val sb = StringBuilder(url.length)
        for (b in url.toByteArray(Charsets.UTF_8)) {
            val c = (b.toInt() and 0xff).toChar()
            val keep = (c in 'a'..'z') || (c in 'A'..'Z') || (c in '0'..'9') || c == '_' || c == '.' || c == '-' || c == '~' ||
                safe.indexOf(c) >= 0
            if (keep) sb.append(c) else sb.append('%').append(String.format("%02X", b.toInt() and 0xff))
        }
        return sb.toString()
    }

    private fun removeDotSegments(path: String): String {
        val input = StringBuilder(path)
        val output = StringBuilder()
        while (input.isNotEmpty()) {
            val s = input.toString()
            when {
                s.startsWith("../") -> input.delete(0, 3)
                s.startsWith("./") -> input.delete(0, 2)
                s.startsWith("/./") -> input.replace(0, 3, "/")
                s == "/." -> input.replace(0, 2, "/")
                s.startsWith("/../") -> {
                    input.replace(0, 4, "/")
                    removeLastSegment(output)
                }
                s == "/.." -> {
                    input.replace(0, 3, "/")
                    removeLastSegment(output)
                }
                s == "." || s == ".." -> input.setLength(0)
                else -> {
                    val start = if (s.startsWith("/")) 1 else 0
                    val end = s.indexOf('/', start).let { if (it < 0) s.length else it }
                    output.append(s, 0, end)
                    input.delete(0, end)
                }
            }
        }
        return output.toString()
    }

    private fun removeLastSegment(sb: StringBuilder) {
        val idx = sb.lastIndexOf("/")
        if (idx >= 0) sb.setLength(idx)
    }

    /** RFC 3986 style resolution, equivalent to `urllib.parse.urljoin`. */
    fun join(base: String, ref: String): String {
        if (ref.isEmpty()) return base
        if (Regex("^[a-zA-Z][a-zA-Z0-9+.-]*:").containsMatchIn(ref)) return ref
        val schemeEnd = base.indexOf("://")
        if (schemeEnd < 0) return ref
        val scheme = base.substring(0, schemeEnd)
        val rest = base.substring(schemeEnd + 3)
        var authorityEnd = rest.length
        for (i in rest.indices) {
            val c = rest[i]
            if (c == '/' || c == '?' || c == '#') {
                authorityEnd = i
                break
            }
        }
        val authority = rest.substring(0, authorityEnd)
        val pathQuery = rest.substring(authorityEnd)
        if (ref.startsWith("//")) return "$scheme:$ref"
        if (ref.startsWith("/")) return "$scheme://$authority$ref"
        if (ref.startsWith("?") || ref.startsWith("#")) {
            val baseBeforeFragment = pathQuery.substringBefore('#')
            return if (ref.startsWith("?")) {
                "$scheme://$authority${baseBeforeFragment.substringBefore('?')}$ref"
            } else {
                "$scheme://$authority$baseBeforeFragment$ref"
            }
        }
        val basePath = pathQuery.substringBefore('?').substringBefore('#')
        val lastSlash = basePath.lastIndexOf('/')
        val baseDir = if (lastSlash >= 0) basePath.substring(0, lastSlash + 1) else ""
        val merged = if (baseDir.isEmpty()) "/$ref" else baseDir + ref
        val mergedPath = merged.substringBefore('?').substringBefore('#')
        val tail = merged.substring(mergedPath.length)
        return "$scheme://$authority${removeDotSegments(mergedPath)}$tail"
    }

    fun githubBlobToRaw(url: String): String {
        if (url.isEmpty() || url.contains("raw.githubusercontent.com")) return url
        val uri = runCatching { java.net.URI(url.trim()) }.getOrNull() ?: return url
        val host = uri.host ?: ""
        if (!host.contains("github.com")) return url
        val parts = uri.rawPath.orEmpty().trimStart('/').split('/')
        if (parts.size < 5) return url
        val (owner, repo, marker) = listOf(parts[0], parts[1], parts[2])
        if (marker != "blob" && marker != "tree") return url
        val branch = parts[3]
        val decoded = parts.drop(4).joinToString("/") { decode(it) }
        return "https://raw.githubusercontent.com/$owner/$repo/$branch/${quote(decoded, "/")}"
    }

    fun decode(text: String): String {
        val out = java.io.ByteArrayOutputStream()
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (c == '%' && i + 2 <= text.length - 1) {
                val code = text.substring(i + 1, i + 3).toIntOrNull(16)
                if (code != null) {
                    out.write(code)
                    i += 3
                    continue
                }
            }
            val end = if (Character.isHighSurrogate(c) && i + 1 < text.length) i + 2 else i + 1
            val bytes = text.substring(i, end).toByteArray(Charsets.UTF_8)
            out.write(bytes, 0, bytes.size)
            i = end
        }
        return String(out.toByteArray(), Charsets.UTF_8)
    }
}

object Names {
    /** upstream `format_name` */
    fun format(name: String): String {
        var result = name
        if (Env.ready) result = Env.t2s.convert(result)
        result = Patterns.SUB.replace(result, "")
        for ((old, new) in Patterns.REPLACE) result = result.replace(old, new)
        return result.lowercase()
    }
}

/**
 * Channel data (upstream `ChannelData` TypedDict). One mutable object per
 * interface so the upstream dict semantics (missing key vs. null) stay simple.
 */
class ChannelData {
    var id: String = ""
    var url: String = ""
    var host: String? = null
    var date: String? = null
    /** `null` = never measured, `-1.0` = unreachable. */
    var delay: Double? = null
    var speed: Double? = null
    var resolution: String? = null
    var videoCodec: String? = null
    var audioCodec: String? = null
    var fps: Double? = null
    var origin: String = ""
    var ipvType: String? = null
    var location: String? = null
    var isp: String? = null
    var headers: Map<String, String>? = null
    var catchup: Map<String, String>? = null
    var tvgLogo: String? = null
    var extraInfo: String = ""
    var supply: Boolean = false

    // runtime-only fields (not exported)
    var name: String? = null
    var testStatus: String? = null
    var errorType: String? = null

    fun copy(): ChannelData {
        val c = ChannelData()
        c.id = id
        c.url = url
        c.host = host
        c.date = date
        c.delay = delay
        c.speed = speed
        c.resolution = resolution
        c.videoCodec = videoCodec
        c.audioCodec = audioCodec
        c.fps = fps
        c.origin = origin
        c.ipvType = ipvType
        c.location = location
        c.isp = isp
        c.headers = headers
        c.catchup = catchup
        c.tvgLogo = tvgLogo
        c.extraInfo = extraInfo
        c.supply = supply
        c.name = name
        c.testStatus = testStatus
        c.errorType = errorType
        return c
    }

    fun toJson(): Map<String, Any?> {
        val map = LinkedHashMap<String, Any?>()
        map["id"] = id
        map["url"] = url
        map["host"] = host
        map["date"] = date
        map["delay"] = delay
        map["speed"] = speed
        map["resolution"] = resolution
        map["video_codec"] = videoCodec
        map["audio_codec"] = audioCodec
        map["fps"] = fps
        map["origin"] = origin
        map["ipv_type"] = ipvType
        map["location"] = location
        map["isp"] = isp
        map["headers"] = headers
        map["catchup"] = catchup
        map["tvg_logo"] = tvgLogo
        map["extra_info"] = extraInfo
        map["supply"] = supply
        return map
    }

    companion object {
        @Suppress("UNCHECKED_CAST")
        fun fromJson(map: Map<String, Any?>): ChannelData {
            val c = ChannelData()
            c.id = map["id"] as? String ?: ""
            c.url = map["url"] as? String ?: ""
            c.host = map["host"] as? String
            c.date = map["date"] as? String
            c.delay = num(map["delay"])
            c.speed = num(map["speed"])
            c.resolution = map["resolution"] as? String
            c.videoCodec = map["video_codec"] as? String
            c.audioCodec = map["audio_codec"] as? String
            c.fps = num(map["fps"])
            c.origin = map["origin"] as? String ?: ""
            c.ipvType = map["ipv_type"] as? String
            c.location = map["location"] as? String
            c.isp = map["isp"] as? String
            c.headers = map["headers"] as? Map<String, String>
            c.catchup = map["catchup"] as? Map<String, String>
            c.tvgLogo = map["tvg_logo"] as? String
            c.extraInfo = map["extra_info"] as? String ?: ""
            c.supply = map["supply"] as? Boolean ?: false
            return c
        }

        fun num(value: Any?): Double? = when (value) {
            is Number -> value.toDouble()
            else -> null
        }
    }
}

typealias CategoryChannelData = LinkedHashMap<String, LinkedHashMap<String, MutableList<ChannelData>>>

fun newCategoryData(): CategoryChannelData = LinkedHashMap()

fun getUrlsLen(data: Map<String, Map<String, List<ChannelData>>>?): Int {
    val urls = HashSet<String>()
    if (data != null) for (channels in data.values) for (items in channels.values) for (item in items) urls.add(item.url)
    return urls.size
}

/** Number of channel entries (a channel with no interfaces still counts). */
fun countChannels(data: Map<String, Map<String, List<ChannelData>>>?): Int {
    var count = 0
    if (data != null) for (channels in data.values) count += channels.size
    return count
}

fun getResolutionValue(resolution: String?): Int = Config.getResolutionValue(resolution)

fun formatInterval(seconds: Double): String {
    val total = seconds.toInt()
    val s = total % 60
    val mins = total / 60
    val m = mins % 60
    val h = mins / 60
    return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, s) else String.format(Locale.US, "%02d:%02d", m, s)
}

/** `HH:MM[,HH:MM...]` → list of (hour, minute). */
fun parseTimes(times: String?): List<Pair<Int, Int>> {
    val result = ArrayList<Pair<Int, Int>>()
    for (part in (times ?: "").split(',')) {
        val p = part.trim()
        if (p.isEmpty()) continue
        val hhMm = p.split(':')
        val h = hhMm[0].trim().toIntOrNull() ?: continue
        val m = if (hhMm.size > 1) hhMm[1].trim().toIntOrNull() ?: 0 else 0
        result.add(h to m)
    }
    return result
}

fun getDatetimeNow(): String {
    val tz = TimeZone.getTimeZone(Env.config.timeZone)
    val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
    fmt.timeZone = tz
    return fmt.format(Date())
}

fun getHeadersKeyValue(content: String): Map<String, String> {
    val result = LinkedHashMap<String, String>()
    for (m in Patterns.KEY_VALUE.findAll(content)) {
        var key = m.groupValues[1].trim().replace("http-", "").replace("-", "").lowercase()
        if (key.contains("refer")) key = "referer"
        var value = m.groupValues[2].trim()
        if (value.length >= 2 && ((value.startsWith("\"") && value.endsWith("\"")) || (value.startsWith("'") && value.endsWith("'")))) {
            value = value.substring(1, value.length - 1)
        }
        if (key.isNotEmpty() && value.isNotEmpty()) result[key] = value
    }
    return result
}

/** `key=value` pairs following a subscribe URL (upstream `get_subscribe_entries`). */
fun getM3uEpgUrls(content: String): List<String> {
    val urls = ArrayList<String>()
    for (line in content.lines()) {
        val stripped = line.trim()
        if (!stripped.startsWith("#EXTM3U")) continue
        val attributes = getHeadersKeyValue(stripped.substring("#EXTM3U".length))
        for (key in listOf("urltvg", "xtvgurl")) {
            for (url in (attributes[key] ?: "").split(',')) {
                val trimmed = url.trim()
                if ((trimmed.startsWith("http://") || trimmed.startsWith("https://")) && trimmed !in urls) urls.add(trimmed)
            }
        }
        break
    }
    return urls
}

class NameValue(
    val name: String,
    val value: String,
    val headers: Map<String, String>?,
    val catchup: Map<String, String>,
    val tvgLogo: String
)

/**
 * Port of upstream `get_name_value()`. `m3u = true` selects the line based M3U
 * parser (`multiline_m3u_pattern`), otherwise [pattern] is applied with
 * `finditer` semantics.
 */
fun getNameValue(content: String, m3u: Boolean, openHeaders: Boolean, checkValue: Boolean = true): List<NameValue> {
    val result = ArrayList<NameValue>()

    fun appendItem(name: String, value: String, attributes: Map<String, String>) {
        if (name.isEmpty() || (checkValue && value.isEmpty())) return
        val headers = LinkedHashMap<String, String>()
        attributes["useragent"]?.takeIf { it.isNotEmpty() }?.let { headers["User-Agent"] = it }
        attributes["referer"]?.takeIf { it.isNotEmpty() }?.let { headers["Referer"] = it }
        attributes["origin"]?.takeIf { it.isNotEmpty() }?.let { headers["Origin"] = it }
        val catchup = LinkedHashMap<String, String>()
        attributes["catchup"]?.takeIf { it.isNotEmpty() }?.let { catchup["catchup"] = it }
        attributes["catchupsource"]?.takeIf { it.isNotEmpty() }?.let { catchup["catchup-source"] = it }
        if (!openHeaders && headers.isNotEmpty()) return
        result.add(NameValue(name, value, if (openHeaders) headers else null, catchup, attributes["tvglogo"] ?: ""))
    }

    if (m3u) {
        val lines = content.lines()
        var index = 0
        val total = lines.size
        while (index < total) {
            val stripped = lines[index].trim()
            if (!stripped.startsWith("#EXTINF:-1")) {
                index++
                continue
            }
            val remainder = stripped.substring("#EXTINF:-1".length).trim()
            if (remainder.isEmpty()) {
                index++
                continue
            }
            var inQuote: Char? = null
            var separatorIndex = -1
            for (pos in remainder.indices) {
                val c = remainder[pos]
                when {
                    c == '"' || c == '\'' -> {
                        if (inQuote == c) inQuote = null
                        else if (inQuote == null) inQuote = c
                    }
                    c == ',' && inQuote == null -> {
                        separatorIndex = pos
                        break
                    }
                }
            }
            if (separatorIndex < 0) {
                separatorIndex = remainder.lastIndexOf(',')
                if (separatorIndex < 0) {
                    index++
                    continue
                }
            }
            val attributesText = remainder.substring(0, separatorIndex).trim()
            val name = remainder.substring(separatorIndex + 1).trim()
            index++
            val optionsLines = ArrayList<String>()
            var value = ""
            loop@ while (index < total) {
                val candidate = lines[index].trim()
                if (candidate.isEmpty()) {
                    index++
                    continue
                }
                if (candidate.startsWith("#EXTVLCOPT:")) {
                    optionsLines.add(candidate)
                    index++
                    continue
                }
                if (candidate.startsWith("#EXTINF:-1")) break@loop
                value = candidate
                index++
                break@loop
            }
            if (name.isEmpty() || (checkValue && value.isEmpty())) continue
            val attributes = getHeadersKeyValue((listOf(attributesText) + optionsLines).filter { it.isNotEmpty() }.joinToString("\n"))
            appendItem(name, value, attributes)
        }
        return result
    }

    for (m in Patterns.MULTILINE_TXT.findAll(content)) {
        val name = m.groups["name"]?.value?.trim() ?: ""
        val value = m.groups["value"]?.value?.trim() ?: ""
        appendItem(name, value, emptyMap())
    }
    return result
}

/**
 * Match a single `name,value` line. `demo = true` uses `demo_txt_pattern`
 * where the value is optional (template lines that only name a channel).
 */
fun matchNameValue(line: String, demo: Boolean, checkValue: Boolean): Pair<String, String>? {
    val m = (if (demo) Patterns.DEMO_TXT else Patterns.TXT).find(line) ?: return null
    val name = m.groups["name"]?.value?.trim() ?: ""
    val value = m.groups["value"]?.value?.trim() ?: ""
    if (name.isEmpty() || (checkValue && value.isEmpty())) return null
    return name to value
}
