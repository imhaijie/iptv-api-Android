package com.iptvapi.core

import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.Collections

class OssTest {
    private val events = ArrayList<Pair<String, Map<String, Any?>>>()
    private val reporter = Reporter(callback = { event -> events.add(event["event"].toString() to event) })

    @Before
    fun setUp() {
        TestEnv.init()
        events.clear()
    }

    @Test
    fun signingMatchesThePythonUploader() {
        val vectors = Json.parse(TestEnv.resource("oss_vectors.json")) as List<*>
        assertTrue(vectors.size >= 4)
        for (entry in vectors) {
            @Suppress("UNCHECKED_CAST")
            val vector = entry as Map<String, Any?>
            @Suppress("UNCHECKED_CAST")
            val headers = (vector["headers"] as? Map<String, Any?>).orEmpty().mapValues { it.value.toString() }
            val signing = Oss.buildStringToSign(
                vector["method"].toString(), "", vector["content_type"].toString(), vector["date"].toString(), headers,
                vector["bucket"].toString(), vector["key"].toString()
            )
            assertEquals(vector["canonical_headers"], signing.canonicalHeaders)
            assertEquals(vector["canonical_resource"], signing.canonicalResource)
            assertEquals(vector["string_to_sign"], signing.stringToSign)
            assertEquals(vector["signature"], Oss.signString(vector["sk"].toString(), signing.stringToSign))
        }
    }

    @Test
    fun objectKeysAreQuotedLikePython() {
        assertEquals("a%20b/c%2Bd/ef.m3u", Oss.quoteKey("a b/c+d/ef.m3u"))
        assertEquals("k%3D1", Oss.quoteKey("k=1"))
        assertEquals("%E4%B8%AD/x-~.txt", Oss.quoteKey("中/x-~.txt"))
    }

    @Test
    fun configIsReadLikeTheIptvOssIniBridge() {
        val config = Oss.parseConfig(
            "# comment\n[oss]\nenabled = 1\naccess_key_id = AK\naccess_key_secret = SK\nbucket = bkt\n" +
                "endpoint = https://oss-cn-shenzhen.aliyuncs.com/\nprefix = iptv\nobject_name = result\nacl = none\ntimeout = 15\n"
        )
        assertTrue(config.enabled)
        assertEquals("AK", config.accessKeyId)
        assertEquals("bkt", config.bucket)
        assertEquals("oss-cn-shenzhen.aliyuncs.com", config.endpoint)
        assertEquals("iptv/", config.prefix)
        assertEquals("result", config.objectName)
        assertEquals("", config.acl)
        assertEquals(15, config.timeout)
        assertTrue(config.missing.isEmpty())
        // Defaults of the original uploader.
        val defaults = Oss.parseConfig("[oss]\n")
        assertFalse(defaults.enabled)
        assertEquals("public-read", defaults.acl)
        assertEquals("result", defaults.objectName)
        assertEquals("", defaults.prefix)
        assertEquals(30, defaults.timeout)
        assertEquals(Oss.DEFAULT_M3U_CONTENT_TYPE, defaults.contentTypeM3u)
        assertEquals(listOf("access_key_id", "access_key_secret", "bucket", "endpoint"), defaults.missing)
        assertEquals("", Oss.parseConfig("[oss]\nacl = INHERIT\n").acl)
        // A single section is accepted under any name, like `oss_env.read_ini`.
        assertTrue(Oss.parseConfig("[upload]\nenabled = yes\n").enabled)
    }

