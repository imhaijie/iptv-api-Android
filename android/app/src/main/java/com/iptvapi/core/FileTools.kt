package com.iptvapi.core

import java.io.File
import java.security.MessageDigest

class SubscribeEntry(val url: String, val headers: Map<String, String>)

/**
 * File based helpers, port of the remaining functions of upstream
 * `utils/tools.py` (lists, subscribe entries, auto-disable, URL helpers).
 */
object FileTools {

    fun readText(file: File): String? = if (file.isFile) file.readText(Charsets.UTF_8) else null

    /** `get_urls_from_file` */
    fun getUrlsFromFile(file: File, patternSearch: Boolean): List<String> {
        val urls = ArrayList<String>()
        val text = readText(file) ?: return urls
        for (line in text.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
            if (patternSearch) {
                Patterns.URL.find(trimmed)?.let { urls.add(it.value.trim()) }
            } else {
                urls.add(trimmed)
            }
        }
        return urls
    }

    /** `get_name_urls_from_file` */
    fun getNameUrlsFromFile(paths: List<File>, formatNameFlag: Boolean = false): LinkedHashMap<String, MutableList<String>> {
        val nameUrls = LinkedHashMap<String, MutableList<String>>()
        for (p in paths) {
            val content = readText(p) ?: continue
            val filename = p.name
            val m3uType = filename.lowercase().endsWith(".m3u") || content.uppercase().contains("#EXTM3U")
            if (m3uType) {
                for (item in getNameValue(content, m3u = true, openHeaders = Env.config.openHeaders)) {
                    val name = if (formatNameFlag) Names.format(item.name) else item.name
                    if (item.value.isNotEmpty()) {
                        val list = nameUrls.getOrPut(name) { ArrayList() }
                        if (item.value !in list) list.add(item.value)
                    }
                }
            } else {
                for (line in content.lines()) {
                    val trimmed = line.trim()
                    if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
                    val nv = matchNameValue(trimmed, demo = false, checkValue = true) ?: continue
                    val name = if (formatNameFlag) Names.format(nv.first) else nv.first
                    val list = nameUrls.getOrPut(name) { ArrayList() }
                    if (nv.second !in list) list.add(nv.second)
                }
            }
        }
        return nameUrls
    }

    /** `get_name_uri_from_dir` (local HLS / live sources, by file name). */
    fun getNameUriFromDir(dir: File): LinkedHashMap<String, MutableList<String>> {
        val nameUrls = LinkedHashMap<String, MutableList<String>>()
        val files = dir.listFiles() ?: return nameUrls
        for (file in files.sortedBy { it.name }) {
            if (!file.isFile) continue
            val name = file.nameWithoutExtension
            nameUrls.getOrPut(name) { ArrayList() }.add(file.absolutePath)
        }
        return nameUrls
    }

    fun buildPathList(
        dir: File,
        exts: List<String>? = null,
        recursive: Boolean = true,
        includeHidden: Boolean = false
    ): List<File> {
        if (!dir.isDirectory) return emptyList()
        val extSet = exts?.map { it.lowercase().let { e -> if (e.startsWith(".")) e else ".$e" } }?.toSet()
        val result = ArrayList<File>()
        fun walk(d: File) {
            val children = d.listFiles() ?: return
            for (f in children.sortedBy { it.name }) {
                if (f.isDirectory) {
                    if (recursive) walk(f)
                    continue
                }
                if (!includeHidden && f.name.startsWith(".")) continue
                if (extSet != null && f.extension.lowercase().let { if (it.isEmpty()) "" else ".$it" } !in extSet) continue
                result.add(f)
            }
        }
        walk(dir)
        return result
    }

    fun countFilesByExt(dir: File, exts: List<String>?): Int = buildPathList(dir, exts, recursive = false).size

