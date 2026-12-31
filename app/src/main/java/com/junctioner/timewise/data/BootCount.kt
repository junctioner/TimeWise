package com.junctioner.timewise.data

import android.content.Context
import android.provider.Settings

/**
 * Stable device boot identity for comparing elapsedRealtime baselines.
 * Android 7.0+ exposes BOOT_COUNT; -1 is retained as an explicit unknown
 * sentinel so callers can conservatively treat legacy grants as pre-session.
 */
object BootCount {
    fun current(context: Context): Long = runCatching {
        Settings.Global.getLong(
            context.contentResolver,
            Settings.Global.BOOT_COUNT,
            -1L
        )
    }.getOrDefault(-1L)
}
