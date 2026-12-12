package com.iptvapi.core

import java.io.File

/** Port of upstream `utils/alias.py` (channel alias mapping with `re:` regex aliases). */
class Alias {
    private var primaryToAliases = LinkedHashMap<String, MutableSet<String>>()
    private var aliasToPrimary = HashMap<String, String>()
    private var patternToPrimary = ArrayList<Pair<Regex, String>>()

    init {
        reload()
    }

    /** Reload the alias file, discarding previous exact and regex mappings. */
    fun reload() {
        primaryToAliases = LinkedHashMap()
        aliasToPrimary = HashMap()
        patternToPrimary = ArrayList()
        val text = FileTools.readText(Env.paths.real(Env.paths.aliasPath)) ?: return
        for (line in text.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#") || !trimmed.contains(",")) continue
            val parts = trimmed.split(",").map { it.trim() }
            val primary = parts[0]
            if (primary.isEmpty()) continue
            val aliases = LinkedHashSet<String>()
            aliases.addAll(parts.drop(1))
            aliases.add(Names.format(primary))
            primaryToAliases[primary] = aliases
            for (alias in aliases) {
                aliasToPrimary[alias] = primary
                if (alias.startsWith("re:")) {
                    val compiled = runCatching { Regex(alias.substring(3)) }.getOrNull()
                    if (compiled != null && patternToPrimary.none { it.first.pattern == compiled.pattern && it.second == primary }) {
                        patternToPrimary.add(compiled to primary)
                    }
                }
            }
            aliasToPrimary[primary] = primary
        }
    }

    fun get(name: String): Set<String> = primaryToAliases[name] ?: emptySet()

    fun getPrimary(name: String): String {
        var primary = aliasToPrimary[name] ?: getPrimaryByPattern(name)
        if (primary == null) {
            val formatted = Names.format(name)
            primary = aliasToPrimary[formatted] ?: name
        }
        return primary
    }

    fun getPrimaryByPattern(name: String): String? =
        patternToPrimary.firstOrNull { it.first.containsMatchIn(name) }?.second

    fun getAliases(name: String): Set<String> = primaryToAliases[name] ?: emptySet()

    fun set(name: String, aliases: Set<String>) {
        primaryToAliases[name]?.forEach { aliasToPrimary.remove(it) }
        primaryToAliases[name] = aliases.toMutableSet()
        for (alias in aliases) {
            aliasToPrimary[alias] = name
            if (alias.startsWith("re:")) {
                val compiled = runCatching { Regex(alias.substring(3)) }.getOrNull()
                if (compiled != null && patternToPrimary.none { it.first.pattern == compiled.pattern && it.second == name }) {
                    patternToPrimary.add(compiled to name)
                }
            }
        }
        aliasToPrimary[name] = name
    }
}

/** Port of upstream `utils/whitelist.py`. */
class WhitelistMaps(val exact: Map<String, List<String>>, val keywords: Map<String, List<String>>) {
    companion object {
        fun load(file: File): WhitelistMaps {
            val exact = LinkedHashMap<String, MutableList<String>>()
            val keywords = LinkedHashMap<String, MutableList<String>>()
            var inKeywordSection = false
            val text = FileTools.readText(file) ?: return WhitelistMaps(exact, keywords)
            for (raw in text.lineSequence()) {
                val s = raw.trim()
                if (s.isEmpty() || s.startsWith("#")) continue
                if (Regex("^\\[.*]$").matches(s)) {
                    inKeywordSection = s.uppercase() == "[KEYWORDS]"
                    continue
                }
                val name: String
                val value: String
                if (s.contains(",")) {
                    val idx = s.indexOf(',')
                    name = s.substring(0, idx).trim()
                    value = s.substring(idx + 1).trim()
                } else {
                    name = ""
                    value = s
                }
                if (value.isEmpty()) continue
                val key = name.ifEmpty { "" }
                val target = if (inKeywordSection) keywords else exact
                val list = target.getOrPut(key) { ArrayList() }
                if (value !in list) list.add(value)
            }
            return WhitelistMaps(exact, keywords)
        }
    }

