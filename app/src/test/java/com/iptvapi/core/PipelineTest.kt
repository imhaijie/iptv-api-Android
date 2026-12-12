package com.iptvapi.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/** Speed test client against a local mock server. */
class HttpMeasureTest {
    private lateinit var server: MockWebServer
    private val http = Http(verifySsl = false)

    @Before
    fun setUp() {
        TestEnv.init()
        Speed.debugSink = { println("SPEED DEBUG: $it") }
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun measuresThroughputAndDelay() = runBlocking {
        val payload = ByteArray(3 * 1024 * 1024) { (it % 251).toByte() }
        server.enqueue(MockResponse().setBody(Buffer().write(payload)))
        val measured = http.measure(server.url("/a.ts").toString(), null, 10_000)
        assertTrue("speed=${measured.speed}", measured.speed > 0)
        assertTrue(measured.delay >= 0)
        assertTrue(measured.size > 0)
        assertTrue(measured.sample.size <= HttpMeasureSampleCap)
    }

    @Test
    fun non200IsUnreachable() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(404).setBody("nope"))
        val measured = http.measure(server.url("/missing.ts").toString(), null, 5000)
        assertEquals(0.0, measured.speed, 0.0)
        assertEquals(-1L, measured.delay)
    }

    @Test
    fun hlsPlaylistFlowYieldsSpeedAndDelay() = runBlocking {
        val segment = ByteArray(600 * 1024) { (it % 97).toByte() }
        val base = server.url("/").toString().trimEnd('/')
        val playlist = "#EXTM3U\n#EXT-X-TARGETDURATION:10\n#EXTINF:10,\nseg1.ts\n#EXTINF:10,\nseg2.ts\n#EXTINF:10,\nseg3.ts\n#EXTINF:10,\nseg4.ts\n"
        var segmentRequests = 0
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path ?: ""
                // Like real servers, answer HEAD with headers only.
                return if (request.method == "HEAD") {
                    MockResponse().setResponseCode(200).setHeader("Content-Type", "application/vnd.apple.mpegurl")
                } else if (path.endsWith(".m3u8")) {
                    MockResponse().setBody(playlist).setHeader("Content-Type", "application/vnd.apple.mpegurl")
                } else {
                    segmentRequests++
                    MockResponse().setBody(Buffer().write(segment))
                }
            }
        }
        val ctx = SpeedContext(http, 4, 2)
        val probe = Speed.getResult(ctx, "$base/live/a.m3u8", emptyMap(), null, filterResolution = true, timeoutSec = 10)
        assertTrue("speed=${probe.result.speed}", (probe.result.speed ?: 0.0) > 0)
        assertTrue("delay=${probe.result.delay}", (probe.result.delay ?: -1.0) >= 0)
        // Exactly the two segments before the newest one are sampled.
        assertEquals(2, segmentRequests)
    }

    @Test
    fun masterPlaylistProvidesResolution() = runBlocking {
        val segment = ByteArray(200 * 1024) { 3 }
        val base = server.url("/").toString().trimEnd('/')
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path ?: ""
                // Like real servers, answer HEAD with headers only.
                return when {
                    request.method == "HEAD" -> MockResponse().setResponseCode(200).setHeader("Content-Type", "application/vnd.apple.mpegurl")
                    path.contains("master.m3u8") -> MockResponse().setBody(
                        "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=640x360\nlow.m3u8\n" +
                            "#EXT-X-STREAM-INF:BANDWIDTH=5000000,RESOLUTION=3840x2160,FRAME-RATE=25\nhi.m3u8\n"
                    )
                    path.contains(".m3u8") -> MockResponse().setBody("#EXTM3U\n#EXTINF:10,\ns1.ts\n#EXTINF:10,\ns2.ts\n#EXTINF:10,\ns3.ts\n#EXTINF:10,\ns4.ts\n")
                    request.method == "HEAD" -> MockResponse().setResponseCode(404)
                    else -> MockResponse().setBody(Buffer().write(segment))
                }
            }
        }
        val ctx = SpeedContext(http, 4, 2)
        val probe = Speed.getResult(ctx, "$base/master.m3u8", emptyMap(), null, filterResolution = true, timeoutSec = 10)
        assertEquals("3840x2160", probe.result.resolution)
        assertEquals(25.0, probe.result.fps!!, 0.0)
        assertTrue(server.takeRequest().path!!.contains("master.m3u8"))   // HEAD
        assertTrue(server.takeRequest().path!!.contains("master.m3u8"))   // playlist
        assertTrue(server.takeRequest().path!!.endsWith("hi.m3u8"))       // best variant
    }

    private companion object {
        const val HttpMeasureSampleCap = 2 * 1024 * 1024
    }
}

/** Full update pipeline against a local mock IPTV source. */
class PipelineTest {
    private lateinit var server: MockWebServer
    private lateinit var base: File

