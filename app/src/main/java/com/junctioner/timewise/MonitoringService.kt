package com.junctioner.timewise

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.util.Log
import com.junctioner.timewise.data.OverLimitStatus
import com.junctioner.timewise.data.SessionEndReason
import com.junctioner.timewise.limit.LimitOutcome
import com.junctioner.timewise.data.TimeWiseDatabase
import com.junctioner.timewise.timer.TimerCoordinator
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
    private val coordinator by lazy { TimerCoordinator(database) }
    private val probe by lazy { UsageStatsProbe(this) }
    private var permissionLost = false
    private var notifiedCycleId: String? = null
    private val notifiedPackages = mutableSetOf<String>()

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        startForeground(NOTIFICATION_ID, buildNotification())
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

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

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
        if (result.status == "未授权使用情况访问") {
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
        val outcome = coordinator.onForegroundState(state)
        checkLimitReached(outcome)
    }

    /** 达到每日限额且无可用延长时，每周期每应用提醒一次（PRD 3.1 普通限制）。 */
    private fun checkLimitReached(outcome: LimitOutcome?) {
        if (outcome == null || outcome.evaluation.status != OverLimitStatus.LIMIT_REACHED) return
        val cycleId = outcome.cycleId
        if (cycleId != notifiedCycleId) {
            notifiedCycleId = cycleId
            notifiedPackages.clear()
        }
        if (notifiedPackages.add(outcome.packageName)) {
            notifyLimitReached()
        }
    }

    private fun notifyLimitReached() {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this, 1, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setContentTitle(getString(R.string.limit_reached_notification_title))
            .setContentText(getString(R.string.limit_reached_notification_text))
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .build()
        getSystemService(NotificationManager::class.java)
            .notify(LIMIT_REACHED_NOTIFICATION_ID, notification)
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.monitor_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.monitor_channel_description)
            }
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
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
        const val LIMIT_REACHED_NOTIFICATION_ID = 1002
        const val SAMPLE_INTERVAL_MILLIS = 2_000L
    }
}
