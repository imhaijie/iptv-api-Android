package com.iptvapi.android

import com.iptvapi.core.ChannelData
import com.iptvapi.core.Env
import com.iptvapi.core.FileTools
import com.iptvapi.core.Http
import com.iptvapi.core.Json
import com.iptvapi.core.M3u8
import com.iptvapi.core.Oss
import com.iptvapi.core.RunState
import com.iptvapi.core.RunStatus
import com.iptvapi.core.Urls
import okhttp3.Request
import okhttp3.Response
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.BindException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.URLDecoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/** Minimal HTTP/1.1 request handled by [HttpServer]. */
class HttpRequest(
    val method: String,
    val path: String,
    val query: Map<String, String>,
    val headers: Map<String, String>,
    val body: ByteArray,
    val remoteAddress: String
) {
    fun isLoopback(): Boolean = remoteAddress == "127.0.0.1" || remoteAddress == "::1" || remoteAddress == "::ffff:127.0.0.1"
}

class HttpResponse(
    val status: Int,
    val mime: String,
    val body: ByteArray,
    val headers: Map<String, String> = emptyMap(),
    val streamer: ((OutputStream) -> Unit)? = null
) {
    companion object {
        fun text(text: String, mime: String = "text/plain; charset=utf-8", status: Int = 200) =
            HttpResponse(status, mime, text.toByteArray(Charsets.UTF_8))

        fun json(text: String, status: Int = 200) = HttpResponse(status, "application/json", text.toByteArray(Charsets.UTF_8))

        fun bytes(bytes: ByteArray, mime: String, status: Int = 200, headers: Map<String, String> = emptyMap()) =
            HttpResponse(status, mime, bytes, headers)
    }
}

/**
 * Small dependency-free HTTP/1.1 server (the Android replacement of the
 * upstream Flask + nginx service). Supports GET/HEAD/POST, keep-alive and
 * streaming responses for the HLS relay.
 *
 * Exposure is user controlled: the socket is bound to 127.0.0.1 unless the
 * user enables "局域网访问" in the app settings, so nothing is reachable from
 * the network by default.
 */
class HttpServer(private val port: Int) {
    private var serverSocket: ServerSocket? = null
    private val workers = Executors.newCachedThreadPool { r -> Thread(r, "iptv-http").apply { isDaemon = true } }

    @Volatile
    var running = false
        private set

    val boundPort: Int get() = serverSocket?.localPort ?: port
    var lastError: String? = null
        private set

    val bindHost: String get() = if (Engine.prefs.getBoolean(Engine.Prefs.LAN_ACCESS, false)) "0.0.0.0" else "127.0.0.1"

    @Synchronized
    fun start(): Boolean {
        if (running) return true
        return try {
            val socket = ServerSocket()
            socket.reuseAddress = true
            socket.bind(InetSocketAddress(bindHost, port), 64)
            serverSocket = socket
            running = true
            lastError = null
            Thread({ acceptLoop(socket) }, "iptv-http-accept").apply { isDaemon = true }.start()
            true
        } catch (e: BindException) {
            lastError = "端口 $port 已被占用"
            false
        } catch (e: Exception) {
            lastError = e.message ?: e::class.simpleName
            false
        }
    }

    @Synchronized
    fun stop() {
        running = false
        runCatching { serverSocket?.close() }
        serverSocket = null
    }

    /** Restart, e.g. after the LAN access preference or the port changed. */
    fun restart(): Boolean {
        stop()
        return start()
    }

    private fun acceptLoop(socket: ServerSocket) {
        while (running) {
            val client = try {
                socket.accept()
            } catch (e: SocketException) {
                break
            } catch (e: IOException) {
                continue
            }
            workers.execute { runCatching { handleConnection(client) } }
        }
    }

