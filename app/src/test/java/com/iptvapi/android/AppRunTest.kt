package com.iptvapi.android

import android.app.Application
import android.app.UiModeManager
import android.content.Context
import android.content.res.Configuration
import android.view.View
import android.view.ViewGroup
import com.iptvapi.core.Env
import com.iptvapi.core.FileTools
import com.iptvapi.core.Json
import com.iptvapi.core.Oss
import com.iptvapi.core.RunState
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.FixMethodOrder
import org.junit.Test
import org.junit.runners.MethodSorters
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.io.File
import java.net.ServerSocket
import java.util.concurrent.TimeUnit

/**
 * App level test: the real service, engine wiring and HTTP service run on the
 * JVM inside the Android runtime provided by Robolectric. It performs one
 * update against a local IPTV source and checks what the app then serves.
 */
@RunWith(RobolectricTestRunner::class)
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
@Config(sdk = [34])
class AppRunTest {
    private val app: Application get() = RuntimeEnvironment.getApplication() as Application

    /** Drain the main looper until [done] holds (service callbacks are delivered there). */
    private fun await(timeoutMs: Long = 120_000, message: String = "timed out waiting for $timeoutMs ms", done: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            ShadowLooper.idleMainLooper()
            if (done()) return
            Thread.sleep(50)
        }
        fail(message)
    }

    /** Settings written like user files dropped into `config/` before the first start. */
    private fun writeUserConfig(subscribeUrl: String?, port: Int) {
        val configDir = File(app.filesDir, "iptv-api/config").apply { mkdirs() }
        configDir.resolve("demo.txt").writeText("CCTV,#genre#\nCCTV-1\nCCTV-2\nCCTV-3\nCCTV-4K\n")
        configDir.resolve("subscribe.txt").writeText(if (subscribeUrl == null) "" else "$subscribeUrl\n")
        configDir.resolve(
            "config.ini"
        ).writeText(
            "[Settings]\nopen_epg = False\nupdate_startup = False\nupdate_interval = 720\nservice_port = $port\n" +
                "min_speed = 0.01\nspeed_test_timeout = 10\nrequest_timeout = 5\n"
        )
    }

    private fun freePort() = ServerSocket(0).use { it.localPort }

    @Test
    fun test1_serviceRunsAnUpdateAndServesTheResults() {
        val server = MockWebServer()
        val segment = File(System.getProperty("user.dir"), "src/test/resources/media/bipbop_1080p.ts").readBytes()
        val base = server.url("/").toString().trimEnd('/')
        // MockWebServer starts itself when the first URL is requested.
        val puts = java.util.Collections.synchronizedList(ArrayList<String>())
        val port = freePort()
        val media = "#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:10\n#EXT-X-MEDIA-SEQUENCE:100\n" +
            (0 until 4).joinToString("") { "#EXTINF:10.0,\nseg/${100 + it}.ts\n" }
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path ?: ""
                if (request.method == "PUT") {
                    // The OSS bucket: accept every object.
                    synchronized(puts) { puts.add("PUT $path") }
                    return MockResponse().setResponseCode(200)
                }
                val playlist = path.endsWith(".m3u8") || path.startsWith("/sub.m3u")
                if (request.method == "HEAD") {
                    // Like real servers, answer HEAD with headers only.
                    return MockResponse().setResponseCode(if (path.contains("dead")) 404 else 200)
                        .setHeader("Content-Type", if (playlist) "application/vnd.apple.mpegurl" else "video/mp2t")
                }
                return when {
                    path.startsWith("/sub.m3u") -> MockResponse().setBody(
                        "#EXTM3U\n" +
                            "#EXTINF:-1 tvg-name=\"CCTV-1\" group-title=\"央视\",CCTV-1 HD\n$base/live/c1.m3u8\n" +
                            "#EXTINF:-1 tvg-name=\"CCTV-2\" group-title=\"央视\",CCTV-2\n$base/live/c2.m3u8\n" +
                            "#EXTINF:-1 tvg-name=\"CCTV-4K\" group-title=\"央视\",CCTV-4K\n$base/live/c4k.m3u8\n" +
                            "#EXTINF:-1 group-title=\"央视\",CCTV-3\n$base/live/dead.m3u8\n"
                    ).setHeader("Content-Type", "application/vnd.apple.mpegurl")
                    path.contains("dead") -> MockResponse().setResponseCode(404)
                    path.contains("c4k") -> MockResponse().setBody(
                        "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=1280x720\nlow.m3u8\n" +
                            "#EXT-X-STREAM-INF:BANDWIDTH=18000000,RESOLUTION=3840x2160,FRAME-RATE=50.0\nmedia.m3u8\n"
                    ).setHeader("Content-Type", "application/vnd.apple.mpegurl")
                    path.endsWith(".m3u8") -> MockResponse().setBody(media).setHeader("Content-Type", "application/vnd.apple.mpegurl")
                    else -> MockResponse().setBody(Buffer().write(segment))
                }
            }
        }
        writeUserConfig(server.url("/sub.m3u").toString(), port)
        // OSS upload is configured like on a real device; the bucket URL points at the local server.
        File(app.filesDir, "iptv-api/config").resolve("oss.ini").writeText(
            "[oss]\nenabled = 1\naccess_key_id = AKID-test\naccess_key_secret = SECRET-test\nbucket = bkt\n" +
                "endpoint = oss-cn-shenzhen.aliyuncs.com\nprefix = iptv\nacl = none\n"
        )
        Oss.uploadUrl = { server.url("/").toString() }
        try {
            // Same call as UpdateService.onCreate(), but unguarded so that a setup error surfaces here.
            Engine.init(app)
            // Drive the service the way the system does: create it, deliver START, later RUN.
            val service = Robolectric.buildService(UpdateService::class.java, UpdateService.intent(app, UpdateService.ACTION_START)).create()
            await { Engine.ready }
            assertTrue("update_startup = False must not start a run", !Engine.updater.isRunning)
            val paths = Engine.paths
            // Bundled defaults are installed once, nested directories included.
            assertTrue(paths.configDir.resolve("logo/CCTV-1.png").isFile)
            assertEquals("CCTV,#genre#", paths.config("demo.txt").readLines().first())
            await(60_000, "ipdb was not copied") { paths.bundledDir.resolve("ipdb/qqwry.ipdb").isFile }
            // Keep the result service up after the run (the TV default).
            Engine.prefs.edit().putBoolean("keep_alive", true).commit()

            service.withIntent(UpdateService.intent(app, UpdateService.ACTION_RUN)).startCommand(0, 1)
            ShadowLooper.idleMainLooper()
            var finalState: Map<String, Any?> = emptyMap()
            await(90_000, "run did not finish: ${RunState.read(paths.runStatePath)} / ${Engine.updater.status}") {
                finalState = RunState.read(paths.runStatePath)
                finalState["status"] in setOf("completed", "completed_empty", "failed", "cancelled")
            }
            val runLog = paths.logPath.takeIf { it.isFile }?.readText() ?: "(no log)"
            assertEquals("run state: $finalState\n$runLog", "completed", finalState["status"])

            val resultTxt = paths.resolve(Env.config.finalFile).readText()
            assertTrue(resultTxt, resultTxt.contains("CCTV-1,$base/live/c1.m3u8"))
            assertTrue(resultTxt, resultTxt.contains("CCTV-2,$base/live/c2.m3u8"))
            assertFalse(resultTxt, resultTxt.contains("dead.m3u8"))
            // The resolution of the real H.264 transport stream was probed from its SPS.
            assertTrue(paths.resultLogPath.readText().contains("1920x1080"))
            // iptv-oss post-processing: the 4K group is appended after the export.
            assertTrue(resultTxt, resultTxt.contains("4K专区,#genre#\nCCTV-4K,$base/live/c4k.m3u8"))
            val m3u = File(paths.resolve(Env.config.finalFile).parentFile, "result.m3u").readText()
            assertTrue(m3u, m3u.contains("group-title=\"4K专区\",CCTV-4K\n$base/live/c4k.m3u8"))

            val http = "http://127.0.0.1:${Engine.httpServer.boundPort}"
            val client = OkHttpClient.Builder().callTimeout(20, TimeUnit.SECONDS).build()
            fun get(path: String): Pair<Int, String> =
                client.newCall(Request.Builder().url(http + path).build()).execute().use { it.code to it.body!!.string() }
            assertTrue(Engine.httpServer.running)
            val status = Json.parseObject(get("/api/status").second)
            assertEquals("completed", (status["run_state"] as Map<*, *>)["status"])
            assertEquals("completed", (status["live"] as Map<*, *>)["status"])
            // The OSS upload ran after the export and the 4K group; the dashboard shows the cloud links.
            assertEquals(listOf("PUT /iptv/result.txt", "PUT /iptv/result.m3u"), puts.toList())
            assertEquals("true", (status["oss"] as Map<*, *>)["enabled"].toString())
            assertEquals("https://bkt.oss-cn-shenzhen.aliyuncs.com/iptv/result.txt", (status["oss"] as Map<*, *>)["txt_url"])
            assertEquals(2, (status["oss_uploads"] as List<*>).size)
            assertTrue(paths.logPath.readText().contains("event=oss.uploaded"))
            assertFalse(paths.logPath.readText().contains("SECRET-test"))
            val txt = get("/txt")
            assertEquals(200, txt.first)
            assertTrue(txt.second.contains("4K专区,#genre#"))
            assertTrue(get("/m3u").second.startsWith("#EXTM3U"))
            assertTrue(get("/ipv4/txt").second.contains("CCTV-1,"))
            assertEquals(200, get("/hls/txt").first)
            assertTrue(get("/dashboard").second.contains("<html"))
            assertTrue(get("/log/result?format=jsonl").second.contains("speed_test.valid_result"))
            assertEquals(200, get("/logo/CCTV-1.png").first)
            assertEquals(404, get("/nope").first)
            // HLS relay: only playlists of result channels are rewritten, only their segments are served.
            val rows = Json.parse(FileTools.readText(paths.rtmpDataPath) ?: "") as List<*>
            val id = (rows.first() as Map<*, *>)["id"].toString()
            val relayed = get("/hls_proxy/$id.m3u8")
            assertEquals(200, relayed.first)
            assertTrue(relayed.second, relayed.second.contains("/hls_proxy/$id/seg?u="))
            val segPath = Regex("/hls_proxy/$id/seg\\?u=\\S+").find(relayed.second)!!.value
            client.newCall(Request.Builder().url(http + segPath).build()).execute().use { segmentResponse ->
                assertEquals(200, segmentResponse.code)
                val bytes = segmentResponse.body!!.bytes()
                assertTrue("segment is ${bytes.size} bytes", bytes.size > 100_000)
                assertEquals(0x47, bytes[0].toInt() and 0xff)
            }
            assertEquals(404, get("/hls_proxy/nosuchchannel.m3u8").first)
            assertEquals(403, get("/hls_proxy/$id/seg?u=http://127.0.0.1:$port/not-served.ts").first)
        } finally {
            Oss.uploadUrl = { Oss.publicBaseUrl(it) }
            server.shutdown()
        }
    }

    @Test
    fun test2_tvLayoutBuildsEveryPage() {
        if (!Engine.ready) writeUserConfig(null, freePort())
        val controller = Robolectric.buildActivity(MainActivity::class.java)
        val activity = controller.get()
        // Report a TV to the app, as an Android TV box would.
        shadowOf(activity.getSystemService(Context.UI_MODE_SERVICE) as UiModeManager)
            .setCurrentModeType(Configuration.UI_MODE_TYPE_TELEVISION)
        controller.setup()
        assertTrue(activity.ui.tv)
        val root = activity.findViewById<ViewGroup>(android.R.id.content).getChildAt(0) as ViewGroup
        // TV layout: a left hand rail with one button per page next to the content area.
        val nav = root.getChildAt(0) as ViewGroup
        val buttons = (0 until nav.childCount).map { nav.getChildAt(it) }.filterIsInstance<android.widget.Button>()
        assertEquals(5, buttons.size)
        for (button in buttons) {
            button.performClick()
            ShadowLooper.idleMainLooper()
            val content = root.getChildAt(1) as ViewGroup
            assertTrue("'${button.text}' page has no content", content.childCount > 0)
        }
        controller.pause().stop().destroy()
    }

    @Test
    fun test3_phoneLayoutFitsTheScreen() {
        if (!Engine.ready) writeUserConfig(null, freePort())
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        assertFalse(activity.ui.tv)
        val root = activity.findViewById<ViewGroup>(android.R.id.content).getChildAt(0) as ViewGroup
        // Lay the shell out like a 1080 px wide phone: the page must be visible and all tabs must fit.
        root.measure(
            View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(2000, View.MeasureSpec.EXACTLY)
        )
        root.layout(0, 0, 1080, 2000)
        val nav = root.getChildAt(0) as ViewGroup
        val content = root.getChildAt(1) as ViewGroup
        assertEquals(5, nav.childCount)
        for (index in 0 until nav.childCount) {
            val button = nav.getChildAt(index)
            assertTrue("tab $index is clipped: ${button.left}..${button.right}", button.width > 0 && button.right <= 1080)
        }
        assertTrue("content area has width ${content.width}", content.width >= 1080)
        assertTrue("home page is not laid out", (content.getChildAt(0) as ViewGroup).getChildAt(0).height > 0)
        controller.pause().stop().destroy()
    }
}
