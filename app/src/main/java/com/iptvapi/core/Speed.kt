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
import okhttp3.Response
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/** Measurement of one interface (upstream `TestResult`). */
class TestResult(
    var speed: Double? = null,
    var delay: Double? = null,
    var resolution: String? = null,
    var fps: Double? = null,
    var videoCodec: String? = null,
    var audioCodec: String? = null,
    var testStatus: String? = null,
    var errorType: String? = null
) {
    /**
     * Merge like Python's `{**info, **result}`: fields present in a result
     * always overwrite, including with `null` (e.g. a re-tested interface
     * loses a stale historical resolution).
     */
    fun applyTo(item: ChannelData) {
        item.speed = speed
        item.delay = delay
        item.resolution = resolution
        item.fps = fps
        item.videoCodec = videoCodec
        item.audioCodec = audioCodec
        testStatus?.let { item.testStatus = it }
        errorType?.let { item.errorType = it }
    }

    companion object {
        fun defaultIpv6() = TestResult(
            speed = Double.POSITIVE_INFINITY,
            delay = SpeedConstants.DEFAULT_IPV6_DELAY,
            resolution = SpeedConstants.DEFAULT_IPV6_RESOLUTION
        )

        fun unreachable(status: String = "unreachable") = TestResult(speed = 0.0, delay = -1.0, resolution = null, testStatus = status)
    }
}

/** Per-run shared resources of the speed test (upstream `create_speed_test_session`). */
class SpeedContext(val http: Http, concurrency: Int, probeConcurrency: Int) {
    val httpSemaphore = Semaphore(concurrency.coerceAtLeast(1))
    val probeSemaphore = Semaphore(probeConcurrency.coerceAtLeast(1))
}

/**
 * Port of upstream `utils/speed.py`.
 *
 * Differences from the Python version are limited to how media metadata is
 * obtained: instead of shelling out to ffprobe, the leading bytes that the
 * throughput download already fetched are parsed by [MediaProbe], so probing
 * costs no extra request.
 */
object Speed {
    const val PROBE_CAPTURE_BYTES = 2 * 1024 * 1024
    const val HEAD_TIMEOUT_MS = 3000L

    private val cache = HashMap<String, MutableList<TestResult>>()
    private val cacheLock = Any()

    /** Optional tester for `rtmp://` / `rtsp://` URLs (upstream uses ffmpeg here). */
    @Volatile
    var rtTester: (suspend (url: String, headers: Map<String, String>, timeoutMs: Long) -> TestResult?)? = null

    /** Diagnostics hook for swallowed request errors (used by tests / debugging). */
    @Volatile
    var debugSink: ((String) -> Unit)? = null

    private fun debug(message: String) {
        debugSink?.invoke(message)
    }

    fun clearCache() = synchronized(cacheLock) { cache.clear() }

    fun invalidateSpeedCache(item: ChannelData) {
        synchronized(cacheLock) {
            cache.remove(item.url)
            cache.remove(item.host)
        }
    }

    fun getAvgResult(result: List<TestResult>): TestResult {
        if (result.isEmpty()) return TestResult(speed = 0.0, delay = -1.0, resolution = null)
        val delays = result.mapNotNull { it.delay }.filter { it >= 0 }
        val resolutions = result.mapNotNull { it.resolution }
        val best = result.maxByOrNull { it.speed ?: 0.0 } ?: result[0]
        val averaged = TestResult(
            speed = result.sumOf { it.speed ?: 0.0 } / result.size,
            delay = if (delays.isNotEmpty()) (delays.sum() / delays.size).roundToInt().toDouble() else -1.0,
            resolution = resolutions.maxByOrNull { getResolutionValue(it) }
        )
        if (best.fps != null) averaged.fps = best.fps
        if (best.videoCodec != null) averaged.videoCodec = best.videoCodec
        if (best.audioCodec != null) averaged.audioCodec = best.audioCodec
        return averaged
    }

