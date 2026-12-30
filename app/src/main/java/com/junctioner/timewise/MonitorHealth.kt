package com.junctioner.timewise

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 用户主动开关监控（PRD 2、8.13）；默认开启，关闭时不启动服务也不补算。 */
object MonitorEnabledStore {
    private const val PREFS = "monitor_enabled"
    private const val KEY_ENABLED = "enabled"

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun isEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_ENABLED, true)

    /** Commit synchronously so a service/receiver cannot observe a stale enabled flag. */
    fun setEnabled(context: Context, enabled: Boolean): Boolean =
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).commit()
}

data class MonitorHealthSnapshot(
    val serviceStarted: Boolean,
    val lastSampleAt: Long,
    val lastSampleElapsed: Long,
    val lastPackage: String?,
    val lastEventType: String?,
    val lastError: String?
) {
    fun isHealthy(nowElapsed: Long = SystemClock.elapsedRealtime()): Boolean =
        serviceStarted && lastError == null && lastSampleAt > 0L &&
            nowElapsed - lastSampleElapsed in 0..15_000L
}

object MonitorHealthStore {
    private const val PREFS = "monitor_health"
    private const val KEY_RUNNING = "service_running"
    private const val KEY_SAMPLE_ELAPSED = "last_sample_elapsed"
    private const val KEY_SAMPLE_WALL = "last_sample_wall"
    private const val KEY_PACKAGE = "last_package"
    private const val KEY_EVENT = "last_event"
    private const val KEY_ERROR = "last_error"

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun markServiceStarted(context: Context) {
        prefs(context).edit().putBoolean(KEY_RUNNING, true).apply()
    }

    fun markServiceStopped(context: Context) {
        prefs(context).edit().putBoolean(KEY_RUNNING, false).apply()
    }

    fun markSampleSuccess(context: Context, packageName: String?, eventType: String?) {
        prefs(context).edit()
            .putBoolean(KEY_RUNNING, true)
            .putLong(KEY_SAMPLE_ELAPSED, SystemClock.elapsedRealtime())
            .putLong(KEY_SAMPLE_WALL, System.currentTimeMillis())
            .putString(KEY_PACKAGE, packageName)
            .putString(KEY_EVENT, eventType)
            .remove(KEY_ERROR)
            .apply()
    }

    fun markSampleFailure(context: Context, error: Throwable) {
        prefs(context).edit()
            .putString(KEY_ERROR, error.message ?: error.javaClass.simpleName)
            .apply()
    }

    fun markUnavailable(context: Context, reason: String) {
        prefs(context).edit().putString(KEY_ERROR, reason).apply()
    }

    fun snapshot(context: Context): MonitorHealthSnapshot {
        val p = prefs(context)
        return MonitorHealthSnapshot(
            serviceStarted = p.getBoolean(KEY_RUNNING, false),
            lastSampleAt = p.getLong(KEY_SAMPLE_WALL, 0L),
            lastSampleElapsed = p.getLong(KEY_SAMPLE_ELAPSED, 0L),
            lastPackage = p.getString(KEY_PACKAGE, null),
            lastEventType = p.getString(KEY_EVENT, null),
            lastError = p.getString(KEY_ERROR, null)
        )
    }
}

