package com.junctioner.timewise.timer

import androidx.room.withTransaction
import com.junctioner.timewise.ForegroundState
import com.junctioner.timewise.SystemUiPackagePolicy
import com.junctioner.timewise.data.MonotonicBasis
import com.junctioner.timewise.limit.LimitManager
import com.junctioner.timewise.limit.LimitOutcome
import com.junctioner.timewise.data.SessionEndReason
import com.junctioner.timewise.data.SessionEndStatus
import com.junctioner.timewise.data.TimeWiseDatabase
import com.junctioner.timewise.data.TimeWiseSettingsFormat
import com.junctioner.timewise.data.UsageSessionEntity

/**
 * M2 计时引擎与 Room 会话记录桥接层；会话关闭与新会话开启在同一事务内完成。
 *
 * - 新增受控应用次日生效：effective_from_date <= cycle_id 才纳入计时（PRD 2.1.2）。
 * - 进程重启恢复：把遗留活跃会话以 PROCESS_RESTART / INVALID 关闭，不补计不可确认区间；
 *   之后由重新确认的前台状态开启新会话（PRD 6.3）。
 */
class TimerCoordinator(
    private val database: TimeWiseDatabase,
    private val clock: TimerClock = AndroidTimerClock,
    private val systemUiPolicy: SystemUiPackagePolicy = SystemUiPackagePolicy(),
    private val resetHourProvider: () -> Int = { TimeWiseSettingsFormat.DEFAULT_DAILY_RESET_HOUR },
    private val resetMinuteProvider: () -> Int = { TimeWiseSettingsFormat.DEFAULT_DAILY_RESET_MINUTE },
    private val bootCountProvider: () -> Long = { -1L }
) {
    private val eligibilitySnapshot = LinkedHashMap<String, String>()
    private val limitManager = LimitManager(
        managedAppDao = database.managedAppDao(),
        limitRuleDao = database.limitRuleDao(),
        extraAuthorizationDao = database.extraAuthorizationDao(),
        dailyStatisticDao = database.dailyStatisticDao(),
        runInTransaction = { block -> database.withTransaction { block() } }
    )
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
                // The device wall clock may have moved backwards while the
                // process was stopped. Keep the audit interval non-negative even
                // though its duration remains governed exclusively by monotonic time.
                val safeEndWallMs = maxOf(active.sessionStartMs, clock.wallClockMs())
                val closed = active.copy(
                    sessionEndMs = safeEndWallMs,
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

    /** 兼容单结果调用方；优先返回当前活动会话，其次返回刚结算会话的结果。 */
    suspend fun onForegroundState(state: ForegroundState): LimitOutcome? =
        onForegroundStateOutcomes(state).lastOrNull()

    /**
     * 处理一次前台状态更新，返回本次采样涉及的所有限额结果：
     * 先包含刚关闭的同周期有效会话，再包含新活动会话的实时投影。
     * 这样应用切换时，旧应用刚好跨过限额阈值也不会丢失提醒。
     */
    suspend fun onForegroundStateOutcomes(state: ForegroundState): List<LimitOutcome> {
        if (recoveryRequired) restore()
        refreshEligibility()
        val hadCycleBaseline = engine.cycleId != null
        val decisions = engine.process(state, resetHourProvider(), resetMinuteProvider())
        // After process/service recovery the engine has no previous cycle to compare.
        // Still apply rules due for the first confirmed cycle before opening a session.
        val initialCycleId = if (hadCycleBaseline) null else engine.cycleId
        val closedOutcomes = apply(decisions, initialCycleId)
        val activeOutcome = currentLimitOutcome()
        return buildList {
            addAll(closedOutcomes)
            if (activeOutcome != null) add(activeOutcome)
        }
    }

    /**
     * 当前已确认活动会话的只读限额投影。
     *
     * 投影使用单调时钟，不写入 daily_statistics；最终关闭时才由
     * applyValidUsageInTransaction 正式累计，避免每 2 秒采样重复落库。
     */
    suspend fun currentLimitOutcome(): LimitOutcome? {
        val snapshot = engine.activeUsageSnapshot() ?: return null
        val segment = snapshot.segment
        return limitManager.evaluateProjectedUsage(
            packageName = segment.packageName,
            cycleId = segment.cycleId,
            additionalSeconds = snapshot.elapsedSeconds,
            sessionStartElapsedMs = segment.startElapsedMs,
            sessionEndElapsedMs = snapshot.currentElapsedMs,
            accumulatedSeconds = segment.accumulatedSeconds,
            currentBootCount = bootCountProvider()
        )
    }

    /** 监控中断（权限撤销、服务停止、用户关闭监控）时关闭当前会话为 INVALID。 */
    suspend fun onMonitorInterrupted(reason: SessionEndReason) {
        if (recoveryRequired) restore()
        val decisions = engine.interrupt(reason, resetHourProvider(), resetMinuteProvider())
        apply(decisions)
    }

    /**
     * 采样停滞（如厂商后台冻结）恢复后调用：仅按最后一次已确认采样时刻关闭活跃会话为 INVALID，
     * 并清空引擎内存状态与周期基线，等待新确认的前台状态再开启新会话（PRD 6.3）。
     */
    suspend fun onSamplingGap(
        reason: SessionEndReason,
        lastConfirmedWallMs: Long,
        lastConfirmedElapsedMs: Long
    ) {
        if (recoveryRequired) restore()
        val decisions = engine.interrupt(
            reason = reason,
            resetHour = resetHourProvider(),
            resetMinute = resetMinuteProvider(),
            confirmedWallMs = lastConfirmedWallMs,
            confirmedElapsedMs = lastConfirmedElapsedMs
        )
        apply(decisions)
        engine.reset()
        activeSessionId = null
        recoveryRequired = false
    }

    /** 读取受控应用生效日期快照（不采集其他应用数据）。 */
    private suspend fun refreshEligibility() {
        eligibilitySnapshot.clear()
        database.managedAppDao().listActive().forEach { app ->
            eligibilitySnapshot[app.packageName] = app.effectiveFromDate
        }
    }

    private suspend fun apply(
        decisions: List<TimerDecision>,
        initialCycleId: String? = null
    ): List<LimitOutcome> {
        if (decisions.isEmpty() && initialCycleId == null) return emptyList()
        var nextActiveSessionId = activeSessionId
        val closedOutcomes = mutableListOf<LimitOutcome>()
        try {
            database.withTransaction {
                // Close and settle the old cycle before applying new-cycle rules.
                // ForegroundTimerEngine emits CycleChanged before CloseSession;
                // persistence deliberately enforces the business transaction order.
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
                    val evaluation = limitManager.applyValidUsageInTransaction(close, bootCountProvider())
                    // INVALID gaps never create a new reminder. Also suppress an old-cycle
                    // outcome at rollover: it must not be surfaced as today's reminder.
                    if (close.status == SessionEndStatus.VALID &&
                        close.segment.cycleId == engine.cycleId
                    ) {
                        closedOutcomes += LimitOutcome(
                            cycleId = close.segment.cycleId,
                            packageName = close.segment.packageName,
                            evaluation = evaluation
                        )
                    }
                    nextActiveSessionId = null
                }
                val cycleChanges = decisions.filterIsInstance<TimerDecision.CycleChanged>()
                for (decision in cycleChanges) {
                    limitManager.onCycleChangedInTransaction(decision.boundary.cycleId)
                }
                if (initialCycleId != null && cycleChanges.isEmpty()) {
                    limitManager.onCycleChangedInTransaction(initialCycleId)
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
        return closedOutcomes
    }
}
