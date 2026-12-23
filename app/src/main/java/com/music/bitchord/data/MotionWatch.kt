package com.music.bitchord.data

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.PowerManager
import com.music.bitchord.ui.player.MotionBudget

/** BitChord Audio: the player's decoration moves half as often while the phone is hot or saves battery. */
object MotionWatch {

    @Volatile private var hot = false
    @Volatile private var saving = false

    fun start(context: Context) {
        val app = context.applicationContext
        val power = app.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
        saving = power.isPowerSaveMode
        runCatching {
            androidx.core.content.ContextCompat.registerReceiver(
                app,
                object : BroadcastReceiver() {
                    override fun onReceive(context: Context, intent: Intent) {
                        saving = power.isPowerSaveMode
                        decide()
                    }
                },
                IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED),
                androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED,
            )
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) runCatching {
            power.addThermalStatusListener { status ->
                hot = status >= PowerManager.THERMAL_STATUS_MODERATE
                decide()
            }
        }
        decide()
    }

    private fun decide() {
        val light = hot || saving
        if (light == MotionBudget.light) return
        MotionBudget.light = light
        TrackLog.d("BitChord", "motion: ${if (light) "less" else "as usual"} (hot $hot, saving battery $saving)")
    }
}
