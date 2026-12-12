package com.iptvapi.android

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import com.iptvapi.core.AppPaths
import com.iptvapi.core.ChannelBuilder
import com.iptvapi.core.Config
import com.iptvapi.core.DnsMode
import com.iptvapi.core.Env
import com.iptvapi.core.FileTools
import com.iptvapi.core.Fourk
import com.iptvapi.core.Http
import com.iptvapi.core.I18n
import com.iptvapi.core.IpChecker
import com.iptvapi.core.IptvDns
import com.iptvapi.core.Json
import com.iptvapi.core.Oss
import com.iptvapi.core.Reporter
import com.iptvapi.core.ResourceInfo
import com.iptvapi.core.T2S
import com.iptvapi.core.UpdateSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.File
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.NetworkInterface
import java.util.Locale

/**
 * Application level wiring of the pure engine (upstream `main.py` entry point):
 * installs the bundled defaults, loads config / locales / dictionaries and
 * owns the single [UpdateSource], reporter and HTTP clients.
 */
object Engine {
    const val VERSION = "3.1.0"
    const val PREFS = "iptv_api"
    private const val BUNDLED_VERSION = "bundled_version"

    lateinit var app: Application
        private set
    lateinit var prefs: SharedPreferences
        private set
    lateinit var paths: AppPaths
        private set

    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val sourceHttp = Http(verifySsl = true)
    val speedHttp = Http(verifySsl = false)
    val reporter: Reporter by lazy { Reporter(logFile = paths.logPath, jsonlFile = paths.runtimeJsonlPath) }
    val httpServer: HttpServer by lazy { HttpServer(Env.config.servicePort) }
    val updater: UpdateSource by lazy {
        UpdateSource(scope, reporter, sourceHttp, speedHttp) { Ipv6.check(app) }.also { updater ->
            // iptv-oss post-processing: append the "4K专区" group once the result files
            // have been exported. It never fails the run (all errors are swallowed).
            updater.addAfterRunHook { Fourk.apply(it) }
            // Upload result.txt / result.m3u to Aliyun OSS (config/oss.ini). It runs after
            // the 4K group so the uploaded files already contain it; it never fails the run.
            updater.addAfterRunHook { Oss.upload(it, sourceHttp.client) }
        }
    }

    @Volatile
    private var initialized = false

    /** App specific preferences (kept out of config.ini so the file stays upstream compatible). */
    object Prefs {
        const val IPV6_DNS = "ipv6_dns"           // DnsMode name
        const val IPV6_MODE = "ipv6_mode"         // auto | on | off
        const val KEEP_AWAKE = "keep_awake"        // hold a wake lock while a run is active
        const val BOOT_START = "boot_start"        // start the service after boot
        const val NETWORK = "network"              // auto | ethernet | wifi | cellular
        const val LAN_ACCESS = "lan_access"        // bind the result service to LAN (default: loopback only)
    }

    @Synchronized
    fun init(context: Context) {
        if (initialized) return
        app = context.applicationContext as Application
        prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        paths = AppPaths(File(app.filesDir, "iptv-api"), File(app.filesDir, "iptv-api/_bundled"))
        installBundled()
        reloadConfig()
        IptvDns.mode = dnsMode()
        initialized = true
    }

    val ready: Boolean get() = initialized

    fun dnsMode(): DnsMode = DnsMode.fromName(prefs.getString(Prefs.IPV6_DNS, "system"))

    /** Copy bundled defaults; user owned `config/` files are never overwritten. */
    private fun installBundled() {
        val versionCode = runCatching { app.packageManager.getPackageInfo(app.packageName, 0).versionCode }.getOrDefault(0)
        val refresh = prefs.getInt(BUNDLED_VERSION, -1) != versionCode
        paths.baseDir.mkdirs()
        paths.outputDir.mkdirs()
        copyAssets("config", paths.configDir, overwrite = false)
        if (refresh) {
            // Pristine defaults; the editable copy lives in `config/config.ini`.
            copyAssets("config/config.ini", File(paths.bundledDir, "config.ini"), overwrite = true)
            copyAssets("locales", File(paths.bundledDir, "locales"), overwrite = true)
            copyAssets("t2s", File(paths.bundledDir, "t2s"), overwrite = true)
            copyAssets("dashboard.html", File(paths.bundledDir, "dashboard.html"), overwrite = true)
            copyAssets("version.json", File(paths.bundledDir, "version.json"), overwrite = true)
            prefs.edit().putInt(BUNDLED_VERSION, versionCode).apply()
        }
        val ipdb = File(paths.bundledDir, "ipdb/qqwry.ipdb")
        if (!ipdb.isFile) {
            scope.launch(Dispatchers.IO) { copyAssets("ipdb", File(paths.bundledDir, "ipdb"), overwrite = false) }
        }
    }

