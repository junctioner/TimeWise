package com.junctioner.timewise

import android.content.Context

/**
 * Durable one-shot latch for a limit-reached episode.
 *
 * LIMIT_REACHED is latched across process restarts and the 2-second sample loop.
 * A later WITHIN_LIMIT or EXTENDED evaluation re-arms the next episode, allowing
 * a second reminder after an extension has been consumed.
 */
class LimitNotificationStore(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences(
        PREFERENCES_NAME,
        Context.MODE_PRIVATE
    )

    @Synchronized
    fun shouldNotify(cycleId: String, packageName: String): Boolean =
        !preferences.getBoolean(key(cycleId, packageName), false)

    @Synchronized
    fun markReachedNotified(cycleId: String, packageName: String) {
        check(
            preferences.edit()
                .putBoolean(key(cycleId, packageName), true)
                .commit()
        ) { "failed to persist limit notification state" }
    }

    @Synchronized
    fun clearReached(cycleId: String, packageName: String) {
        preferences.edit().remove(key(cycleId, packageName)).commit()
    }

    private fun key(cycleId: String, packageName: String): String =
        "reached:$cycleId:$packageName"

    private companion object {
        const val PREFERENCES_NAME = "timewise_limit_notifications"
    }
}
