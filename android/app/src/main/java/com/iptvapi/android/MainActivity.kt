package com.iptvapi.android

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import com.iptvapi.core.Env
import com.iptvapi.core.RunStatus
import com.iptvapi.core.formatInterval
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.roundToInt

/**
 * Single activity shell with five pages (home, channels, sources, settings,
 * logs). The navigation adapts itself: a left hand rail for TV (D-pad
 * friendly, 10-foot sizing) and a top tab strip on phones.
 */
class MainActivity : Activity() {
    private val pages = intArrayOf(R.string.nav_home, R.string.nav_channels, R.string.nav_sources, R.string.nav_settings, R.string.nav_logs)
    private val REQUEST_NOTIFICATION = 1001
    private val REQUEST_IMPORT = 1002

    lateinit var ui: Ui
        private set
    private lateinit var content: FrameLayout
    private lateinit var root: LinearLayout
    private var navButtons: List<TextView> = emptyList()
    private var page = 0
    private var pageView: View? = null

    var service: UpdateService? = null
        private set
    private var editor: android.widget.EditText? = null
    private var editorFile: java.io.File? = null

    private val handler = Handler(Looper.getMainLooper())
    private val recentEvents = CopyOnWriteArrayList<Map<String, Any?>>()
    private var logLines = ArrayList<String>()
    private var logTab = 0
    private var logView: TextView? = null
    private var homeRefs: HomeRefs? = null
    private var lastStatus: RunStatus = RunStatus()