    private fun checkExact(key: String, url: String): Boolean =
        exact[key]?.any { it.isNotEmpty() && it.trim() == url } == true

    fun isUrlWhitelisted(url: String?, channelName: String? = null): Boolean {
        if (url.isNullOrEmpty() || (exact.isEmpty() && keywords.isEmpty())) return false
        val channelKey = channelName ?: ""
        if (checkExact(channelKey, url) || checkExact("", url)) return true
        for (kw in (keywords[channelKey] ?: emptyList()) + (keywords[""] ?: emptyList())) {
            if (kw.isNotEmpty() && url.contains(kw)) return true
        }
        return false
    }

    fun getWhitelistUrls(channelName: String?): List<String> {
        val channelKey = channelName ?: ""
        val seen = HashSet<String>()
        val result = ArrayList<String>()
        for (value in (exact[channelKey] ?: emptyList()) + (exact[""] ?: emptyList())) {
            val item = value.trim()
            if (item.isEmpty() || item in seen) continue
            seen.add(item)
            result.add(item)
        }
        return result
    }

    fun totalCount(): Int {
        val unique = HashSet<String>()
        for (entries in exact.values) for (entry in entries) unique.add(entry.trim())
        for (entries in keywords.values) for (entry in entries) unique.add(entry.trim())
        return unique.size
    }
}

/** Port of upstream `utils/frozen.py` (freeze repeatedly failing URLs with back-off). */
object Frozen {
    private const val MAX_BACKOFF = 24 * 3600
    private const val BASE_BACKOFF = 60
    private const val FREEZE_THRESHOLD = 3

    private class Meta {
        var badCount = 0
        var lastBad = 0L
        var lastGood = 0L
        var frozenUntil: Long? = null
    }

    private val entries = HashMap<String, Meta>()

    private fun now(): Long = System.currentTimeMillis() / 1000

    fun markUrlBad(url: String?, initial: Boolean = false) {
        if (url.isNullOrEmpty()) return
        val meta = entries.getOrPut(url) { Meta() }
        if (initial) meta.badCount = maxOf(meta.badCount, FREEZE_THRESHOLD) else meta.badCount++
        meta.lastBad = now()
        if (meta.badCount < FREEZE_THRESHOLD) {
            meta.frozenUntil = null
            return
        }
        val shift = meta.badCount.coerceAtMost(20)
        val backoff = minOf(MAX_BACKOFF.toLong(), (1L shl shift) * BASE_BACKOFF)
        meta.frozenUntil = now() + backoff
    }

    fun markUrlGood(url: String?) {
        if (url.isNullOrEmpty()) return
        val meta = entries[url] ?: return
        meta.lastGood = now()
        // A success breaks the consecutive-failure streak.
        entries.remove(url)
    }

    fun isUrlFrozen(url: String?): Boolean {
        if (url.isNullOrEmpty()) return false
        val meta = entries[url] ?: return false
        val frozenUntil = meta.frozenUntil ?: return false
        val current = now()
        if (frozenUntil > current) return true
        meta.frozenUntil = null
        meta.badCount = maxOf(0, meta.badCount - 1)
        if (meta.badCount == 0) entries.remove(url)
        return false
    }

    fun currentFrozenSet(): Set<String> {
        val current = now()
        val result = HashSet<String>()
        for ((url, meta) in entries.entries.toList()) {
            val frozenUntil = meta.frozenUntil
            if (frozenUntil != null && frozenUntil > current) result.add(url) else isUrlFrozen(url)
        }
        return result
    }

    fun clear() = entries.clear()

    fun snapshot(): Map<String, Any?> {
        val map = LinkedHashMap<String, Any?>()
        for ((url, meta) in entries) {
            map[url] = linkedMapOf(
                "bad_count" to meta.badCount,
                "last_bad" to meta.lastBad,
                "last_good" to meta.lastGood,
                "frozen_until" to meta.frozenUntil
            )
        }
        return map
    }