    private fun handleConnection(client: Socket) {
        client.use { socket ->
            socket.soTimeout = 15_000
            val input = BufferedInputStream(socket.getInputStream())
            val output = BufferedOutputStream(socket.getOutputStream())
            var keepAlive = true
            while (keepAlive && running) {
                val request = readRequest(input, socket) ?: return
                keepAlive = request.headers["connection"]?.lowercase() != "close"
                val response = runCatching { Routes.handle(request) }.getOrElse { e ->
                    HttpResponse.text("error: ${e::class.simpleName}", "text/plain; charset=utf-8", 500)
                }
                writeResponse(output, request.method == "HEAD", response, keepAlive)
                if (response.streamer != null) return
            }
        }
    }

    private fun writeResponse(output: OutputStream, headOnly: Boolean, response: HttpResponse, keepAlive: Boolean) {
        val statusText = when (response.status) {
            200 -> "OK"; 202 -> "Accepted"; 206 -> "Partial Content"; 400 -> "Bad Request"; 403 -> "Forbidden"
            404 -> "Not Found"; 405 -> "Method Not Allowed"; 409 -> "Conflict"; 503 -> "Service Unavailable"; else -> "Error"
        }
        val sb = StringBuilder()
        sb.append("HTTP/1.1 ").append(response.status).append(' ').append(statusText).append("\r\n")
        sb.append("Content-Type: ").append(response.mime).append("\r\n")
        sb.append("Connection: ").append(if (keepAlive) "keep-alive" else "close").append("\r\n")
        sb.append("Cache-Control: no-store\r\n")
        for ((key, value) in response.headers) sb.append(key).append(": ").append(value).append("\r\n")
        val streaming = response.streamer != null
        if (streaming) sb.append("Transfer-Encoding: chunked\r\n") // length is unknown up front
        else sb.append("Content-Length: ").append(response.body.size).append("\r\n")
        sb.append("\r\n")
        output.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
        if (!headOnly) {
            if (streaming) {
                // Chunked transfer: unknown length up front.
                val sink = object : OutputStream() {
                    override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

                    override fun write(b: ByteArray, off: Int, len: Int) {
                        if (len <= 0) return
                        output.write(Integer.toHexString(len).toByteArray(Charsets.ISO_8859_1))
                        output.write("\r\n".toByteArray(Charsets.ISO_8859_1))
                        output.write(b, off, len)
                        output.write("\r\n".toByteArray(Charsets.ISO_8859_1))
                    }
                }
                try {
                    response.streamer?.invoke(sink)
                } catch (_: IOException) {
                }
                runCatching {
                    output.write("0\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
                    output.flush()
                }
                return
            }
            output.write(response.body)
        }
        output.flush()
    }

    private fun readRequest(input: InputStream, socket: Socket): HttpRequest? {
        val line = readLine(input, 16 * 1024) ?: return null
        val parts = line.split(" ")
        if (parts.size < 2) return null
        val method = parts[0]
        val target = parts[1]
        val headers = HashMap<String, String>()
        while (true) {
            val headerLine = readLine(input, 16 * 1024) ?: return null
            if (headerLine.isEmpty()) break
            val colon = headerLine.indexOf(':')
            if (colon <= 0) continue
            headers[headerLine.substring(0, colon).trim().lowercase()] = headerLine.substring(colon + 1).trim()
            if (headers.size > 128) return null
        }
        var body = ByteArray(0)
        val length = headers["content-length"]?.toIntOrNull() ?: 0
        if (length > 0) {
            if (length > 1024 * 1024) return null
            body = ByteArray(length)
            var done = 0
            while (done < length) {
                val n = input.read(body, done, length - done)
                if (n < 0) break
                done += n
            }
        }
        val query = HashMap<String, String>()
        val rawTarget = if (target.startsWith("http://") || target.startsWith("https://")) target.substringAfter("://").substringAfter('/') else target
        val queryIndex = rawTarget.indexOf('?')
        val path: String
        if (queryIndex >= 0) {
            path = rawTarget.substring(0, queryIndex)
            for (pair in rawTarget.substring(queryIndex + 1).split('&')) {
                if (pair.isEmpty()) continue
                val eq = pair.indexOf('=')
                if (eq < 0) query[decode(pair)] = "" else query[decode(pair.substring(0, eq))] = decode(pair.substring(eq + 1))
            }
        } else {
            path = rawTarget
        }
        val remote = socket.inetAddress?.hostAddress ?: ""
        return HttpRequest(method, decode(path), query, headers, body, remote)
    }

    private fun decode(text: String): String = URLDecoder.decode(text, "UTF-8")

    private fun readLine(input: InputStream, limit: Int): String? {
        val buffer = java.io.ByteArrayOutputStream()
        var previousCr = false
        while (buffer.size() < limit) {
            val b = input.read()
            if (b < 0) return if (buffer.size() == 0) null else buffer.toString("ISO-8859-1")
            if (previousCr && b == '\n'.code) {
                val bytes = buffer.toByteArray()
                return String(bytes, 0, bytes.size - 1, Charsets.ISO_8859_1)
            }
            previousCr = b == '\r'.code
            buffer.write(b)
        }
        return null
    }
}

/**
 * HLS relay for `/hls_proxy/<id>.m3u8`: the Android replacement of the
 * ffmpeg + nginx-rtmp push stream. It only serves interfaces that are part of
 * the generated result list and only segments that appeared in a playlist it
 * handed out, i.e. it is not an open proxy.
 */
object HlsRelay {
    private const val ALLOWED_TTL = 15 * 60 * 1000L

