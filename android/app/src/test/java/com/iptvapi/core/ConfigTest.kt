package com.iptvapi.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConfigTest {
    @Test
    fun upstreamDefaultsLoadAndValidate() {
        TestEnv.init()
        val config = Env.config
        assertTrue(config.openUpdate)
        assertEquals(5, config.outputUrlsLimit)
        assertEquals("quick", config.speedTestMode)
        assertEquals(8080, config.servicePort)
        assertEquals(listOf("auto"), config.ipvTypePrefer)
        assertEquals(0.5, config.minSpeed, 0.0)
        assertEquals(mapOf("1280x720" to 0.2, "1920x1080" to 0.5, "3840x2160" to 1.0), config.resolutionSpeedMap)
        assertTrue("unexpected issues: ${config.issues}", config.issues.isEmpty())
    }

    @Test
    fun legacyUrlsLimitOverridesOutputLimit() {
        TestEnv.init(userIni = "[Settings]\nurls_limit = 8\n")
        assertEquals(8, Env.config.outputUrlsLimit)
    }

    @Test
    fun explicitOutputLimitWins() {
        TestEnv.init(userIni = "[Settings]\noutput_urls_limit = 3\nurls_limit = 8\n")
        assertEquals(3, Env.config.outputUrlsLimit)
    }

    @Test
    fun legacySpeedTestSwitchesMigrate() {
        TestEnv.init(userIni = "[Settings]\nopen_speed_test = False\n")
        assertEquals("manual", Env.config.speedTestMode)
        TestEnv.init(userIni = "[Settings]\nopen_full_speed_test = True\n")
        assertEquals("full", Env.config.speedTestMode)
    }

    @Test
    fun userValuesOverrideDefaults() {
        TestEnv.init(userIni = "[Settings]\nspeed_test_mode = full\nmin_speed = 1.25\nipv_type = ipv6\n")
        assertEquals("full", Env.config.speedTestMode)
        assertEquals(1.25, Env.config.minSpeed, 0.0)
        assertEquals("ipv6", Env.config.ipvType)
    }

    @Test
    fun validationReportsProblems() {
        TestEnv.init(userIni = "[Settings]\nno_such_key = 1\nspeed_test_mode = weird\nmin_speed = abc\n")
        val text = Env.config.issues.joinToString("\n")
        assertTrue(text, text.contains("未知配置项"))
        assertTrue(text, text.contains("speed_test_mode"))
        assertTrue(text, text.contains("min_speed"))
    }

    @Test
    fun performanceModesFollowResources() {
        assertEquals("powersave", Performance.settings("auto", 0, ResourceInfo(1.0, 1.0)).resolvedMode)
        assertEquals("fast", Performance.settings("auto", 0, ResourceInfo(8.0, 8.0)).resolvedMode)
        assertEquals("balance", Performance.settings("auto", 0, ResourceInfo(4.0, 4.0)).resolvedMode)
        assertEquals(20, Performance.settings("auto", 20, ResourceInfo(1.0, 1.0)).speedTestConcurrency)
        assertEquals(3, Performance.settings("powersave", 0, ResourceInfo(8.0, 8.0)).speedTestConcurrency)
    }

    @Test
    fun iniParserFollowsConfigparserSemantics() {
        val parsed = Ini.parse("[Settings]\nKey = Value # not a comment\nurl = http://a:8080/x\n; line comment\n# other\n[Other]\nb = 2\n")
        assertEquals("Value # not a comment", parsed["Settings"]!!["key"])
        assertEquals("http://a:8080/x", parsed["Settings"]!!["url"])
        assertEquals("2", parsed["Other"]!!["b"])
        assertFalse(parsed["Settings"]!!.containsKey("line comment"))
    }

    @Test
    fun savedConfigReloads() {
        TestEnv.init()
        Env.config.set("min_speed", "0.75")
        val saved = Env.config.save()
        TestEnv.init(userIni = saved)
        assertEquals(0.75, Env.config.minSpeed, 0.0)
    }
}
