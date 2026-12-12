package com.iptvapi.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

/**
 * Port of the speed-test / sort / export half of upstream `utils/channel.py`.
 */
object SpeedTest {

    fun getSpeedTestStatus(info: ChannelData, isValid: Boolean): String {
        val status = info.testStatus
        if (status != null && status in setOf("timeout", "request_error", "probe_error", "cancelled")) return status
        if (isValid) return "valid"
        val delay = info.delay
        val speed = info.speed ?: 0.0
        if (delay == null || delay == -1.0 || speed == 0.0) return status ?: "unreachable"
        return Quality.channelResultRejection(info) ?: status ?: "invalid"
    }

    fun buildSpeedTestRecord(
        cate: String,
        name: String,
        merged: ChannelData,
        isValid: Boolean,
        runId: String? = null
    ): LinkedHashMap<String, Any?> {
        val origin = merged.origin
        val record = LinkedHashMap<String, Any?>()
        record["event"] = "speed_test.completed"
        record["run_id"] = runId
        record["category"] = cate
        record["id"] = merged.id
        record["name"] = name
        record["url"] = merged.url
        record["origin"] = origin
        record["origin_name"] = if (origin.isNotEmpty()) Env.t("name.$origin") else origin
        record["ipv_type"] = merged.ipvType
        record["location"] = merged.location
        record["isp"] = merged.isp
        record["delay_ms"] = if (merged.delay != null && merged.delay != -1.0) merged.delay else null
        record["speed_mib_s"] = merged.speed ?: 0.0
        record["resolution"] = merged.resolution
        record["fps"] = merged.fps
        record["video_codec"] = merged.videoCodec
        record["audio_codec"] = merged.audioCodec
        record["error_type"] = merged.errorType
        record["status"] = getSpeedTestStatus(merged, isValid)
        record["valid"] = isValid
        return record
    }

    private fun num(value: Any?): String {
        val d = (value as? Number)?.toDouble() ?: return "—"
        return String.format(Locale.US, "%.2f", d)
    }

    fun formatSpeedTestRecord(record: Map<String, Any?>): String {
        val t = { key: String -> Env.t(key) }
        val status = record["status"]?.toString() ?: "unknown"
        val statusLabel = Env.t("status.$status", status)
        val dash = "—"
        return "ID: ${record["id"]}, ${t("name.name")}: ${record["name"]}, ${t("log.status")}: $statusLabel, " +
            "${t("pbar.url")}: ${record["url"]}, ${t("name.from")}: ${record["origin_name"]}, " +
            "${t("name.ipv_type")}: ${record["ipv_type"]}, ${t("name.location")}: ${record["location"] ?: dash}, " +
            "${t("name.isp")}: ${record["isp"] ?: dash}, " +
            "${t("name.delay")}: ${record["delay_ms"]?.toString() ?: dash} ms, " +
            "${t("name.speed")}: ${num(record["speed_mib_s"])} MiB/s, ${t("name.resolution")}: ${record["resolution"] ?: dash}, " +
            "${t("name.fps")}: ${record["fps"] ?: t("name.unknown")}, " +
            "${t("name.video_codec")}: ${record["video_codec"] ?: t("name.unknown")}, " +
            "${t("name.audio_codec")}: ${record["audio_codec"] ?: t("name.unknown")}"
    }

    fun isValidSpeedResult(info: ChannelData): Boolean = Quality.isChannelResultValid(info)

