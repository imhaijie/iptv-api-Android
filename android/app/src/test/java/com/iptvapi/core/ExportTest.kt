package com.iptvapi.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class FourkTest {
    private lateinit var txt: java.io.File
    private lateinit var m3u: java.io.File

    @Before
    fun setUp() {
        TestEnv.init()
        // Fourk.apply() operates on the configured result files.
        txt = Env.paths.resolve(Env.config.finalFile).apply { parentFile!!.mkdirs() }
        m3u = java.io.File(txt.parentFile, "result.m3u")
        txt.writeText(
            "央视,#genre#\nCCTV-1,http://a/1080\nCCTV-4K,http://a/4k\n\n港澳,#genre#\nCCTV-4K,http://b/4k2\n", Charsets.UTF_8
        )
        m3u.writeText(
            "#EXTM3U\n#EXTINF:-1 tvg-id=\"CCTV-1\" group-title=\"央视\",CCTV-1\nhttp://a/1080\n" +
                "#EXTINF:-1 tvg-id=\"CCTV-4K\" group-title=\"央视\",CCTV-4K\nhttp://a/4k\n" +
                "#EXTINF:-1 tvg-id=\"CCTV-4K\" group-title=\"港澳\",CCTV-4K\nhttp://b/4k2\n", Charsets.UTF_8
        )
    }

    private fun writeResults(entries: List<Triple<String, String, String>>) {
        val lines = entries.joinToString("\n") { (name, url, resolution) ->
            Json.write(mapOf("event" to "speed_test.valid_result", "name" to name, "url" to url, "resolution" to resolution))
        }
        Env.paths.resultJsonlPath.parentFile?.mkdirs()
        Env.paths.resultJsonlPath.writeText(lines + "\n", Charsets.UTF_8)
    }

    @Test
    fun appends4kGroupIdempotently() {
        writeResults(listOf(Triple("CCTV-4K", "http://a/4k", "3840x2160"), Triple("CCTV-4K", "http://b/4k2", "4096x2160"), Triple("CCTV-1", "http://a/1080", "1920x1080"), Triple("X", "http://gone/4k", "3840x2160")))
        // The count is the number of 4K results found (before the presence check below).
        assertEquals(mapOf("status" to "ok", "count" to 3), Fourk.apply(null))
        val text = txt.readText()
        assertTrue(text, text.endsWith("4K专区,#genre#\nCCTV-4K,http://a/4k\nCCTV-4K,http://b/4k2\n"))
        assertEquals(1, Regex("4K专区,#genre#").findAll(text).count())
        val m3uText = m3u.readText()
        assertTrue(m3uText.contains("group-title=\"4K专区\",CCTV-4K\nhttp://a/4k\n"))
        // One entry per 4K interface present in the result.
        assertEquals(2, Regex("group-title=\"4K专区\"").findAll(m3uText).count())
        assertTrue(m3uText.startsWith("#EXTM3U\n"))
        // Second run: the old group is stripped and rebuilt, never duplicated.
        assertEquals(mapOf("status" to "ok", "count" to 3), Fourk.apply(null))
        assertEquals(1, Regex("4K专区,#genre#").findAll(txt.readText()).count())
        assertEquals(2, Regex("group-title=\"4K专区\"").findAll(m3u.readText()).count())
    }

    @Test
    fun no4kMeansNoGroup() {
        writeResults(listOf(Triple("CCTV-1", "http://a/1080", "1920x1080")))
        assertEquals(mapOf("status" to "no_4k"), Fourk.apply(null))
        assertFalse(txt.readText().contains("4K专区"))
    }

    @Test
    fun onlyUrlsPresentInTheResultAreAdded() {
        writeResults(listOf(Triple("Gone", "http://gone/4k", "3840x2160")))
        assertEquals(mapOf("status" to "ok", "count" to 1), Fourk.apply(null))
        assertFalse(txt.readText().contains("http://gone/4k"))
    }

    @Test
    fun resolutionDetection() {
        assertTrue(Fourk.is4k("3840x2160"))
        assertTrue(Fourk.is4k("4096X2160"))
        assertFalse(Fourk.is4k("1920x1080"))
        assertFalse(Fourk.is4k(null))
    }
}

class ExportTest {
    @Before
    fun setUp() {
        TestEnv.init()
    }

