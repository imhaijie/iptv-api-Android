package com.iptvapi.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.SAXParseException
import org.xml.sax.helpers.DefaultHandler
import java.io.BufferedInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import java.util.zip.InflaterInputStream
import javax.xml.parsers.SAXParserFactory

class EpgProgramme(val channel: String, val start: String, val stop: String, val title: String)

class EpgStats(val downloadedBytes: Long, val decompressedBytes: Long, val programmes: Int, val retainedProgrammes: Int)

class EpgResourceLimitError(message: String) : RuntimeException(message)

/**
 * Port of upstream `EpgStreamParser` (updates/epg/request.py) on top of a
 * streaming SAX parser: channels are filtered by the template names and
 * programmes outside the configured day window are dropped while parsing, so
 * even very large XMLTV files never have to be held in memory.
 */
class EpgStreamParser(
    normalizedNames: Set<String>,
    private val includeUnmatched: Boolean,
    private val maxProgrammes: Int = Epg.MAX_PROGRAMMES,
    private val daysBack: Int? = Epg.DAYS_BACK,
    private val daysAhead: Int? = Epg.DAYS_AHEAD
) : DefaultHandler() {
    val channels = LinkedHashMap<String, String>()
    private val normalizedNames = normalizedNames
    private val includedChannelIds = HashSet<String>()
    val programmes = HashMap<String, MutableList<EpgProgramme>>()
    var programmeCount = 0
        private set
    var retainedProgrammeCount = 0
        private set

    private var currentChannelId: String? = null
    private var pendingDisplayName: String? = null
    private var captureDisplayName = false
    private var currentProgrammeChannel: String? = null
    private var currentStart: String? = null
    private var currentStop: String? = null
    private var pendingTitle: String? = null
    private var captureTitle = false
    private val text = StringBuilder()

    override fun startElement(uri: String?, localName: String?, qName: String?, attributes: Attributes) {
        when (qName) {
            "channel" -> {
                currentChannelId = attributes.getValue("id")
                pendingDisplayName = null
            }
            "display-name" -> if (currentChannelId != null) {
                captureDisplayName = true
                text.setLength(0)
            }
            "programme" -> {
                currentProgrammeChannel = attributes.getValue("channel")
                currentStart = attributes.getValue("start")
                currentStop = attributes.getValue("stop")
                pendingTitle = null
            }
            "title" -> if (currentProgrammeChannel != null) {
                captureTitle = true
                text.setLength(0)
            }
        }
    }

    override fun characters(ch: CharArray, start: Int, length: Int) {
        if (captureDisplayName || captureTitle) text.appendRange(ch, start, start + length)
    }

    override fun endElement(uri: String?, localName: String?, qName: String?) {
        when (qName) {
            "display-name" -> if (captureDisplayName) {
                captureDisplayName = false
                if (pendingDisplayName == null) pendingDisplayName = text.toString()
            }
            "channel" -> {
                val channelId = currentChannelId
                val displayName = pendingDisplayName?.trim()
                currentChannelId = null
                if (channelId.isNullOrEmpty() || displayName.isNullOrEmpty()) return
                val normalized = ChannelBuilder.formatChannelName(displayName)
                if (!includeUnmatched && normalizedNames.isNotEmpty() && normalized !in normalizedNames) return
                channels[channelId] = displayName
                includedChannelIds.add(channelId)
            }
            "title" -> if (captureTitle) {
                captureTitle = false
                pendingTitle = text.toString()
            }
            "programme" -> {
                val channel = currentProgrammeChannel ?: return
                currentProgrammeChannel = null
                programmeCount++
                if (maxProgrammes > 0 && programmeCount > maxProgrammes) {
                    throw EpgResourceLimitError("EPG programme count exceeds $maxProgrammes")
                }
                if (channel !in includedChannelIds) return
                val startMs = parseEpgTime(currentStart) ?: return
                val stopMs = parseEpgTime(currentStop) ?: return
                val now = System.currentTimeMillis()
                if (daysBack != null && stopMs < now - daysBack * 86_400_000L) return
                if (daysAhead != null && startMs > now + daysAhead * 86_400_000L) return
                val title = pendingTitle?.trim()
                if (title.isNullOrEmpty()) return
                val converted = if (Env.ready) Env.t2s.convert(title) else title
                val programme = EpgProgramme(channel, formatEpgTime(currentStart), formatEpgTime(currentStop), converted)
                programmes.getOrPut(channel) { ArrayList() }.add(programme)
                retainedProgrammeCount++
            }
        }
    }

    companion object {
        /** `strptime("20240101120000 +0800", "%Y%m%d%H%M%S%z")` equivalent → epoch millis. */
        fun parseEpgTime(raw: String?): Long? {
            if (raw.isNullOrEmpty()) return null
            val value = raw.replace(Regex("\\s+"), "")
            if (value.length < 14 || !value.substring(0, 14).all { it.isDigit() }) return null
            val fmt = SimpleDateFormat("yyyyMMddHHmmss", Locale.US)
            fmt.isLenient = false
            val offsetMinutes: Int?
            if (value.length == 14) {
                offsetMinutes = null
            } else if (value.endsWith("Z")) {
                offsetMinutes = 0
            } else if (value.length >= 19 && (value[14] == '+' || value[14] == '-')) {
                val sign = if (value[14] == '-') -1 else 1
                val hh = value.substring(15, 17).toIntOrNull() ?: return null
                val mm = if (value[17] == ':') (value.substring(18, 20).toIntOrNull() ?: return null) else (value.substring(17, 19).toIntOrNull() ?: return null)
                offsetMinutes = sign * (hh * 60 + mm)
            } else {
                return null
            }
            val date = runCatching { fmt.parse(value.substring(0, 14)) }.getOrNull() ?: return null
            return if (offsetMinutes != null) date.time - offsetMinutes * 60_000L else date.time - TimeZone.getDefault().getOffset(date.time)
        }

        /** Normalize the offset part like Python's `%z` output: `20240101120000 +0800`. */
        fun formatEpgTime(raw: String?): String {
            val value = raw?.replace(Regex("\\s+"), "") ?: ""
            if (value.length < 14) return value
            val offset = value.substring(14)
            val normalized = when {
                offset.isEmpty() -> ""
                offset == "Z" -> " +0000"
                offset.contains(':') -> " " + offset.replace(":", "")
                else -> " $offset"
            }
            return value.substring(0, 14) + normalized
        }
    }
}

