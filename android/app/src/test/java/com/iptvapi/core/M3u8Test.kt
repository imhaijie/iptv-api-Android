package com.iptvapi.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File

class M3u8Test {
    private val media = "#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:10\n#EXTINF:9.6,\nseg-1.ts\n#EXTINF:9.6,\nseg-2.ts\n" +
        "#EXTINF:9.6,\n../seg/3.ts?token=a%20b\n#EXT-X-ENDLIST\n"
    private val master = "#EXTM3U\n#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID=\"aud\",NAME=\"a\",URI=\"a.m3u8\"\n" +
        "#EXT-X-STREAM-INF:BANDWIDTH=1280000,RESOLUTION=640x360,FRAME-RATE=25.000,CODECS=\"avc1\"\nlow.m3u8\n" +
        "#EXT-X-STREAM-INF:BANDWIDTH=5000000,RESOLUTION=1920x1080,FRAME-RATE=50.0\nhi/chunklist.m3u8\n"
    private val live = "#EXTM3U\n#EXT-X-TARGETDURATION:6\n#EXT-X-MEDIA-SEQUENCE:2680\n#EXTINF:5.22,\nck-2680.ts\n#EXTINF:5.22,\nck-2681.ts\n"
    private val ad = "#EXTM3U\n#EXT-X-TARGETDURATION:5\n#EXTINF:5.0,\nhttp://cdn.example.com/ad/clip1.ts\n#EXTINF:5.0,\n" +
        "http://cdn.example.com/ad/clip2.ts\n#EXT-X-ENDLIST\n"

    @Before
    fun setUp() {
        TestEnv.init()
    }

    @Test
    fun parsesLikeTheM3u8Library() {
        val vectors = Json.parse(TestEnv.resource("m3u8_vectors.json")) as List<*>
        val contents = mapOf("media" to media, "master" to master, "live" to live)
        for (entry in vectors) {
            @Suppress("UNCHECKED_CAST")
            val vector = entry as Map<String, Any?>
            val content = contents[vector["name"]] ?: continue
            val playlist = M3u8.loads(content)
            assertEquals("${vector["name"]}: is_endlist", vector["is_endlist"], playlist.isEndList)
            @Suppress("UNCHECKED_CAST")
            val expectedPlaylists = vector["playlists"] as List<Map<String, Any?>>
            assertEquals(expectedPlaylists.size, playlist.playlists.size)
            for (i in expectedPlaylists.indices) {
                val expected = expectedPlaylists[i]
                assertEquals(expected["uri"], playlist.playlists[i].uri)
                assertEquals((expected["bandwidth"] as Number).toLong(), playlist.playlists[i].bandwidth)
                assertEquals((expected["resolution"] as? List<*>)?.map { (it as Number).toInt() }, playlist.playlists[i].resolution?.let { listOf(it.first, it.second) })
                assertEquals(expected["frame_rate"], playlist.playlists[i].frameRate)
            }
            @Suppress("UNCHECKED_CAST")
            val expectedSegments = vector["segments"] as List<Map<String, Any?>>
            assertEquals(expectedSegments.map { it["uri"] }, playlist.segments.map { it.uri })
            assertEquals(expectedSegments.map { it["duration"] }, playlist.segments.map { it.duration })
        }
    }

    @Test
    fun adFilterMatchesUpstreamRules() {
        assertTrue(SpeedConstants.isAdPlaylist(M3u8.loads(ad), "http://x/a.m3u8"))
        assertTrue(SpeedConstants.isAdPlaylist(M3u8.loads(media), "http://x/a.m3u8")) // short ENDLIST loop
        assertTrue(!SpeedConstants.isAdPlaylist(M3u8.loads(live), "http://x/a.m3u8"))
        assertTrue(!SpeedConstants.isAdPlaylist(M3u8.loads(master), "http://x/a.m3u8"))
    }

    @Test
    fun segmentSamplingSkipsTheNewestSegment() {
        val urls = listOf("a", "b", "c", "d")
        assertEquals(listOf("b", "c"), Speed.sampleSegments(urls, 2))
        assertEquals(listOf("a"), Speed.sampleSegments(listOf("a", "b"), 2))
        assertEquals(listOf("a"), Speed.sampleSegments(listOf("a"), 2))
    }
}

class QualityTest {
    @Before
    fun setUp() {
        TestEnv.init()
    }

    private fun measured(speed: Double, delay: Double, resolution: String? = "1920x1080") =
        TestEnv.item("http://q/1").apply {
            this.speed = speed
            this.delay = delay
            this.resolution = resolution
        }