    fun getSpeedResult(key: String?): TestResult {
        val entries = synchronized(cacheLock) { cache[key] } ?: return TestResult(speed = 0.0, delay = -1.0, resolution = null)
        return getAvgResult(entries)
    }

    private class HttpReply(val code: Int, val headers: Map<String, String>, val body: ByteArray)

    private suspend fun fetch(
        ctx: SpeedContext,
        method: String,
        url: String,
        headers: Map<String, String>?,
        timeoutMs: Long,
        followRedirects: Boolean,
        maxBodyBytes: Int
    ): HttpReply = withContext(Dispatchers.IO) {
        val builder = Request.Builder().url(url)
        headers?.forEach { (k, v) -> if (v.isNotEmpty()) builder.header(k, v) }
        if (method == "HEAD") builder.head() else builder.get()
        val call = ctx.http.client.newBuilder()
            .callTimeout(timeoutMs.coerceAtLeast(1), TimeUnit.MILLISECONDS)
            .readTimeout(timeoutMs.coerceAtLeast(1), TimeUnit.MILLISECONDS)
            .followRedirects(followRedirects)
            .followSslRedirects(followRedirects)
            .build()
            .newCall(builder.build())
        coroutineContext[kotlinx.coroutines.Job]?.invokeOnCompletion { call.cancel() }
        try {
            call.execute().use { response: Response ->
                val map = HashMap<String, String>()
                for (name in response.headers.names()) map[name] = response.header(name) ?: ""
                var body = ByteArray(0)
                if (method != "HEAD") {
                    val stream = response.body?.byteStream()
                    val buffer = ByteArray(64 * 1024)
                    val out = java.io.ByteArrayOutputStream()
                    while (out.size() <= maxBodyBytes) {
                        val n = stream?.read(buffer) ?: break
                        if (n <= 0) break
                        out.write(buffer, 0, n)
                    }
                    body = out.toByteArray()
                }
                HttpReply(response.code, map, body)
            }
        } finally {
            runCatching { call.cancel() }
        }
    }

