package com.junctioner.timewise

import android.app.AppOpsManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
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
    val appLabels = remember(apps) { apps.associate { it.packageName to it.label } }
    val permissionGranted = remember(refreshKey) { hasUsageAccess(context) }
    val probe = remember(context) { UsageStatsProbe(context) }
    var result by remember(permissionGranted) {
        mutableStateOf(
            if (permissionGranted) probe.readForeground()
            else ForegroundResult.unavailable("未授权使用情况访问")
        )
    }
    var selectedPage by remember { mutableStateOf(0) }

    LaunchedEffect(permissionGranted) {
        if (permissionGranted) {
            while (true) {
                result = probe.readForeground()
                delay(2000)
            }
        }
    }

    val timeFormatter = remember {
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())
    }

    Column(Modifier.fillMaxSize()) {
        Text(
            "专注时光 · M1 技术验证",
            modifier = Modifier.padding(start = 20.dp, top = 20.dp, end = 20.dp, bottom = 4.dp),
            style = MaterialTheme.typography.headlineSmall
        )
        Text(
            "前台应用识别历史与已安装应用分别展示。",
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp),
            style = MaterialTheme.typography.bodySmall
        )

        TabRow(selectedTabIndex = selectedPage) {
            Tab(
                selected = selectedPage == 0,
                onClick = { selectedPage = 0 },
                text = { Text("识别历史") }
            )
            Tab(
                selected = selectedPage == 1,
                onClick = { selectedPage = 1 },
                text = { Text("已安装应用") }
            )
            Tab(
                selected = selectedPage == 2,
                onClick = { selectedPage = 2 },
                text = { Text("数据库") }
            )
        }

        when (selectedPage) {
            0 -> {
                LazyColumn(
                    modifier = Modifier.fillMaxSize().padding(horizontal = 20.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    item {
                        Text(
                            "使用情况访问权限：" + if (permissionGranted) "已授权" else "未授权",
                            style = MaterialTheme.typography.bodyMedium
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = {
                                context.startActivity(
                                    Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)
                                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                )
                            }) {
                                Text("权限设置")
                            }
                            OutlinedButton(onClick = onRefresh) {
                                Text("刷新")
                            }
                        }
                        Text("识别状态：${result.status}")
                        Text("当前前台应用：${result.packageName?.let { resolveAppLabel(context, it, appLabels) } ?: "暂无"}")
                        Divider()
                        Text(
                            "前台应用识别历史（最新记录在前）",
                            style = MaterialTheme.typography.titleMedium
                        )
                        Text(
                            "显示应用名称、包名和进入前台时间；最多保留最近 100 条。",
                            style = MaterialTheme.typography.bodySmall
                        )
                        if (result.history.isEmpty()) {
                            Text("暂无前台应用记录")
                        }
                    }

                    items(
                        items = result.history.sortedByDescending { it.timestamp },
                        key = { "${it.timestamp}-${it.packageName}-${it.eventType}" }
                    ) { record ->
                        Column(
                            Modifier.fillMaxWidth().padding(vertical = 6.dp)
                        ) {
                            Text(
                                timeFormatter.format(Date(record.timestamp)),
                                style = MaterialTheme.typography.bodySmall
                            )
                            Text(
                                resolveAppLabel(context, record.packageName, appLabels),
                                style = MaterialTheme.typography.titleMedium
                            )
                            Text(
                                record.packageName,
                                style = MaterialTheme.typography.bodySmall
                            )
                            Text(
                                record.eventType,
                                style = MaterialTheme.typography.labelSmall
                            )
                        }
                        Divider()
                    }
                }
            }

            1 -> {
                LazyColumn(
                    modifier = Modifier.fillMaxSize().padding(horizontal = 20.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    item {
                        Text(
                            "已安装应用（可从启动器启动）",
                            style = MaterialTheme.typography.titleMedium
                        )
                        Text("应用数量：${apps.size}", style = MaterialTheme.typography.bodySmall)
                        OutlinedButton(onClick = onRefresh) {
                            Text("刷新应用列表")
                        }
                    }
                    items(apps, key = { it.packageName }) { app ->
                        Column(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
                            Text(app.label, style = MaterialTheme.typography.titleMedium)
                            Text(app.packageName, style = MaterialTheme.typography.bodySmall)
                        }
                        Divider()
                    }
                }
            }
            else -> DatabaseInspectorScreen(context, refreshKey, onRefresh)
        }
    }
}

private fun resolveAppLabel(
    context: Context,
    packageName: String,
    knownLabels: Map<String, String>
): String {
    knownLabels[packageName]?.let { return it }
    return try {
        val applicationInfo = context.packageManager.getApplicationInfo(packageName, 0)
        context.packageManager.getApplicationLabel(applicationInfo).toString()
    } catch (_: PackageManager.NameNotFoundException) {
        packageName
    }
}

private fun hasUsageAccess(context: Context): Boolean {
    val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
    return appOps.checkOpNoThrow(
        AppOpsManager.OPSTR_GET_USAGE_STATS,
        android.os.Process.myUid(),
        context.packageName
    ) == AppOpsManager.MODE_ALLOWED
}

private fun loadLaunchableApps(context: Context): List<LaunchableApp> {
    val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
    return context.packageManager.queryIntentActivities(intent, 0)
        .map {
            LaunchableApp(
                it.loadLabel(context.packageManager).toString(),
                it.activityInfo.packageName
            )
        }
        .distinctBy { it.packageName }
        .sortedBy { it.label.lowercase() }
}