    private var rows: Map<String, ChannelData> = emptyMap()
    private var rowsLoadedAt = 0L
    private val lastAccess = ConcurrentHashMap<String, Long>()
    private val allowedSegments = ConcurrentHashMap<String, Long>()

    private class Counter(@Volatile var value: Int = 0)

    private val active = ConcurrentHashMap<String, Counter>()

    private fun loadRows() {
        val file = Env.paths.rtmpDataPath
        val stamp = file.lastModified()
        if (rowsLoadedAt == stamp) return
        runCatching {
            val list = Json.parse(FileTools.readText(file) ?: "") as? List<*> ?: return
            val map = HashMap<String, ChannelData>()
            for (entry in list) {
                @Suppress("UNCHECKED_CAST")
                (entry as? Map<String, Any?>)?.let { map[it["id"]?.toString() ?: ""] = ChannelData.fromJson(it) }
            }
            rows = map
            rowsLoadedAt = stamp
        }
    }

    fun snapshot(): Map<String, Any?> {
        val now = System.currentTimeMillis()
        val streams = LinkedHashMap<String, Any?>()
        for ((id, last) in lastAccess) {
            streams[id] = mapOf(
                "last_access" to last / 1000.0,
                "idle_remaining" to maxOf(0L, Env.config.rtmpIdleTimeout * 1000L - (now - last)) / 1000.0,
                "active_requests" to (active[id]?.value ?: 0)
            )
        }
        return mapOf("streams" to streams, "idle_timeout" to Env.config.rtmpIdleTimeout, "max_streams" to Env.config.rtmpMaxStreams)
    }

    private fun headers(item: ChannelData): Map<String, String> = Http.mergeHeaders(Http.defaultHeaders(), item.headers ?: emptyMap())

    private fun client(): okhttp3.OkHttpClient = Engine.speedHttp.client

