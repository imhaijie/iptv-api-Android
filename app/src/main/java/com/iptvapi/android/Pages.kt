package com.iptvapi.android

import android.app.AlertDialog
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Switch
import com.iptvapi.core.ChannelData
import com.iptvapi.core.Env
import com.iptvapi.core.IptvDns
import com.iptvapi.core.Json
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/** A single channel row / detail is shared by the channels page. */
class ChannelRow(val category: String, val name: String, val items: List<ChannelData>)

/** Reads the latest result snapshot (candidates / measurements / selection). */
object Snapshot {
    data class Data(val selected: Map<String, Map<String, List<ChannelData>>>, val updatedAt: Long)

    fun load(): Data {
        val text = com.iptvapi.core.FileTools.readText(Engine.paths.channelResultsPath) ?: return Data(emptyMap(), 0)
        val root = runCatching { Json.parseObject(text) }.getOrDefault(emptyMap())
        @Suppress("UNCHECKED_CAST")
        val selectedList = root["selected"] as? List<Map<String, Any?>> ?: emptyList()
        val selected = LinkedHashMap<String, LinkedHashMap<String, List<ChannelData>>>()
        for (category in selectedList) {
            val cate = category["category"]?.toString() ?: continue
            val channels = selected.getOrPut(cate) { LinkedHashMap() }
            @Suppress("UNCHECKED_CAST")
            for ((name, items) in (category["channels"] as? Map<String, Any?>) ?: emptyMap()) {
                channels[name] = (items as? List<Map<String, Any?>> ?: emptyList()).map { ChannelData.fromJson(it) }
            }
        }
        return Data(selected, (root["updated_at"] as? Number)?.toLong() ?: 0L)
    }
}

fun MainActivity.buildChannels(): View {
    val column = ui.column()
    val data = Snapshot.load()
    val categories = data.selected.keys.toList()
    var currentCategory = categories.firstOrNull() ?: ""
    val list = ui.column()

    fun renderList() {
        list.removeAllViews()
        val channels = data.selected[currentCategory] ?: emptyMap()
        if (channels.isEmpty()) {
            list.addView(ui.text(getString(R.string.channels_empty), 13f, 0xFF8A98A8.toInt()))
            return
        }
        for ((name, items) in channels) {
            val best = items.mapNotNull { it.speed }.filter { it.isFinite() }.maxOrNull()
            val resolution = items.mapNotNull { it.resolution }.maxByOrNull { com.iptvapi.core.getResolutionValue(it) } ?: "—"
            val line = String.format(
                java.util.Locale.US, "%s   %d   %s   %s", name, items.size,
                best?.let { String.format(java.util.Locale.US, "%.2fM", it) } ?: "—", resolution
            )
            list.addView(ui.button(line) { _ -> showChannelResults(ChannelRow(currentCategory, name, items)) })
        }
    }

    val tabs = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; isHorizontalScrollBarEnabled = true }
    val scroll = android.widget.HorizontalScrollView(this).apply { addView(tabs) }
    val categoryButtons = ArrayList<android.widget.Button>()
    for (category in categories) {
        val button = ui.button(category) { _ ->
            currentCategory = category
            categoryButtons.forEachIndexed { i, b -> b.isSelected = i == categories.indexOf(category) }
            renderList()
        }
        categoryButtons.add(button)
        tabs.addView(button, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = ui.dp(6) })
    }
    column.addView(ui.section(getString(R.string.channels_title)))
    column.addView(scroll)
    column.addView(ui.card(list))
    renderList()
    return ui.scroll(column)
}