    /** `get_subscribe_entries`: entries inside `[WHITELIST]` and outside of it. */
    fun getSubscribeEntries(file: File): Pair<List<SubscribeEntry>, List<SubscribeEntry>> {
        val inside = ArrayList<SubscribeEntry>()
        val outside = ArrayList<SubscribeEntry>()
        val text = readText(file) ?: return inside to outside
        val headerRe = Regex("^\\[.*]$")
        val kvRe = Regex("(?<k>\\w+)=((?<q>\".*?\"|'.*?')|(?<v>\\S+))")
        var inSection = false
        val seenInside = HashSet<String>()
        val seenOutside = HashSet<String>()
        for (raw in text.lines()) {
            val s = raw.trim()
            if (s.isEmpty()) continue
            if (headerRe.matches(s)) {
                inSection = s.uppercase() == "[WHITELIST]"
                continue
            }
            if (s.startsWith("#")) continue
            val match = Patterns.URL.find(s) ?: continue
            val url = match.value.trim()
            val remainder = s.substring(match.range.last + 1).trim()
            val headers = LinkedHashMap<String, String>()
            for (m in kvRe.findAll(remainder)) {
                val key = m.groupValues[1]
                var value = (m.groups["q"]?.value ?: m.groups["v"]?.value) ?: continue
                if (value.isEmpty()) continue
                value = value.trim()
                if ((value.startsWith("\"") && value.endsWith("\"")) || (value.startsWith("'") && value.endsWith("'"))) {
                    value = value.substring(1, value.length - 1)
                }
                val lower = key.lowercase()
                if (lower == "ua" || lower == "useragent" || lower == "user-agent") headers["User-Agent"] = value
                else headers[key] = value
            }
            val entry = SubscribeEntry(url, headers)
            val seen = if (inSection) seenInside else seenOutside
            val dedupeKey = url + "|" + headers.entries.sortedBy { it.key }.joinToString("&") { "${it.key}=${it.value}" }
            if (dedupeKey in seen) continue
            seen.add(dedupeKey)
            (if (inSection) inside else outside).add(entry)
        }
        return inside to outside
    }

    fun countDisabledUrls(file: File): Int {
        val text = readText(file) ?: return 0
        var disabled = 0
        for (raw in text.lines()) {
            val line = raw.trim()
            if (!line.startsWith("#")) continue
            val commented = line.trimStart('#').trim()
            if (commented.isNotEmpty() && Patterns.URL.matches(commented)) disabled++
        }
        return disabled
    }

    /**
     * Comment out matching URL lines and move them after the active ones of the
     * same section. Returns (disabled, active).
     */
    fun disableUrlsInFile(file: File, urls: Collection<String>): Pair<Int, Int> {
        val targets = urls.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        if (targets.isEmpty()) return 0 to 0
        val text = readText(file) ?: return 0 to 0
        val lines = text.split("\n").map { it.trimEnd('\r') }.toMutableList()
        val newline = if (text.contains("\r\n")) "\r\n" else "\n"
        val headerRe = Regex("^\\s*\\[.*]\\s*$")

        class Section(val header: String?) {
            val misc = ArrayList<String>()
            val active = ArrayList<String>()
            val disabled = ArrayList<Pair<String, String>>()
        }

        val sections = ArrayList<Section>()
        sections.add(Section(null))
        var disabledCount = 0
        var activeCount = 0
        for (raw in lines) {
            val stripped = raw.trim()
            if (stripped.isEmpty()) continue
            if (headerRe.matches(stripped)) {
                sections.add(Section(raw))
                continue
            }
            val current = sections.last()
            val indent = raw.substring(0, raw.length - raw.trimStart().length)
            if (stripped.startsWith("#")) {
                val commented = stripped.trimStart('#').trim()
                val match = Patterns.URL.find(commented)
                if (match != null) {
                    val url = match.value.trim()
                    if (url in targets) {
                        current.disabled.add(indent to url)
                        disabledCount++
                    } else {
                        current.misc.add(raw)
                    }
                } else {
                    current.misc.add(raw)
                }
                continue
            }
            val match = Patterns.URL.find(stripped)
            if (match != null) {
                val url = match.value.trim()
                if (url in targets) {
                    current.disabled.add(indent to url)
                    disabledCount++
                } else {
                    current.active.add(raw)
                    activeCount++
                }
            } else {
                current.misc.add(raw)
            }
        }

        val output = ArrayList<String>()
        for (section in sections) {
            val sectionLines = ArrayList<String>()
            if (section.header != null) {
                if (output.isNotEmpty() && output.last() != "") output.add("")
                output.add(section.header)
            }
            sectionLines.addAll(section.misc)
            sectionLines.addAll(section.active)
            if (sectionLines.isNotEmpty() && section.disabled.isNotEmpty()) {
                if (sectionLines.last() != "") sectionLines.add("")
            }
            section.disabled.forEach { (indent, url) -> sectionLines.add("$indent# $url") }
            var prevBlank = false
            for (line in sectionLines) {
                if (line.trim().isEmpty()) {
                    if (!prevBlank) output.add("")
                    prevBlank = true
                } else {
                    output.add(line)
                    prevBlank = false
                }
            }
        }
        val newContent = output.joinToString(newline)
        val content = if (text.isNotEmpty() && lines.last().isEmpty()) newContent + newline else newContent
        if (content != text) file.writeText(content, Charsets.UTF_8)
        return disabledCount to activeCount
    }