    /** Fetch a playlist and rewrite every URI to the relay so headers keep working in players. */
    fun playlist(channelId: String): HttpResponse {
        loadRows()
        val item = rows[channelId] ?: return HttpResponse.json("{\"error\":\"频道id不存在\"}", 404)
        val counter = active.getOrPut(channelId) { Counter() }
        if (counter.value >= Env.config.rtmpMaxStreams.coerceAtLeast(1)) {
            return HttpResponse.json("{\"error\":\"推流并发已满\",\"error_code\":\"capacity_reached\"}", 409)
        }
        counter.value++
        try {
            var playlistUrl = item.url
            var content = fetchText(playlistUrl, headers(item))
                ?: return HttpResponse.json("{\"error\":\"HLS m3u8未就绪，请刷新或稍后再试\"}", 503)
            var playlist = M3u8.loads(content)
            var depth = 0
            while (playlist.playlists.isNotEmpty() && depth < 3) {
                val best = playlist.playlists.maxByOrNull { it.bandwidth } ?: playlist.playlists[0]
                playlistUrl = Urls.join(playlistUrl, best.uri)
                content = fetchText(playlistUrl, headers(item))
                    ?: return HttpResponse.json("{\"error\":\"HLS m3u8未就绪，请刷新或稍后再试\"}", 503)
                playlist = M3u8.loads(content)
                depth++
            }
            if (playlist.segments.isEmpty()) return HttpResponse.json("{\"error\":\"HLS m3u8未就绪，请刷新或稍后再试\"}", 503)
            val expiry = System.currentTimeMillis() + ALLOWED_TTL
            val sb = StringBuilder()
            for (line in content.lines()) {
                val trimmed = line.trim()
                if (trimmed.isEmpty()) continue
                if (trimmed.startsWith("#")) {
                    sb.append(rewriteTagUri(trimmed, channelId, playlistUrl, expiry)).append('\n')
                } else {
                    val absolute = Urls.join(playlistUrl, trimmed)
                    allowedSegments[absolute] = expiry
                    sb.append("/hls_proxy/$channelId/seg?u=").append(Urls.quote(absolute)).append('\n')
                }
            }
            lastAccess[channelId] = System.currentTimeMillis()
            return HttpResponse.bytes(sb.toString().toByteArray(Charsets.UTF_8), "application/vnd.apple.mpegurl")
        } finally {
            counter.value--
        }
    }

    private fun rewriteTagUri(line: String, channelId: String, base: String, expiry: Long): String {
        val regex = Regex("URI=\"([^\"]*)\"")
        val match = regex.find(line) ?: return line
        val absolute = Urls.join(base, match.groupValues[1])
        allowedSegments[absolute] = expiry
        return line.replaceRange(match.range, "URI=\"/hls_proxy/$channelId/seg?u=${Urls.quote(absolute)}\"")
    }

    private fun fetchText(url: String, headers: Map<String, String>): String? {
        return runCatching {
            val request = Request.Builder().url(url).header("Accept-Encoding", "identity")
            headers.forEach { (k, v) -> if (v.isNotEmpty()) request.header(k, v) }
            client().newCall(request.build()).execute().use { response ->
                if (!response.isSuccessful) return null
                val bytes = response.body?.bytes() ?: return null
                if (bytes.size > Http.PLAYLIST_MAX_BYTES) return null
                String(bytes, Charsets.UTF_8)
            }
        }.getOrNull()
    }