    fun restore(data: Map<String, Any?>) {
        for ((url, value) in data) {
            if (entries.containsKey(url)) continue
            @Suppress("UNCHECKED_CAST")
            val m = value as? Map<String, Any?> ?: continue
            val meta = Meta()
            meta.badCount = (m["bad_count"] as? Number)?.toInt() ?: 0
            meta.lastBad = (m["last_bad"] as? Number)?.toLong() ?: 0L
            meta.lastGood = (m["last_good"] as? Number)?.toLong() ?: 0L
            meta.frozenUntil = (m["frozen_until"] as? Number)?.toLong()
            entries[url] = meta
        }
    }

    fun load(path: java.io.File) {
        if (!path.isFile) return
        runCatching {
            java.util.zip.GZIPInputStream(path.inputStream().buffered()).use { input ->
                @Suppress("UNCHECKED_CAST")
                val data = Json.parse(input.readBytes().toString(Charsets.UTF_8)) as? Map<String, Any?> ?: return
                restore(data)
            }
        }
    }

    fun save(path: java.io.File) {
        runCatching {
            path.parentFile?.mkdirs()
            java.util.zip.GZIPOutputStream(path.outputStream().buffered()).use { output ->
                output.write(Json.write(snapshot()).toByteArray(Charsets.UTF_8))
            }
        }
    }
}

/** Port of upstream `utils/channel_quality.py`. */
object Quality {
    fun channelResultRejection(
        item: ChannelData,
        retainSpecial: Boolean = false,
        supply: Boolean? = null,
        filterSpeed: Boolean? = null,
        minSpeed: Double? = null,
        resolutionSpeedMap: Map<String, Double>? = null,
        filterResolution: Boolean? = null,
        minResolution: Int? = null,
        maxResolution: Int? = null
    ): String? {
        if (retainSpecial && item.origin in RETAIN_ORIGIN) return null
        val speed = item.speed
        val delay = item.delay
        if (speed == null || speed <= 0 || !speed.isFinite() || delay == null || delay < 0 || !delay.isFinite()) {
            return "unreachable"
        }
        val config = Env.config
        if (supply ?: config.openSupply) return null
        val useFilterSpeed = filterSpeed ?: config.openFilterSpeed
        val useMinSpeed = minSpeed ?: config.minSpeed
        val map = resolutionSpeedMap ?: config.resolutionSpeedMap
        val resolution = item.resolution
        val requiredSpeed = if (resolution != null) (map[resolution] ?: useMinSpeed) else useMinSpeed
        if (useFilterSpeed && speed < requiredSpeed) return "filtered_speed"
        val useFilterResolution = filterResolution ?: config.openFilterResolution
        if (useFilterResolution && !resolution.isNullOrEmpty()) {
            val minRes = minResolution ?: config.minResolutionValue
            val maxRes = maxResolution ?: config.maxResolutionValue
            val value = getResolutionValue(resolution)
            if (value <= 0 || value < minRes || value > maxRes) return "filtered_resolution"
        }
        return null
    }

    fun isChannelResultValid(
        item: ChannelData,
        retainSpecial: Boolean = false,
        supply: Boolean? = null,
        filterSpeed: Boolean? = null,
        minSpeed: Double? = null,
        resolutionSpeedMap: Map<String, Double>? = null,
        filterResolution: Boolean? = null,
        minResolution: Int? = null,
        maxResolution: Int? = null
    ): Boolean = channelResultRejection(
        item, retainSpecial, supply, filterSpeed, minSpeed, resolutionSpeedMap, filterResolution, minResolution, maxResolution
    ) == null

    /** True when a measured result should freeze its URL (unreachable or resolution filtered). */
    fun checkChannelNeedFrozen(item: ChannelData): Boolean =
        channelResultRejection(item, retainSpecial = true) in setOf("unreachable", "filtered_resolution")
}