/** Port of upstream `updates/epg/request.py` and `updates/epg/tools.py`. */
object Epg {
    const val SUBSCRIBE_EPG_MAX_SOURCES = 3
    const val MAX_DOWNLOAD_BYTES = 64L * 1024 * 1024
    const val MAX_DECOMPRESSED_BYTES = 256L * 1024 * 1024
    const val MAX_PROGRAMMES = 500000
    const val DAYS_BACK = 1
    const val DAYS_AHEAD = 14

    /** Counts bytes, enforces an upper bound and feeds a SHA-256 digest. */
    private class CountingInputStream(
        private val input: InputStream,
        private val limit: Long,
        private val label: String,
        private val digest: MessageDigest? = null
    ) : InputStream() {
        var count = 0L
            private set

        override fun read(): Int {
            val b = input.read()
            if (b >= 0) account(1)
            digest?.let { if (b >= 0) it.update(b.toByte()) }
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = input.read(b, off, len)
            if (n > 0) {
                account(n.toLong())
                digest?.update(b, off, n)
            }
            return n
        }

        private fun account(n: Long) {
            count += n
            if (count > limit) throw EpgResourceLimitError("EPG $label exceeds $limit bytes")
        }

        override fun close() = input.close()
    }

    private fun hex(bytes: ByteArray): String {
        val sb = StringBuilder()
        for (b in bytes) sb.append(String.format("%02x", b.toInt() and 0xff))
        return sb.toString()
    }