    /** Stream one segment / key / init segment that belongs to a served playlist. */
    fun segment(target: String, range: String?): HttpResponse {
        val expiry = allowedSegments[target]
        if (expiry == null || expiry < System.currentTimeMillis()) {
            return HttpResponse.json("{\"error\":\"无效地址\"}", 403)
        }
        val request = Request.Builder().url(target).header("Accept-Encoding", "identity")
        if (!range.isNullOrEmpty()) request.header("Range", range)
        return HttpResponse(200, "video/mp2t", ByteArray(0), headers = mapOf("Access-Control-Allow-Origin" to "*")) { output ->
            try {
                client().newCall(request.build()).execute().use { response: Response ->
                    val input = response.body?.byteStream()
                    if (input != null) input.copyTo(output, 64 * 1024)
                }
            } catch (_: IOException) {
            }
        }
    }
}

/**
 * URL routing of the upstream Flask app plus the iptv-oss dashboard additions.
 * Only the loopback gated run control endpoints (`/api/run/...`) change app state.
 */
object Routes {
    fun handle(request: HttpRequest): HttpResponse {
        val path = request.path.trimEnd('/')
        val method = request.method
        if (method !in setOf("GET", "HEAD", "POST")) return HttpResponse.text("method not allowed", "text/plain", 405)
        if (path.isEmpty() || path == "/") return resultFile(Env.paths.resolve(Env.config.finalFile), if (Env.config.openM3uResult) "m3u" else "txt")
        if (path == "/favicon.ico") return HttpResponse.text("", "image/x-icon", 404)
        if (path == "/dashboard") return dashboard()
        if (path == "/api/status") return apiStatus()
        if (path == "/api/run-state") return HttpResponse.json(Json.write(RunState.read(Env.paths.runStatePath)))
        if (path.startsWith("/api/run/")) return runControl(request, path.substringAfterLast('/'))
        if (path.startsWith("/hls_proxy/")) return hlsProxy(request, path)
        if (path.startsWith("/logo/")) return logo(path.substringAfter("/logo/"))
        if (path == "/txt") return resultFile(Env.paths.resolve(Env.config.finalFile), "txt")
        if (path == "/m3u") return resultFile(Env.paths.resolve(Env.config.finalFile), "m3u")
        if (path == "/content") return resultFile(Env.paths.resolve(Env.config.finalFile), if (Env.config.openM3uResult) "m3u" else "txt", showContent = true)
        val directTypes = mapOf(
            "/ipv4" to Env.paths.ipv4ResultPath, "/ipv6" to Env.paths.ipv6ResultPath, "/hls" to Env.paths.hlsResultPath,
            "/hls/ipv4" to Env.paths.hlsIpv4ResultPath, "/hls/ipv6" to Env.paths.hlsIpv6ResultPath
        )
        directTypes[path]?.let { return resultFile(it, if (Env.config.openM3uResult) "m3u" else "txt") }
        val typeFiles = mapOf(
            "/ipv4/txt" to (Env.paths.ipv4ResultPath to "txt"), "/ipv4/m3u" to (Env.paths.ipv4ResultPath to "m3u"),
            "/ipv6/txt" to (Env.paths.ipv6ResultPath to "txt"), "/ipv6/m3u" to (Env.paths.ipv6ResultPath to "m3u"),
            "/hls/txt" to (Env.paths.hlsResultPath to "txt"), "/hls/m3u" to (Env.paths.hlsResultPath to "m3u"),
            "/hls/ipv4/txt" to (Env.paths.hlsIpv4ResultPath to "txt"), "/hls/ipv4/m3u" to (Env.paths.hlsIpv4ResultPath to "m3u"),
            "/hls/ipv6/txt" to (Env.paths.hlsIpv6ResultPath to "txt"), "/hls/ipv6/m3u" to (Env.paths.hlsIpv6ResultPath to "m3u")
        )
        typeFiles[path]?.let { (file, type) -> return resultFile(file, type) }
        if (path == "/epg/epg.xml") return resultFile(Env.paths.epgResultPath, "xml")
        if (path == "/epg/epg.gz") return resultFile(Env.paths.epgGzResultPath, "gz")
        if (path.startsWith("/log/")) {
            // Same file mapping as the upstream Flask routes (`speed-test` → speed_test.log).
            val logFiles = mapOf(
                "result" to (Env.paths.resultLogPath to Env.paths.resultJsonlPath),
                "speed-test" to (Env.paths.speedTestLogPath to Env.paths.speedTestJsonlPath),
                "statistic" to (Env.paths.statisticLogPath to Env.paths.statisticJsonlPath),
                "unmatch" to (Env.paths.unmatchLogPath to Env.paths.unmatchJsonlPath)
            )
            logFiles[path.substringAfter("/log/")]?.let { (textLog, jsonlLog) -> return logFile(textLog, jsonlLog, request.query["format"]) }
        }
        return HttpResponse.text("404 Not Found: $path", "text/plain; charset=utf-8", 404)
    }

