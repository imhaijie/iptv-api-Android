package com.iptvapi.android

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.app.UiModeManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import com.iptvapi.core.Env
import com.iptvapi.core.parseTimes
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Foreground service hosting the engine: runs updates, keeps the result HTTP
 * service alive, schedules the next run and mirrors progress into a
 * notification that also offers pause / resume / stop.
 */
class UpdateService : Service() {
    companion object {
        const val CHANNEL_ID = "update"
        const val NOTIFICATION_ID = 1
        const val ACTION_START = "com.iptvapi.android.action.START"
        const val ACTION_RUN = "com.iptvapi.android.action.RUN"
        const val ACTION_PAUSE = "com.iptvapi.android.action.PAUSE"
        const val ACTION_RESUME = "com.iptvapi.android.action.RESUME"
        const val ACTION_STOP = "com.iptvapi.android.action.STOP"
        const val ACTION_ALARM = "com.iptvapi.android.action.ALARM"
        const val ACTION_QUIT = "com.iptvapi.android.action.QUIT"

        fun intent(context: Context, action: String): Intent = Intent(context, UpdateService::class.java).setAction(action)

        fun start(context: Context, runNow: Boolean) {
            val intent = intent(context, ACTION_START)
            if (runNow) intent.putExtra("run", true)
            runCatching { context.startForegroundService(intent) }.onFailure { runCatching { context.startService(intent) } }
        }

        /** Millis of the next scheduled run, or null when no schedule is configured. */
        fun nextRunAt(now: Long = System.currentTimeMillis()): Long? {
            val config = Env.config
            return if (config.updateMode == "time") {
                val times = parseTimes(config.updateTimesRaw)
                if (times.isEmpty()) null else {
                    val tz = TimeZone.getTimeZone(config.timeZone)
                    var best: Long? = null
                    for ((hour, minute) in times) {
                        val calendar = Calendar.getInstance(tz, Locale.US)
                        calendar.timeInMillis = now
                        calendar.set(Calendar.HOUR_OF_DAY, hour)
                        calendar.set(Calendar.MINUTE, minute)
                        calendar.set(Calendar.SECOND, 0)
                        calendar.set(Calendar.MILLISECOND, 0)
                        if (calendar.timeInMillis <= now) calendar.add(Calendar.DAY_OF_YEAR, 1)
                        if (best == null || calendar.timeInMillis < best) best = calendar.timeInMillis
                    }
                    best
                }
            } else {
                val interval = config.updateInterval ?: return null
                if (interval <= 0) null else now + (interval * 3_600_000).toLong()
            }
        }
    }

    inner class LocalBinder : Binder() {
        val service: UpdateService get() = this@UpdateService
    }

    private val binder = LocalBinder()
    private var wakeLock: PowerManager.WakeLock? = null
    private var boundNetwork: Network? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var clients = 0
    private var lastNotificationUpdate = 0L
    private var lastNotificationText = ""

    private val isTv: Boolean
        get() = (getSystemService(Context.UI_MODE_SERVICE) as UiModeManager).currentModeType == android.content.res.Configuration.UI_MODE_TYPE_TELEVISION

    override fun onCreate() {
        super.onCreate()
        Engine.init(this)
        createChannel()
        Engine.updater.onStatus = { status -> onStatus(status) }
    }

    override fun onBind(intent: Intent?): IBinder {
        clients++
        return binder
    }

    override fun onUnbind(intent: Intent?): Boolean {
        clients--
        // A run in progress keeps the service alive; it stops itself when the run ends.
        if (clients <= 0 && !keepAliveNeeded() && !Engine.updater.isRunning) stopEverything()
        return false
    }