    @Before
    fun setUp() {
        base = TestEnv.init(
            userIni = "[Settings]\nopen_epg = False\nopen_filter_resolution = False\nmin_speed = 0.01\nrequest_timeout = 5\nspeed_test_timeout = 10\n"
        )
        Speed.debugSink = { println("SPEED DEBUG: $it") }
        server = MockWebServer()
        val segment = ByteArray(400 * 1024) { (it % 251).toByte() }
        val url = { path: String -> server.url(path).toString() }
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path ?: ""
                val isPlaylist = path.startsWith("/sub.m3u") || path.endsWith(".m3u8")
                // Like real servers, answer HEAD with headers only.
                if (request.method == "HEAD") {
                    return MockResponse().setResponseCode(if (path.contains("dead")) 404 else 200)
                        .setHeader("Content-Type", if (isPlaylist) "application/vnd.apple.mpegurl" else "video/mp2t")
                }
                return when {
                    path.startsWith("/sub.m3u") -> MockResponse().setBody(
                        "#EXTM3U\n#EXTINF:-1 tvg-id=\"1\" tvg-name=\"CCTV-1\" group-title=\"央视\",CCTV-1 HD\n${url("/live/c1.m3u8")}\n" +
                            "#EXTINF:-1 tvg-name=\"CCTV-2\" group-title=\"央视\",CCTV-2\n${url("/live/c2.m3u8")}\n" +
                            "#EXTINF:-1 group-title=\"其他\",某个不在模板里的频道\n${url("/live/other.m3u8")}\n" +
                            "#EXTINF:-1 group-title=\"央视\",CCTV-3\n${url("/dead.m3u8")}\n"
                    ).setHeader("Content-Type", "application/vnd.apple.mpegurl")
                    path.contains("dead") -> MockResponse().setResponseCode(404)
                    path.endsWith(".m3u8") -> MockResponse().setBody("#EXTM3U\n#EXT-X-TARGETDURATION:10\n#EXTINF:10,\nseg1.ts\n#EXTINF:10,\nseg2.ts\n#EXTINF:10,\nseg3.ts\n#EXTINF:10,\nseg4.ts\n")
                        .setHeader("Content-Type", "application/vnd.apple.mpegurl")
                    else -> MockResponse().setBody(Buffer().write(segment))
                }
            }
        }
        server.start()
        val paths = Env.paths
        paths.configDir.mkdirs()
        paths.config("demo.txt").writeText("央视频道,#genre#\nCCTV-1\nCCTV-2\nCCTV-3\n", Charsets.UTF_8)
        paths.config("subscribe.txt").writeText("${url("/sub.m3u")}\n", Charsets.UTF_8)
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun fullUpdateProducesPlaylistAndLogs() = runBlocking {
        // Wired like the app: the runtime log is persisted to log.log / runtime.jsonl.
        val reporter = Reporter(logFile = Env.paths.logPath, jsonlFile = Env.paths.runtimeJsonlPath)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val source = UpdateSource(scope, reporter, Http(true), Http(false)) { false }
        source.runOnce()
        reporter.close()

        val paths = Env.paths
        val resultTxt = paths.resolve(Env.config.finalFile).readText()
        val serverUrl = server.url("/").toString().trimEnd('/')
        println("SPEED LOG:\n" + paths.speedTestLogPath.readText())
        println("RESULT TXT:\n$resultTxt")
        assertTrue(resultTxt, resultTxt.contains("央视频道,#genre#"))
        assertTrue(resultTxt, resultTxt.contains("CCTV-1,$serverUrl/live/c1.m3u8"))
        assertTrue(resultTxt, resultTxt.contains("CCTV-2,$serverUrl/live/c2.m3u8"))
        assertFalse(resultTxt, resultTxt.contains("dead.m3u8"))
        assertFalse(resultTxt, resultTxt.contains("other.m3u8"))
        assertTrue(resultTxt, resultTxt.contains("更新时间,#genre#"))
        // First line after the update time header points at the first exported interface.
        assertTrue(resultTxt.lines()[1].endsWith("/live/c1.m3u8"))
        val m3u = File(paths.resolve(Env.config.finalFile).parentFile, "result.m3u").readText()
        assertTrue(m3u.contains("tvg-name=\"CCTV-1\""))
        assertTrue(m3u.contains("group-title=\"央视频道\""))
        assertTrue(m3u.contains("#EXTINF:-1 tvg-id=\"CCTV-1\""))
        assertTrue(m3u.contains("$serverUrl/live/c1.m3u8\n"))
        assertTrue(paths.ipv4ResultPath.readText().contains("CCTV-1,"))
        assertTrue(paths.ipv6ResultPath.isFile)
        assertTrue(paths.speedTestLogPath.readText().contains("CCTV-3"))
        val resultJsonl = paths.resultJsonlPath.readText()
        assertTrue(resultJsonl.contains("speed_test.valid_result"))
        assertTrue(paths.statisticLogPath.readText().contains("CCTV-1"))
        assertEquals("completed", RunState.read(paths.runStatePath)["status"])
        assertEquals("completed", source.runHistory.last().status)
        assertEquals(3, source.runHistory.last().channels - 0)
        assertTrue(paths.logPath.isFile)
        val snapshot = Json.parseObject(FileTools.readText(paths.channelResultsPath) ?: "")
        assertTrue(snapshot.toString().contains("CCTV-1"))
    }

    @Test
    fun emptyTemplateIsReported() = runBlocking {
        Env.paths.config("demo.txt").writeText("分类,#genre#\n", Charsets.UTF_8)
        val reporter = Reporter()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val source = UpdateSource(scope, reporter, Http(true), Http(false)) { false }
        source.runOnce()
        reporter.close()
        assertEquals("completed_empty", RunState.read(Env.paths.runStatePath)["status"])
        assertEquals("template_empty", RunState.read(Env.paths.runStatePath)["reason"])
        assertNull(source.runHistory.last().reason?.takeIf { it != "template_empty" })
    }
}