    private fun resultFile(path: java.io.File, type: String, showContent: Boolean = false): HttpResponse {
        val requested = type.lowercase()
        val resultFile = java.io.File(path.parentFile, path.nameWithoutExtension + ".$requested")
        if (resultFile.isFile && resultFile.length() > 0) {
            val extension = resultFile.extension.lowercase()
            val mime = when (extension) {
                "txt" -> "text/plain; charset=utf-8"
                "m3u" -> "application/vnd.apple.mpegurl"
                "gz" -> "application/gzip"
                "xml" -> "application/xml"
                else -> "application/octet-stream"
            }
            val body = resultFile.readBytes()
            return if (extension == "gz" || (!showContent && requested !in setOf("", "txt"))) {
                HttpResponse.bytes(body, mime, headers = mapOf("Content-Disposition" to "attachment; filename=\"${resultFile.name}\""))
            } else {
                HttpResponse.bytes(body, mime)
            }
        }
        return emptyResult("msg.result_empty_never", "msg.result_empty_running", "msg.result_empty_after_run", "msg.result_empty_failed", "msg.result_empty_cancelled")
    }

    private fun emptyResult(never: String, running: String, afterRun: String, failed: String, cancelled: String): HttpResponse {
        val state = RunState.read(Env.paths.runStatePath)
        val status = state["status"]?.toString() ?: "never_run"
        val messageKey = when (status) {
            "never_run" -> never; "running" -> running; "completed_empty" -> afterRun; "failed" -> failed; "cancelled" -> cancelled
            else -> "msg.result_empty"
        }
        val code = when (status) {
            "never_run" -> 404; "running" -> 202; "completed_empty" -> 404; "failed" -> 503; "cancelled" -> 409; else -> 404
        }
        return HttpResponse.json(Json.write(mapOf("status" to status, "message" to Env.t(messageKey))), code)
    }

    private fun logFile(textLog: java.io.File, jsonlLog: java.io.File, format: String?): HttpResponse {
        val useJsonl = format?.lowercase() in setOf("json", "jsonl", "ndjson")
        val path = if (useJsonl) jsonlLog else textLog
        if (path.isFile && path.length() > 0) {
            return HttpResponse.bytes(path.readBytes(), if (useJsonl) "application/x-ndjson" else "text/plain; charset=utf-8")
        }
        return emptyResult("msg.log_empty_never", "msg.log_empty_running", "msg.log_empty_after_run", "msg.log_empty_failed", "msg.log_empty_cancelled")
    }

    private fun logo(name: String): HttpResponse {
        val safe = name.replace("/", "").replace("\\", "").replace("..", "").trimStart('.')
        if (safe.isEmpty()) return HttpResponse.json("{\"error\":\"filename required\"}", 400)
        val file = java.io.File(Env.paths.channelLogoPath, safe)
        if (!file.isFile) return HttpResponse.json("{\"error\":\"logo not found\"}", 404)
        val mime = when (file.extension.lowercase()) {
            "jpg", "jpeg" -> "image/jpeg"; "gif" -> "image/gif"; "svg" -> "image/svg+xml"; "webp" -> "image/webp"; else -> "image/png"
        }
        return HttpResponse.bytes(file.readBytes(), mime)
    }

    private fun hlsProxy(request: HttpRequest, path: String): HttpResponse {
        val rest = path.substringAfter("/hls_proxy/")
        if (rest.endsWith("/seg")) {
            val target = request.query["u"] ?: return HttpResponse.json("{\"error\":\"无效地址\"}", 400)
            return HlsRelay.segment(target, request.headers["range"])
        }
        val channelId = rest.removeSuffix(".m3u8")
        if (channelId.isEmpty()) return HttpResponse.json("{\"error\":\"频道id不存在\"}", 400)
        return HlsRelay.playlist(channelId)
    }