@Composable
fun MonitorHealthPanel(context: Context, refreshKey: Int) {
    var snapshot by remember { mutableStateOf(MonitorHealthStore.snapshot(context)) }
    var enabled by remember { mutableStateOf(MonitorEnabledStore.isEnabled(context)) }
    var showDisableConfirmation by remember { mutableStateOf(false) }
    var controlError by remember { mutableStateOf<String?>(null) }
    var now by remember { mutableStateOf(SystemClock.elapsedRealtime()) }
    val formatter = remember { SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()) }

    LaunchedEffect(refreshKey) {
        while (true) {
            snapshot = MonitorHealthStore.snapshot(context)
            enabled = MonitorEnabledStore.isEnabled(context)
            now = SystemClock.elapsedRealtime()
            delay(2_000L)
        }
    }

    val healthy = enabled && snapshot.isHealthy(now)
    Card(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        colors = CardDefaults.cardColors(
            containerColor = if (healthy || !enabled) MaterialTheme.colorScheme.secondaryContainer
            else MaterialTheme.colorScheme.errorContainer
        )
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Text(
                when {
                    !enabled -> "监控已关闭（用户主动关闭）"
                    healthy -> "监控服务正常"
                    else -> "监控不可用或状态未确认"
                },
                style = MaterialTheme.typography.titleSmall
            )
            Text(
                "最近成功采样：" +
                    if (snapshot.lastSampleAt > 0L) formatter.format(Date(snapshot.lastSampleAt))
                    else "暂无成功采样",
                style = MaterialTheme.typography.bodySmall
            )
            Text(
                "最近识别：${snapshot.lastPackage ?: "暂无"} · ${snapshot.lastEventType ?: "—"}",
                style = MaterialTheme.typography.bodySmall
            )
            if (!enabled) {
                Text(
                    "关闭期间不监控、不限制，也不补算任何使用时长；重新开启后从重新确认前台状态的时刻继续计时。",
                    style = MaterialTheme.typography.bodySmall
                )
            } else if (!healthy) {
                Text(
                    snapshot.lastError?.let { "最近错误：$it" }
                        ?: "超过 15 秒未收到成功采样。厂商后台策略可能已冻结监控进程；冻结期间不补算使用时长。",
                    style = MaterialTheme.typography.bodySmall
                )
            }
            controlError?.let {
                Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = {
                    if (enabled) {
                        showDisableConfirmation = true
                    } else {
                        controlError = null
                        if (MonitorEnabledStore.setEnabled(context, true)) {
                            try {
                                context.startForegroundService(Intent(context, MonitoringService::class.java))
                                enabled = true
                            } catch (t: Throwable) {
                                MonitorEnabledStore.setEnabled(context, false)
                                controlError = "恢复监控失败：${t.message ?: t.javaClass.simpleName}"
                            }
                        } else {
                            controlError = "无法保存监控开关状态，请重试"
                        }
                    }
                }) {
                    Text(if (enabled) "关闭监控与限制" else "重新开启监控与限制")
                }
                OutlinedButton(onClick = {
                    val intent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    runCatching { context.startActivity(intent) }.onFailure {
                        context.startActivity(
                            Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        )
                    }
                }) {
                    Text("电池优化设置")
                }
            }
            Text(
                "华为设备可在「设置 > 电池 > 应用启动管理」中找到专注时光，关闭自动管理并允许自启动、关联启动和后台活动（若系统提供这些选项）。PCT-AL10（Android 10 / API 29）实测有效：关闭后前台服务进程 150 秒未被冻结；不同系统版本菜单名称可能不同，其他设备仍待验证。应用启动管理需手动进入，受系统限制无法由本应用直接跳转；上方按钮仅打开电池优化设置。",
                style = MaterialTheme.typography.bodySmall
            )
            if (showDisableConfirmation) {
                AlertDialog(
                    onDismissRequest = { showDisableConfirmation = false },
                    title = { Text("关闭监控与限制？") },
                    text = {
                        Text(
                            "关闭后，专注时光将停止前台应用监控和每日限额提醒/限制；关闭期间不记录、不补算使用时长。之后只有你主动重新开启，监控才会恢复。"
                        )
                    },
                    confirmButton = {
                        TextButton(onClick = {
                            controlError = null
                            if (MonitorEnabledStore.setEnabled(context, false)) {
                                showDisableConfirmation = false
                                enabled = false
                                context.stopService(Intent(context, MonitoringService::class.java))
                            } else {
                                controlError = "无法保存关闭状态，监控仍保持开启"
                            }
                        }) { Text("确认关闭") }
                    },
                    dismissButton = {
                        TextButton(onClick = { showDisableConfirmation = false }) { Text("取消") }
                    }
                )
            }
        }
    }
}
