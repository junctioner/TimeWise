package com.junctioner.timewise

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.provider.Settings
import android.view.accessibility.AccessibilityManager
import android.accessibilityservice.AccessibilityServiceInfo
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

data class LaunchableApp(val label: String, val packageName: String)

class MainActivity : ComponentActivity() {
    private val refreshKey = mutableStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                Surface(Modifier.fillMaxSize()) {
                    ProbeScreen(this, refreshKey.value, { refreshKey.value++ }) {
                        startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                    }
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
private fun ProbeScreen(
    context: Context,
    refreshKey: Int,
    onRefresh: () -> Unit,
    onOpenSettings: () -> Unit
) {
    val apps = remember(refreshKey) { loadLaunchableApps(context) }
    val prefs = remember(refreshKey) {
        context.getSharedPreferences(ForegroundProbeService.PREFS, Context.MODE_PRIVATE)
    }
    val manager = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as AccessibilityManager
    val serviceEnabled = manager.getEnabledAccessibilityServiceList(
        AccessibilityServiceInfo.FEEDBACK_ALL_MASK
    ).any {
        it.resolveInfo.serviceInfo.packageName == context.packageName &&
            it.resolveInfo.serviceInfo.name == ForegroundProbeService::class.java.name
    }

    Column(
        Modifier.fillMaxSize().padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("专注时光 · M1 技术验证", style = MaterialTheme.typography.headlineSmall)
        Text("仅验证应用列表与前台包名识别，不包含限额和统计功能。")
        Text("无障碍服务：" + if (serviceEnabled) "系统设置中已启用" else "未启用")
        Button(onClick = onOpenSettings) { Text("打开无障碍设置") }
        Button(onClick = onRefresh) { Text("刷新状态与应用列表") }
        Text("最近识别的包名：" + (prefs.getString(ForegroundProbeService.KEY_LAST_PACKAGE, "暂无") ?: "暂无"))
        Text("最近事件：" + (prefs.getString(ForegroundProbeService.KEY_EVENT_TYPE, "暂无") ?: "暂无"))
        Text("事件时间：" + prefs.getLong(ForegroundProbeService.KEY_EVENT_TIME, 0L).toString())
        Text("启动器应用数量：" + apps.size.toString())
        Text("已安装应用（可从启动器启动）", style = MaterialTheme.typography.titleMedium)
        LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            items(apps, key = { it.packageName }) { app ->
                Row(Modifier.fillMaxWidth()) {
                    Column {
                        Text(app.label, style = MaterialTheme.typography.bodyLarge)
                        Text(app.packageName, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }
}

private fun loadLaunchableApps(context: Context): List<LaunchableApp> {
    val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
    return context.packageManager.queryIntentActivities(intent, PackageManager.MATCH_ALL)
        .map {
            LaunchableApp(
                it.loadLabel(context.packageManager).toString(),
                it.activityInfo.packageName
            )
        }
        .distinctBy { it.packageName }
        .sortedBy { it.label.lowercase() }
}
