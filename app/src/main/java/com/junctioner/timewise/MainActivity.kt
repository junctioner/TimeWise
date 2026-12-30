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
import com.junctioner.timewise.data.LimitRuleEntity
import com.junctioner.timewise.data.ManagedAppLimitRepository
import com.junctioner.timewise.data.ManagedAppEntity
import com.junctioner.timewise.data.ManagementStatus
import com.junctioner.timewise.data.TimeWiseDatabase
import com.junctioner.timewise.limit.LimitRules
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Date
import java.util.Locale

data class LaunchableApp(val label: String, val packageName: String)

class MainActivity : ComponentActivity() {
    private val refreshKey = mutableStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (MonitorEnabledStore.isEnabled(this)) {
            startForegroundService(Intent(this, MonitoringService::class.java))
        }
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
    var permissionGranted by remember { mutableStateOf(hasUsageAccess(context)) }
    val probe = remember(context) { UsageStatsProbe(context) }
    val database = remember(context) { TimeWiseDatabase.build(context) }
    val scope = rememberCoroutineScope()
    var managedApps by remember { mutableStateOf<Map<String, ManagedAppEntity>>(emptyMap()) }
    var limitRules by remember { mutableStateOf<Map<String, LimitRuleEntity>>(emptyMap()) }
    var managementError by remember { mutableStateOf<String?>(null) }
    var managementBusyPackage by remember { mutableStateOf<String?>(null) }
    var editingLimitApp by remember { mutableStateOf<LaunchableApp?>(null) }
    var limitInputMinutes by remember { mutableStateOf("") }

    DisposableEffect(database) {
        onDispose { database.close() }
    }

    LaunchedEffect(database, refreshKey) {
        try {
            val loaded = withContext(Dispatchers.IO) {
                ManagedAppLimitRepository.ensureDefaultRulesForActiveApps(
                    database = database,
                    nowMs = System.currentTimeMillis()
                )
                Pair(
                    database.managedAppDao().listAll().associateBy { it.packageName },
                    database.managedAppDao().listActive().mapNotNull { app ->
                        database.limitRuleDao().get(app.packageName)?.let { app.packageName to it }
                    }.toMap()
                )
            }
            managedApps = loaded.first
            limitRules = loaded.second
            managementError = null
        } catch (t: Throwable) {
            managementError = t.message ?: t.javaClass.simpleName
        }
    }

    var result by remember(permissionGranted) {
        mutableStateOf(
            if (permissionGranted) probe.readForeground()
            else ForegroundResult.unavailable("未授权使用情况访问")
        )
    }
    var selectedPage by remember { mutableStateOf(0) }

    // 使用情况访问权限可在系统设置中随时撤销或恢复，定期同步避免界面显示过期状态。
    LaunchedEffect(Unit) {
        while (true) {
            val granted = hasUsageAccess(context)
            if (granted != permissionGranted) permissionGranted = granted
            delay(2_000L)
        }
    }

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
    val dateFormatter = remember { DateTimeFormatter.ISO_LOCAL_DATE }

    fun setManaged(app: LaunchableApp, existing: ManagedAppEntity?) {
        scope.launch {
            managementBusyPackage = app.packageName
            try {
                withContext(Dispatchers.IO) {
                    val now = System.currentTimeMillis()
                    val entity = if (existing?.managementStatus == ManagementStatus.ACTIVE) {
                        existing.copy(managementStatus = ManagementStatus.REMOVED)
                    } else {
                        ManagedAppEntity(
                            packageName = app.packageName,
                            appLabel = app.label,
                            addedAtMs = now,
                            managementStatus = ManagementStatus.ACTIVE,
                            effectiveFromDate = LocalDate.now().plusDays(1).format(dateFormatter)
                        )
                    }
                    ManagedAppLimitRepository.upsertManagedApp(
                        database = database,
                        app = entity,
                        nowMs = now
                    )
                }
                val loaded = withContext(Dispatchers.IO) {
                    Pair(
                        database.managedAppDao().listAll().associateBy { it.packageName },
                        database.managedAppDao().listActive().mapNotNull { item ->
                            database.limitRuleDao().get(item.packageName)?.let { item.packageName to it }
                        }.toMap()
                    )
                }
                managedApps = loaded.first
                limitRules = loaded.second
                managementError = null
            } catch (t: Throwable) {
                managementError = t.message ?: t.javaClass.simpleName
            } finally {
                managementBusyPackage = null
            }
        }
    }

