package com.iptvapi.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.ConnectionPool
import okhttp3.Dns
import okhttp3.Headers
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.net.InetAddress
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager
import kotlin.math.roundToInt

/** DNS strategies for the speed-test client. */
enum class DnsMode {
    /** System resolver order (IPv4/IPv6 as returned by the platform). */
    SYSTEM,

    /** Prefer AAAA records when the host has both families (IPv6 first). */
    IPV6_FIRST,

    /** Only A records. */
    IPV4_ONLY;

    companion object {
        fun fromName(name: String?): DnsMode = when (name?.trim()?.lowercase()) {
            "ipv6_first", "ipv6first", "ipv6" -> IPV6_FIRST
            "ipv4_only", "ipv4only", "ipv4" -> IPV4_ONLY
            else -> SYSTEM
        }
    }
}

object IptvDns : Dns {
    @Volatile
    var mode: DnsMode = DnsMode.SYSTEM

    override fun lookup(hostname: String): List<InetAddress> {
        val addresses = Dns.SYSTEM.lookup(hostname)
        return when (mode) {
            DnsMode.SYSTEM -> addresses
            DnsMode.IPV4_ONLY -> addresses.filter { it is java.net.Inet4Address }.ifEmpty { addresses }
            DnsMode.IPV6_FIRST -> {
                val v6 = addresses.filter { it is java.net.Inet6Address }
                val v4 = addresses.filter { it !is java.net.Inet6Address }
                v6 + v4
            }
        }
    }
}

/**
 * Shared HTTP plumbing (OkHttp). Two client flavours mirror the upstream
 * behaviour: sources (subscriptions / EPG / OSS) are fetched with certificate
 * verification, while speed tests use the same "ssl=False" leniency as the
 * Python project because most IPTV servers do not present valid certificates.
 */
class Http(private val verifySsl: Boolean = true) {
    val client: OkHttpClient = build(verifySsl)