    fun sanitizeFilenameFromUrl(url: String, maxLen: Int = 200): String {
        return runCatching {
            if (url.isEmpty()) throw IllegalArgumentException("empty url")
            var safe = Urls.decode(url)
            safe = Regex("[<>:\"/\\\\|?*]").replace(safe, "_")
            safe = Regex("\\s+").replace(safe, "_")
            safe = Regex("_+").replace(safe, "_")
            safe = safe.trim('.', '_')
            if (safe.isEmpty()) throw IllegalArgumentException("sanitized empty")
            if (safe.length > maxLen) {
                val h = sha256Hex(url)
                safe = safe.substring(0, maxOf(1, maxLen - 1 - h.length)) + "_" + h
            }
            safe
        }.getOrElse { sha256Hex(url) }
    }

    fun sha256Hex(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder()
        for (b in digest) sb.append(String.format("%02x", b.toInt() and 0xff))
        return sb.toString()
    }

    /** `get_request_url_candidates` (CDN mirror fallback for GitHub raw URLs). */
    fun getRequestUrlCandidates(url: String): List<String> {
        val cdnUrls = Env.config.cdnUrls
        if (cdnUrls.isEmpty()) return listOf(url)
        val rawUrl = Urls.githubBlobToRaw(url)
        if (rawUrl.contains("raw.githubusercontent.com")) return cdnUrls.map { joinUrl(it, rawUrl) }
        return listOf(rawUrl)
    }

    fun joinUrl(url1: String, url2: String): String {
        if (url1.isEmpty()) return url2
        if (url2.isEmpty()) return url1
        val base = if (url1.endsWith("/")) url1 else "$url1/"
        return base + url2
    }

    fun addUrlInfo(url: String, info: String?): String {
        if (info.isNullOrEmpty()) return url
        val separator = if (url.contains("$")) "-" else "$"
        return "$url$separator$info"
    }

    fun checkUrlByKeywords(url: String?, keywords: List<String>?): Boolean {
        if (keywords.isNullOrEmpty() || url == null) return false
        return keywords.any { it.isNotEmpty() && url.contains(it) }
    }

    /** Infer the IP version from a host literal without DNS (`fast_get_ipv_type`). */
    fun fastGetIpvType(host: String?): String? {
        if (host.isNullOrEmpty()) return null
        var normalized = host.trim().trim('[', ']')
        val pct = normalized.indexOf('%')
        if (pct >= 0) normalized = normalized.substring(0, pct)
        return try {
            "ipv${if (normalized.contains(':')) 6 else 4}"
        } catch (_: Exception) {
            "ipv4"
        }
    }

    fun checkIpvTypeMatch(ipvType: String?): Boolean {
        val configured = Env.config.ipvType
        return configured == ipvType || configured == "all"
    }

    /** Save the raw content fetched from a source for troubleshooting. */
    fun saveUrlContent(category: String, url: String, content: String) {
        runCatching {
            val dir = File(Env.paths.outputDir, "log/" + (category.ifEmpty { "misc" }))
            dir.mkdirs()
            File(dir, sanitizeFilenameFromUrl(url) + ".txt").writeText(content, Charsets.UTF_8)
        }
    }
}

/**
 * Result selection, port of upstream `get_total_urls()` and its signature
 * based cache. Interfaces are grouped by the preferred origin and IP type
 * order, supply (down-ranked) entries go last, and the per-channel output
 * limit is applied.
 */