    /** HEAD request without redirect following (upstream `get_headers`, 3s timeout). */
    private suspend fun getHeaders(ctx: SpeedContext, url: String, headers: Map<String, String>): Map<String, String> {
        return try {
            ctx.httpSemaphore.withPermit {
                fetch(ctx, "HEAD", url, headers, HEAD_TIMEOUT_MS, followRedirects = false, maxBodyBytes = 0).headers
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            debug("getHeaders failed for $url: $e")
            emptyMap()
        }
    }

    private suspend fun getUrlContent(
        ctx: SpeedContext,
        url: String,
        headers: Map<String, String>,
        timeoutSec: Int
    ): String {
        return try {
            ctx.httpSemaphore.withPermit {
                val reply = fetch(ctx, "GET", url, headers, timeoutSec * 1000L, followRedirects = true, maxBodyBytes = Http.PLAYLIST_MAX_BYTES)
                if (reply.code == 200 && reply.body.size <= Http.PLAYLIST_MAX_BYTES) {
                    String(reply.body, Charsets.UTF_8)
                } else {
                    ""
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            debug("getUrlContent failed for $url: $e")
            ""
        }
    }

    /** Upstream `segment_urls[-(limit + 1):-1]`, falling back to the last `limit` entries. */
    fun sampleSegments(segmentUrls: List<String>, limit: Int): List<String> {
        if (segmentUrls.isEmpty()) return emptyList()
        val sampled = segmentUrls.subList((segmentUrls.size - limit - 1).coerceAtLeast(0), (segmentUrls.size - 1).coerceAtLeast(0))
        return if (sampled.isNotEmpty()) sampled.toList() else segmentUrls.takeLast(limit)
    }

    class SpeedProbe(val result: TestResult, val sample: ByteArray)

    suspend fun getResult(
        ctx: SpeedContext,
        url: String,
        headers: Map<String, String>,
        resolution: String?,
        filterResolution: Boolean,
        timeoutSec: Int,
        redirectsRemaining: Int = 5
    ): SpeedProbe = coroutineScope {
        val info = TestResult(speed = 0.0, delay = -1.0, resolution = resolution)
        var location: String? = null
        var sample = ByteArray(0)
        try {
            val normalizedUrl = Urls.quote(url.substringBefore("$"))
            val resHeaders = getHeaders(ctx, normalizedUrl, headers)
            location = resHeaders["Location"]
            if (!location.isNullOrEmpty()) {
                if (redirectsRemaining <= 0) throw IllegalStateException("Too many redirects")
                val redirect = getResult(ctx, Urls.join(normalizedUrl, location), headers, resolution, filterResolution, timeoutSec, redirectsRemaining - 1)
                return@coroutineScope redirect
            }
            val config = Env.config
            val shouldParseM3u8 = normalizedUrl.lowercase().contains(".m3u8") ||
                SpeedConstants.isM3u8ContentType(resHeaders["Content-Type"])
            val urlContent = if (shouldParseM3u8) getUrlContent(ctx, normalizedUrl, headers, timeoutSec) else ""
            if (shouldParseM3u8 && urlContent.isNotEmpty()) {
                val playlist = M3u8.loads(urlContent)
                var segmentUrls = emptyList<String>()
                if (playlist.playlists.isNotEmpty()) {
                    val best = playlist.playlists.maxByOrNull { it.bandwidth } ?: playlist.playlists[0]
                    best.resolution?.let { info.resolution = "${it.first}x${it.second}" }
                    if (best.frameRate != null) info.fps = best.frameRate
                    val playlistUrl = Urls.join(normalizedUrl, best.uri)
                    val playlistContent = getUrlContent(ctx, playlistUrl, headers, timeoutSec)
                    if (playlistContent.isNotEmpty()) {
                        val media = M3u8.loads(playlistContent)
                        if (config.openFilterAd && SpeedConstants.isAdPlaylist(media, playlistUrl)) {
                            throw IllegalStateException("Ad source filtered")
                        }
                        segmentUrls = media.segments.map { Urls.join(playlistUrl, it.uri) }
                    }
                } else {
                    if (config.openFilterAd && SpeedConstants.isAdPlaylist(playlist, normalizedUrl)) {
                        throw IllegalStateException("Ad source filtered")
                    }
                    segmentUrls = playlist.segments.map { Urls.join(normalizedUrl, it.uri) }
                }
                if (segmentUrls.isEmpty()) throw IllegalStateException("Segment urls not found")
                val sampled = sampleSegments(segmentUrls, SpeedConstants.SEGMENT_SAMPLE_LIMIT)
                val results = sampled.map { seg ->
                    async {
                        ctx.httpSemaphore.withPermit {
                            ctx.http.measure(seg, headers, timeoutSec * 1000L, captureBytes = PROBE_CAPTURE_BYTES)
                        }
                    }
                }.awaitAll()
                val valid = results.filter { it.size > 0 && it.time > 0 }
                val totalSize = valid.sumOf { it.size }
                val totalTime = valid.sumOf { it.time }
                info.speed = if (totalTime > 0) totalSize / totalTime / 1024 / 1024 else 0.0
                val delays = valid.filter { it.delay >= 0 }.map { it.delay }
                info.delay = if (delays.isNotEmpty()) (delays.sum().toDouble() / delays.size).roundToInt().toDouble() else -1.0
                sample = valid.firstOrNull { it.sample.size >= 1024 }?.sample ?: ByteArray(0)
            } else {
                val measured = ctx.httpSemaphore.withPermit {
                    ctx.http.measure(normalizedUrl, headers, timeoutSec * 1000L, captureBytes = PROBE_CAPTURE_BYTES)
                }
                info.speed = measured.speed
                info.delay = measured.delay.toDouble()
                sample = measured.sample
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // unreachable / invalid response: keep defaults
            debug("getResult failed for $url: $e")
        }
        val config = Env.config
        val threshold = (listOf(config.minSpeed) + config.resolutionSpeedMap.values).min()
        val speedValue = info.speed ?: 0.0
        val shouldProbe = config.openSupply || !config.openFilterSpeed || speedValue >= threshold
        if (filterResolution && shouldProbe && location.isNullOrEmpty() && info.resolution.isNullOrEmpty() && info.delay != -1.0 && sample.isNotEmpty()) {
            ctx.probeSemaphore.withPermit {
                withContext(Dispatchers.Default) { MediaProbe.probe(sample) }?.let { probed ->
                    info.resolution = probed.resolution
                    info.fps = probed.fps
                    info.videoCodec = probed.videoCodec
                    info.audioCodec = probed.audioCodec
                }
            }
        }
        SpeedProbe(info, sample)
    }

    /** Port of upstream `get_speed()`. */
    suspend fun getSpeed(
        ctx: SpeedContext,
        data: ChannelData,
        headers: Map<String, String>? = null,
        ipv6Proxy: String? = null,
        filterResolution: Boolean = true,
        timeoutSec: Int = 10
    ): TestResult {
        val config = Env.config
        val url = data.url
        var result = TestResult(speed = 0.0, delay = -1.0, resolution = data.resolution)
        val mergedHeaders = Http.mergeHeaders(Http.defaultHeaders(), headers ?: emptyMap())
        try {
            val cacheKey = if (config.speedTestFilterHost) data.host else url
            val cached = cacheKey?.let { key -> synchronized(cacheLock) { cache[key] } }
            if (cacheKey != null && cached != null) {
                result = getAvgResult(cached)
            } else if (data.ipvType == "ipv6" && !ipv6Proxy.isNullOrEmpty()) {
                result = TestResult.defaultIpv6()
            } else if (Patterns.RT_URL.matches(url)) {
                val tester = rtTester
                if (tester != null) {
                    val tested = ctx.probeSemaphore.withPermit { tester(url, mergedHeaders, timeoutSec * 1000L) }
                    if (tested != null) result = tested
                }
            } else {
                val probed = getResult(ctx, url, mergedHeaders, data.resolution, filterResolution, timeoutSec)
                result = probed.result
            }
            if (cacheKey != null) {
                synchronized(cacheLock) { cache.getOrPut(cacheKey) { ArrayList() }.add(copy(result)) }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            result.testStatus = "request_error"
            result.errorType = e::class.simpleName
        } finally {
            if (result.testStatus == null) {
                result.testStatus =
                    if (result.delay != null && result.delay != -1.0 && (result.speed ?: 0.0) > 0) "measured" else "unreachable"
            }
        }
        return result
    }

    private fun copy(result: TestResult): TestResult {
        val c = TestResult()
        c.speed = result.speed
        c.delay = result.delay
        c.resolution = result.resolution
        c.fps = result.fps
        c.videoCodec = result.videoCodec
        c.audioCodec = result.audioCodec
        c.testStatus = result.testStatus
        c.errorType = result.errorType
        return c
    }

    /** Port of upstream `get_sort_result()`. */
    fun getSortResult(results: List<ChannelData>, ipv6Support: Boolean): List<ChannelData> {
        val total = ArrayList<ChannelData>()
        for (result in results) {
            if (!ipv6Support && result.ipvType == "ipv6") {
                result.speed = Double.POSITIVE_INFINITY
                result.delay = SpeedConstants.DEFAULT_IPV6_DELAY
                result.resolution = SpeedConstants.DEFAULT_IPV6_RESOLUTION
                total.add(result)
                continue
            }
            if (!Quality.isChannelResultValid(result, retainSpecial = true)) continue
            total.add(result)
        }
        val dims = Env.config.sort_by
        fun key(item: ChannelData, dim: String): Double = when (dim) {
            "speed" -> -(item.speed ?: 0.0)
            "delay" -> item.delay?.takeIf { it >= 0 } ?: Double.POSITIVE_INFINITY
            "resolution" -> -getResolutionValue(item.resolution ?: "").toDouble()
            else -> 0.0
        }
        total.sortWith(Comparator { a, b ->
            for (dim in dims) {
                val c = key(a, dim).compareTo(key(b, dim))
                if (c != 0) return@Comparator c
            }
            0
        })
        return total
    }
}