    private val statusListener: (RunStatus) -> Unit = { status -> handler.post { renderStatus(status) } }
    private val eventListener: (Map<String, Any?>) -> Unit = { event ->
        recentEvents.add(event)
        while (recentEvents.size > 200) recentEvents.removeAt(0)
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            service = (binder as? UpdateService.LocalBinder)?.service
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service = null
        }
    }

    private val ticker: Runnable = object : Runnable {
        override fun run() {
            refreshPage()
            handler.postDelayed(this, 2000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Engine.init(this)
        ui = Ui(this)
        buildShell()
        Engine.updater.addStatusListener(statusListener)
        Engine.reporter.addListener(eventListener)
        Engine.updater.runHistory.addAll(com.iptvapi.core.RunHistoryStore.load(Engine.paths))
        bindService(Intent(this, UpdateService::class.java), connection, Context.BIND_AUTO_CREATE)
        UpdateService.start(this, runNow = false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQUEST_NOTIFICATION)
        }
    }

    override fun onDestroy() {
        handler.removeCallbacks(ticker)
        Engine.updater.removeStatusListener(statusListener)
        Engine.reporter.removeListener(eventListener)
        runCatching { unbindService(connection) }
        super.onDestroy()
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_IMPORT && resultCode == RESULT_OK && data != null) {
            val text = data.data?.let { uri -> runCatching { contentResolver.openInputStream(uri)?.use { s -> String(s.readBytes(), Charsets.UTF_8) } }.getOrNull() }
            if (text != null) editor?.setText(text)
        }
    }

    // ------------------------------------------------------------------
    // shell
    // ------------------------------------------------------------------

    private fun buildShell() {
        root = LinearLayout(this).apply { orientation = if (ui.tv) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL }
        val nav = LinearLayout(this).apply {
            orientation = if (ui.tv) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            if (ui.tv) {
                setBackgroundColor(0xFF0B0F14.toInt())
                setPadding(ui.dp(16), ui.dp(24), ui.dp(12), ui.dp(16))
            } else {
                setPadding(ui.dp(8), ui.dp(12), ui.dp(8), ui.dp(4))
            }
        }
        val title = ui.text(getString(R.string.app_name), 20f, 0xFFEEF4FA.toInt(), bold = true)
        if (ui.tv) nav.addView(title, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = ui.dp(16) })
        navButtons = pages.mapIndexed { index, res ->
            ui.button(getString(res)) { _ -> showPage(index) }.apply {
                if (ui.tv) {
                    nav.addView(this, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = ui.dp(6) })
                } else {
                    // Phone: share the row equally so every page tab fits on narrow screens.
                    minWidth = 0
                    maxLines = 1
                    setPadding(ui.dp(6), ui.dp(6), ui.dp(6), ui.dp(6))
                    nav.addView(this, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                }
            }
        }
        content = FrameLayout(this).apply {
            if (ui.tv) setPadding(ui.dp(20), ui.dp(24), ui.dp(28), 0) else setPadding(ui.dp(12), 0, ui.dp(12), 0)
            clipToPadding = false
        }
        root.addView(nav, if (ui.tv) LinearLayout.LayoutParams(ui.dp(196), ViewGroup.LayoutParams.MATCH_PARENT) else LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        // The weighted axis is the one the container stacks its children along.
        root.addView(
            content,
            if (ui.tv) LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
            else LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        )
        setContentView(root)
        showPage(0)
        handler.postDelayed(ticker, 2000)
    }

    private fun showPage(index: Int) {
        page = index
        navButtons.forEachIndexed { i, button -> button.isSelected = i == index }
        content.removeAllViews()
        pageView = when (index) {
            0 -> buildHome()
            1 -> buildChannels()
            2 -> buildSources()
            3 -> buildSettings()
            else -> buildLogs()
        }
        content.addView(pageView)
        pageView?.let { if (ui.tv) it.post { navButtons[index].requestFocus() } }
    }

    fun toast(text: CharSequence) = Toast.makeText(this, text, Toast.LENGTH_SHORT).show()

    fun copy(text: CharSequence) {
        (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("iptv", text))
        toast(getString(R.string.copied))
    }

    private fun refreshPage() {
        if (isDestroyed) return
        when (page) {
            0 -> refreshHome()
            4 -> refreshLogs()
        }
    }

    // ------------------------------------------------------------------
    // home / dashboard
    // ------------------------------------------------------------------

    private class HomeRefs(
        val stateText: TextView,
        val percent: TextView,
        val percentSub: TextView,
        val bar: ProgressBar,
        val channel: TextView,
        val category: TextView,
        val total: TextView,
        val valid: TextView,
        val invalid: TextView,
        val eta: TextView,
        val elapsed: TextView,
        val message: TextView,
        val ipv6: TextView,
        val run: android.widget.Button,
        val pause: android.widget.Button,
        val resume: android.widget.Button,
        val stop: android.widget.Button,
        val links: LinearLayout,
        val fourk: LinearLayout,
        val speed: LinearLayout,
        val stats: LinearLayout
    )

    private fun buildHome(): View {
        val column = ui.column()
        val stateText = ui.text("", 13f, 0xFF8A98A8.toInt(), bold = true)
        val percent = ui.text("--", 52f, 0xFF4DB2FF.toInt(), bold = true)
        val percentSub = ui.text(getString(R.string.home_waiting), 13f, 0xFF8A98A8.toInt())
        val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progressTintList = android.content.res.ColorStateList.valueOf(0xFF2EEA8B.toInt())
            progressBackgroundTintList = android.content.res.ColorStateList.valueOf(0xFF232D3A.toInt())
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ui.dp(14)).apply { topMargin = ui.dp(12); bottomMargin = ui.dp(10) }
        }
        val channelLabel = ui.text(getString(R.string.home_current_channel), 11f, 0xFF8A98A8.toInt())
        val channel = ui.text("—", 26f, 0xFFEEF4FA.toInt(), bold = true)
        val category = ui.chip("")
        val total = ui.chip("")
        val valid = ui.chip("")
        val invalid = ui.chip("")
        val eta = ui.chip("")
        val elapsed = ui.chip("")
        val ipv6 = ui.chip("")
        val message = ui.text("", 13f, 0xFFEEF4FA.toInt())
        val run = ui.primaryButton(getString(R.string.action_run)) { Engine.updater.start() }
        val pause = ui.button(getString(R.string.action_pause)) { Engine.updater.pause() }
        val resume = ui.button(getString(R.string.action_resume)) { Engine.updater.resume() }
        val stop = ui.button(getString(R.string.action_stop)) { Engine.updater.stop() }
        val actions = ui.row().apply {
            addView(run); addView(pause); addView(resume); addView(stop)
        }
        val heroContent = ui.column().apply {
            addView(ui.row().apply {
                addView(percent, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                addView(percentSub, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { leftMargin = ui.dp(10) })
                addView(stateText, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = ui.dp(8) })
                gravity = Gravity.CENTER_VERTICAL
            })
            addView(bar)
            addView(channelLabel)
            addView(channel)
            addView(category)
            addView(android.widget.HorizontalScrollView(this@MainActivity).apply {
                isHorizontalScrollBarEnabled = false
                // The statistic chips keep their natural width on narrow screens.
                addView(ui.row().apply {
                    addView(total); addView(valid); addView(invalid); addView(eta); addView(elapsed); addView(ipv6)
                    (layoutParams as LinearLayout.LayoutParams).setMargins(0, ui.dp(12), 0, ui.dp(12))
                }.apply { setPadding(0, ui.dp(8), 0, ui.dp(8)) })
            })
            addView(message)
            addView(actions)
        }
        column.addView(ui.card(heroContent))
        val links = ui.column()
        column.addView(ui.section(getString(R.string.home_links)))
        column.addView(ui.card(links))
        column.addView(ui.section(getString(R.string.home_fourk)))
        val fourk = ui.column()
        column.addView(ui.card(fourk))
        column.addView(ui.section(getString(R.string.home_speed_recent)))
        val speed = ui.column()
        column.addView(ui.card(speed))
        column.addView(ui.section(getString(R.string.home_stats)))
        val stats = ui.column()
        column.addView(ui.card(stats))
        homeRefs = HomeRefs(stateText, percent, percentSub, bar, channel, category, total, valid, invalid, eta, elapsed, message, ipv6, run, pause, resume, stop, links, fourk, speed, stats)
        renderStatus(Engine.updater.status)
        Thread { Routes.apiStatus(); handler.post { refreshHome() } }.start()
        return ui.scroll(column)
    }

    private fun statusLabel(status: RunStatus): String = when (status.status) {
        "running" -> getString(R.string.status_running)
        "paused" -> getString(R.string.status_paused)
        "completed", "completed_empty" -> getString(R.string.status_completed)
        "cancelled" -> getString(R.string.status_cancelled)
        "failed" -> getString(R.string.status_failed)
        "disabled" -> getString(R.string.status_disabled)
        else -> getString(R.string.status_idle)
    }

    private fun renderStatus(status: RunStatus) {
        lastStatus = status
        val refs = homeRefs ?: return
        refs.stateText.text = statusLabel(status)
        refs.percent.text = if (status.total > 0) "${status.percent}%" else if (status.status == "running") "…" else "--"
        refs.percentSub.text = if (status.total > 0) "${status.completed} / ${status.total}" else getString(R.string.home_waiting)
        refs.bar.progress = status.percent
        refs.channel.text = status.channel ?: "—"
        refs.category.text = status.category ?: ""
        refs.category.visibility = if (status.category.isNullOrEmpty()) View.GONE else View.VISIBLE
        refs.total.text = getString(R.string.home_speed_total, if (status.total > 0) status.total.toString() else "—")
        refs.valid.text = getString(R.string.home_valid, if (status.valid > 0) status.valid.toString() else "—")
        refs.invalid.text = getString(R.string.home_invalid, if (status.invalid > 0) status.invalid.toString() else "—")
        val now = System.currentTimeMillis()
        refs.elapsed.text = if (status.startedAt > 0) getString(R.string.home_elapsed, formatInterval(((if (status.finishedAt > 0) status.finishedAt else now) - status.startedAt) / 1000.0)) else getString(R.string.home_elapsed, "—")
        val eta = Routes.lastStatus["eta_seconds"] as? Number
        refs.eta.text = if (eta != null && status.status == "running") getString(R.string.home_eta, formatInterval(eta.toDouble())) else getString(R.string.home_eta, "—")
        refs.ipv6.text = "IPv6 " + (if (status.ipv6) "✓" else "✗")
        refs.ipv6.visibility = View.VISIBLE
        refs.message.text = status.message
        val running = status.status == "running"
        val paused = status.status == "paused"
        refs.run.visibility = if (running || paused) View.GONE else View.VISIBLE
        refs.pause.visibility = if (running) View.VISIBLE else View.GONE
        refs.resume.visibility = if (paused) View.VISIBLE else View.GONE
        refs.stop.visibility = if (running || paused) View.VISIBLE else View.GONE
    }

    @Suppress("UNCHECKED_CAST")
    private fun refreshHome() {
        val refs = homeRefs ?: return
        val data = Routes.lastStatus
        val base = Env.config.getPublicUrl()
        refs.links.removeAllViews()
        val links = mutableListOf(
            getString(R.string.home_local_m3u) to "$base/m3u",
            getString(R.string.home_local_txt) to "$base/txt"
        )
        // The cloud copies, once the OSS upload is configured.
        val oss = data["oss"] as? Map<*, *>
        val ossUrl = oss?.takeIf { it["enabled"] == true }?.get("txt_url")?.toString().orEmpty().removeSuffix(".txt")
        if (ossUrl.isNotEmpty()) {
            links += getString(R.string.home_oss_m3u) to "$ossUrl.m3u"
            links += getString(R.string.home_oss_txt) to "$ossUrl.txt"
        }
        for ((label, url) in links) {
            refs.links.addView(ui.row().apply {
                val name = ui.text(label, 13f, 0xFFEEF4FA.toInt(), bold = true)
                val value = ui.text(url, 11f, 0xFF8A98A8.toInt()).apply { maxLines = 1 }
                addView(ui.column().apply { addView(name); addView(value) }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                addView(ui.button(getString(R.string.action_copy)) { _ -> copy(url) })
            })
        }
        if (!Engine.prefs.getBoolean(Engine.Prefs.LAN_ACCESS, false)) {
            refs.links.addView(ui.text(getString(R.string.lan_hint), 11f, 0xFFFFC24B.toInt()))
        }
        val fourk = data["fourk_recent"] as? List<Map<String, Any?>> ?: emptyList()
        refs.fourk.removeAllViews()
        if (fourk.isEmpty()) refs.fourk.addView(ui.text(getString(R.string.home_fourk_empty), 12f, 0xFF8A98A8.toInt()))
        for (item in fourk.take(30)) {
            refs.fourk.addView(ui.text("${item["name"] ?: ""}   ${item["resolution"] ?: ""}   ${speedText(item["speed_mib_s"])}   ${delayText(item["delay_ms"])}", 13f, 0xFF2EEA8B.toInt()))
        }
        val speed = data["speed_recent"] as? List<Map<String, Any?>> ?: emptyList()
        refs.speed.removeAllViews()
        if (speed.isEmpty()) refs.speed.addView(ui.text(getString(R.string.home_empty), 12f, 0xFF8A98A8.toInt()))
        for (item in speed.take(15)) {
            val ok = item["valid"] == true
            refs.speed.addView(ui.text(
                "${timeText(item["timestamp"])}  ${item["name"] ?: ""}  ${item["resolution"] ?: "—"}  ${speedText(item["speed_mib_s"])}  ${delayText(item["delay_ms"])}  ${item["status"] ?: ""}",
                12f, if (ok) 0xFF2EEA8B.toInt() else 0xFFFF5C5C.toInt()
            ))
        }
        val stats = data["stats_recent"] as? List<Map<String, Any?>> ?: emptyList()
        refs.stats.removeAllViews()
        if (stats.isEmpty()) refs.stats.addView(ui.text(getString(R.string.home_empty), 12f, 0xFF8A98A8.toInt()))
        for (item in stats.take(30)) {
            refs.stats.addView(ui.text(
                "${item["name"] ?: ""}  ${item["valid"]}/${item["tested"]}  ${percentText(item["valid_percent"])}  ${delayText(item["min_delay_ms"])}  ${speedText(item["avg_valid_speed_mib_s"])}  ${item["max_resolution"] ?: "—"}",
                12f, 0xFFEEF4FA.toInt()
            ))
        }
    }

    private fun speedText(value: Any?): String = ((value as? Number)?.toDouble()?.takeIf { it.isFinite() })?.let { String.format(Locale.US, "%.2fM", it) } ?: "—"
    private fun delayText(value: Any?): String = (value as? Number)?.let { "${if (it.toDouble() % 1.0 == 0.0) it.toLong() else it}ms" } ?: "—"
    private fun percentText(value: Any?): String = (value as? Number)?.let { "${it.toDouble().roundToInt()}%" } ?: "—"
    private fun timeText(value: Any?): String = value?.toString()?.replace("T", " ")?.take(19)?.substring(11) ?: "—"

    // ------------------------------------------------------------------
    // logs
    // ------------------------------------------------------------------

    private fun buildLogs(): View {
        val column = ui.column()
        val tabs = ui.row()
        val tabLabels = intArrayOf(R.string.logs_tab_runtime, R.string.logs_tab_speed, R.string.logs_tab_result, R.string.logs_tab_stats)
        val logFiles = listOf("log.log", "speed_test.log", "result.log", "statistic.log")
        val buttons = ArrayList<android.widget.Button>()
        for (index in tabLabels.indices) {
            val button = ui.button(getString(tabLabels[index])) { _ ->
                logTab = index
                loadLog(logFiles[index])
                buttons.forEachIndexed { i, b -> b.isSelected = i == index }
                logView?.requestFocus()
            }.apply { maxLines = 1 }
            buttons.add(button)
        }
        buttons.forEachIndexed { i, b -> b.isSelected = i == logTab; tabs.addView(b) }
        tabs.addView(ui.button(getString(R.string.logs_share)) { _ ->
            startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, logLines.joinToString("\n"))
            }, getString(R.string.logs_share)))
        })
        column.addView(tabs)
        logView = ui.text("", 11f, 0xFFEEF4FA.toInt()).apply {
            typeface = android.graphics.Typeface.MONOSPACE
            setTextIsSelectable(true)
            isFocusable = true
            setPadding(ui.dp(10), ui.dp(10), ui.dp(10), ui.dp(10))
        }
        loadLog(logFiles[logTab])
        column.addView(ui.card(logView!!))
        return ui.scroll(column)
    }

    private fun loadLog(name: String) {
        val file = Engine.paths.output("log/$name")
        logLines = runCatching {
            if (!file.isFile) ArrayList() else {
                val all = file.readLines(Charsets.UTF_8)
                ArrayList(all.takeLast(600))
            }
        }.getOrDefault(ArrayList())
        logView?.text = if (logLines.isEmpty()) getString(R.string.logs_empty) else logLines.joinToString("\n")
    }

    private fun refreshLogs() {
        val files = listOf("log.log", "speed_test.log", "result.log", "statistic.log")
        loadLog(files[logTab])
    }

    // ------------------------------------------------------------------
    // file editor (sources page)
    // ------------------------------------------------------------------

    fun editFile(file: java.io.File, fallback: java.io.File) {
        val text = runCatching { if (file.isFile) file.readText(Charsets.UTF_8) else if (fallback.isFile) fallback.readText(Charsets.UTF_8) else "" }.getOrDefault("")
        val editor = android.widget.EditText(this).apply {
            setText(text)
            typeface = android.graphics.Typeface.MONOSPACE
            gravity = Gravity.TOP
            setBackgroundColor(0xFF0B0F14.toInt())
            setTextColor(0xFFEEF4FA.toInt())
            setHintTextColor(0xFF8A98A8.toInt())
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, ui.sp(12f))
            isVerticalScrollBarEnabled = true
            setPadding(ui.dp(12), ui.dp(12), ui.dp(12), ui.dp(12))
        }
        this.editor = editor
        this.editorFile = file
        val dialog = android.app.Dialog(this, android.R.style.Theme_Material_NoActionBar_Fullscreen)
        val column = ui.column().apply { setPadding(ui.dp(16), ui.dp(16), ui.dp(16), ui.dp(16)) }
        column.addView(ui.text(file.name, 18f, 0xFFEEF4FA.toInt(), bold = true))
        column.addView(ui.row().apply {
            addView(ui.button(getString(R.string.action_save)) { _ ->
                runCatching { file.parentFile?.mkdirs(); file.writeText(editor.text.toString(), Charsets.UTF_8); Engine.reloadConfig(); toast(getString(R.string.saved)) }
                    .onFailure { toast(it.toString()) }
                dialog.dismiss()
            })
            addView(ui.button(getString(R.string.action_import)) { _ ->
                runCatching { startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply { type = "text/*" }, REQUEST_IMPORT) }
            })
            addView(ui.button(getString(R.string.action_reset)) { _ -> editor.setText(runCatching { fallback.readText(Charsets.UTF_8) }.getOrDefault("")) })
            addView(ui.button(getString(R.string.action_close)) { _ -> dialog.dismiss() })
        })
        column.addView(editor, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        dialog.setContentView(column)
        dialog.show()
        if (!ui.tv) runCatching { dialog.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE) }
    }
}