private fun MainActivity.showChannelResults(row: ChannelRow) {
    val column = ui.column()
    column.addView(ui.button(getString(R.string.action_retest)) { _ ->
        Engine.scope.launch { Engine.updater.retestChannel(row.category, row.name) }
    })
    for (item in row.items) {
        column.addView(ui.row().apply {
            val info = buildString {
                append(item.speed?.takeIf { it.isFinite() }?.let { String.format(java.util.Locale.US, "%.2fM ", it) } ?: "")
                append(item.resolution ?: "")
                append(if (item.ipvType != null) " ${item.ipvType}" else "")
                append(" ${item.origin}")
            }
            addView(ui.column().apply {
                addView(ui.text(info.trim(), 12f, 0xFF8A98A8.toInt()))
                addView(ui.text(item.url, 11f, 0xFFEEF4FA.toInt()).apply { maxLines = 2 })
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(ui.button(getString(R.string.action_copy)) { _ -> copy(item.url) })
        })
    }
    val scroll = ui.scroll(column)
    AlertDialog.Builder(this)
        .setTitle(getString(R.string.channel_results_title, row.name))
        .setView(scroll)
        .setPositiveButton(R.string.action_close, null)
        .show()
}

fun MainActivity.buildSources(): View {
    val column = ui.column()
    column.addView(ui.section(getString(R.string.sources_hint)))
    val files = listOf(
        "config/subscribe.txt" to "订阅源列表",
        "config/epg.txt" to "EPG 源列表",
        "config/local.txt" to "本地源列表",
        "config/demo.txt" to "频道模板（demo.txt）",
        "config/alias.txt" to "频道别名",
        "config/whitelist.txt" to "接口白名单",
        "config/blacklist.txt" to "接口黑名单",
        "config/config.ini" to "配置文件 config.ini",
        "config/oss.ini" to "OSS 上传配置"
    )
    for ((path, title) in files) {
        val file = Engine.paths.resolve(path)
        val fallback = java.io.File(Engine.paths.bundledDir, path)
        column.addView(ui.button("$title  ($path)") { _ -> editFile(file, fallback) })
    }
    // The reset / default content comes from the bundled assets.
    for ((path, _) in files) {
        val fallback = java.io.File(Engine.paths.bundledDir, path)
        if (!fallback.isFile && path.startsWith("config/")) {
            runCatching {
                fallback.parentFile?.mkdirs()
                assets.open(path).use { input -> fallback.outputStream().use { input.copyTo(it) } }
            }
        }
    }
    return ui.scroll(column)
}

private class SettingRow(
    val key: String,
    val zh: String,
    val en: String,
    val kind: String,
    val options: List<Pair<String, String>> = emptyList(),
    val default: String = ""
)

/**
 * Settings page: every upstream config.ini switch that matters, plus the
 * Android specific preferences. Changes are written straight to
 * config/config.ini (comments preserved) and reloaded immediately.
 */
fun MainActivity.buildSettings(): View {
    val config = Env.config
    val column = ui.column()
    val english = resources.configuration.locales[0].language.equals("en", ignoreCase = true)
    val label = { row: SettingRow -> if (english) row.en else row.zh }
    val prefs = Engine.prefs

    fun title(res: Int) = column.addView(ui.section(getString(res)))

    fun addRow(row: SettingRow) {
        val layout = ui.row()
        layout.addView(ui.text(label(row), 13f, 0xFFEEF4FA.toInt()), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        when (row.kind) {
            "bool" -> {
                val current = config.raw(row.key, row.default).trim().lowercase() in setOf("true", "1", "yes", "on")
                val toggle = Switch(this).apply {
                    isChecked = current
                    setOnCheckedChangeListener { _, checked -> Engine.setConfigValue(row.key, if (checked) "True" else "False") }
                }
                layout.addView(toggle)
            }
            else -> {
                val current = config.raw(row.key, row.default)
                val display = row.options.firstOrNull { it.first.equals(current, ignoreCase = true) }?.let { (value, name) -> if (english) value else name } ?: current.ifEmpty { "—" }
                val button = ui.button(display) { view ->
                    if (row.kind == "choice") {
                        val values = row.options.map { it.first }
                        val index = values.indexOfFirst { it.equals(current, ignoreCase = true) }
                        val next = values[(index + 1) % values.size]
                        Engine.setConfigValue(row.key, next)
                        (view as? android.widget.Button)?.text = row.options.first { it.first == next }.let { if (english) it.first else it.second }
                        toast(getString(R.string.settings_reload))
                    } else {
                        val input = EditText(this).apply { setText(current); isSingleLine = true }
                        AlertDialog.Builder(this)
                            .setTitle(label(row))
                            .setView(input)
                            .setPositiveButton(R.string.action_save) { _, _ ->
                                Engine.setConfigValue(row.key, input.text.toString().trim())
                                (view as? android.widget.Button)?.text = input.text.toString().trim().ifEmpty { "—" }
                                toast(getString(R.string.settings_reload))
                            }
                            .setNegativeButton(R.string.action_cancel, null)
                            .show()
                    }
                }
                layout.addView(button)
            }
        }
        layout.setPadding(0, ui.dp(6), 0, ui.dp(6))
        column.addView(layout)
    }

    title(R.string.settings_engine)
    val bool = listOf("True" to "开", "False" to "关")
    for (row in listOf(
        SettingRow("open_update", "开启更新", "Enable update", "bool", default = "True"),
        SettingRow("update_startup", "启动时执行更新", "Update on startup", "bool", default = "True"),
        SettingRow("update_mode", "定时模式", "Schedule mode", "choice", listOf("interval" to "按间隔", "time" to "按时间点"), "interval"),
        SettingRow("update_interval", "更新间隔（小时）", "Interval (hours)", "text", default = "12"),
        SettingRow("update_times", "更新时间点（HH:MM,…）", "Update times (HH:MM,…)", "text"),
        SettingRow("time_zone", "时区", "Time zone", "text", default = "Asia/Shanghai"),
        SettingRow("open_subscribe", "开启订阅源", "Subscriptions", "bool", default = "True"),
        SettingRow("open_local", "开启本地源", "Local sources", "bool", default = "True"),
        SettingRow("open_epg", "开启 EPG", "EPG", "bool", default = "True"),
        SettingRow("open_history", "使用历史结果", "Use history", "bool", default = "True"),
        SettingRow("open_unmatch_category", "未匹配频道分类", "Unmatched category", "bool", default = "False"),
        SettingRow("speed_test_mode", "测速模式", "Speed test mode", "choice", listOf("quick" to "快速", "full" to "全量", "manual" to "仅采集"), "quick"),
        SettingRow("performance_mode", "性能模式", "Performance mode", "choice", listOf("auto" to "自动", "powersave" to "节能", "balance" to "均衡", "fast" to "快速"), "auto"),
        SettingRow("speed_test_limit", "测速并发（0 自动）", "Concurrency (0 = auto)", "text", default = "0"),
        SettingRow("speed_test_filter_host", "同 Host 共用测速结果", "Share results by host", "bool", default = "False"),
        SettingRow("output_urls_limit", "每频道输出数量", "Interfaces per channel", "text", default = "5"),
        SettingRow("open_filter_speed", "速率过滤", "Speed filter", "bool", default = "True"),
        SettingRow("min_speed", "最低速率 MiB/s", "Min speed MiB/s", "text", default = "0.5"),
        SettingRow("open_filter_resolution", "分辨率过滤", "Resolution filter", "bool", default = "True"),
        SettingRow("min_resolution", "最低分辨率", "Min resolution", "text", default = "1280x720"),
        SettingRow("max_resolution", "最大分辨率", "Max resolution", "text", default = "3840x2160"),
        SettingRow("open_filter_ad", "广告/占位源过滤", "Ad / placeholder filter", "bool", default = "True"),
        SettingRow("open_supply", "补偿模式", "Supply mode", "bool", default = "False"),
        SettingRow("sort_by", "排序维度", "Sort by", "text", default = "speed")
    )) addRow(row)

    title(R.string.settings_network)
    for (row in listOf(
        SettingRow("ipv_type", "输出协议类型", "Output protocol type", "choice", listOf("all" to "全部", "ipv4" to "IPv4", "ipv6" to "IPv6"), "all"),
        SettingRow("ipv_type_prefer", "协议偏好", "Protocol preference", "choice", listOf("auto" to "自动", "ipv4" to "IPv4", "ipv6" to "IPv6"), "auto"),
        SettingRow("ipv6_support", "强制认为支持 IPv6", "Assume IPv6 support", "bool", default = "False"),
        SettingRow("location", "接口归属地", "Location filter", "text"),
        SettingRow("isp", "接口运营商", "ISP filter", "text")
    )) addRow(row)

    // Android specific options live in SharedPreferences.
    fun prefChoice(key: String, titleRes: Int, options: List<Pair<String, Int>>, default: String, onChange: (() -> Unit)? = null) {
        val layout = ui.row()
        layout.addView(ui.text(getString(titleRes), 13f, 0xFFEEF4FA.toInt()), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val current = prefs.getString(key, default) ?: default
        val index = options.indexOfFirst { it.first == current }.let { if (it < 0) 0 else it }
        val button = ui.button(getString(options[index].second)) { view ->
            val next = options[(index + 1) % options.size]
            prefs.edit().putString(key, next.first).apply()
            (view as? android.widget.Button)?.text = getString(next.second)
            onChange?.invoke()
        }
        layout.addView(button)
        layout.setPadding(0, ui.dp(6), 0, ui.dp(6))
        column.addView(layout)
    }

    fun prefSwitch(key: String, titleRes: Int, descRes: Int?, default: Boolean, onChange: (() -> Unit)? = null) {
        val textColumn = ui.column()
        textColumn.addView(ui.text(getString(titleRes), 13f, 0xFFEEF4FA.toInt()))
        if (descRes != null) textColumn.addView(ui.text(getString(descRes), 11f, 0xFF8A98A8.toInt()))
        val toggle = Switch(this).apply {
            isChecked = prefs.getBoolean(key, default)
            setOnCheckedChangeListener { _, checked ->
                prefs.edit().putBoolean(key, checked).apply()
                onChange?.invoke()
            }
        }
        val layout = ui.row().apply {
            addView(textColumn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(toggle)
            setPadding(0, ui.dp(6), 0, ui.dp(6))
        }
        column.addView(layout)
    }

    prefChoice(Engine.Prefs.IPV6_MODE, R.string.pref_ipv6_mode, listOf("auto" to R.string.mode_auto, "on" to R.string.mode_on, "off" to R.string.mode_off), "auto")
    prefChoice(Engine.Prefs.IPV6_DNS, R.string.pref_ipv6_dns, listOf("system" to R.string.dns_system, "ipv6_first" to R.string.dns_ipv6_first, "ipv4_only" to R.string.dns_ipv4_only), "system") { IptvDns.mode = Engine.dnsMode() }
    prefChoice(Engine.Prefs.NETWORK, R.string.pref_network, listOf("auto" to R.string.network_auto, "ethernet" to R.string.network_ethernet, "wifi" to R.string.network_wifi, "cellular" to R.string.network_cellular), "auto") {
        service?.let { UpdateService.intent(this, UpdateService.ACTION_START); UpdateService.start(this, false) }
    }
    prefSwitch(Engine.Prefs.LAN_ACCESS, R.string.pref_lan_access, R.string.pref_lan_access_desc, false) {
        Engine.reloadConfig()
        if (Engine.httpServer.running) Engine.httpServer.restart()
    }
    prefSwitch(Engine.Prefs.KEEP_AWAKE, R.string.pref_keep_awake, R.string.pref_keep_awake_desc, true)
    prefSwitch(Engine.Prefs.BOOT_START, R.string.pref_boot_start, R.string.pref_boot_start_desc, ui.tv)
    prefSwitch("keep_alive", R.string.pref_keep_alive, R.string.pref_keep_alive_desc, ui.tv)

    title(R.string.settings_result)
    for (row in listOf(
        SettingRow("open_m3u_result", "生成 M3U 结果", "M3U output", "bool", default = "True"),
        SettingRow("open_url_info", "显示接口说明信息", "Show interface info", "bool", default = "False"),
        SettingRow("open_update_time", "显示更新时间", "Show update time", "bool", default = "True"),
        SettingRow("update_time_position", "更新时间位置", "Update time position", "choice", listOf("top" to "顶部", "bottom" to "底部"), "top"),
        SettingRow("open_empty_category", "显示无结果频道", "Show empty channels", "bool", default = "False"),
        SettingRow("open_realtime_write", "实时写入结果", "Realtime output", "bool", default = "True"),
        SettingRow("open_service", "开启结果服务", "Result service", "bool", default = "True")
    )) addRow(row)
    addRow(SettingRow("service_port", "服务端口", "Service port", "text", default = "8080"))
    addRow(SettingRow("open_rtmp", "HLS 推流（代理）", "HLS relay", "bool", default = "True"))
    addRow(SettingRow("rtmp_max_streams", "HLS 并发上限", "HLS concurrency", "text", default = "10"))
    addRow(SettingRow("open_headers", "使用订阅内请求头", "Use request headers", "bool", default = "True"))
    addRow(SettingRow("open_auto_disable_source", "自动停用失效源", "Auto disable dead sources", "bool", default = "False"))
    addRow(SettingRow("cdn_url", "CDN 加速地址", "CDN prefix", "text"))
    addRow(SettingRow("http_proxy", "HTTP 代理（仅订阅/EPG）", "HTTP proxy (sources)", "text"))
    addRow(SettingRow("user_agent", "全局 User-Agent", "Global User-Agent", "text"))
    addRow(SettingRow("public_url", "公网完整访问地址", "Public URL", "text"))

    // configuration problems reported by the validator
    val issues = config.issues
    if (issues.isNotEmpty()) {
        column.addView(ui.section(getString(R.string.settings_issues)))
        for (issue in issues.take(30)) {
            column.addView(ui.text(issue.toString(), 12f, 0xFFFF5C5C.toInt()))
        }
    }
    column.addView(ui.section(getString(R.string.about_title)))
    column.addView(ui.text(getString(R.string.about_text, Engine.VERSION), 12f, 0xFF8A98A8.toInt()))
    return ui.scroll(column)
}