    /** Local-only run control: POST /api/run/start | pause | resume | stop. */
    private fun runControl(request: HttpRequest, action: String): HttpResponse {
        if (!request.isLoopback()) return HttpResponse.json("{\"error\":\"该操作仅允许在本机执行\"}", 403)
        if (request.method != "POST") return HttpResponse.json("{\"error\":\"POST required\"}", 405)
        val updater = Engine.updater
        when (action) {
            "start" -> if (!updater.start()) return HttpResponse.json("{\"accepted\":false}", 409)
            "pause" -> updater.pause()
            "resume" -> updater.resume()
            "stop" -> updater.stop()
            else -> return HttpResponse.json("{\"error\":\"invalid action\"}", 400)
        }
        return HttpResponse.json("{\"accepted\":true,\"action\":\"$action\"}", 202)
    }

    private fun dashboard(): HttpResponse {
        val file = java.io.File(Env.paths.bundledDir, "dashboard.html")
        if (!file.isFile) return HttpResponse.text("dashboard.html missing", "text/html; charset=utf-8", 404)
        return HttpResponse.bytes(file.readBytes(), "text/html; charset=utf-8")
    }

    private fun tail(file: java.io.File, nbytes: Long): List<String> {
        if (!file.isFile) return emptyList()
        return runCatching {
            file.inputStream().use { input ->
                val size = file.length()
                if (size > nbytes) input.skip(size - nbytes)
                String(input.readBytes(), Charsets.UTF_8)
            }
        }.getOrNull()?.split("\n") ?: emptyList()
    }