    /** Copy an asset file or directory tree to [target], keeping sub directories. */
    private fun copyAssets(assetPath: String, target: File, overwrite: Boolean) {
        runCatching {
            val assets = app.assets
            val names = assets.list(assetPath) ?: arrayOf()
            if (names.isEmpty()) {
                if (overwrite || !target.isFile) {
                    target.parentFile?.mkdirs()
                    assets.open(assetPath).use { input -> target.outputStream().use { input.copyTo(it) } }
                }
                return
            }
            for (name in names) copyAssets("$assetPath/$name", File(target, name), overwrite)
        }
    }

    fun reloadConfig() {
        val defaults = FileTools.readText(File(paths.bundledDir, "config.ini")) ?: ""
        val userConfig = FileTools.readText(paths.config("config.ini")) ?: ""
        val extra = FileTools.readText(paths.config("user_config.ini"))
        val am = app.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val memoryInfo = ActivityManager.MemoryInfo()
        am.getMemoryInfo(memoryInfo)
        val resources = ResourceInfo(
            Runtime.getRuntime().availableProcessors().toDouble(),
            (memoryInfo.totalMem / (1024.0 * 1024.0 * 1024.0)).coerceAtLeast(0.5)
        )
        val config = Config.load(defaults, userConfig, emptyMap(), resources, { publicHost() }, extra)
        Env.config = config
        Env.paths = paths
        val zh = Json.parseObject(FileTools.readText(File(paths.bundledDir, "locales/zh_CN.json")) ?: "")
        val en = Json.parseObject(FileTools.readText(File(paths.bundledDir, "locales/en.json")) ?: "")
        Env.i18n = I18n(zh, zh)
        Env.i18n.setLanguage(config.language, if (config.language == "en") en else zh)
        Env.t2s = T2S(
            FileTools.readText(File(paths.bundledDir, "t2s/TSPhrases.txt")) ?: "",
            FileTools.readText(File(paths.bundledDir, "t2s/TSCharacters.txt")) ?: ""
        )
        ChannelBuilder.ipChecker = IpChecker(File(paths.bundledDir, "ipdb/qqwry.ipdb"))
    }

    /** Host used in generated links: the LAN IP only when LAN access is enabled. */
    fun publicHost(): String? = if (prefs.getBoolean(Prefs.LAN_ACCESS, false)) localIpv4() ?: "127.0.0.1" else "127.0.0.1"

    /** First usable site-local IPv4 address (replaces upstream's primary IPv4 detection). */
    fun localIpv4(): String? {
        return runCatching {
            var fallback: String? = null
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
            for (iface in interfaces) {
                if (iface.isLoopback || !iface.isUp) continue
                for (addr in iface.inetAddresses) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val name = iface.name.lowercase(Locale.ROOT)
                        if (name.startsWith("wlan") || name.startsWith("eth") || name.startsWith("ap")) return addr.hostAddress
                        if (fallback == null) fallback = addr.hostAddress
                    }
                }
            }
            fallback
        }.getOrNull()
    }

    /**
     * Persist one setting in `config/config.ini` (comments are preserved). The
     * key is appended to `[Settings]` when it is not present yet.
     */
    fun setConfigValue(key: String, value: String): Boolean {
        val file = paths.config("config.ini")
        val text = FileTools.readText(file) ?: FileTools.readText(File(paths.bundledDir, "config.ini")) ?: return false
        val regex = Regex("^\\s*${Regex.escape(key)}\\s*=.*$", RegexOption.IGNORE_CASE)
        val lines = text.lines().toMutableList()
        var replaced = false
        for (i in lines.indices) {
            val trimmed = lines[i].trim()
            if (trimmed.startsWith("#") || trimmed.startsWith(";")) continue
            if (regex.matches(lines[i])) {
                lines[i] = "$key = $value"
                replaced = true
                break
            }
        }
        if (!replaced) {
            var settingsIndex = lines.indexOfFirst { it.trim().equals("[Settings]", ignoreCase = true) }
            if (settingsIndex < 0) {
                lines.add(0, "[Settings]")
                settingsIndex = 0
            }
            lines.add(settingsIndex + 1, "$key = $value")
        }
        file.writeText(lines.joinToString("\n"), Charsets.UTF_8)
        reloadConfig()
        return true
    }

    fun shutdown() {
        scope.cancel()
    }
}

/**
 * IPv6 capability detection. It is purely local (no outbound request): a
 * network counts as IPv6 capable when Android reports a global IPv6 address on
 * the active network. `ipv6_support = True` in config.ini or the IPv6 mode
 * preference can force the result on / off.
 */
object Ipv6 {
    suspend fun check(context: Context): Boolean {
        when (Engine.prefs.getString(Engine.Prefs.IPV6_MODE, "auto") ?: "auto") {
            "on" -> return true
            "off" -> return false
        }
        return hasGlobalIpv6(context)
    }

    /** True when an active network has a global (non link-local) IPv6 address. */
    fun hasGlobalIpv6(context: Context): Boolean {
        return runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
            val network = cm.activeNetwork ?: return false
            val props = cm.getLinkProperties(network) ?: return false
            props.linkAddresses.any {
                it.address is Inet6Address && !it.address.isLinkLocalAddress && !it.address.isLoopbackAddress
            }
        }.getOrDefault(false)
    }
}
