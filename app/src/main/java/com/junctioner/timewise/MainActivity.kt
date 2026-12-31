package com.junctioner.timewise

import android.Manifest
import android.app.AppOpsManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.junctioner.timewise.data.BootCount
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

data class LimitPrompt(
    val packageName: String,
    val appLabel: String,
    val cycleId: String,
    val usedSeconds: Long,
    val limitSeconds: Long
)

class MainActivity : ComponentActivity() {
    private val refreshKey = mutableStateOf(0)
    private val limitPrompt = mutableStateOf<LimitPrompt?>(null)
    private val showNotificationPermissionPrompt = mutableStateOf(false)
    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        showNotificationPermissionPrompt.value = false
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        limitPrompt.value = intent.toLimitPrompt()
            ?: LimitNotificationStore(this).latestPending(LocalDate.now().format(DateTimeFormatter.ISO_LOCAL_DATE))?.toLimitPrompt()
        if (MonitorEnabledStore.isEnabled(this)) {
            startForegroundService(Intent(this, MonitoringService::class.java))
            maybeRequestNotificationPermission()
        }
        setContent {
            MaterialTheme {
                Surface(Modifier.fillMaxSize()) {
                    val prompt = limitPrompt.value
                    if (prompt == null) {
                        ProbeScreen(this, refreshKey.value) { refreshKey.value++ }
                    } else {
                        LimitReachedScreen(this, prompt) { acknowledgeLimitPrompt(prompt) }
                    }
                    if (prompt == null && showNotificationPermissionPrompt.value) {
                        AlertDialog(
                            onDismissRequest = { showNotificationPermissionPrompt.value = false },
                            title = { Text(getString(R.string.notification_permission_title)) },
                            text = { Text(getString(R.string.notification_permission_body)) },
                            confirmButton = {
                                TextButton(onClick = {
                                    showNotificationPermissionPrompt.value = false
                                    notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                                }) { Text(getString(R.string.notification_permission_allow)) }
                            },
                            dismissButton = {
                                TextButton(onClick = {
                                    showNotificationPermissionPrompt.value = false
                                }) { Text(getString(R.string.notification_permission_later)) }
                            }
                        )
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        limitPrompt.value = intent.toLimitPrompt()
            ?: LimitNotificationStore(this).latestPending(LocalDate.now().format(DateTimeFormatter.ISO_LOCAL_DATE))?.toLimitPrompt()
    }

    override fun onResume() {
        super.onResume()
        refreshKey.value++
    }

    private fun maybeRequestNotificationPermission() {
        if (Build.VERSION.SDK_INT < 33 ||
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        ) return
        val preferences = getSharedPreferences("timewise_permission_prompts", MODE_PRIVATE)
        if (!preferences.getBoolean("notification_prompt_shown", false)) {
            preferences.edit().putBoolean("notification_prompt_shown", true).apply()
            showNotificationPermissionPrompt.value = true
        }
    }

    private fun acknowledgeLimitPrompt(prompt: LimitPrompt) {
        LimitNotificationStore(this).clearPending(prompt.cycleId, prompt.packageName)
        limitPrompt.value = null
        returnToHome()
    }

    private fun returnToHome() {
        startActivity(
            Intent(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_HOME)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
        finish()
    }

    companion object {
        const val EXTRA_LIMIT_PACKAGE = "com.junctioner.timewise.extra.LIMIT_PACKAGE"
        const val EXTRA_LIMIT_APP_LABEL = "com.junctioner.timewise.extra.LIMIT_APP_LABEL"
        const val EXTRA_LIMIT_CYCLE = "com.junctioner.timewise.extra.LIMIT_CYCLE"
        const val EXTRA_LIMIT_USED_SECONDS = "com.junctioner.timewise.extra.LIMIT_USED_SECONDS"
        const val EXTRA_LIMIT_SECONDS = "com.junctioner.timewise.extra.LIMIT_SECONDS"
    }
}

private fun PendingLimitReminder.toLimitPrompt(): LimitPrompt =
    LimitPrompt(
        packageName = packageName,
        appLabel = appLabel,
        cycleId = cycleId,
        usedSeconds = usedSeconds,
        limitSeconds = limitSeconds
    )

private fun Intent.toLimitPrompt(): LimitPrompt? {
    val packageName = getStringExtra(MainActivity.EXTRA_LIMIT_PACKAGE) ?: return null
    return LimitPrompt(
        packageName = packageName,
        appLabel = getStringExtra(MainActivity.EXTRA_LIMIT_APP_LABEL) ?: packageName,
        cycleId = getStringExtra(MainActivity.EXTRA_LIMIT_CYCLE) ?: return null,
        usedSeconds = getLongExtra(MainActivity.EXTRA_LIMIT_USED_SECONDS, 0L),
        limitSeconds = getLongExtra(MainActivity.EXTRA_LIMIT_SECONDS, 0L)
    )
}

@Composable
private fun LimitReachedScreen(
    context: Context,
    prompt: LimitPrompt,
    onReturnHome: () -> Unit
) {
    BackHandler(onBack = onReturnHome)
    val database = remember(context) { TimeWiseDatabase.build(context) }
    val scope = rememberCoroutineScope()
    var availability by remember(prompt.packageName, prompt.cycleId) {
        mutableStateOf<ManagedAppLimitRepository.ExtensionAvailability?>(null)
    }
    var extensionBusy by remember { mutableStateOf(false) }
    var availabilityLoadFailed by remember { mutableStateOf(false) }
    var extensionMessage by remember { mutableStateOf<String?>(null) }
    var extensionGranted by remember { mutableStateOf(false) }
    var extensionCleanupFailed by remember { mutableStateOf(false) }

    DisposableEffect(database) {
        onDispose { database.close() }
    }

    fun refreshAvailability() {
        scope.launch {
            availability = null
            availabilityLoadFailed = false
            val result = runCatching {
                withContext(Dispatchers.IO) {
                    ManagedAppLimitRepository.extensionAvailability(
                        database = database,
                        packageName = prompt.packageName,
                        cycleId = prompt.cycleId
                    )
                }
            }
            availability = result.getOrNull()
            availabilityLoadFailed = result.isFailure
        }
    }

    LaunchedEffect(database, prompt.packageName, prompt.cycleId) {
        refreshAvailability()
    }

    fun grantExtension(durationSeconds: Long) {
        if (!MonitorEnabledStore.isEnabled(context)) {
            extensionMessage = "监控与限制已关闭，无法申请延长。请先主动重新开启。"
            return
        }
        if (prompt.usedSeconds < prompt.limitSeconds) {
            extensionMessage = "当前记录尚未达到限额，不能申请延长。"
            return
        }
        scope.launch {
            extensionBusy = true
            extensionMessage = null
            try {
                val updatedAvailability = withContext(Dispatchers.IO) {
                    val nowMs = System.currentTimeMillis()
                    val grantBootCount = BootCount.current(context)
                    require(grantBootCount >= 0L) {
                        "当前设备无法读取启动标识，暂不能安全创建延长授权。"
                    }
                    ManagedAppLimitRepository.grantExtension(
                        database = database,
                        packageName = prompt.packageName,
                        durationSeconds = durationSeconds,
                        cycleId = prompt.cycleId,
                        nowMs = nowMs,
                        grantBootCount = grantBootCount
                    )
                    val reminderStateCleared = clearExtensionReminderState {
                        LimitNotificationStore(context)
                            .clearForExtension(prompt.cycleId, prompt.packageName)
                    }
                    Pair(
                        ManagedAppLimitRepository.extensionAvailability(
                            database = database,
                            packageName = prompt.packageName,
                            cycleId = prompt.cycleId
                        ),
                        reminderStateCleared
                    )
                }
                availability = updatedAvailability.first
                extensionGranted = true
                extensionCleanupFailed = !updatedAvailability.second
                extensionMessage = if (updatedAvailability.second) {
                    "已授权延长 " + (durationSeconds / 60L) +
                        " 分钟。只在该应用处于有效前台时消耗。"
                } else {
                    "延长 " + (durationSeconds / 60L) +
                        " 分钟已成功授权，但旧提醒状态清理失败。请重试清理；不要再次申请延长。"
                }
            } catch (t: Throwable) {
                val detail = t.message.orEmpty()
                extensionMessage = if (detail.contains("daily limit must be reached", ignoreCase = true)) {
                    "已结算的使用记录尚未达到限额。请等待监控完成当前会话结算，再重新申请；未结算时不会创建授权。"
                } else {
                    t.message ?: "申请延长失败，请稍后重试。"
                }
                refreshAvailability()
            } finally {
                extensionBusy = false
            }
        }
    }

    fun retryExtensionReminderCleanup() {
        scope.launch {
            val cleared = withContext(Dispatchers.IO) {
                LimitNotificationStore(context)
                    .clearForExtension(prompt.cycleId, prompt.packageName)
            }
            extensionCleanupFailed = !cleared
            extensionMessage = if (cleared) {
                "旧提醒状态已成功清理。延长授权仍有效。"
            } else {
                "提醒状态仍未清理成功。请稍后重试；不要再次申请延长。"
            }
        }
    }

    fun returnToTargetApp() {
        val launchIntent = context.packageManager.getLaunchIntentForPackage(prompt.packageName)
        if (launchIntent == null) {
            extensionMessage = "无法启动该应用，请从桌面手动打开。"
        } else {
            runCatching { context.startActivity(launchIntent) }
                .onFailure {
                    extensionMessage = "打开应用失败：" + (it.message ?: it.javaClass.simpleName)
                }
        }
    }

    Column(
        modifier = Modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally
    ) {
        Text(
            text = stringResource(R.string.limit_page_title),
            style = MaterialTheme.typography.headlineMedium
        )
        Spacer(Modifier.height(20.dp))
        Text(prompt.appLabel, style = MaterialTheme.typography.titleLarge)
        Spacer(Modifier.height(8.dp))
        Text(
            "今日已使用 " + ((prompt.usedSeconds.coerceAtLeast(0L) + 59L) / 60L) +
                " 分钟 / 每日限额 " + ((prompt.limitSeconds.coerceAtLeast(0L) + 59L) / 60L) + " 分钟",
            style = MaterialTheme.typography.bodyLarge
        )
        Spacer(Modifier.height(16.dp))
        Text(
            stringResource(R.string.limit_page_body),
            style = MaterialTheme.typography.bodyMedium
        )
        Spacer(Modifier.height(16.dp))
        when {
            availability == null && availabilityLoadFailed -> {
                Text("暂时无法读取今日延长授权状态。", style = MaterialTheme.typography.bodySmall)
                OutlinedButton(
                    enabled = !extensionBusy,
                    onClick = { refreshAvailability() }
                ) { Text("重新读取授权状态") }
            }
            availability == null -> Text("正在读取今日延长授权状态…", style = MaterialTheme.typography.bodySmall)
            else -> {
                Text(
                    "今日已申请延长：" + availability!!.grantedCount + "/" +
                        LimitRules.MAX_EXTENSIONS_PER_CYCLE + " 次；剩余 " +
                        availability!!.remainingGrants + " 次",
                    style = MaterialTheme.typography.bodySmall
                )
                if (availability!!.remainingActiveSeconds > 0L) {
                    Text(
                        "当前剩余延长时间：" + availability!!.remainingActiveSeconds / 60L + " 分钟",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
                if (availability!!.remainingGrants > 0) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            enabled = !extensionBusy,
                            onClick = { grantExtension(LimitRules.EXTENSION_5_MINUTES_SECONDS) }
                        ) { Text("延长 5 分钟") }
                        OutlinedButton(
                            enabled = !extensionBusy,
                            onClick = { grantExtension(LimitRules.EXTENSION_10_MINUTES_SECONDS) }
                        ) { Text("延长 10 分钟") }
                    }
                } else {
                    Text("今日延长次数已用完。", style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        if (extensionBusy) {
            Text("正在保存延长授权…", style = MaterialTheme.typography.bodySmall)
        }
        extensionMessage?.let {
            Text(it, style = MaterialTheme.typography.bodySmall)
        }
        Spacer(Modifier.height(16.dp))
        if (extensionCleanupFailed) {
            OutlinedButton(
                enabled = !extensionBusy,
                onClick = { retryExtensionReminderCleanup() }
            ) {
                Text("重试清理旧提醒状态")
            }
        }
        if (extensionGranted) {
            Button(onClick = { returnToTargetApp() }) {
                Text("返回应用继续使用")
            }
        }
        Spacer(Modifier.height(8.dp))
        OutlinedButton(onClick = onReturnHome) {
            Text(stringResource(R.string.limit_page_return_home))
        }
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
