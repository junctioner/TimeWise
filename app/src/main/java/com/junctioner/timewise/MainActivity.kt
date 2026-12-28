package com.junctioner.timewise

import android.app.AppOpsManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class LaunchableApp(val label: String, val packageName: String)

class MainActivity : ComponentActivity() {
    private val refreshKey = mutableStateOf(0)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        startForegroundService(Intent(this, MonitoringService::class.java))
        setContent {
            MaterialTheme {
                Surface(Modifier.fillMaxSize()) {
                    ProbeScreen(this, refreshKey.value) { refreshKey.value++ }
                }
            }
        }
    }
    override fun onResume() {
        super.onResume()
        refreshKey.value++
    }
}

@Composable
private fun ProbeScreen(context: Context, refreshKey: Int, onRefresh: () -> Unit) {
    val apps = remember(refreshKey) { loadLaunchableApps(context) }
    val permissionGranted = remember(refreshKey) { hasUsageAccess(context) }
    val probe = remember(context) { UsageStatsProbe(context) }
    var result by remember(permissionGranted) {
        mutableStateOf(if (permissionGranted) probe.readForeground() else ForegroundResult.unavailable("未授权使用情况访问"))
    }
    LaunchedEffect(permissionGranted) {
        if (permissionGranted) while (true) {
            result = probe.readForeground()
            delay(2000)
        }
    }
    val timeFormatter = remember { SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault()) }

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item {
            Text("专注时光 · M1 技术验证", style = MaterialTheme.typography.headlineSmall)
            Text("仅验证应用列表与前台应用识别，不包含限额和统计功能。")
            Text("使用情况访问权限：" + if (permissionGranted) "已授权" else "未授权")
            Button(onClick = {
                context.startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }) { Text("打开使用情况访问设置") }
            Button(onClick = onRefresh) { Text("刷新状态与应用列表") }
            Text("识别状态：${result.status}")
            Text("当前前台包名：${result.packageName ?: "暂无"}")
            Text("最近一次状态转换：${result.eventType}")
            Text("状态转换时间：${result.eventTimeMillis}")
            Divider()
            Text("最近一条原始事件包名：${result.rawEventPackageName ?: "暂无"}")
            Text("最近一条原始事件类型：${result.rawEventType}")
            Text("最近一条原始事件时间：${result.rawEventTimeMillis}")
            Text("本轮读取事件数量：${result.eventsRead}")
        }

        item {
            Text("前台应用识别历史（按时间顺序）", style = MaterialTheme.typography.titleMedium)
            Text("记录每次进入前台的包名；最多保留最近 100 条。", style = MaterialTheme.typography.bodySmall)
            if (result.history.isEmpty()) {
                Text("暂无前台应用记录", style = MaterialTheme.typography.bodyMedium)
            }
        }
        items(
            items = result.history,
            key = { "${it.timestamp}-${it.packageName}-${it.eventType}" }
        ) { record ->
            Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                Text(timeFormatter.format(Date(record.timestamp)), style = MaterialTheme.typography.bodySmall)
                Text(record.packageName, style = MaterialTheme.typography.bodyLarge)
                Text(record.eventType, style = MaterialTheme.typography.bodySmall)
            }
            Divider()
        }

        item {
            Text("启动器应用数量：${apps.size}")
            Text("已安装应用（可从启动器启动）", style = MaterialTheme.typography.titleMedium)
        }
        items(apps, key = { it.packageName }) { app ->
            Column(Modifier.fillMaxWidth()) {
                Text(app.label, style = MaterialTheme.typography.bodyLarge)
                Text(app.packageName, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

private fun hasUsageAccess(context: Context): Boolean {
    val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
    return appOps.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, android.os.Process.myUid(), context.packageName) == AppOpsManager.MODE_ALLOWED
}

private fun loadLaunchableApps(context: Context): List<LaunchableApp> {
    val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
    return context.packageManager.queryIntentActivities(intent, 0)
        .map { LaunchableApp(it.loadLabel(context.packageManager).toString(), it.activityInfo.packageName) }
        .distinctBy { it.packageName }
        .sortedBy { it.label.lowercase() }
}
