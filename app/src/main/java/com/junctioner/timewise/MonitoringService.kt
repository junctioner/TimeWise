package com.junctioner.timewise

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import com.junctioner.timewise.data.BootCount
import com.junctioner.timewise.data.SessionEndReason
import com.junctioner.timewise.data.TimeWiseDatabase
import com.junctioner.timewise.timer.TimerCoordinator
import com.junctioner.timewise.limit.LimitOutcome
import com.junctioner.timewise.data.OverLimitStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * M2 本地监控前台服务：周期性采集 M1 已验证的 UsageEvents 前台识别结果，
 * 并交给 [TimerCoordinator] 做有效前台计时与会话落库。
 *
 * 不读取其他应用 UI、文字、通知或无障碍节点；不联网、不上传。
 * 权限撤销时立即关闭当前会话为 INVALID，恢复后从重新确认前台状态的时刻继续计时（PRD 6.3）。
 */
class MonitoringService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val database by lazy { TimeWiseDatabase.build(this) }
    private val coordinator by lazy { TimerCoordinator(database, bootCountProvider = { BootCount.current(this) }) }
    private val probe by lazy { UsageStatsProbe(this) }
    private var permissionLost = false
    private var lastSuccessfulSampleElapsedMs: Long? = null
    private var lastSuccessfulSampleWallMs: Long? = null
    private var notificationPermissionWarningLogged = false

    override fun onCreate() {
        super.onCreate()
        if (!MonitorEnabledStore.isEnabled(this)) {
            stopSelf()
            return
        }
        createNotificationChannel()
        startForeground(NOTIFICATION_ID, buildNotification())
        MonitorHealthStore.markServiceStarted(this)
        // UNDISPATCHED guarantees the coroutine enters its try/finally before
        // onCreate returns, so cancellation always reaches the asynchronous cleanup.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            var startupFailed = false
            try {
                coordinator.restore()
                while (isActive) {
                    try {
                        sampleOnce()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (t: Throwable) {
                        Log.e(TAG, "sampleOnce failed", t)
                        MonitorHealthStore.markSampleFailure(this@MonitoringService, t)
                        // 单次采样失败不得逃逸到线程顶层，下一轮继续；无法确认区间不计入。
                    }
                    delay(SAMPLE_INTERVAL_MILLIS)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (t: Throwable) {
                startupFailed = true
                Log.e(TAG, "monitor startup failed; stopping foreground service", t)
            } finally {
                // Service callbacks run on the main thread. Do not block on a
                // potentially slow UsageEvents query or Room transaction there.
                // The monitor job owns coordinator/DB cleanup after its last sample.
                withContext(NonCancellable + Dispatchers.IO) {
                    try {
                        MonitorHealthStore.markServiceStopped(this@MonitoringService)
                        coordinator.onMonitorInterrupted(SessionEndReason.MONITOR_DISABLED)
                    } catch (_: Throwable) {
                        // If compensation fails, restore() closes the persisted active row on restart.
                    }
                    try {
                        database.close()
                    } catch (_: Throwable) {
                        Unit
                    }
                }
                // A fatal restore/startup error must not leave an idle foreground
                // notification suggesting that monitoring is still active.
                if (startupFailed) {
                    withContext(NonCancellable + Dispatchers.Main.immediate) {
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        stopSelf()
                    }
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!MonitorEnabledStore.isEnabled(this)) {
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        // Cancellation is asynchronous. The monitor coroutine's NonCancellable
        // finally block serializes shutdown settlement after any in-flight sample,
        // then closes Room without blocking the service main thread.
        scope.cancel()
        super.onDestroy()
    }

    private suspend fun sampleOnce() {
        val result = probe.readForeground()
        val now = System.currentTimeMillis()
        val nowElapsed = SystemClock.elapsedRealtime()
        val lastElapsed = lastSuccessfulSampleElapsedMs
        // A vendor freezer can suspend this process without restarting it, so
        // restore() never runs. Invalidate the active session at the last
        // confirmed sample and drop replayed events before requiring a fresh
        // foreground confirmation (PRD 6.3).
        if (lastElapsed != null && nowElapsed - lastElapsed > SAMPLING_STALL_THRESHOLD_MILLIS) {
            val confirmedWall = lastSuccessfulSampleWallMs ?: (now - (nowElapsed - lastElapsed))
            coordinator.onSamplingGap(
                reason = SessionEndReason.MONITOR_UNAVAILABLE,
                lastConfirmedWallMs = confirmedWall,
                lastConfirmedElapsedMs = lastElapsed
            )
            probe.resetAfterGap(now)
            lastSuccessfulSampleElapsedMs = null
            lastSuccessfulSampleWallMs = null
            MonitorHealthStore.markSampleFailure(
                this, IllegalStateException("sampling stalled for ${nowElapsed - lastElapsed}ms")
            )
            Log.w(TAG, "sampling gap ${nowElapsed - lastElapsed}ms: invalidated active session, dropped stale events")
            return
        }
        if (result.status == "未授权使用情况访问") {
            MonitorHealthStore.markUnavailable(this, result.status)
            if (!permissionLost) {
                permissionLost = true
                coordinator.onMonitorInterrupted(SessionEndReason.MONITOR_UNAVAILABLE)
            }
            return
        }
        val wasLost = permissionLost
        permissionLost = false

        // UsageEvents timestamps describe transitions, not state expiry. Confirm
        // every retained foreground package at the current sample time so a
        // long-lived app stays active and daily cycle boundaries are not delayed.
        val state = ForegroundStatePolicy.resolve(
            packageName = result.packageName,
            eventType = result.eventType,
            eventTimeMillis = result.eventTimeMillis,
            nowMillis = now,
            permissionWasLost = wasLost
        )
        coordinator.onForegroundStateOutcomes(state).forEach(::publishLimitOutcome)
        lastSuccessfulSampleElapsedMs = SystemClock.elapsedRealtime()
        lastSuccessfulSampleWallMs = System.currentTimeMillis()
        MonitorHealthStore.markSampleSuccess(this, result.packageName, result.eventType)
    }


    /**
     * M3-C: consume the projected limit state on every successful sample.
     * The persisted episode latch suppresses the 2-second sampling loop from
     * posting repeated alerts, and is cleared only after the app returns below
     * the limit or enters an EXTENDED state.
     */
    private fun publishLimitOutcome(outcome: LimitOutcome) {
        val store = LimitNotificationStore(this)
        if (outcome.evaluation.status != OverLimitStatus.LIMIT_REACHED) {
            store.clearReached(outcome.cycleId, outcome.packageName)
            return
        }
        if (!store.shouldNotify(outcome.cycleId, outcome.packageName)) return

        val appLabel = try {
            val info = packageManager.getApplicationInfo(outcome.packageName, 0)
            packageManager.getApplicationLabel(info).toString()
        } catch (_: PackageManager.NameNotFoundException) {
            outcome.packageName
        }
        val pendingSaved = publishReminderOnlyIfPersisted(
            persistPending = {
                store.savePending(
                    cycleId = outcome.cycleId,
                    packageName = outcome.packageName,
                    appLabel = appLabel,
                    usedSeconds = outcome.evaluation.usedSeconds,
                    limitSeconds = outcome.evaluation.activeLimitSeconds,
                    nowMs = System.currentTimeMillis()
                )
            },
            publish = { publishLimitNotification(outcome, appLabel, store) }
        )
        if (!pendingSaved) {
            Log.w(TAG, "unable to persist pending limit reminder; skipping notification and reached latch")
        }
    }

    private fun publishLimitNotification(
        outcome: LimitOutcome,
        appLabel: String,
        store: LimitNotificationStore
    ) {
            if (Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                if (!notificationPermissionWarningLogged) {
                    Log.w(TAG, "limit reached but notification permission is not granted")
                    notificationPermissionWarningLogged = true
                }
                return
            }
    
            val manager = getSystemService(NotificationManager::class.java)
            val limitChannel = manager.getNotificationChannel(LIMIT_CHANNEL_ID)
            if (!manager.areNotificationsEnabled() ||
                limitChannel == null ||
                limitChannel.importance == NotificationManager.IMPORTANCE_NONE
            ) {
                if (!notificationPermissionWarningLogged) {
                    Log.w(TAG, "limit reached but app or limit notification channel is disabled")
                    notificationPermissionWarningLogged = true
                }
                return
            }
            notificationPermissionWarningLogged = false
    
            val openLimitPage = Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                putExtra(MainActivity.EXTRA_LIMIT_PACKAGE, outcome.packageName)
                putExtra(MainActivity.EXTRA_LIMIT_APP_LABEL, appLabel)
                putExtra(MainActivity.EXTRA_LIMIT_CYCLE, outcome.cycleId)
                putExtra(MainActivity.EXTRA_LIMIT_USED_SECONDS, outcome.evaluation.usedSeconds)
                putExtra(MainActivity.EXTRA_LIMIT_SECONDS, outcome.evaluation.activeLimitSeconds)
            }
            val pendingIntent = PendingIntent.getActivity(
                this,
                notificationId(outcome.cycleId, outcome.packageName),
                openLimitPage,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val notification = Notification.Builder(this, LIMIT_CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_dialog_alert)
                .setContentTitle(getString(R.string.limit_reached_notification_title))
                .setContentText(getString(R.string.limit_reached_notification_text, appLabel))
                .setContentIntent(pendingIntent)
                .setAutoCancel(true)
                .setCategory(Notification.CATEGORY_REMINDER)
                .setOnlyAlertOnce(false)
                .build()
    
            try {
                manager.notify(notificationId(outcome.cycleId, outcome.packageName), notification)
                // Persist only after notify succeeds. If Android rejects the post,
                // the next successful sample can retry instead of losing the alert.
                if (!store.markReachedNotified(outcome.cycleId, outcome.packageName)) {
                    Log.w(TAG, "limit notification posted but episode latch could not be persisted")
                }
            } catch (security: SecurityException) {
                Log.w(TAG, "unable to post limit notification", security)
            }
    }

    private fun notificationId(cycleId: String, packageName: String): Int =
        ("$cycleId|$packageName").hashCode() and 0x7fffffff

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.monitor_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.monitor_channel_description)
            }
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
            manager.createNotificationChannel(
                NotificationChannel(
                    LIMIT_CHANNEL_ID,
                    getString(R.string.limit_reached_channel_name),
                    NotificationManager.IMPORTANCE_DEFAULT
                ).apply {
                    description = getString(R.string.limit_reached_channel_description)
                }
            )
        }
    }

    private fun buildNotification(): Notification {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(getString(R.string.monitor_notification_title))
            .setContentText(getString(R.string.monitor_notification_text))
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .build()
    }

    private companion object {
        const val TAG = "TimeWiseMonitor"
        const val CHANNEL_ID = "timewise_monitor"
        const val NOTIFICATION_ID = 1001
        const val LIMIT_CHANNEL_ID = "timewise_limit_reached"
        const val SAMPLE_INTERVAL_MILLIS = 2_000L
        /** Four missed sample cycles; safely above transient scheduler jitter. */
        const val SAMPLING_STALL_THRESHOLD_MILLIS = 8_000L
    }
}

/**
 * A system reminder must never be published unless its recoverable in-app
 * pending record was committed successfully. Keeping this decision isolated
 * makes the persistence-failure path directly testable.
 */
internal fun publishReminderOnlyIfPersisted(
    persistPending: () -> Boolean,
    publish: () -> Unit
): Boolean {
    if (!persistPending()) return false
    publish()
    return true
}