    @Test
    fun writesTxtAndM3uVariants() {
        val paths = Env.paths
        val data = newCategoryData()
        val channels = LinkedHashMap<String, MutableList<ChannelData>>()
        channels["CCTV-1"] = ArrayList(
            listOf(
                TestEnv.item("http://a/1", "subscribe").apply { speed = 2.0; delay = 30.0; resolution = "1920x1080" },
                TestEnv.item("http://a/w", "whitelist").apply { speed = 0.0; delay = -1.0 }
            )
        )
        channels["空频道"] = ArrayList()
        data["央视"] = channels
        SpeedTest.writeChannelToFile(data, ipv6 = true, firstChannelName = "CCTV-1", isLast = true)
        val txt = paths.resolve(Env.config.finalFile).readText()
        assertTrue(txt, txt.contains("央视,#genre#"))
        // Whitelist interfaces always come first, even when they were not measurable.
        val lines = txt.lines().filter { it.startsWith("CCTV-1,http://a/") }
        assertEquals("CCTV-1,http://a/w", lines[0])
        assertEquals("CCTV-1,http://a/1", lines[1])
        assertTrue(paths.ipv4ResultPath.isFile)
        assertTrue(paths.ipv6ResultPath.isFile)
        val m3u = java.io.File(paths.resolve(Env.config.finalFile).parentFile, "result.m3u").readText()
        assertTrue(m3u.startsWith("#EXTM3U x-tvg-url=\"http://192.168.1.10:8080/epg/epg.gz\"\n"))
        assertTrue(m3u.contains("#EXTINF:-1 tvg-id=\"CCTV-1\" tvg-name=\"CCTV-1\" tvg-logo=\"https://www.xn--rgv465a.top/tvlogo/CCTV-1.png\" group-title=\"央视\",CCTV-1\n"))
        assertTrue(m3u.contains("http://a/1\n"))
        // Unchanged content is not rewritten (signature cache).
        val before = paths.resolve(Env.config.finalFile).lastModified()
        SpeedTest.writeChannelToFile(data, ipv6 = true, firstChannelName = "CCTV-1", isLast = true)
        assertEquals(before, paths.resolve(Env.config.finalFile).lastModified())
    }

    @Test
    fun m3uCarriesHeadersAndCatchup() {
        val paths = Env.paths
        val data = newCategoryData()
        val channels = LinkedHashMap<String, MutableList<ChannelData>>()
        channels["CCTV-5"] = ArrayList(
            listOf(
                TestEnv.item("http://a/5", "subscribe").apply {
                    speed = 1.0; delay = 10.0; headers = mapOf("User-Agent" to "MyUA"); catchup = mapOf("catchup" to "default", "catchup-source" to "append")
                }
            )
        )
        data["央视"] = channels
        SpeedTest.writeChannelToFile(data, ipv6 = false, isLast = true)
        val m3u = java.io.File(paths.resolve(Env.config.finalFile).parentFile, "result.m3u").readText()
        assertTrue(m3u, m3u.contains("catchup=\"default\" catchup-source=\"append\",CCTV-5\n#EXTVLCOPT:http-user-agent=MyUA\nhttp://a/5\n"))
    }

    @Test
    fun channelStatisticMatchesUpstreamShape() {
        val values = listOf(
            TestEnv.item("http://a/1").apply { speed = 2.0; delay = 30.0; ipvType = "ipv4"; resolution = "1920x1080" },
            TestEnv.item("http://a/2").apply { speed = 0.1; delay = 80.0; ipvType = "ipv6" },
            TestEnv.item("http://a/3").apply { speed = 0.0; delay = -1.0; ipvType = "ipv4" }
        )
        val record = SpeedTest.buildChannelStatistic("央视", "CCTV-1", values)
        assertEquals(3, record["tested"])
        assertEquals(1, record["valid"])
        assertEquals(33.33, record["valid_percent"])
        assertEquals(1, record["ipv6"])
        assertEquals(30L.toDouble(), (record["min_delay_ms"] as Number).toDouble(), 0.0)
        assertEquals("1920x1080", record["max_resolution"])
        assertEquals(2.0, (record["avg_valid_speed_mib_s"] as Number).toDouble(), 0.0)
    }

    @Test
    fun subscribeEntriesAndAutoDisable() {
        val file = java.io.File.createTempFile("subscribe", ".txt").apply {
            writeText(
                "# comment\nhttps://example.com/a.m3u UA=\"First UA\"\nhttps://example.com/b.txt\n\n[WHITELIST]\nhttps://example.com/w.m3u\n" +
                    "https://example.com/a.m3u UA=\"First UA\"\n"
            )
        }
        val (whitelist, default) = FileTools.getSubscribeEntries(file)
        assertEquals(listOf("https://example.com/w.m3u", "https://example.com/a.m3u"), whitelist.map { it.url })
        assertEquals(listOf("https://example.com/a.m3u", "https://example.com/b.txt"), default.map { it.url })
        assertEquals("First UA", default[0].headers["User-Agent"])

        val (disabled, active) = FileTools.disableUrlsInFile(file, setOf("https://example.com/b.txt", "https://example.com/w.m3u"))
        assertEquals(2, disabled)
        assertEquals(2, active)
        val text = file.readText()
        assertTrue(text.contains("# https://example.com/b.txt"))
        assertTrue(text.contains("# https://example.com/w.m3u"))
        assertTrue(text.contains("https://example.com/a.m3u UA=\"First UA\""))
        assertEquals(2, FileTools.countDisabledUrls(file))
    }
}