    /**
     * Port of upstream `test_speed()`: runs the candidates of [data] with a
     * worker pool and reports every finished interface through
     * [onTaskComplete]. Returns the grouped merged results.
     */
    suspend fun run(
        data: CategoryChannelData,
        ctx: SpeedContext,
        ipv6: Boolean,
        pauseWait: suspend () -> Unit,
        onTaskComplete: (cate: String, name: String, merged: ChannelData, isChannelLast: Boolean, isLast: Boolean, isValid: Boolean) -> Unit,
        reporter: Reporter?
    ): CategoryChannelData = coroutineScope {
        val config = Env.config
        val ipv6Proxy = if (!(config.openIpv6 && ipv6)) IPV6_PROXY else null
        val openFullSpeedTest = config.speedTestMode == "full" || config.openFullSpeedTest
        val getResolution = config.openFilterResolution
        val timeoutSec = config.speedTestTimeout
        val speedWriter = ArtifactWriter(Env.paths.speedTestLogPath, Env.paths.speedTestJsonlPath, ::formatSpeedTestRecord)
        val resultWriter = ArtifactWriter(Env.paths.resultLogPath, Env.paths.resultJsonlPath, ::formatSpeedTestRecord)

        val items = ArrayList<Triple<String, String, ChannelData>>()
        val totalTasksByChannel = HashMap<Pair<String, String>, Int>()
        for ((cate, channelObj) in data) {
            for ((name, infoList) in channelObj) {
                totalTasksByChannel[cate to name] = (totalTasksByChannel[cate to name] ?: 0) + infoList.size
                for (info in infoList) {
                    info.name = name
                    items.add(Triple(cate, name, info))
                }
            }
        }
        val totalTasks = items.size
        val completed = AtomicInteger(0)
        val skipped = AtomicInteger(0)
        val groupedResults = newCategoryData()
        val completedByChannel = HashMap<Pair<String, String>, Int>()
        val validCountByChannel = HashMap<Pair<String, String>, Int>()
        val stoppedChannels = HashSet<Pair<String, String>>()
        val speedTestTarget = config.speedTestTarget
        val nextLock = Mutex()
        var cursor = 0
        val handleLock = Mutex()

        suspend fun handleResult(cate: String, name: String, info: ChannelData, result: TestResult) {
            val merged = info.copy()
            result.applyTo(merged)
            handleLock.withLock {
                groupedResults.getOrPut(cate) { LinkedHashMap() }.getOrPut(name) { ArrayList() }.add(merged)
                if (Quality.checkChannelNeedFrozen(merged)) Frozen.markUrlBad(merged.url) else Frozen.markUrlGood(merged.url)
            }
            val isValid = isValidSpeedResult(merged)
            var reachedLimit = false
            if (isValid) {
                val key = cate to name
                val count = handleLock.withLock {
                    val value = (validCountByChannel[key] ?: 0) + 1
                    validCountByChannel[key] = value
                    value
                }
                if (!openFullSpeedTest && count >= speedTestTarget) {
                    handleLock.withLock { stoppedChannels.add(key) }
                    reachedLimit = count == speedTestTarget
                }
            }
            val record = buildSpeedTestRecord(cate, name, merged, isValid, reporter?.runId)
            speedWriter.write(record)
            if (isValid) {
                val validRecord = LinkedHashMap(record)
                validRecord["event"] = "speed_test.valid_result"
                resultWriter.write(validRecord)
            }
            val done = completed.incrementAndGet()
            val channelDone = handleLock.withLock {
                val key = cate to name
                val value = (completedByChannel[key] ?: 0) + 1
                completedByChannel[key] = value
                value
            }
            val isChannelLast = reachedLimit || channelDone >= (totalTasksByChannel[cate to name] ?: 0)
            val isLast = done >= totalTasks
            runCatching { onTaskComplete(cate, name, merged, isChannelLast, isLast, isValid) }
        }

        try {
            val concurrency = config.performanceSettings.speedTestConcurrency
            val workers = (0 until minOf(concurrency, totalTasks)).map {
                launch {
                    while (true) {
                        pauseWait()
                        val next = nextLock.withLock {
                            // Skip channels that already reached their quick-test target.
                            var picked: Triple<String, String, ChannelData>? = null
                            while (cursor < totalTasks) {
                                val candidate = items[cursor]
                                cursor++
                                if (candidate.first to candidate.second in stoppedChannels) {
                                    skipped.incrementAndGet()
                                    continue
                                }
                                picked = candidate
                                break
                            }
                            picked ?: return@withLock null
                        } ?: return@launch
                        val (cate, name, info) = next
                        var result: TestResult? = null
                        try {
                            result = withTimeoutOrNull(timeoutSec * 1000L) {
                                Speed.getSpeed(ctx, info, info.headers, ipv6Proxy, getResolution, timeoutSec)
                            }
                        } catch (e: TimeoutCancellationException) {
                            result = null
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            result = TestResult(
                                speed = 0.0, delay = -1.0, resolution = null, testStatus = "request_error", errorType = e::class.simpleName
                            )
                        }
                        val finalResult = result ?: TestResult(
                            speed = 0.0, delay = -1.0, resolution = null, testStatus = "timeout"
                        )
                        pauseWait()
                        handleResult(cate, name, info, finalResult)
                    }
                }
            }
            workers.forEach { it.join() }
        } finally {
            speedWriter.close()
            resultWriter.close()
        }
        reporter?.info(
            "speed_test.artifacts_written",
            I18n.fmt(
                Env.t("log.speed_artifacts_written"),
                "speed_log" to Env.paths.speedTestLogPath.path, "result_log" to Env.paths.resultLogPath.path
            ),
            phase = "speed_test",
            data = mapOf(
                "attempted" to speedWriter.count, "valid" to resultWriter.count, "skipped" to skipped.get(),
                "speed_log" to Env.paths.speedTestLogPath.path, "result_log" to Env.paths.resultLogPath.path
            )
        )
        groupedResults
    }