    /** `_consume_epg_response`: stream, decompress and parse one EPG source. */
    private suspend fun fetchAndParse(
        http: Http,
        candidate: String,
        headers: Map<String, String>,
        parser: EpgStreamParser,
        timeoutSec: Int
    ): Pair<String, EpgStats> = withContext(Dispatchers.IO) {
        val proxy = Env.config.httpProxy.ifEmpty { null }
        val request = Request.Builder().url(candidate)
        headers.forEach { (k, v) -> if (v.isNotEmpty()) request.header(k, v) }
        request.header("Accept-Encoding", "identity")
        val clientBuilder = http.client.newBuilder()
            .callTimeout(maxOf(60, timeoutSec * 6) * 1000L, TimeUnit.MILLISECONDS)
            .readTimeout(timeoutSec * 1000L, TimeUnit.MILLISECONDS)
        if (proxy != null) {
            val parsed = java.net.URI(proxy)
            clientBuilder.proxy(java.net.Proxy(java.net.Proxy.Type.HTTP, java.net.InetSocketAddress(parsed.host ?: proxy, if (parsed.port > 0) parsed.port else 80)))
        }
        val call = clientBuilder.build().newCall(request.build())
        call.execute().use { response ->
            if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
            val buffered = BufferedInputStream(response.body?.byteStream() ?: throw IOException("empty body"), 64 * 1024)
            buffered.mark(2)
            val first = buffered.read()
            val second = buffered.read()
            buffered.reset()
            val downloaded = CountingInputStream(buffered, MAX_DOWNLOAD_BYTES, "response")
            val encoding = response.header("Content-Encoding")?.lowercase() ?: ""
            var stream: InputStream = downloaded
            if (first == 0x1f && second == 0x8b) {
                stream = GZIPInputStream(downloaded)
            } else if (encoding == "deflate") {
                stream = InflaterInputStream(downloaded)
            }
            val digest = MessageDigest.getInstance("SHA-256")
            val decompressed = CountingInputStream(stream, MAX_DECOMPRESSED_BYTES, "decompressed content", digest)
            val factory = SAXParserFactory.newInstance()
            runCatching { factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
            val xmlReader = factory.newSAXParser().xmlReader
            xmlReader.contentHandler = parser
            try {
                xmlReader.parse(InputSource(decompressed.reader(Charsets.UTF_8)))
            } catch (e: SAXParseException) {
                throw IllegalArgumentException("Invalid XML: ${e.message}")
            }
            if (decompressed.count == 0L) throw IOException("Empty EPG response")
            hex(digest.digest()) to EpgStats(downloaded.count, decompressed.count, parser.programmeCount, parser.retainedProgrammeCount)
        }
    }

    private fun canonicalEpgUrl(url: String): String {
        val rawUrl = Urls.githubBlobToRaw(url.trim())
        return runCatching {
            val parsed = java.net.URI(rawUrl)
            val hostname = parsed.host
            if (parsed.scheme.isNullOrEmpty() || hostname.isNullOrEmpty()) return rawUrl
            val scheme = parsed.scheme.lowercase()
            val lowerHost = hostname.lowercase()
            val host = if (lowerHost.contains(':')) "[$lowerHost]" else lowerHost
            val port = parsed.port
            val defaultPort = (scheme == "http" && port == 80) || (scheme == "https" && port == 443)
            val hostPart = if (port > 0 && !defaultPort) "$host:$port" else host
            val userInfo = parsed.rawUserInfo?.let { "$it@" } ?: ""
            "${scheme}://$userInfo$hostPart${parsed.rawPath ?: "/"}" + (parsed.rawQuery?.let { "?$it" } ?: "")
        }.getOrDefault(rawUrl)
    }

    private fun entryKey(entry: SubscribeEntry): String {
        val headerKey = entry.headers.entries.sortedBy { it.key.lowercase() }.joinToString(",") { "${it.key.lowercase()}=${it.value}" }
        return canonicalEpgUrl(entry.url) + "|" + headerKey
    }

    /** Port of `dedupe_epg_entries`: whitelist → configured → discovered (limited). */
    fun dedupeEntries(
        whitelistEntries: List<SubscribeEntry>,
        defaultEntries: List<SubscribeEntry>,
        discoveredEntries: List<String>,
        discoveredLimit: Int
    ): List<Pair<SubscribeEntry, Int>> {
        val result = ArrayList<Pair<SubscribeEntry, Int>>()
        val seen = HashSet<String>()
        var discoveredAdded = 0
        val groups = listOf(whitelistEntries to 0, defaultEntries to 1, discoveredEntries.map { SubscribeEntry(it, emptyMap()) } to 2)
        for ((entries, priority) in groups) {
            for (entry in entries) {
                if (priority == 2 && discoveredAdded >= discoveredLimit) continue
                val key = entryKey(entry)
                if (entry.url.isEmpty() || key in seen) continue
                seen.add(key)
                result.add(entry to priority)
                if (priority == 2) discoveredAdded++
            }
        }
        return result
    }

    private suspend fun fetchEpg(
        http: Http,
        entry: SubscribeEntry,
        fetchSemaphore: Semaphore,
        timeoutSec: Int,
        parser: EpgStreamParser,
        reporter: Reporter?,
        requestUrl: String
    ): Pair<String, EpgStats> {
        var lastError: Exception? = null
        for (attempt in 0 until Subscribe.MAX_RETRIES) {
            for (candidate in FileTools.getRequestUrlCandidates(entry.url)) {
                try {
                    fetchSemaphore.withPermit {
                        return fetchAndParse(http, candidate, Http.mergeHeaders(Http.defaultHeaders(), entry.headers), parser, timeoutSec)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: EpgResourceLimitError) {
                    throw e
                } catch (e: Exception) {
                    lastError = e
                }
            }
            if (attempt < Subscribe.MAX_RETRIES - 1) {
                reporter?.warning(
                    "request.retrying", I18n.fmt(Env.t("msg.failed_retrying_count"), "name" to requestUrl, "count" to attempt + 1),
                    phase = "fetch", data = mapOf("url" to requestUrl, "attempt" to attempt + 1)
                )
            }
        }
        throw IllegalStateException(I18n.fmt(Env.t("msg.failed_retry_max"), "name" to requestUrl) + (lastError?.let { ": ${it.message}" } ?: ""))
    }

    /** Port of `get_epg`: fetch every configured EPG source and merge programmes per channel. */
    suspend fun getEpg(
        http: Http,
        names: List<String>,
        extraEntries: List<String>? = null,
        pauseWait: suspend () -> Unit = {},
        reporter: Reporter? = null,
        onProgress: ((completed: Int, total: Int) -> Unit)? = null
    ): Map<String, List<EpgProgramme>> = coroutineScope {
        val config = Env.config
        val paths = Env.paths
        val normalizedNames = names.filter { it.isNotEmpty() }.map { ChannelBuilder.formatChannelName(it) }.toSet()
        val (whitelistEntries, defaultEntries) = withContext(Dispatchers.IO) { FileTools.getSubscribeEntries(paths.real(paths.epgPath)) }
        val entries = dedupeEntries(whitelistEntries, defaultEntries, extraEntries ?: emptyList(), SUBSCRIBE_EPG_MAX_SOURCES)
        val disabledCount = withContext(Dispatchers.IO) { FileTools.countDisabledUrls(paths.real(paths.epgPath)) }
        reporter?.info(
            "sources.epg.summary",
            I18n.fmt(
                Env.t("msg.epg_urls_whitelist_total"), "default_count" to defaultEntries.size, "whitelist_count" to whitelistEntries.size,
                "disabled_count" to disabledCount, "total" to entries.size
            ),
            phase = "fetch",
            data = mapOf(
                "default_count" to defaultEntries.size, "whitelist_count" to whitelistEntries.size, "disabled_count" to disabledCount,
                "total" to entries.size
            )
        )
        if (entries.isEmpty()) return@coroutineScope emptyMap()

        val total = entries.size
        val modeName = Env.t("name.epg")
        reporter?.startProgress("epg", I18n.fmt(Env.t("pbar.getting_name"), "name" to modeName), total, phase = "fetch")
        val startTime = System.currentTimeMillis()
        val disabledUrls = LinkedHashSet<String>()
        val seenContentHashes = HashSet<String>()
        val performance = config.performanceSettings
        val processSemaphore = Semaphore(performance.epgParseConcurrency)
        val fetchSemaphore = Semaphore(performance.epgFetchConcurrency)
        val lock = Any()
        var completedSources = 0
        val records = HashMap<String, HashMap<Pair<String, String>, Pair<Int, EpgProgramme>>>()

        suspend fun advanceProgress() {
            val completed = synchronized(lock) { ++completedSources }
            reporter?.updateProgress("epg", completed, I18n.fmt(Env.t("log.remaining"), "count" to maxOf(0, total - completed)))
            onProgress?.invoke(completed, total)
        }

        suspend fun processRun(entry: SubscribeEntry, priority: Int) {
            val requestUrl = entry.url
            var disableReason: String? = null
            var cancelled = false
            try {
                pauseWait()
                val parser = EpgStreamParser(normalizedNames, config.openUnmatchCategory)
                val (contentHash, stats) = processSemaphore.withPermit {
                    pauseWait()
                    fetchEpg(http, entry, fetchSemaphore, config.requestTimeout, parser, reporter, requestUrl)
                }
                val duplicate = synchronized(lock) { !seenContentHashes.add(contentHash) }
                if (duplicate) {
                    reporter?.info(
                        "epg.source_duplicate", I18n.fmt(Env.t("msg.epg_duplicate_skipped"), "url" to requestUrl), phase = "fetch",
                        data = mapOf("url" to requestUrl, "downloaded_bytes" to stats.downloadedBytes, "decompressed_bytes" to stats.decompressedBytes, "programmes" to stats.programmes, "retained_programmes" to stats.retainedProgrammes)
                    )
                    return
                }
                for ((channelId, displayName) in parser.channels) {
                    val normalized = ChannelBuilder.formatChannelName(displayName)
                    for (programme in parser.programmes[channelId] ?: emptyList()) {
                        val key = programme.start to programme.stop
                        synchronized(lock) {
                            val channelRecords = records.getOrPut(normalized) { HashMap() }
                            val existing = channelRecords[key]
                            if (existing == null || priority < existing.first) channelRecords[key] = priority to programme
                        }
                    }
                }
                reporter?.info(
                    "epg.source_parsed",
                    I18n.fmt(Env.t("msg.epg_source_parsed"), "url" to requestUrl, "programmes" to stats.retainedProgrammes),
                    phase = "fetch",
                    data = mapOf("url" to requestUrl, "downloaded_bytes" to stats.downloadedBytes, "decompressed_bytes" to stats.decompressedBytes, "programmes" to stats.programmes, "retained_programmes" to stats.retainedProgrammes)
                )
                if (parser.channels.isEmpty()) disableReason = Env.t("msg.auto_disable_no_match")
            } catch (e: CancellationException) {
                cancelled = true
                throw e
            } catch (e: Exception) {
                reporter?.error(
                    "source.parse_failed",
                    I18n.fmt(Env.t("msg.error_name_info"), "name" to requestUrl, "info" to e),
                    phase = "fetch", data = mapOf("url" to requestUrl, "error_type" to e::class.simpleName)
                )
                disableReason = Env.t("msg.auto_disable_request_failed")
            } finally {
                if (disableReason != null && config.openAutoDisableSource) {
                    disabledUrls.add(requestUrl)
                    reporter?.warning(
                        "source.disabled",
                        I18n.fmt(Env.t("msg.auto_disable_source"), "name" to modeName, "url" to requestUrl, "reason" to disableReason),
                        phase = "fetch", data = mapOf("source" to modeName, "url" to requestUrl, "reason" to disableReason)
                    )
                }
                if (!cancelled) advanceProgress()
            }
        }

        try {
            entries.map { (entry, priority) -> async { processRun(entry, priority) } }.awaitAll()
            var activeCount = whitelistEntries.size + defaultEntries.size
            var disabledTotal = 0
            if (disabledUrls.isNotEmpty()) {
                val (disabled, active) = withContext(Dispatchers.IO) { FileTools.disableUrlsInFile(paths.real(paths.epgPath), disabledUrls) }
                activeCount = active
                disabledTotal = disabled
            }
            val result = LinkedHashMap<String, List<EpgProgramme>>()
            for ((name, channelRecords) in records) {
                result[name] = channelRecords.entries.sortedWith(compareBy({ it.key.first }, { it.key.second })).map { it.value.second }
            }
            reporter?.info(
                "sources.epg.finished",
                I18n.fmt(Env.t("msg.auto_disable_source_done"), "name" to modeName, "active_count" to activeCount, "disabled_count" to disabledTotal),
                phase = "fetch", data = mapOf("active_count" to activeCount, "disabled_count" to disabledTotal, "matched_channels" to result.size)
            )
            result
        } finally {
            reporter?.finishProgress("epg", I18n.fmt(Env.t("log.matched_channels"), "count" to records.size), mapOf("matched_channels" to records.size))
        }
    }

    /** Port of `write_to_xml` (XMLTV output, indented with tabs). */
    fun writeEpgXml(programmes: Map<String, List<EpgProgramme>>, path: File) {
        val tz = TimeZone.getTimeZone(Env.config.timeZone)
        val fmt = SimpleDateFormat("yyyyMMddHHmmss Z", Locale.US)
        fmt.timeZone = tz
        val sb = StringBuilder()
        sb.append("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n")
        sb.append("<tv date=\"").append(esc(fmt.format(Date()))).append("\">\n")
        for ((channelId, _) in programmes) {
            sb.append("\t<channel id=\"").append(esc(channelId)).append("\">\n")
            sb.append("\t\t<display-name lang=\"zh\">").append(esc(channelId)).append("</display-name>\n")
            sb.append("\t</channel>\n")
        }
        for ((channelId, data) in programmes) {
            for (programme in data) {
                sb.append("\t<programme channel=\"").append(esc(channelId)).append("\" start=\"").append(esc(programme.start))
                    .append("\" stop=\"").append(esc(programme.stop)).append("\">\n")
                sb.append("\t\t\t<title lang=\"zh\">").append(esc(programme.title)).append("</title>\n")
                sb.append("\t\t</programme>\n")
            }
        }
        sb.append("</tv>\n")
        path.parentFile?.mkdirs()
        val tmp = File(path.parentFile, path.name + ".tmp")
        tmp.writeText(sb.toString(), Charsets.UTF_8)
        if (!tmp.renameTo(path)) {
            path.delete()
            tmp.renameTo(path)
        }
    }

    /** Port of `compress_to_gz`. */
    fun gzipFile(input: File, output: File) {
        output.parentFile?.mkdirs()
        GZIPOutputStream(output.outputStream().buffered()).use { out -> input.inputStream().use { it.copyTo(out) } }
    }

    private fun esc(text: String): String = text
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
}
