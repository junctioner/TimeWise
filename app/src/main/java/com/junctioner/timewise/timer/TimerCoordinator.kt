package com.junctioner.timewise.timer

import androidx.room.withTransaction
import com.junctioner.timewise.ForegroundState
import com.junctioner.timewise.SystemUiPackagePolicy
import com.junctioner.timewise.data.MonotonicBasis
import com.junctioner.timewise.data.SessionEndReason
import com.junctioner.timewise.data.SessionEndStatus
import com.junctioner.timewise.data.TimeWiseDatabase
import com.junctioner.timewise.data.TimeWiseSettingsFormat
import com.junctioner.timewise.data.UsageSessionEntity
import com.junctioner.timewise.limit.LimitManager
import com.junctioner.timewise.limit.LimitOutcome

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
    val limitManager: LimitManager = LimitManager(
        managedAppDao = database.managedAppDao(),
        limitRuleDao = database.limitRuleDao(),
        extraAuthorizationDao = database.extraAuthorizationDao(),
        dailyStatisticDao = database.dailyStatisticDao(),
        runInTransaction = { block -> database.withTransaction(block) }
    )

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
    /** A failed persistence transaction invalidates the in-memory engine until DB recovery succeeds. */
    private var recoveryRequired = false

    /** 当前已确认的周期标识。 */
    val cycleId: String?
        get() = engine.cycleId

    /** 进程重启后调用：结算遗留活跃会话为 INVALID，并清空内存计时状态。 */
    suspend fun restore() {
        database.withTransaction {
            val active = database.usageSessionDao().getActive()
            if (active != null) {
                val nowElapsed = clock.elapsedRealtimeMs()
                val decoded = runCatching { MonotonicBasis.decode(active.monotonicBasis) }.getOrNull()
                // The process boundary makes the unobserved interval invalid.
                // Preserve only the previously accumulated basis; never extend it
                // to the current elapsedRealtime, which would include downtime.
                val invalidBasis = decoded?.copy(
                    endElapsedMs = decoded.startElapsedMs
                ) ?: MonotonicBasis(
                    startElapsedMs = nowElapsed,
                    endElapsedMs = nowElapsed,
                    accumulatedSeconds = 0
                )
                val closed = active.copy(
                    sessionEndMs = clock.wallClockMs(),
                    monotonicBasis = invalidBasis.encode(),
                    endReason = SessionEndReason.PROCESS_RESTART,
                    endStatus = SessionEndStatus.INVALID
                )
                database.usageSessionDao().update(closed)
            }
        }
        activeSessionId = null
        engine.reset()
        recoveryRequired = false
    }

    /** 处理一次前台状态更新并落库；返回本次有效前台结算产生的限额结果（若有）。 */
    suspend fun onForegroundState(state: ForegroundState): LimitOutcome? {
        if (recoveryRequired) restore()
        refreshEligibility()
        val decisions = engine.process(state, resetHourProvider(), resetMinuteProvider())
        return apply(decisions)
    }

    /** 监控中断（权限撤销、服务停止、用户关闭监控）时关闭当前会话为 INVALID。 */
    suspend fun onMonitorInterrupted(reason: SessionEndReason) {
        if (recoveryRequired) restore()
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

    private suspend fun apply(decisions: List<TimerDecision>): LimitOutcome? {
        if (decisions.isEmpty()) return null
        var nextActiveSessionId = activeSessionId
        var outcome: LimitOutcome? = null
        try {
            limitManager.transact {
                // 顺序：先结算上一周期有效会话（含延长消耗），再切换周期（授权过期、次日限额生效），最后开启新会话。
                for (decision in decisions.filterIsInstance<TimerDecision.CloseSession>()) {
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
                        outcome = LimitOutcome(
                            cycleId = close.segment.cycleId,
                            packageName = close.segment.packageName,
                            evaluation = limitManager.applyValidUsageInTransaction(close)
                        )
                    }
                }
                for (decision in decisions.filterIsInstance<TimerDecision.CycleChanged>()) {
                    limitManager.onCycleChangedInTransaction(decision.boundary.cycleId)
                }
                for (decision in decisions.filterIsInstance<TimerDecision.OpenSession>()) {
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
            }
        } catch (t: Throwable) {
            // The engine has already advanced. Never continue sampling against a DB
            // snapshot that may not contain these decisions: recover by invalidating
            // any persisted active row and resetting the engine before the next sample.
            recoveryRequired = true
            throw t
        }
        activeSessionId = nextActiveSessionId
        return outcome
    }
}