    /** Port of `sort_channel_result`. */
    fun sortChannelResult(
        channelData: Map<String, Map<String, List<ChannelData>>>?,
        result: Map<String, Map<String, List<ChannelData>>>?,
        filterHost: Boolean = false,
        ipv6Support: Boolean = true,
        cate: String? = null,
        name: String? = null
    ): CategoryChannelData {
        val channelResult = newCategoryData()
        val categories = if (cate != null) listOf(cate) else channelData?.keys?.toList() ?: emptyList()
        val hasResult = !result.isNullOrEmpty()

        fun mergeMeasured(item: ChannelData, lookup: TestResult) {
            lookup.speed?.let { item.speed = it }
            lookup.delay?.let { item.delay = it }
            lookup.resolution?.let { item.resolution = it }
            lookup.fps?.let { item.fps = it }
            lookup.videoCodec?.let { item.videoCodec = it }
            lookup.audioCodec?.let { item.audioCodec = it }
        }

        for (c in categories) {
            val obj = channelData?.get(c) ?: continue
            val names = if (name != null) listOf(name) else obj.keys.toList()
            for (n in names) {
                val values = obj[n] ?: continue
                val whitelistResult = ArrayList<ChannelData>()
                val resultList = if (hasResult) result!![c]?.get(n) ?: emptyList() else emptyList()

                if (c == Env.unmatchCategory) {
                    val seen = HashSet<String>()
                    for (item in values) {
                        val resultId = Ids.stableResultId(item.url, item.headers)
                        if (item.url.isNotEmpty() && resultId !in seen) {
                            channelResult.getOrPut(c) { LinkedHashMap() }.getOrPut(n) { ArrayList() }.add(item)
                            seen.add(resultId)
                        }
                    }
                    continue
                }

                var totalResult: List<ChannelData>
                if (filterHost) {
                    val mergedItems = ArrayList<ChannelData>()
                    for (value in values) {
                        val origin = value.origin
                        if (origin in RETAIN_ORIGIN || (!ipv6Support && hasResult && value.ipvType == "ipv6")) {
                            whitelistResult.add(value)
                        } else {
                            val merged = value.copy()
                            mergeMeasured(merged, Speed.getSpeedResult(value.host))
                            mergedItems.add(merged)
                        }
                    }
                    val sorterInput = if (mergedItems.isNotEmpty()) resultList + mergedItems else resultList
                    totalResult = whitelistResult + Speed.getSortResult(sorterInput, ipv6Support)
                } else {
                    for (value in values) {
                        if (value.origin in RETAIN_ORIGIN || (!ipv6Support && hasResult && value.ipvType == "ipv6")) {
                            whitelistResult.add(value)
                        }
                    }
                    totalResult = whitelistResult + Speed.getSortResult(resultList, ipv6Support)
                }
                val seen = HashSet<String>()
                for (item in totalResult) {
                    val resultId = Ids.stableResultId(item.url, item.headers)
                    if (item.url.isNotEmpty() && resultId !in seen) {
                        channelResult.getOrPut(c) { LinkedHashMap() }.getOrPut(n) { ArrayList() }.add(item)
                        seen.add(resultId)
                    }
                }
            }
        }
        return channelResult
    }