    @Test
    fun rejectsUnreachableAndFilteredResults() {
        assertEquals("unreachable", Quality.channelResultRejection(measured(1.0, -1.0)))
        assertEquals("unreachable", Quality.channelResultRejection(TestEnv.item("http://q/1")))
        assertEquals("filtered_speed", Quality.channelResultRejection(measured(0.4, 50.0)))
        assertEquals("filtered_resolution", Quality.channelResultRejection(measured(2.0, 50.0, "640x360")))
        assertNull(Quality.channelResultRejection(measured(0.6, 50.0)))
        assertNull(Quality.channelResultRejection(measured(0.6, 50.0, "1280x720")))
        assertNull(Quality.channelResultRejection(measured(1.2, 50.0, "3840x2160")))
        assertEquals("filtered_speed", Quality.channelResultRejection(measured(0.9, 50.0, "3840x2160")))
        assertNull(Quality.channelResultRejection(TestEnv.item("http://q/1", "whitelist"), retainSpecial = true))
    }

    @Test
    fun supplyModeKeepsLowSpeedResults() {
        Env.config.set("open_supply", "True")
        assertNull(Quality.channelResultRejection(measured(0.1, 50.0, "640x360")))
    }

    @Test
    fun sortOrdersBySpeedAndKeepsIpv6WithoutSupport() {
        val items = listOf(
            measured(1.0, 40.0),
            measured(3.0, 90.0),
            measured(0.2, 5.0),
            TestEnv.item("http://q/v6", ipvType = "ipv6").apply { speed = 0.0; delay = -1.0 }
        )
        val sorted = Speed.getSortResult(items, ipv6Support = true)
        assertEquals(listOf("http://q/1", "http://q/1"), sorted.map { it.url })
        assertEquals(3.0, sorted[0].speed!!, 0.0)
        val sortedNoV6 = Speed.getSortResult(items, ipv6Support = false)
        assertEquals(3, sortedNoV6.size)
        assertEquals(Double.POSITIVE_INFINITY, sortedNoV6[0].speed!!, 0.0)
        assertEquals("1920x1080", sortedNoV6[0].resolution)
        Speed.clearCache()
    }

    @Test
    fun speedStatusLabels() {
        val item = TestEnv.item("http://q/1").apply { speed = 1.0; delay = 20.0 }
        assertEquals("valid", SpeedTest.getSpeedTestStatus(item, true))
        item.testStatus = "timeout"
        assertEquals("timeout", SpeedTest.getSpeedTestStatus(item, false))
        item.testStatus = "measured"
        // Like upstream: an explicit test status wins whenever delay/speed are unusable.
        assertEquals("measured", SpeedTest.getSpeedTestStatus(item, false))
        item.testStatus = null
        item.delay = -1.0
        assertEquals("unreachable", SpeedTest.getSpeedTestStatus(item, false))
        item.speed = 0.3
        assertEquals("unreachable", SpeedTest.getSpeedTestStatus(item, false))
        item.delay = 20.0
        assertEquals("filtered_speed", SpeedTest.getSpeedTestStatus(item, false))
    }
}

class IpDbTest {
    @Test
    fun lookupsMatchThePythonIpdbReader() {
        val db = IpDbReader(File(TestEnv.rootDir, "utils/ip_checker/data/qqwry.ipdb"))
        val vectors = Json.parse(TestEnv.resource("ipdb_vectors.json")) as List<*>
        var checked = 0
        for (entry in vectors) {
            @Suppress("UNCHECKED_CAST")
            val vector = entry as Map<String, Any?>
            if (vector.containsKey("error")) continue
            val raw = db.find(vector["ip"].toString())
            val result = db.findMap(vector["ip"].toString())
            val location = listOfNotNull(
                result?.get("country_name")?.takeIf { it.isNotEmpty() },
                result?.get("region_name")?.takeIf { it.isNotEmpty() },
                result?.get("city_name")?.takeIf { it.isNotEmpty() }
            ).joinToString("-")
            assertEquals("ip ${vector["ip"]} raw=$raw", vector["location"], location)
            assertEquals("ip ${vector["ip"]} raw=$raw", vector["isp"], result?.get("isp_domain"))
            checked++
        }
        assertEquals(204, checked)
        assertNull(db.findMap("2409:8a20::1"))
        db.close()
    }
}

class MediaProbeTest {
    private val fixture = TestEnv.resourceFile("media/bipbop_1080p.ts")

    @Test
    fun garbageIsRejected() {
        assertNull(MediaProbe.probe(ByteArray(4096) { 7 }))
        assertNull(MediaProbe.probe(ByteArray(10)))
    }

    @Test
    fun realTransportStreamYieldsResolutionAndCodecs() {
        assumeTrue("fixture not downloaded", fixture.isFile)
        val info = MediaProbe.probe(fixture.readBytes())
        println("probe: $info")
        assertEquals("1920x1080", info?.resolution)
        assertEquals("h264", info?.videoCodec)
        assertEquals("aac", info?.audioCodec)
        assertTrue("fps=${info?.fps}", (info?.fps ?: 0.0) > 1.0)
    }
}
