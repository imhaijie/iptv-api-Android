package com.iptvapi.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ToolsTest {
    @Before
    fun setUp() {
        TestEnv.init()
    }

    @Test
    fun formatNameMatchesOpenccReference() {
        val vectors = Json.parse(TestEnv.resource("t2s_vectors.json")) as List<*>
        for (entry in vectors) {
            @Suppress("UNCHECKED_CAST")
            val map = entry as Map<String, Any?>
            assertEquals("format_name('${map["in"]}')", map["format"], Names.format(map["in"].toString()))
        }
    }

    @Test
    fun stableResultIdIsDeterministic() {
        val a = Ids.stableResultId("http://a/x", mapOf("User-Agent" to "UA"))
        val b = Ids.stableResultId("http://a/x", mapOf("user-agent" to "UA"))
        val c = Ids.stableResultId("http://a/y", null)
        assertEquals(a, b)
        assertEquals(24, a.length)
        assertNotEquals(a, c)
    }

    @Test
    fun urlJoinResolvesLikeUrljoin() {
        assertEquals("http://a/b/seg.ts", Urls.join("http://a/b/c.m3u8", "seg.ts"))
        assertEquals("http://a/x.ts", Urls.join("http://a/b/c.m3u8", "../x.ts"))
        assertEquals("http://a/root.ts", Urls.join("http://a/b/c.m3u8", "/root.ts"))
        assertEquals("http://cdn/x.ts", Urls.join("http://a/b/c.m3u8", "//cdn/x.ts"))
        assertEquals("https://other/p.m3u8", Urls.join("http://a/b/c.m3u8", "https://other/p.m3u8"))
        assertEquals("http://a/p/q/z.ts", Urls.join("http://a/p/q/", "z.ts"))
        assertEquals("http://a/b/c.m3u8?x=1", Urls.join("http://a/b/c.m3u8", "?x=1"))
    }

    @Test
    fun quoteKeepsUrlSyntax() {
        assertEquals("http://a/b%20c.m3u8?q=%E4%B8%AD", Urls.quote("http://a/b c.m3u8?q=中"))
        assertEquals("http://[2409:1::1]:8080/x", Urls.quote("http://[2409:1::1]:8080/x"))
    }

    @Test
    fun hostExtractionHandlesIpv6LiteralsAndPorts() {
        assertEquals("http://example.com", Urls.host("http://example.com:8080/live/1.m3u8"))
        // `url_host_pattern` keeps the optional scheme when one is present (same as upstream).
        assertEquals("http://[2409:8a20::1]", Urls.host("http://[2409:8a20::1]:9981/a"))
    }

    @Test
    fun headerKeyValuesAreNormalized() {
        val values = getHeadersKeyValue("tvg-id=\"CCTV-1\" tvg-name=\"CCTV1\" group-title=\"央视\" catchup-source=\"http://x\" user-agent=\"UA\"")
        assertEquals("CCTV-1", values["tvgid"])
        assertEquals("CCTV1", values["tvgname"])
        assertEquals("央视", values["grouptitle"])
        assertEquals("http://x", values["catchupsource"])
        assertEquals("UA", values["useragent"])
    }

    @Test
    fun m3uEntriesParseWithHeaders() {
        val content = "#EXTM3U\n" +
            "#EXTINF:-1 tvg-id=\"1\" tvg-name=\"CCTV-1\" tvg-logo=\"http://logo/1.png\" group-title=\"央视\" user-agent=\"UA1\" catchup=\"default\",CCTV-1HD\n" +
            "#EXTVLCOPT:http-user-agent=UA2\nhttp://a/1.m3u8\n" +
            "#EXTINF:-1 group-title=\"央视\",CCTV-2\nhttp://a/2.m3u8\n"
        val items = getNameValue(content, m3u = true, openHeaders = true)
        assertEquals(2, items.size)
        assertEquals("CCTV-1HD", items[0].name)
        assertEquals("http://a/1.m3u8", items[0].value)
        assertEquals("UA2", items[0].headers!!["User-Agent"])
        assertEquals("default", items[0].catchup["catchup"])
        assertEquals("http://logo/1.png", items[0].tvgLogo)
        assertEquals("CCTV-2", items[1].name)
        // Without open_headers an entry that carries header attributes is dropped.
        assertEquals(1, getNameValue(content, m3u = true, openHeaders = false).size)
    }

    @Test
    fun channelNamesNormalizeThroughTheAliasTable() {
        // Regex aliases (re:) and exact aliases from config/alias.txt behave like the Python reader.
        assertEquals("CCTV-1", ChannelBuilder.formatChannelName("CCTV-1 HD"))
        assertEquals("CCTV-1", ChannelBuilder.formatChannelName("CCTV1HD"))
        assertEquals("CCTV-2", ChannelBuilder.formatChannelName("CCTV2[1280*720]"))
        assertEquals("CCTV-3", ChannelBuilder.formatChannelName(" CCTV-03_高清 "))
        // The negative lookahead keeps CCTV-13 (and unknown names) from collapsing into CCTV-1.
        assertNotEquals("CCTV-1", ChannelBuilder.formatChannelName("CCTV-13"))
        assertEquals("某个频道", ChannelBuilder.formatChannelName("某个频道"))
    }

    @Test
    fun txtEntriesParse() {
        val items = getNameValue("CCTV-1,http://a/1\n，broken\nCCTV-2，http://a/2\n", m3u = false, openHeaders = false)
        assertEquals(2, items.size)
        assertEquals("CCTV-1", items[0].name)
        assertEquals("http://a/2", items[1].value)
        assertEquals("CCTV-1" to "http://x", matchNameValue("CCTV-1,http://x", demo = true, checkValue = false))
        assertEquals("CCTV-1" to "", matchNameValue("CCTV-1", demo = true, checkValue = false))
        assertNull(matchNameValue("CCTV-1", demo = false, checkValue = true))
    }

    @Test
    fun timesAndIntervals() {
        assertEquals(listOf(6 to 0, 18 to 30), parseTimes("06:00, 18:30"))
        assertEquals("05:07", formatInterval(307.9))
        assertEquals("1:02:03", formatInterval(3723.0))
    }

    @Test
    fun totalUrlsFollowPreferencesAndLimit() {
        val items = listOf(
            TestEnv.item("http://a/1", "subscribe", "ipv4").apply { speed = 3.0 },
            TestEnv.item("http://a/2", "subscribe", "ipv6").apply { speed = 9.0 },
            TestEnv.item("http://a/3", "local", "ipv4").apply { speed = 1.0 },
            TestEnv.item("http://a/4", "whitelist", "ipv4"),
            TestEnv.item("http://a/5", "subscribe", "ipv4").apply { speed = 8.0; supply = true }
        )
        val selected = Selection.getTotalUrls(items, listOf("ipv4", "ipv6"), listOf("local", "subscribe"), applyLimit = true)
        assertEquals(listOf("http://a/4", "http://a/3", "http://a/1", "http://a/2", "http://a/5"), selected.map { it.url })
        assertEquals(4, Selection.getTotalUrls(items, listOf("ipv4", "ipv6"), listOf("local", "subscribe"), applyLimit = false).count { it.origin != "whitelist" })
        assertEquals(4, Selection.getTotalUrls(items, listOf("ipv4"), emptyList(), applyLimit = false).size)
    }

    @Test
    fun whitelistExactAndKeywordRules() {
        val file = java.io.File.createTempFile("wlist", ".txt").apply {
            writeText("# comment\nhttp://global/1\nCCTV-1,http://cctv1/1\n\n[KEYWORDS]\nCCTV-2,keyword2\ncommon-kw\n")
        }
        val maps = WhitelistMaps.load(file)
        assertTrue(maps.isUrlWhitelisted("http://global/1", "CCTV-9"))
        assertTrue(maps.isUrlWhitelisted("http://cctv1/1", "CCTV-1"))
        assertFalse(maps.isUrlWhitelisted("http://cctv1/1", "CCTV-2"))
        assertTrue(maps.isUrlWhitelisted("http://x/keyword2/y", "CCTV-2"))
        assertFalse(maps.isUrlWhitelisted("http://x/keyword2/y", "CCTV-3"))
        assertTrue(maps.isUrlWhitelisted("http://x/common-kw/y", "any"))
        assertEquals(listOf("http://cctv1/1", "http://global/1"), maps.getWhitelistUrls("CCTV-1"))
        assertEquals(4, maps.totalCount())
    }

    @Test
    fun frozenUrlsBackOff() {
        Frozen.clear()
        val url = "http://frozen/1"
        Frozen.markUrlBad(url)
        Frozen.markUrlBad(url)
        assertFalse(Frozen.isUrlFrozen(url))
        Frozen.markUrlBad(url)
        assertTrue(Frozen.isUrlFrozen(url))
        Frozen.markUrlGood(url)
        assertFalse(Frozen.isUrlFrozen(url))
        Frozen.markUrlBad(url, initial = true)
        assertTrue(Frozen.isUrlFrozen(url))
    }

    @Test
    fun jsonRoundTripKeepsTypes() {
        val value = mapOf("a" to 1L, "b" to listOf("x", 2.5, true, null), "c" to "中文\"quote\"", "d" to Double.POSITIVE_INFINITY)
        val parsed = Json.parse(Json.write(value)) as Map<*, *>
        assertEquals(1L, parsed["a"])
        assertEquals(2.5, (parsed["b"] as List<*>)[1])
        assertEquals("中文\"quote\"", parsed["c"])
        assertEquals(Double.POSITIVE_INFINITY, parsed["d"])
    }
}