    private fun keepAliveNeeded(): Boolean =
        Engine.prefs.getBoolean(Engine.Prefs.LAN_ACCESS, false) || Engine.prefs.getBoolean("keep_alive", isTv)

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Engine.init(this)
        when (intent?.action) {
            ACTION_PAUSE -> Engine.updater.pause()
            ACTION_RESUME -> Engine.updater.resume()
            ACTION_STOP -> Engine.updater.stop()
            else -> {
                promote()
                applyNetworkBinding()
                if (Env.config.openService) {
                    if (!Engine.httpServer.running) Engine.httpServer.start()
                } else if (Engine.httpServer.running) {
                    Engine.httpServer.stop()
                }
                when (intent?.action) {
                    ACTION_RUN, ACTION_ALARM -> Engine.updater.start()
                    ACTION_START -> if (intent.getBooleanExtra("run", false) || Env.config.updateStartup) {
                        if (intent.getBooleanExtra("run", false) || !ranSinceBoot) {
                            ranSinceBoot = true
                            Engine.updater.start()
                        }
                    }
                    ACTION_QUIT -> {
                        Engine.updater.stop()
                        stopEverything()
                    }
                }
            }
        }
        updateNotification(Engine.updater.status)
        return START_STICKY
    }

    private var ranSinceBoot = false

    private fun promote() {
        val notification = buildNotification(Engine.updater.status)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(CHANNEL_ID, getString(R.string.notif_channel_name), NotificationManager.IMPORTANCE_LOW).apply {
            setShowBadge(false)
            description = getString(R.string.notif_channel_desc)
        }
        manager.createNotificationChannel(channel)
    }

    private fun action(action: String, requestCode: Int): PendingIntent = PendingIntent.getService(
        this, requestCode, intent(this, action), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    private fun buildNotification(status: com.iptvapi.core.RunStatus): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val running = status.status == "running" || status.status == "paused"
        val text = when {
            running && status.phase == "speed_test" -> getString(R.string.notif_testing, status.completed, status.total, status.valid, status.percent)
            running -> getString(R.string.notif_phase, status.message.ifEmpty { getString(R.string.notif_preparing) })
            else -> status.message.ifEmpty { getString(R.string.notif_idle) }
        }
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
            .setSmallIcon(R.drawable.ic_stat_tv)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_SERVICE)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            @Suppress("DEPRECATION")
            builder.setPriority(Notification.PRIORITY_MIN)
        }
        if (status.status == "running") builder.addAction(0, getString(R.string.action_pause), action(ACTION_PAUSE, 1))
        if (status.status == "paused") builder.addAction(0, getString(R.string.action_resume), action(ACTION_RESUME, 2))
        if (running) builder.addAction(0, getString(R.string.action_stop), action(ACTION_STOP, 3))
        return builder.build()
    }

    private fun updateNotification(status: com.iptvapi.core.RunStatus) {
        val text = "${status.status}|${status.completed}|${status.total}|${status.valid}|${status.percent}|${status.message}"
        val now = System.currentTimeMillis()
        if (text == lastNotificationText) return
        if (status.status == "running" && now - lastNotificationUpdate < 1000) return
        lastNotificationUpdate = now
        lastNotificationText = text
        runCatching { (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).notify(NOTIFICATION_ID, buildNotification(status)) }
    }

    private fun onStatus(status: com.iptvapi.core.RunStatus) {
        updateNotification(status)
        when (status.status) {
            "running" -> acquireWakeLock()
            "completed", "completed_empty", "cancelled", "failed" -> {
                releaseWakeLock()
                scheduleNext()
                if (clients <= 0 && !keepAliveNeeded()) stopEverything()
            }
        }
    }

    private fun acquireWakeLock() {
        if (!Engine.prefs.getBoolean(Engine.Prefs.KEEP_AWAKE, true)) return
        if (wakeLock?.isHeld == true) return
        runCatching {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "iptvapi:update").apply {
                setReferenceCounted(false)
                acquire(6 * 60 * 60 * 1000L)
            }
        }
    }

    private fun releaseWakeLock() {
        runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
        wakeLock = null
    }

    private fun scheduleNext() {
        val am = getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val pending = PendingIntent.getService(
            this, 10, intent(this, ACTION_ALARM), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val next = nextRunAt()
        if (next == null) {
            am.cancel(pending)
            return
        }
        try {
            am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next, pending)
        } catch (e: SecurityException) {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next, pending)
        }
    }

    private fun cancelAlarm() {
        val am = getSystemService(Context.ALARM_SERVICE) as AlarmManager
        am.cancel(PendingIntent.getService(this, 10, intent(this, ACTION_ALARM), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
    }

    /** Pin the whole app process to one network transport when the user chose one. */
    private fun applyNetworkBinding() {
        val choice = Engine.prefs.getString(Engine.Prefs.NETWORK, "auto") ?: "auto"
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        networkCallback?.let { runCatching { cm.unregisterNetworkCallback(it) } }
        networkCallback = null
        if (choice == "auto") {
            runCatching { cm.bindProcessToNetwork(null) }
            return
        }
        val transport = when (choice) {
            "ethernet" -> NetworkCapabilities.TRANSPORT_ETHERNET
            "wifi" -> NetworkCapabilities.TRANSPORT_WIFI
            "cellular" -> NetworkCapabilities.TRANSPORT_CELLULAR
            else -> return
        }
        val request = NetworkRequest.Builder().addTransportType(transport).build()
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                boundNetwork = network
                runCatching { cm.bindProcessToNetwork(network) }
            }

            override fun onLost(network: Network) {
                if (boundNetwork == network) runCatching { cm.bindProcessToNetwork(null) }
            }
        }
        networkCallback = callback
        runCatching { cm.registerNetworkCallback(request, callback) }
    }

    private fun stopEverything() {
        releaseWakeLock()
        cancelAlarm()
        if (Engine.httpServer.running) Engine.httpServer.stop()
        stopForeground(true)
        stopSelf()
    }

    override fun onDestroy() {
        releaseWakeLock()
        networkCallback?.let { callback ->
            runCatching { (getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager).unregisterNetworkCallback(callback) }
        }
        runCatching { (getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager).bindProcessToNetwork(null) }
        super.onDestroy()
    }
}
