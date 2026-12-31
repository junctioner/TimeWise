package com.junctioner.timewise

import android.content.Context
import org.json.JSONObject

data class PendingLimitReminder(
    val packageName: String,
    val appLabel: String,
    val cycleId: String,
    val usedSeconds: Long,
    val limitSeconds: Long,
    val updatedAtMs: Long
)

/**
 * Durable reminder state, independent of Android notification delivery.
 *
 * The reached latch suppresses repeated notifications from the 2-second sample
 * loop. Pending records remain until the user opens and acknowledges the in-app
 * reminder, so dismissing a system notification does not lose the information.
 */
internal fun clearExtensionReminderState(clear: () -> Boolean): Boolean = clear()

class LimitNotificationStore(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences(
        PREFERENCES_NAME,
        Context.MODE_PRIVATE
    )

    @Synchronized
    fun shouldNotify(cycleId: String, packageName: String): Boolean =
        !preferences.getBoolean(reachedKey(cycleId, packageName), false)

    @Synchronized
    fun markReachedNotified(cycleId: String, packageName: String): Boolean =
        preferences.edit()
            .putBoolean(reachedKey(cycleId, packageName), true)
            .commit()

    @Synchronized
    fun clearReached(cycleId: String, packageName: String) {
        preferences.edit().remove(reachedKey(cycleId, packageName)).commit()
    }

    @Synchronized
    fun savePending(
        cycleId: String,
        packageName: String,
        appLabel: String,
        usedSeconds: Long,
        limitSeconds: Long,
        nowMs: Long
    ): Boolean {
        val key = pendingKey(cycleId, packageName)
        val existing = preferences.getString(key, null)
        if (existing != null) {
            try {
                val previous = JSONObject(existing)
                if (previous.optString("appLabel") == appLabel &&
                    previous.optLong("limitSeconds", -1L) == limitSeconds.coerceAtLeast(0L)
                ) return true
            } catch (_: Exception) {
                // Replace a malformed persisted reminder with a valid record.
            }
        }
        val record = JSONObject()
            .put("packageName", packageName)
            .put("appLabel", appLabel)
            .put("cycleId", cycleId)
            .put("usedSeconds", usedSeconds.coerceAtLeast(0L))
            .put("limitSeconds", limitSeconds.coerceAtLeast(0L))
            .put("updatedAtMs", nowMs)
            .toString()
        if (preferences.getString(key, null) == record) return true
        return preferences.edit().putString(key, record).commit()
    }

    @Synchronized
    fun latestPending(cycleId: String? = null): PendingLimitReminder? =
        preferences.all.entries
            .asSequence()
            .filter { it.key.startsWith(PENDING_PREFIX) && it.value is String }
            .mapNotNull { (_, value) ->
                try {
                    val json = JSONObject(value as String)
                    PendingLimitReminder(
                        packageName = json.getString("packageName"),
                        appLabel = json.getString("appLabel"),
                        cycleId = json.getString("cycleId"),
                        usedSeconds = json.getLong("usedSeconds"),
                        limitSeconds = json.getLong("limitSeconds"),
                        updatedAtMs = json.getLong("updatedAtMs")
                    )
                } catch (_: Exception) {
                    null
                }
            }
            .filter { cycleId == null || it.cycleId == cycleId }
            .maxByOrNull { it.updatedAtMs }

    @Synchronized
    fun clearPending(cycleId: String, packageName: String): Boolean =
        preferences.edit().remove(pendingKey(cycleId, packageName)).commit()

    /**
     * Called only after an extension grant has been committed successfully.
     * Remove the pending reminder and reached latch in one preferences commit,
     * so the next projected limit episode can notify normally.
     */
    @Synchronized
    fun clearForExtension(cycleId: String, packageName: String): Boolean =
        preferences.edit()
            .remove(pendingKey(cycleId, packageName))
            .remove(reachedKey(cycleId, packageName))
            .commit()

    private fun reachedKey(cycleId: String, packageName: String): String =
        "reached:$cycleId:$packageName"

    private fun pendingKey(cycleId: String, packageName: String): String =
        "$PENDING_PREFIX$cycleId:$packageName"

    private companion object {
        const val PREFERENCES_NAME = "timewise_limit_notifications"
        const val PENDING_PREFIX = "pending:"
    }
}
