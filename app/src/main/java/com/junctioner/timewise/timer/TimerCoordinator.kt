package com.junctioner.timewise.timer

import androidx.room.withTransaction
import com.junctioner.timewise.ForegroundState
import com.junctioner.timewise.SystemUiPackagePolicy
import com.junctioner.timewise.data.DailyStatisticEntity
import com.junctioner.timewise.data.MonotonicBasis
import com.junctioner.timewise.data.OverLimitStatus
import com.junctioner.timewise.data.SessionEndReason
import com.junctioner.timewise.data.SessionEndStatus
import com.junctioner.timewise.data.TimeWiseDatabase
import com.junctioner.timewise.data.TimeWiseSettingsFormat
import com.junctioner.timewise.data.UsageSessionEntity

/**
 * 计时引擎与 Room 的桥接层：所有会话写入与统计累加在同一数据库事务内完成。
 *
 * - 新增受控应用次日生效：effective_from_date <= cycle_id 才纳入计时（PRD 2.1.2）。
 * - 每日统计仅累加 end_status = VALID 的会话秒数，按 (cycle_id, package_name) 归档。
 * - 进程重启恢复：把遗留活跃会话以 PROCESS_RESTART / INVALID 关闭，不补计不可确认区间；
 *   之后由重新确认的前台状态开启新会话（PRD 6.3）。
 */
class TimerCoordinator(
    private val database: TimeWiseDatabase,
    private val clock: TimerClock = AndroidTimerClock,
    private val systemUiPolicy: SystemUiPackagePolicy = SystemUiPackagePolicy(),
    private val resetHourProvider: () -> Int = { TimeWiseSettingsFormat.DEFAULT_DAILY_RESET_HOUR },
    private val resetMinuteProvider: () -> Int = { TimeWiseSettingsFormat.DEFAULT_DAILY_RESET_MINUTE }
) {
    private val eligibilitySnapshot = LinkedHashMap<String, String>()
    private val engine = ForegroundTimerEngine(
        clock = clock,
        systemUiPolicy = systemUiPolicy,
        isEligible = { packageName, cycleId ->
            val effectiveFrom = eligibilitySnapshot[packageName]
            effectiveFrom != null && effectiveFrom <= cycleId
        }
    )

    private var activeSessionId: Long? = null

    /** 当前已确认的周期标识。 */
    val cycleId: String?
        get() = engine.cycleId

    /** 进程重启后调用：结算遗留活跃会话为 INVALID，并清空内存计时状态。 */
    suspend fun restore() {
        val active = database.usageSessionDao().getActive()
        if (active != null) {
            val decoded = MonotonicBasis.decode(active.monotonicBasis)
            val endElapsed = maxOf(decoded.startElapsedMs, clock.elapsedRealtimeMs())
            val closed = active.copy(
                sessionEndMs = clock.wallClockMs(),
                monotonicBasis = decoded.copy(endElapsedMs = endElapsed).encode(),
                endReason = SessionEndReason.PROCESS_RESTART,
                endStatus = SessionEndStatus.INVALID
            )
            database.usageSessionDao().update(closed)
        }
        activeSessionId = null
        engine.reset()
    }

    /** 处理一次前台状态更新并落库。 */
    suspend fun onForegroundState(state: ForegroundState) {
        refreshEligibility()
        val decisions = engine.process(state, resetHourProvider(), resetMinuteProvider())
        apply(decisions)
    }

    /** 监控中断（权限撤销、服务停止、用户关闭监控）时关闭当前会话为 INVALID。 */
    suspend fun onMonitorInterrupted(reason: SessionEndReason) {
        val decisions = engine.interrupt(reason, resetHourProvider(), resetMinuteProvider())
        apply(decisions)
    }

    /** 读取受控应用生效日期快照（不采集其他应用数据）。 */
    private suspend fun refreshEligibility() {
        eligibilitySnapshot.clear()
        database.managedAppDao().listActive().forEach { app ->
            eligibilitySnapshot[app.packageName] = app.effectiveFromDate
        }
    }

    private suspend fun apply(decisions: List<TimerDecision>) {
        if (decisions.isEmpty()) return
        var nextActiveSessionId = activeSessionId
        database.withTransaction {
            for (decision in decisions) {
                when (decision) {
                    is TimerDecision.OpenSession -> {
                        val segment = decision.segment
                        val entity = UsageSessionEntity(
                            packageName = segment.packageName,
                            cycleId = segment.cycleId,
                            sessionStartMs = segment.startWallMs,
                            monotonicBasis = MonotonicBasis(
                                startElapsedMs = segment.startElapsedMs,
                                endElapsedMs = null,
                                accumulatedSeconds = segment.accumulatedSeconds
                            ).encode()
                        )
                        nextActiveSessionId = database.usageSessionDao().insert(entity)
                    }

                    is TimerDecision.CloseSession -> {
                        val close = decision.close
                        val entity = UsageSessionEntity(
                            sessionId = nextActiveSessionId ?: 0L,
                            packageName = close.segment.packageName,
                            cycleId = close.segment.cycleId,
                            sessionStartMs = close.segment.startWallMs,
                            sessionEndMs = close.endWallMs,
                            monotonicBasis = MonotonicBasis(
                                startElapsedMs = close.segment.startElapsedMs,
                                endElapsedMs = close.endElapsedMs,
                                accumulatedSeconds = close.segment.accumulatedSeconds
                            ).encode(),
                            endReason = close.reason,
                            endStatus = close.status
                        )
                        if (entity.sessionId == 0L) {
                            database.usageSessionDao().insert(entity)
                        } else {
                            database.usageSessionDao().update(entity)
                        }
                        nextActiveSessionId = null
                        if (close.status == SessionEndStatus.VALID && close.elapsedSeconds > 0L) {
                            addEffectiveSeconds(close)
                        }
                    }

                    is TimerDecision.CycleChanged,
                    TimerDecision.None -> Unit
                }
            }
        }
        activeSessionId = nextActiveSessionId
    }

    private suspend fun addEffectiveSeconds(close: SessionClose) {
        val statDao = database.dailyStatisticDao()
        val existing = statDao.get(close.segment.cycleId, close.segment.packageName)
        val appliedLimit = existing?.appliedLimitSeconds
            ?: database.limitRuleDao().get(close.segment.packageName)?.activeLimitSeconds
            ?: 0L
        statDao.upsert(
            DailyStatisticEntity(
                cycleId = close.segment.cycleId,
                cycleStartMs = close.cycleStartMs,
                cycleEndMs = close.cycleEndMs,
                packageName = close.segment.packageName,
                totalEffectiveSeconds = (existing?.totalEffectiveSeconds ?: 0L) + close.elapsedSeconds,
                appliedLimitSeconds = appliedLimit,
                overLimitStatus = existing?.overLimitStatus ?: OverLimitStatus.WITHIN_LIMIT,
                summaryData = existing?.summaryData
                    ?: "{\"extensionCount\":0,\"extensionConsumedSeconds\":0}"
            )
        )
    }
}