    @Test
    fun uploadsTxtAndM3uAndReportsRejections() {
        val server = MockWebServer()
        val recorded = Collections.synchronizedList(ArrayList<RecordedRequest>())
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = synchronized(recorded) {
                recorded.add(request)
                if (request.path!!.endsWith(".m3u")) {
                    MockResponse().setResponseCode(403).setBody("<Error><Code>AccessDenied</Code><Message>nope</Message></Error>")
                } else {
                    MockResponse().setResponseCode(200)
                }
            }
        }
        try {
            val txt = Env.paths.resolve(Env.config.finalFile).apply { parentFile!!.mkdirs(); writeText("hello") }
            File(txt.parentFile, "result.m3u").writeText("#EXTM3U\n")
            val config = Oss.parseConfig(
                "[oss]\nenabled = true\naccess_key_id = AKID-test-key\naccess_key_secret = SECRET-value-XYZ\nbucket = bkt\n" +
                    "endpoint = oss-cn-shenzhen.aliyuncs.com\nprefix = iptv\nacl = public-read\ncontent_type_m3u = application/vnd.apple.mpegurl\n"
            )
            val result = Oss.uploadResults(config, reporter, OkHttpClient(), txt, server.url("/").toString())
            assertEquals(
                mapOf("status" to "partial", "uploaded" to listOf("iptv/result.txt"), "failed" to listOf("iptv/result.m3u")), result
            )
            assertEquals(2, recorded.size)
            val put = recorded[0]
            assertEquals("PUT", put.method)
            assertEquals("/iptv/result.txt", put.path)
            assertEquals("text/plain; charset=utf-8", put.getHeader("Content-Type"))
            assertEquals("public-read", put.getHeader("x-oss-object-acl"))
            assertEquals("hello", put.body.readUtf8())
            // The same request signed by the reference Python code gives this header.
            val expected = Oss.signString(
                "SECRET-value-XYZ",
                Oss.buildStringToSign(
                    "PUT", "", "text/plain; charset=utf-8", put.getHeader("Date")!!,
                    mapOf("x-oss-object-acl" to "public-read"), "bkt", "iptv/result.txt"
                ).stringToSign
            )
            assertEquals("OSS AKID-test-key:$expected", put.getHeader("Authorization"))
            assertEquals("/iptv/result.m3u", recorded[1].path)
            assertEquals("application/vnd.apple.mpegurl", recorded[1].getHeader("Content-Type"))

            val uploaded = events.first { it.first == "oss.uploaded" }.second
            assertEquals("INFO", uploaded["level"])
            assertEquals("output", uploaded["phase"])
            assertEquals("iptv/result.txt", (uploaded["data"] as Map<*, *>)["object"])
            val rejected = events.first { it.first == "oss.upload_rejected" }.second
            assertEquals("ERROR", rejected["level"])
            assertEquals("AccessDenied", (rejected["data"] as Map<*, *>)["error_code"])
            assertTrue(rejected["message"].toString().contains("403 AccessDenied nope"))
            // Credentials never reach the log.
            assertFalse(events.any { Json.write(it.second).contains("SECRET-value-XYZ") || Json.write(it.second).contains("AKID-test-key") })
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun networkErrorsAreReportedNotThrown() {
        val txt = Env.paths.resolve(Env.config.finalFile).apply { parentFile!!.mkdirs(); writeText("hello") }
        File(txt.parentFile, "result.m3u").writeText("#EXTM3U\n")
        // Port 1 is closed: both uploads fail with a connection error.
        val result = Oss.uploadResults(Oss.parseConfig("[oss]\nenabled = 1\naccess_key_id = a\naccess_key_secret = s\nbucket = b\nendpoint = e\n"), reporter, OkHttpClient(), txt, "http://127.0.0.1:1/")
        assertEquals("failed", result["status"])
        assertEquals(2, events.count { it.first == "oss.upload_exception" })
    }

    @Test
    fun disabledOrIncompleteConfigUploadsNothing() {
        val server = MockWebServer()
        val txt = Env.paths.resolve(Env.config.finalFile).apply { parentFile!!.mkdirs(); writeText("hello") }
        try {
            val baseUrl = server.url("/").toString()
            assertEquals(
                mapOf("status" to "disabled"),
                Oss.uploadResults(Oss.parseConfig("[oss]\nenabled = 0\naccess_key_id = a\naccess_key_secret = s\nbucket = b\nendpoint = e\n"), reporter, OkHttpClient(), txt, baseUrl)
            )
            val incomplete = Oss.uploadResults(Oss.parseConfig("[oss]\nenabled = 1\naccess_key_id = a\n"), reporter, OkHttpClient(), txt, baseUrl)
            assertEquals("config_incomplete", incomplete["status"])
            assertEquals(listOf("access_key_secret", "bucket", "endpoint"), incomplete["missing"])
            assertEquals(0, server.requestCount)
            assertEquals("oss.config_incomplete", events.single().first)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun statusInfoMirrorsTheIptvOssDashboard() {
        val disabled = Oss.statusInfo(Oss.parseConfig("[oss]\nenabled = 0\nbucket = bkt\nendpoint = oss-cn-hangzhou.aliyuncs.com\n"))
        assertEquals(mapOf("enabled" to false, "txt_url" to "", "m3u_url" to ""), disabled)
        val enabled = Oss.statusInfo(Oss.parseConfig("[oss]\nenabled = 1\nbucket = bkt\nendpoint = https://oss-cn-hangzhou.aliyuncs.com/\nprefix = iptv\n"))
        assertEquals(
            mapOf(
                "enabled" to true,
                "txt_url" to "https://bkt.oss-cn-hangzhou.aliyuncs.com/iptv/result.txt",
                "m3u_url" to "https://bkt.oss-cn-hangzhou.aliyuncs.com/iptv/result.m3u"
            ),
            enabled
        )
    }
}
