package com.iptvapi.core

import java.io.File

/** Test environment: upstream defaults + a temporary data directory. */
object TestEnv {
    val moduleDir: File = File(System.getProperty("user.dir")).canonicalFile
    val rootDir: File = File(moduleDir, "../..").canonicalFile

    fun init(userIni: String? = null): File {
        val base = createTempDir("iptv-test")
        val bundled = File(base, "_bundled").apply { mkdirs() }
        val paths = AppPaths(base, bundled)
        Env.paths = paths
        // The app installs the bundled config before its first run; do the same for the alias table.
        paths.configDir.mkdirs()
        File(rootDir, "config/alias.txt").copyTo(paths.config("alias.txt"), overwrite = true)
        val defaults = File(rootDir, "config/config.ini").readText(Charsets.UTF_8)
        Env.config = Config.load(defaults, userIni, emptyMap(), ResourceInfo(4.0, 4.0), { "192.168.1.10" })
        val zh = Json.parseObject(File(rootDir, "locales/zh_CN.json").readText(Charsets.UTF_8))
        Env.i18n = I18n(zh, zh)
        Env.t2s = T2S(
            File(moduleDir, "src/main/assets/t2s/TSPhrases.txt").readText(Charsets.UTF_8),
            File(moduleDir, "src/main/assets/t2s/TSCharacters.txt").readText(Charsets.UTF_8)
        )
        ChannelBuilder.ipChecker = IpChecker(File(rootDir, "utils/ip_checker/data/qqwry.ipdb"))
        return base
    }

    fun resource(name: String): String = File(moduleDir, "src/test/resources/$name").readText(Charsets.UTF_8)

    fun resourceFile(name: String): File = File(moduleDir, "src/test/resources/$name")

    fun item(url: String, origin: String = "subscribe", ipvType: String = "ipv4"): ChannelData {
        val item = ChannelData()
        item.url = url
        item.host = Urls.host(url)
        item.origin = origin
        item.ipvType = ipvType
        item.id = Ids.stableResultId(url, null)
        item.extraInfo = Env.originMap()[origin] ?: ""
        return item
    }
}
