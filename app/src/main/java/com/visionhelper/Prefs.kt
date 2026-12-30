package com.visionhelper

import android.content.Context
import android.content.SharedPreferences

object Prefs {
    const val NAME = "visionhelper_prefs"
    const val KEY_THRESHOLD = "confidence_threshold"
    const val KEY_BATTERY = "battery_saver"
    const val KEY_OVERLAY = "floating_overlay"
    const val KEY_GPU = "use_gpu"

    const val DEFAULT_THRESHOLD = 0.30f

    fun get(ctx: Context): SharedPreferences =
        ctx.applicationContext.getSharedPreferences(NAME, Context.MODE_PRIVATE)

    fun threshold(p: SharedPreferences): Float =
        p.getFloat(KEY_THRESHOLD, DEFAULT_THRESHOLD).coerceIn(0.05f, 0.95f)
}