object Selection {
    private const val CACHE_MAX = 2048
    private val cache = object : LinkedHashMap<Triple<String, String, String>, List<ChannelData>>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Triple<String, String, String>, List<ChannelData>>?): Boolean = size > CACHE_MAX
    }
    private val lock = Any()

    private val OUTPUT_FIELDS = listOf(
        "id", "url", "origin", "ipv_type", "extra_info", "headers", "catchup", "tvg_logo", "supply",
        "video_codec", "audio_codec", "resolution", "fps"
    )

    fun buildTotalUrlsSignature(infoList: List<ChannelData>?): String {
        val sb = StringBuilder()
        if (infoList != null) for (info in infoList) {
            val output = LinkedHashMap<String, Any?>()
            for (key in OUTPUT_FIELDS) output[key] = info.toJson()[key]
            val origin = output["origin"] as? String ?: ""
            var extraInfo = output["extra_info"] as? String ?: ""
            if (origin !in RETAIN_ORIGIN && extraInfo.isEmpty()) extraInfo = Env.originMap()[origin] ?: ""
            output["extra_info"] = extraInfo
            // sorted keys like json.dumps(sort_keys=True)
            val sorted = output.entries.sortedBy { it.key }
            sb.append(Json.write(sorted.associate { it.key to it.value }))
            sb.append(30.toChar())
        }
        return FileTools.sha256Hex(sb.toString())
    }

    fun getTotalUrls(
        infoList: List<ChannelData>?,
        ipvTypePrefer: List<String>?,
        originTypePrefer: List<String>?,
        rtmpType: List<String>? = null,
        applyLimit: Boolean = true
    ): List<ChannelData> {
        val ipvPrefer = ipvTypePrefer?.filter { it.isNotEmpty() } ?: emptyList()
        val originPrefer = originTypePrefer?.filter { it.isNotEmpty() } ?: emptyList()
        val ipvTypes = if (ipvPrefer.isEmpty()) listOf("all") else ipvPrefer
        val origins = if (originPrefer.isEmpty()) listOf("all") else originPrefer
        val primary = HashMap<String, HashMap<String, MutableList<ChannelData>>>()
        val supply = HashMap<String, HashMap<String, MutableList<ChannelData>>>()
        for (origin in origins) {
            primary[origin] = HashMap()
            supply[origin] = HashMap()
            for (ipv in ipvTypes) {
                primary[origin]!![ipv] = ArrayList()
                supply[origin]!![ipv] = ArrayList()
            }
        }
        val totalUrls = ArrayList<ChannelData>()
        if (infoList != null) for (info in infoList) {
            var origin = info.origin
            if (origin.isEmpty()) continue
            if (origin == "hls") {
                if (rtmpType == null || origin in rtmpType) totalUrls.add(info)
                continue
            }
            if (origin == "whitelist") {
                totalUrls.add(info)
                continue
            }
            if (originPrefer.isNotEmpty() && origin !in originPrefer) continue
            if (info.extraInfo.isEmpty()) info.extraInfo = Env.originMap()[origin] ?: ""
            if (originPrefer.isEmpty()) origin = "all"
            val target = if (info.supply) supply else primary
            val bucketOrigin = if (originPrefer.isEmpty()) "all" else origin
            if (ipvPrefer.isNotEmpty()) {
                val type = info.ipvType
                if (type != null && type in ipvTypes) {
                    target[bucketOrigin]?.get(type)?.add(info)
                }
            } else {
                target[bucketOrigin]?.get("all")?.add(info)
            }
        }
        val urlsLimit = if (applyLimit) Env.config.outputUrlsLimit else null

        fun fill(categorized: Map<String, Map<String, MutableList<ChannelData>>>) {
            for (origin in origins) {
                if (urlsLimit != null && totalUrls.size >= urlsLimit) break
                for (ipv in ipvTypes) {
                    if (urlsLimit != null && totalUrls.size >= urlsLimit) break
                    val urls = categorized[origin]?.get(ipv) ?: continue
                    if (urls.isEmpty()) continue
                    if (urlsLimit == null) {
                        totalUrls.addAll(urls)
                    } else {
                        val remaining = urlsLimit - totalUrls.size
                        totalUrls.addAll(urls.take(remaining))
                    }
                }
            }
        }
        fill(primary)
        fill(supply)
        return if (urlsLimit != null) totalUrls.take(urlsLimit) else totalUrls
    }

    fun getTotalUrlsCached(
        infoList: List<ChannelData>,
        ipvTypePrefer: List<String>?,
        originTypePrefer: List<String>?,
        rtmpType: List<String>? = null,
        applyLimit: Boolean = true
    ): List<ChannelData> {
        val key = Triple(
            buildTotalUrlsSignature(infoList),
            "${ipvTypePrefer.orEmpty()}|${originTypePrefer.orEmpty()}|${rtmpType.orEmpty()}|$applyLimit|${Env.config.outputUrlsLimit}",
            ""
        )
        synchronized(lock) {
            cache[key]?.let { return it }
            val value = getTotalUrls(infoList, ipvTypePrefer, originTypePrefer, rtmpType, applyLimit)
            cache[key] = value
            return value
        }
    }

    /** Drop duplicates across the whole candidate set (upstream `process_nested_dict`). */
    fun removeDuplicates(itemList: List<ChannelData>, seen: MutableSet<String>, filterHost: Boolean, ipv6Support: Boolean): List<ChannelData> {
        val unique = ArrayList<ChannelData>()
        for (item in itemList) {
            if (item.origin in listOf("whitelist", "hls")) continue
            if (!ipv6Support && item.ipvType == "ipv6") continue
            val part = if (filterHost) item.host ?: "" else Ids.stableResultId(item.url, item.headers)
            if (part !in seen) {
                seen.add(part)
                unique.add(item)
            }
        }
        return unique
    }

    fun processNestedDict(
        data: MutableMap<String, LinkedHashMap<String, MutableList<ChannelData>>>,
        seen: MutableSet<String>,
        filterHost: Boolean,
        ipv6Support: Boolean
    ) {
        for ((_, channels) in data) {
            for ((name, items) in channels) {
                channels[name] = removeDuplicates(items, seen, filterHost, ipv6Support).toMutableList()
            }
        }
    }

    fun clearCache() = synchronized(lock) { cache.clear() }
}