    fun saveLimit(app: LaunchableApp) {
        val minutes = limitInputMinutes.toLongOrNull()
        if (minutes == null || minutes <= 0L || minutes > Long.MAX_VALUE / 60L) {
            managementError = "每日限额请输入大于 0 的整数分钟数"
            return
        }
        scope.launch {
            managementBusyPackage = app.packageName
            try {
                withContext(Dispatchers.IO) {
                    val now = System.currentTimeMillis()
                    ManagedAppLimitRepository.scheduleLimitChange(
                        database = database,
                        packageName = app.packageName,
                        newLimitMinutes = minutes,
                        nowMs = now
                    )
                }
                limitRules = withContext(Dispatchers.IO) {
                    database.managedAppDao().listActive().mapNotNull { item ->
                        database.limitRuleDao().get(item.packageName)?.let { item.packageName to it }
                    }.toMap()
                }
                editingLimitApp = null
                managementError = null
            } catch (t: Throwable) {
                managementError = t.message ?: t.javaClass.simpleName
            } finally {
                managementBusyPackage = null
            }
        }
    }

    Column(Modifier.fillMaxSize()) {
        MonitorHealthPanel(context, refreshKey)
        Text(
            "专注时光 · M2 前台监控",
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
                        Text(
                            "加入管理后从次日开始统计和限制；移除管理不会删除已有历史记录。",
                            style = MaterialTheme.typography.bodySmall
                        )
                        OutlinedButton(onClick = onRefresh) {
                            Text("刷新应用列表")
                        }
                        managementError?.let {
                            Text("管理操作失败：$it", color = MaterialTheme.colorScheme.error)
                        }
                    }
                    items(apps, key = { it.packageName }) { app ->
                        val managed = managedApps[app.packageName]
                        val isActive = managed?.managementStatus == ManagementStatus.ACTIVE
                        Column(
                            Modifier.fillMaxWidth().padding(vertical = 6.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Text(app.label, style = MaterialTheme.typography.titleMedium)
                            Text(app.packageName, style = MaterialTheme.typography.bodySmall)
                            if (isActive) {
                                Text(
                                    "管理中 · ${managed?.effectiveFromDate} 生效",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.primary
                                )
                                val rule = limitRules[app.packageName]
                                if (rule != null) {
                                    Text(
                                        "当前每日额度：${rule.activeLimitSeconds / 60L} 分钟",
                                        style = MaterialTheme.typography.bodySmall
                                    )
                                    if (rule.pendingLimitSeconds != null && rule.pendingEffectiveDate != null) {
                                        Text(
                                            "待生效：${rule.pendingLimitSeconds / 60L} 分钟（${rule.pendingEffectiveDate} 起）",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.primary
                                        )
                                    }
                                }
                            } else if (managed?.managementStatus == ManagementStatus.REMOVED) {
                                Text("曾加入管理，当前已移除", style = MaterialTheme.typography.bodySmall)
                            }
                            Row {
                                if (isActive) {
                                    OutlinedButton(
                                        enabled = managementBusyPackage != app.packageName,
                                        onClick = {
                                            limitInputMinutes = ((limitRules[app.packageName]?.activeLimitSeconds
                                                ?: LimitRules.DEFAULT_ACTIVE_LIMIT_SECONDS) / 60L).toString()
                                            editingLimitApp = app
                                        }
                                    ) { Text("调整限额") }
                                    OutlinedButton(
                                        enabled = managementBusyPackage != app.packageName,
                                        onClick = { setManaged(app, managed) }
                                    ) { Text("移除管理") }
                                } else {
                                    Button(
                                        enabled = managementBusyPackage != app.packageName,
                                        onClick = { setManaged(app, managed) }
                                    ) { Text("加入管理") }
                                }
                                if (managementBusyPackage == app.packageName) {
                                    Text("处理中…", modifier = Modifier.padding(start = 10.dp, top = 12.dp))
                                }
                            }
                        }
                        Divider()
                    }
                }
            }

            else -> DatabaseInspectorScreen(context, refreshKey, onRefresh)
        }
    }

    editingLimitApp?.let { app ->
        AlertDialog(
            onDismissRequest = { editingLimitApp = null },
            title = { Text("调整每日限额") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(app.label)
                    OutlinedTextField(
                        value = limitInputMinutes,
                        onValueChange = { value -> limitInputMinutes = value.filter { it.isDigit() } },
                        label = { Text("每日限额（分钟）") },
                        singleLine = true
                    )
                    Text(
                        "修改后次日生效；今天继续执行当前额度。同一天再次修改会覆盖之前的待生效设置。",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = managementBusyPackage != app.packageName,
                    onClick = { saveLimit(app) }
                ) { Text("保存") }
            },
            dismissButton = {
                TextButton(onClick = { editingLimitApp = null }) { Text("取消") }
            }
        )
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
        .filterNot { it.packageName == context.packageName }
        .sortedBy { it.label.lowercase() }
}
