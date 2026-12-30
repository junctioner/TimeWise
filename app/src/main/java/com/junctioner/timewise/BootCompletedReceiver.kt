package com.junctioner.timewise

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * PRD 8.1：设备重启后恢复必要监控状态，并重新确认前台应用后再继续计时。
 *
 * 仅恢复监控服务；UsageStatsProbe 在进程/开机后的有界证据窗口内重新确认前台，
 * 不会把关机前未 PAUSED 的旧事件当作重启后前台，也不补算中断区间。
 * 用户主动关闭监控时不自启（PRD 8.13）。
 */
class BootCompletedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        Log.i(TAG, "onReceive action=${intent.action}")
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val enabled = MonitorEnabledStore.isEnabled(context)
        Log.i(TAG, "monitorEnabled=$enabled")
        if (!enabled) return
        try {
            context.startForegroundService(Intent(context, MonitoringService::class.java))
        } catch (t: Throwable) {
            Log.w(TAG, "boot foreground service start failed", t)
            MonitorHealthStore.markUnavailable(
                context,
                "开机自启受系统限制，请手动打开专注时光恢复监控"
            )
        }
    }

    private companion object {
        const val TAG = "TimeWiseBoot"
    }
}