    fun buildChannelStatistic(cate: String, name: String, values: List<ChannelData>): LinkedHashMap<String, Any?> {
        val total = values.size
        val validItems = values.filter { isValidSpeedResult(it) }
        val valid = validItems.size
        val validRate = if (total > 0) valid.toDouble() / total * 100 else 0.0
        var ipv4Count = 0
        var ipv6Count = 0
        for (v in values) {
            if (v.ipvType == "ipv4") ipv4Count++
            if (v.ipvType == "ipv6") ipv6Count++
        }
        val delays = values.mapNotNull { it.delay }.filter { it != -1.0 }
        val minDelay = delays.minOrNull()
        val speeds = values.mapNotNull { it.speed }.filter { it > 0 && it.isFinite() }
        val maxSpeed = speeds.maxOrNull() ?: 0.0
        val avgSpeed = if (valid > 0) validItems.sumOf { it.speed ?: 0.0 } / valid else 0.0
        val maxResolution = values.mapNotNull { it.resolution }.maxByOrNull { getResolutionValue(it) }
        val videoCodecs = values.mapNotNull { it.videoCodec }
        val audioCodecs = values.mapNotNull { it.audioCodec }
        val mostVideo = videoCodecs.groupingBy { it }.eachCount().maxByOrNull { it.value }?.key
        val mostAudio = audioCodecs.groupingBy { it }.eachCount().maxByOrNull { it.value }?.key
        val fpsValues = values.mapNotNull { it.fps }
        val avgFps = if (fpsValues.isNotEmpty()) fpsValues.average() else null
        val record = LinkedHashMap<String, Any?>()
        record["event"] = "channel.statistic"
        record["category"] = cate
        record["name"] = name
        record["tested"] = total
        record["valid"] = valid
        record["valid_percent"] = Math.round(validRate * 100) / 100.0
        record["ipv4"] = ipv4Count
        record["ipv6"] = ipv6Count
        record["min_delay_ms"] = minDelay
        record["max_speed_mib_s"] = Math.round(maxSpeed * 10000) / 10000.0
        record["avg_valid_speed_mib_s"] = Math.round(avgSpeed * 10000) / 10000.0
        record["max_resolution"] = maxResolution
        record["avg_fps"] = avgFps?.let { Math.round(it * 100) / 100.0 }
        record["video_codec"] = mostVideo ?: Env.t("name.unknown")
        record["audio_codec"] = mostAudio ?: Env.t("name.unknown")
        return record
    }

    fun formatChannelStatistic(record: Map<String, Any?>): String {
        val fields = ArrayList<String>()
        fields.add("${Env.t("name.category")}: ${record["category"]}")
        fields.add("${Env.t("name.name")}: ${record["name"]}")
        if (Env.config.openFullSpeedTest) {
            fields.add("${Env.t("name.total")}: ${record["tested"] ?: 0}")
            fields.add("${Env.t("name.valid_percent")}: ${String.format(Locale.US, "%.2f", (record["valid_percent"] as? Number)?.toDouble() ?: 0.0)}%")
        }
        fields.add("${Env.t("name.valid")}: ${record["valid"] ?: 0}")
        fields.add("IPv4: ${record["ipv4"] ?: 0}")
        fields.add("IPv6: ${record["ipv6"] ?: 0}")
        fields.add("${Env.t("name.min_delay")}: ${record["min_delay_ms"]?.toString() ?: "—"} ms")
        fields.add("${Env.t("name.max_speed")}: ${String.format(Locale.US, "%.2f", (record["max_speed_mib_s"] as? Number)?.toDouble() ?: 0.0)} MiB/s")
        fields.add("${Env.t("name.average_speed")}: ${String.format(Locale.US, "%.2f", (record["avg_valid_speed_mib_s"] as? Number)?.toDouble() ?: 0.0)} MiB/s")
        fields.add("${Env.t("name.max_resolution")}: ${record["max_resolution"] ?: "—"}")
        fields.add("${Env.t("name.avg_fps")}: ${record["avg_fps"] ?: Env.t("name.unknown")}")
        fields.add("${Env.t("name.video_codec")}: ${record["video_codec"] ?: Env.t("name.unknown")}")
        fields.add("${Env.t("name.audio_codec")}: ${record["audio_codec"] ?: Env.t("name.unknown")}")
        return fields.joinToString(", ")
    }