    private fun build(verify: Boolean): OkHttpClient {
        val builder = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .connectionPool(ConnectionPool(32, 5, TimeUnit.MINUTES))
            .dns(IptvDns)
        if (!verify) {
            val trustAll = arrayOf<TrustManager>(object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = Unit
                override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) = Unit
                override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
            })
            val sslContext = SSLContext.getInstance("TLS")
            sslContext.init(null, trustAll, SecureRandom())
            builder.sslSocketFactory(sslContext.socketFactory, trustAll[0] as X509TrustManager)
            builder.hostnameVerifier { _, _ -> true }
        }
        return builder.build()
    }

    class Result(val code: Int, val headers: Headers, val body: ByteArray, val url: String) {
        fun header(name: String): String? = headers[name]
    }

    private fun call(
        method: String,
        url: String,
        headers: Map<String, String>?,
        timeoutMs: Long,
        followRedirects: Boolean,
        proxy: String?,
        body: ByteArray = ByteArray(0)
    ): Result {
        val builder = client.newBuilder()
            .callTimeout(timeoutMs.coerceAtLeast(1), TimeUnit.MILLISECONDS)
            .followRedirects(followRedirects)
            .followSslRedirects(followRedirects)
        if (!proxy.isNullOrBlank()) {
            val parsed = java.net.URI(proxy.trim())
            val host = parsed.host ?: proxy
            val port = if (parsed.port > 0) parsed.port else 80
            builder.proxy(java.net.Proxy(java.net.Proxy.Type.HTTP, java.net.InetSocketAddress(host, port)))
        }
        val request = Request.Builder().url(url)
        headers?.forEach { (k, v) -> if (v.isNotEmpty()) request.header(k, v) }
        when (method) {
            "HEAD" -> request.head()
            "PUT" -> request.put(okhttp3.RequestBody.create(null, body))
            else -> request.get()
        }
        if (headers == null || headers.keys.none { it.equals("Accept-Encoding", ignoreCase = true) }) {
            request.header("Accept-Encoding", "gzip, deflate")
        }
        builder.build().newCall(request.build()).execute().use { response: Response ->
            val bytes = response.body?.bytes() ?: ByteArray(0)
            return Result(response.code, response.headers, bytes, response.request.url.toString())
        }
    }

    suspend fun request(
        method: String,
        url: String,
        headers: Map<String, String>? = null,
        timeoutMs: Long,
        followRedirects: Boolean = true,
        proxy: String? = null,
        body: ByteArray = ByteArray(0)
    ): Result = withContext(Dispatchers.IO) { call(method, url, headers, timeoutMs, followRedirects, proxy, body) }

    suspend fun put(
        url: String,
        headers: Map<String, String>,
        body: ByteArray,
        timeoutMs: Long
    ): Result = request("PUT", url, headers, timeoutMs, followRedirects = true, body = body)

    suspend fun getString(
        url: String,
        headers: Map<String, String>? = null,
        timeoutMs: Long,
        followRedirects: Boolean = true,
        proxy: String? = null
    ): String {
        val result = request("GET", url, headers, timeoutMs, followRedirects, proxy)
        val charset = result.headers["Content-Type"]?.let { Regex("charset=([\\w-]+)").find(it)?.groupValues?.get(1) }
        return String(result.body, charset?.let { runCatching { charset(it) }.getOrNull() } ?: Charsets.UTF_8)
    }

    class Measure(val speed: Double, val delay: Long, val size: Long, val time: Double, val sample: ByteArray)

    /**
     * Port of upstream `get_speed_with_download`: download for at most
     * [maxDurationMs] or [maxBytes] and report the average throughput in
     * MiB/s. If the transfer breaks early the partial result is kept, exactly
     * like the Python version.
     *
     * When [captureBytes] > 0 the leading bytes are copied out so the caller
     * can probe the media without downloading the stream twice.
     */
    suspend fun measure(
        url: String,
        headers: Map<String, String>? = null,
        timeoutMs: Long,
        maxBytes: Long = STREAM_SAMPLE_MAX_BYTES,
        maxDurationMs: Long = (STREAM_SAMPLE_MAX_SECONDS * 1000).toLong(),
        captureBytes: Int = 0
    ): Measure = withContext(Dispatchers.IO) {
        val limitMs = minOf(timeoutMs, maxDurationMs)
        val requestBuilder = Request.Builder().url(url)
        headers?.forEach { (k, v) -> if (v.isNotEmpty()) requestBuilder.header(k, v) }
        requestBuilder.header("Accept-Encoding", "identity")
        val call = client.newBuilder()
            .callTimeout(limitMs, TimeUnit.MILLISECONDS)
            .readTimeout(limitMs, TimeUnit.MILLISECONDS)
            .build()
            .newCall(requestBuilder.build())
        // Cancelling the coroutine must also unblock the socket read.
        val cancelHook = coroutineContext[kotlinx.coroutines.Job]?.invokeOnCompletion { call.cancel() }
        val startTime = System.nanoTime()
        var delay = -1L
        var totalSize = 0L
        val minBytes = 64 * 1024
        var lastSampleTime = startTime
        var lastSampleSize = 0L
        val samples = ArrayDeque<Double>()
        var returned: Measure? = null
        val capture = if (captureBytes > 0) ByteArray(captureBytes) else null
        var captured = 0
        var response: Response? = null
        try {
            response = call.execute()
            if (response.code != 200) throw IllegalStateException("Invalid response")
            delay = ((System.nanoTime() - startTime) / 1e6).roundToInt().toLong()
            val input = response.body?.byteStream()
            val buffer = ByteArray(64 * 1024)
            while (true) {
                if (Thread.currentThread().isInterrupted) break
                val n = input?.read(buffer) ?: break
                if (n <= 0) break
                if (capture != null && captured < capture.size) {
                    val take = minOf(n, capture.size - captured)
                    System.arraycopy(buffer, 0, capture, captured, take)
                    captured += take
                }
                totalSize += n
                val now = System.nanoTime()
                val elapsed = (now - startTime) / 1e9
                val deltaT = (now - lastSampleTime) / 1e9
                val deltaB = totalSize - lastSampleSize
                if (deltaT > 0 && deltaB > 0) {
                    samples.addLast(deltaB / deltaT / 1024.0 / 1024.0)
                    if (samples.size > STABILITY_WINDOW) samples.removeFirst()
                    lastSampleTime = now
                    lastSampleSize = totalSize
                }
                if ((maxBytes > 0 && totalSize >= maxBytes) || (maxDurationMs > 0 && elapsed * 1000 >= maxDurationMs)) {
                    returned = Measure(totalSize / elapsed / 1024 / 1024, delay, totalSize, elapsed, capture ?: ByteArray(0))
                    break
                }
                if (elapsed >= MIN_MEASURE_TIME && totalSize >= minBytes && samples.size >= STABILITY_WINDOW) {
                    val mean = samples.average()
                    if (mean > 0 && (samples.max() - samples.min()) / mean < STABILITY_THRESHOLD) {
                        returned = Measure(totalSize / elapsed / 1024 / 1024, delay, totalSize, elapsed, capture ?: ByteArray(0))
                        break
                    }
                }
            }
        } catch (_: Exception) {
            // keep partial result
        } finally {
            runCatching { response?.close() }
            runCatching { call.cancel() }
        }
        returned?.let { return@withContext it }
        val totalTime = (System.nanoTime() - startTime) / 1e9
        val speed = if (totalTime > 0) totalSize / totalTime / 1024 / 1024 else 0.0
        Measure(speed, delay, totalSize, totalTime, capture ?: ByteArray(0))
    }

    companion object {
        const val MIN_MEASURE_TIME = 1.0
        const val STABILITY_WINDOW = 4
        const val STABILITY_THRESHOLD = 0.12
        const val PLAYLIST_MAX_BYTES = 2 * 1024 * 1024
        const val STREAM_SAMPLE_MAX_BYTES = 4L * 1024 * 1024
        const val STREAM_SAMPLE_MAX_SECONDS = 2.0

        val DEFAULT_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"

        fun defaultHeaders(): MutableMap<String, String> {
            val headers = LinkedHashMap<String, String>()
            headers["Accept"] = "*/*"
            headers["Connection"] = "keep-alive"
            headers["Accept-Language"] = "zh-CN,zh;q=0.8"
            headers["User-Agent"] = Env.config.userAgent.ifEmpty { DEFAULT_USER_AGENT }
            return headers
        }

        fun mergeHeaders(base: Map<String, String>, override: Map<String, String>?): Map<String, String> {
            val result = LinkedHashMap(base)
            override?.forEach { (k, v) -> if (v.isNotEmpty()) result[k] = v }
            return result
        }
    }
}
