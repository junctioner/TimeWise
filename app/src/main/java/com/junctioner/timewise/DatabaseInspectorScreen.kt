package com.junctioner.timewise

import android.content.Context
import android.os.SystemClock
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.junctioner.timewise.data.MonotonicBasis
import com.junctioner.timewise.data.TimeWiseDatabase
import com.junctioner.timewise.data.UsageSessionEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun DatabaseInspectorScreen(context: Context, refreshKey: Int, onRefresh: () -> Unit) {
    val database = remember(context) { TimeWiseDatabase.build(context) }
    var sessions by remember { mutableStateOf<List<UsageSessionEntity>>(emptyList()) }
    var error by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(true) }
    var elapsedNow by remember { mutableStateOf(SystemClock.elapsedRealtime()) }

    DisposableEffect(database) {
        onDispose { database.close() }
    }

    LaunchedEffect(database, refreshKey) {
        while (true) {
            try {
                sessions = withContext(Dispatchers.IO) {
                    database.usageSessionDao().listAllForInspector()
                }
                error = null
            } catch (t: Throwable) {
                error = t.message ?: t.javaClass.simpleName
            } finally {
                loading = false
            }
            elapsedNow = SystemClock.elapsedRealtime()
            delay(2_000)
        }
    }

    val validCount = sessions.count { it.endStatus?.name == "VALID" }
    val invalidCount = sessions.count { it.endStatus?.name == "INVALID" }
    val activeCount = sessions.count { it.sessionEndMs == null }
    val formatter = remember { SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()) }

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item {
            Column(Modifier.fillMaxWidth().padding(top = 12.dp)) {
                Text("本地数据库 · usage_sessions", style = MaterialTheme.typography.titleLarge)
                Text("直接读取应用 Room 数据库，只读查看，不导出、不修改记录。", style = MaterialTheme.typography.bodySmall)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = onRefresh) { Text("立即刷新") }
                    Text(if (loading) "读取中…" else "每 2 秒自动刷新", modifier = Modifier.padding(top = 14.dp))
                }
                if (error != null) {
                    Text("读取失败：$error", color = MaterialTheme.colorScheme.error)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SummaryCard("总记录", sessions.size.toString())
                    SummaryCard("有效", validCount.toString())
                    SummaryCard("无效", invalidCount.toString())
                    SummaryCard("进行中", activeCount.toString())
                }
                Text("记录按开始时间倒序排列", style = MaterialTheme.typography.bodySmall)
            }
        }

        if (sessions.isEmpty() && !loading && error == null) {
            item { Text("数据库中还没有会话记录。") }
        }

        items(sessions, key = { it.sessionId }) { session ->
            val durationSeconds = runCatching {
                val basis = MonotonicBasis.decode(session.monotonicBasis)
                basis.elapsedSeconds ?: (basis.accumulatedSeconds +
                    (elapsedNow - basis.startElapsedMs).coerceAtLeast(0L) / 1_000L)
            }.getOrNull()
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
            ) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("记录 #${session.sessionId} · ${session.packageName}", style = MaterialTheme.typography.titleSmall)
                    Text("周期：${session.cycleId}", style = MaterialTheme.typography.bodySmall)
                    Text("开始：${formatter.format(Date(session.sessionStartMs))}")
                    Text("结束：${session.sessionEndMs?.let { formatter.format(Date(it)) } ?: "进行中"}")
                    Text("时长：${durationSeconds?.let { formatDuration(it) } ?: "计时数据异常"}")
                    Text("状态：${session.endStatus?.name ?: "ACTIVE"}")
                    Text("结束原因：${session.endReason?.name ?: "—"}")
                }
            }
        }
    }
}

@Composable
private fun RowScope.SummaryCard(label: String, value: String) {
    Card(modifier = Modifier.weight(1f)) {
        Column(Modifier.padding(8.dp)) {
            Text(label, style = MaterialTheme.typography.labelSmall)
            Text(value, style = MaterialTheme.typography.titleMedium)
        }
    }
}

private fun formatDuration(seconds: Long): String {
    val hours = seconds / 3600
    val minutes = (seconds % 3600) / 60
    val remaining = seconds % 60
    return if (hours > 0) "${hours}小时${minutes}分${remaining}秒"
    else if (minutes > 0) "${minutes}分${remaining}秒" else "${remaining}秒"
}