    // ---------------------------------------------------------------------
    // Export
    // ---------------------------------------------------------------------

    private val writtenDigests = HashMap<String, ByteArray>()
    private val writeLock = Any()

    private fun sha256(text: String): ByteArray =
        java.security.MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))

    private fun epgUrl(): String {
        val config = Env.config
        return if (config.publicUrl.isNotEmpty()) "${config.publicUrl}/epg/epg.gz" else "${config.getPublicUrl()}/epg/epg.gz"
    }

    private fun logoUrl(): String {
        val config = Env.config
        var logoUrl = if (config.logoUrl.contains("raw.githubusercontent.com")) FileTools.joinUrl(config.cdnUrl, config.logoUrl) else config.logoUrl
        if (logoUrl.isEmpty()) logoUrl = "${config.getPublicUrl()}/logo/"
        return logoUrl
    }

    /**
     * Port of `convert_to_m3u`: render the M3U companion of a TXT result.
     * [data] maps channel name → its exported items (same order as the lines).
     */
    fun convertToM3u(txtPath: File, firstChannelName: String?, data: Map<String, List<ChannelData>>?, content: String) {
        val config = Env.config
        val source = if (content.isNotEmpty()) content.lines() else txtPath.readLines()
        val sb = StringBuilder()
        sb.append(if (config.openEpg) "#EXTM3U x-tvg-url=\"${epgUrl()}\"\n" else "#EXTM3U\n")
        var currentGroup: String? = null
        val logo = logoUrl()
        val fromFanmingming = logo.contains("https://raw.githubusercontent.com/fanmingming/live/main/tv")
        val dataPositions = HashMap<String, Int>()
        val cctvRegex = Regex("(CCTV|CETV)-(\\d+)(\\+.*)?")
        for (line in source) {
            val trimmedLine = line.trim()
            if (trimmedLine.isEmpty()) continue
            if (trimmedLine.contains("#genre#")) {
                currentGroup = trimmedLine.replace(",#genre#", "").trim()
                continue
            }
            val comma = trimmedLine.indexOf(',')
            if (comma < 0) continue
            val originalChannelName = trimmedLine.substring(0, comma).trim()
            val channelLink = trimmedLine.substring(comma + 1).trim()
            val isTimeGroup = currentGroup == Env.t("content.update_time") || currentGroup == Env.t("content.update_running")
            val useName = if (isTimeGroup) (firstChannelName ?: "") else originalChannelName
            var processedChannelName = useName
            if (fromFanmingming) {
                processedChannelName = cctvRegex.replace(useName) { m ->
                    "${m.groupValues[1]}${m.groupValues[2]}" + (if (m.groupValues[3].isNotEmpty()) "+" else "")
                }
            }
            val tvgId = ChannelBuilder.channelAlias.getPrimary(useName).ifEmpty { processedChannelName }
            var itemData: ChannelData? = null
            if (data != null) {
                val itemList = data[originalChannelName] ?: emptyList()
                val position = dataPositions[originalChannelName] ?: 0
                if (position < itemList.size) {
                    itemData = itemList[position]
                    dataPositions[originalChannelName] = position + 1
                }
            }
            var channelLogo = ""
            if (config.openSubscribeLogo && itemData != null) channelLogo = itemData.tvgLogo ?: ""
            if (channelLogo.isEmpty()) channelLogo = FileTools.joinUrl(logo, "$processedChannelName.${config.logoType}")
            sb.append("#EXTINF:-1 tvg-id=\"$tvgId\" tvg-name=\"$processedChannelName\" tvg-logo=\"$channelLogo\"")
            if (!currentGroup.isNullOrEmpty()) sb.append(" group-title=\"$currentGroup\"")
            itemData?.catchup?.forEach { (key, value) -> sb.append(" $key=\"$value\"") }
            sb.append(",$originalChannelName\n")
            val itemHeaders = LinkedHashMap<String, String>()
            itemData?.headers?.let { itemHeaders.putAll(it) }
            if (config.userAgent.isNotEmpty() && itemHeaders.keys.none { it.equals("User-Agent", ignoreCase = true) }) {
                itemHeaders["User-Agent"] = config.userAgent
            }
            for ((key, value) in itemHeaders) {
                sb.append("#EXTVLCOPT:http-${key.lowercase()}=$value\n")
            }
            sb.append(channelLink).append('\n')
        }
        val m3uFile = File(txtPath.parentFile, txtPath.nameWithoutExtension + ".m3u")
        writeAtomic(m3uFile, sb.toString())
    }

    private fun writeAtomic(file: File, text: String) {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(text, Charsets.UTF_8)
        if (!tmp.renameTo(file)) {
            file.delete()
            tmp.renameTo(file)
        }
    }

    /**
     * Port of `process_write_content`: render and write one TXT result and its
     * M3U companion. Returns true when the files changed.
     */
    fun processWriteContent(
        path: File,
        data: CategoryChannelData,
        hlsUrl: String? = null,
        openEmptyCategory: Boolean = false,
        ipvTypePrefer: List<String>? = null,
        originTypePrefer: List<String>? = null,
        firstChannelName: String? = null,
        isLast: Boolean = false,
        reporter: Reporter? = null
    ): Boolean {
        val config = Env.config
        val unmatchCategory = Env.unmatchCategory
        val sb = StringBuilder()
        val noResultName = ArrayList<String>()
        var firstCate = true
        val resultData = LinkedHashMap<String, MutableList<ChannelData>>()
        val rtmpType = if (hlsUrl != null) listOf("hls") else emptyList()
        val openUrlInfo = config.openUrlInfo
        for ((cate, channelObj) in data) {
            sb.append(if (!firstCate) "\n\n" else "").append(cate).append(",#genre#")
            firstCate = false
            for (name in channelObj.keys) {
                val infoList = data[cate]?.get(name) ?: emptyList()
                val channelUrls = Selection.getTotalUrlsCached(infoList, ipvTypePrefer, originTypePrefer, rtmpType, applyLimit = cate != unmatchCategory)
                resultData.getOrPut(name) { ArrayList() }.addAll(channelUrls)
                if (channelUrls.isEmpty()) {
                    if (openEmptyCategory) noResultName.add(name)
                    continue
                }
                for (item in channelUrls) {
                    var itemUrl = item.url
                    val extraInfo = item.extraInfo
                    if (openUrlInfo && extraInfo.isNotEmpty()) itemUrl = FileTools.addUrlInfo(itemUrl, extraInfo)
                    val totalItemUrl = if (hlsUrl != null) "$hlsUrl/${item.id}.m3u8" else itemUrl
                    sb.append('\n').append(name).append(',').append(totalItemUrl)
                }
            }
        }
        var content = sb.toString()
        if (openEmptyCategory && noResultName.isNotEmpty() && isLast) {
            content += "\n\n${Env.t("content.no_result_channel")},#genre#"
            for (name in noResultName) content += "\n$name,url"
        }
        if (config.openUpdateTime) {
            var updateItem: ChannelData? = null
            loop@ for (channelObj in data.values) {
                for (infoList in channelObj.values) {
                    val urls = Selection.getTotalUrlsCached(infoList, ipvTypePrefer, originTypePrefer, rtmpType, applyLimit = true)
                    if (urls.isNotEmpty()) {
                        updateItem = urls[0]
                        break@loop
                    }
                }
            }
            val now = getDatetimeNow()
            val updateTitle = if (isLast) Env.t("content.update_time") else Env.t("content.update_running")
            var value = updateItem?.url ?: "url"
            val extra = updateItem?.extraInfo ?: ""
            if (openUrlInfo && extra.isNotEmpty()) value = FileTools.addUrlInfo(value, extra)
            if (hlsUrl != null) value = "$hlsUrl/${updateItem?.id ?: "id"}.m3u8"
            content = if (config.updateTimePosition == "top") {
                "$updateTitle,#genre#\n$now,$value\n\n$content"
            } else {
                "$content\n\n$updateTitle,#genre#\n$now,$value"
            }
        }
        val signature = sha256(content + " " + Json.write(config.all()) + " $isLast $firstChannelName")
        val m3uPath = File(path.parentFile, path.nameWithoutExtension + ".m3u")
        synchronized(writeLock) {
            if (writtenDigests[path.path] contentEquals signature && path.isFile && m3uPath.isFile) return false
        }
        try {
            writeAtomic(path, content)
        } catch (e: Exception) {
            reporter?.error("output.file_write_failed", I18n.fmt(Env.t("msg.write_error"), "info" to e.toString()), phase = "output", data = mapOf("path" to path.path))
            return false
        }
        try {
            convertToM3u(path, firstChannelName, resultData, content)
            synchronized(writeLock) { writtenDigests[path.path] = signature }
        } catch (e: Exception) {
            reporter?.error("output.m3u_conversion_failed", I18n.fmt(Env.t("msg.write_error"), "info" to "convert m3u error: $e"), phase = "output", data = mapOf("path" to path.path))
        }
        return true
    }

    /** Port of `write_channel_to_file`: TXT + M3U for all result variants. */
    fun writeChannelToFile(
        data: CategoryChannelData,
        ipv6: Boolean,
        firstChannelName: String? = null,
        isLast: Boolean = false,
        reporter: Reporter? = null
    ): List<String> {
        val config = Env.config
        val paths = Env.paths
        val changedPaths = ArrayList<String>()
        try {
            var ipvTypePrefer = config.ipvTypePrefer
            if (ipvTypePrefer.any { it == "auto" }) ipvTypePrefer = if (ipv6) listOf("ipv6", "ipv4") else listOf("ipv4", "ipv6")
            val originTypePrefer = config.originTypePrefer
            // The relay serves /hls_proxy/<id>.m3u8 (Android replacement of nginx-rtmp).
            val hlsUrl = "${config.getPublicUrl()}/hls_proxy"
            class Target(val path: File, val hlsUrl: String? = null, val ipv: List<String>? = null)
            val fileList = ArrayList<Target>()
            fileList.add(Target(paths.resolve(config.finalFile)))
            fileList.add(Target(paths.ipv4ResultPath, ipv = listOf("ipv4")))
            fileList.add(Target(paths.ipv6ResultPath, ipv = listOf("ipv6")))
            if (config.rtmpAvailable) {
                fileList.add(Target(paths.hlsResultPath, hlsUrl = hlsUrl))
                fileList.add(Target(paths.hlsIpv4ResultPath, hlsUrl = hlsUrl, ipv = listOf("ipv4")))
                fileList.add(Target(paths.hlsIpv6ResultPath, hlsUrl = hlsUrl, ipv = listOf("ipv6")))
            }
            val rtmpRows = LinkedHashMap<String, ChannelData>()
            for (file in fileList) {
                if (file.hlsUrl == null) continue
                for ((cate, channelObj) in data) {
                    for (infoList in channelObj.values) {
                        val channelUrls = Selection.getTotalUrlsCached(infoList, file.ipv ?: ipvTypePrefer, originTypePrefer, listOf("hls"), applyLimit = cate != Env.unmatchCategory)
                        for (item in channelUrls) rtmpRows[item.id] = item
                    }
                }
            }
            synchronized(writeLock) {
                // rtmp.db: lookup table used by the HLS relay (/hls_proxy/<id>)
                writeAtomic(paths.rtmpDataPath, Json.write(rtmpRows.values.map { it.toJson() }))
            }
            for (file in fileList) {
                file.path.parentFile?.mkdirs()
                val changed = processWriteContent(
                    file.path, data, file.hlsUrl, config.openEmptyCategory, file.ipv ?: ipvTypePrefer, originTypePrefer,
                    firstChannelName, isLast, reporter
                )
                if (changed) changedPaths.add(file.path.path)
            }
            if (reporter != null && isLast) {
                reporter.info(
                    "output.written", I18n.fmt(Env.t("log.output_written"), "count" to changedPaths.size),
                    phase = "output",
                    data = mapOf("changed_count" to changedPaths.size, "changed_paths" to changedPaths, "final_file" to config.finalFile)
                )
            }
        } catch (e: Exception) {
            reporter?.error("output.write_failed", I18n.fmt(Env.t("msg.write_error"), "info" to e.toString()), phase = "output")
        }
        return changedPaths
    }

    fun nowString(): String = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
}