    /** Same JSON shape as the iptv-oss `/api/status` so the dashboard page keeps working. */
    fun apiStatus(): HttpResponse {
        val paths = Env.paths
        val state = RunState.read(paths.runStatePath)
        val runId = state["run_id"]
        val phases = LinkedHashMap<String, Any?>()
        val samples = ArrayList<Pair<Double, Int>>()
        val recentEvents = ArrayList<Map<String, Any?>>()
        for (line in tail(paths.runtimeJsonlPath, 262144)) {
            val event = runCatching { Json.parseObject(line) }.getOrNull() ?: continue
            @Suppress("UNCHECKED_CAST")
            val data = (event["data"] as? Map<String, Any?>) ?: emptyMap()
            val key = data["progress_key"]?.toString()
            if (key != null && event["run_id"] == runId) {
                phases[key] = mapOf(
                    "current" to data["current"], "total" to data["total"], "valid" to data["valid"], "invalid" to data["invalid"],
                    "channel" to data["channel"], "category" to data["category"], "message" to event["message"], "timestamp" to event["timestamp"]
                )
                if (key == "speed_test") {
                    val ts = parseTimestamp(event["timestamp"])
                    if (ts != null) samples.add(ts / 1000.0 to ((data["current"] as? Number)?.toInt() ?: 0))
                }
            }
            recentEvents.add(mapOf("timestamp" to event["timestamp"], "phase" to event["phase"], "event" to event["event"], "message" to event["message"]))
            if (recentEvents.size > 60) recentEvents.removeAt(0)
        }
        var etaSeconds: Double? = null
        if (samples.size >= 2) {
            val (t0, c0) = samples.first()
            val (t1, c1) = samples.last()
            val total = (phases["speed_test"] as? Map<*, *>)?.get("total") as? Number
            if (t1 > t0 && c1 >= c0 && total != null) {
                val rate = (c1 - c0) / (t1 - t0)
                if (rate > 0 && total.toDouble() > c1) etaSeconds = (total.toDouble() - c1) / rate
            }
        }
        val speedRecent = ArrayList<Map<String, Any?>>()
        for (line in tail(paths.speedTestJsonlPath, 262144)) {
            val event = runCatching { Json.parseObject(line) }.getOrNull() ?: continue
            if (event["event"] != "speed_test.completed") continue
            speedRecent.add(
                mapOf(
                    "timestamp" to event["timestamp"], "name" to event["name"], "category" to event["category"],
                    "delay_ms" to event["delay_ms"], "speed_mib_s" to event["speed_mib_s"], "resolution" to event["resolution"],
                    "status" to event["status"], "valid" to event["valid"]
                )
            )
        }
        while (speedRecent.size > 15) speedRecent.removeAt(0)
        speedRecent.reverse()
        val statsRecent = ArrayList<Map<String, Any?>>()
        for (line in tail(paths.statisticJsonlPath, 524288)) {
            val event = runCatching { Json.parseObject(line) }.getOrNull() ?: continue
            if (event["event"] != "channel.statistic" || event["run_id"] != runId) continue
            statsRecent.add(
                mapOf(
                    "category" to event["category"], "name" to event["name"], "tested" to event["tested"], "valid" to event["valid"],
                    "valid_percent" to event["valid_percent"], "min_delay_ms" to event["min_delay_ms"],
                    "avg_valid_speed_mib_s" to event["avg_valid_speed_mib_s"], "max_resolution" to event["max_resolution"]
                )
            )
        }
        val validRecent = ArrayList<Map<String, Any?>>()
        val fourkRecent = ArrayList<Map<String, Any?>>()
        for (line in tail(paths.resultJsonlPath, 262144)) {
            val event = runCatching { Json.parseObject(line) }.getOrNull() ?: continue
            if (event["event"] != "speed_test.valid_result" || event["run_id"] != runId) continue
            val item = mapOf(
                "timestamp" to event["timestamp"], "name" to event["name"], "location" to event["location"], "isp" to event["isp"],
                "ipv_type" to event["ipv_type"], "delay_ms" to event["delay_ms"], "speed_mib_s" to event["speed_mib_s"],
                "resolution" to event["resolution"]
            )
            validRecent.add(item)
            if (com.iptvapi.core.Fourk.is4k(event["resolution"]?.toString())) fourkRecent.add(item)
        }
        while (validRecent.size > 10) validRecent.removeAt(0)
        validRecent.reverse()
        fourkRecent.reverse()
        val ossUploads = tail(paths.logPath, 131072).filter { "event=oss.uploaded" in it }.takeLast(5).map { it.trim() }
        val body = LinkedHashMap<String, Any?>()
        body["run_state"] = state
        body["live"] = Engine.updater.status.toMap()
        body["phases"] = phases
        body["eta_seconds"] = etaSeconds
        body["recent_events"] = recentEvents.takeLast(40)
        body["speed_recent"] = speedRecent
        body["stats_recent"] = statsRecent.takeLast(200)
        body["valid_recent"] = validRecent
        body["fourk_recent"] = fourkRecent
        body["oss"] = Oss.statusInfo(Oss.loadConfig(Env.paths.resolve(Oss.CONFIG_FILE)))
        body["oss_uploads"] = ossUploads
        body["server_time"] = System.currentTimeMillis() / 1000.0
        lastStatus = body
        return HttpResponse.json(Json.write(body))
    }

    /** Last computed dashboard data (shared with the in-app home page). */
    @Volatile
    var lastStatus: Map<String, Any?> = emptyMap()
        private set

    /** Same keys as the upstream `RunStatus` dataclass (`asdict`). */
    private fun RunStatus.toMap(): Map<String, Any?> = mapOf(
        "status" to status, "phase" to phase, "message" to message, "percent" to percent, "channel" to channel,
        "category" to category, "total" to total, "completed" to completed, "valid" to valid, "invalid" to invalid,
        "started_at" to startedAt / 1000.0, "finished_at" to finishedAt / 1000.0, "ipv6" to ipv6, "run_id" to runId,
        "reason" to reason, "duration_seconds" to durationSeconds
    )

    private fun parseTimestamp(value: Any?): Long? {
        val text = value?.toString() ?: return null
        val fmt = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", java.util.Locale.US)
        return runCatching { fmt.parse(text)?.time }.getOrNull()
    }
}
