package com.iptvapi.android

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Starts the update service after boot when the user enabled "开机自动启动". */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        runCatching {
            Engine.init(context)
            val tv = (context.getSystemService(Context.UI_MODE_SERVICE) as android.app.UiModeManager)
                .currentModeType == android.content.res.Configuration.UI_MODE_TYPE_TELEVISION
            if (!Engine.prefs.getBoolean(Engine.Prefs.BOOT_START, tv)) return
            UpdateService.start(context, runNow = false)
        }
    }
}
