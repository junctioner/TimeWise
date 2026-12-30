package com.junctioner.timewise.timer

import com.junctioner.timewise.ForegroundBoundaryPolicy
import com.junctioner.timewise.ForegroundEventReducer
import com.junctioner.timewise.ForegroundState
import com.junctioner.timewise.SystemUiPackagePolicy
import com.junctioner.timewise.data.CycleKeys
import com.junctioner.timewise.data.MonotonicBasis
import com.junctioner.timewise.data.SessionEndReason
import com.junctioner.timewise.data.SessionEndStatus
import java.time.ZoneId
import kotlin.math.abs

/**
 * M2 有效前台计时状态机（PRD 2.2、2.3、6.3）。
 *
 * 输入为 M1 已验证的 [ForegroundState]，先经 [SystemUiPackagePolicy] 过滤系统界面 / UNKNOWN / 空包名，
 * 再判断受控应用是否已到生效日期；仅对有效前台状态开启和维持计时段，其余一律关闭并暂停。
 *
 * 计时差只使用 [TimerClock.elapsedRealtimeMs] 单调时钟；[ForegroundState.eventTimeMillis]
 * 与 [TimerClock.wallClockMs] 仅用于周期边界归属和会话起止标记，绝不参与时长差计算。
 * 同一进程内对同一包名与同一周期的重复状态更新是幂等的，不会重复开启会话。
 *
 * 监控中断（进程重启、权限撤销、服务停止）经 [interrupt] 关闭为 INVALID，不补计不可确认区间；
 * 恢复时从重新确认前台状态的时刻开启新会话（PRD 6.3）。
 */
class ForegroundTimerEngine(
    private val clock: TimerClock,
    private val systemUiPolicy: SystemUiPackagePolicy = SystemUiPackagePolicy(),
    private val isEligible: (packageName: String, cycleId: String) -> Boolean = { _, _ -> true }
) {
    private var active: ActiveSegment? = null
    private var currentCycleId: String? = null
    private var lastSampleWallMs: Long? = null
    private var lastSampleElapsedMs: Long? = null
    private var lastSampleZoneId: String? = null

    /** 当前已确认的统计周期标识；尚未收到状态时为 null。 */
    val cycleId: String?
        get() = currentCycleId

    /** 返回活动会话的实时单调时钟使用量；不改变状态机，也不持久化。 */
    fun activeUsageSnapshot(): ActiveUsageSnapshot? {
        val segment = active ?: return null
        val nowElapsed = clock.elapsedRealtimeMs()
        val elapsedSeconds = MonotonicBasis(
            startElapsedMs = segment.startElapsedMs,
            endElapsedMs = nowElapsed.coerceAtLeast(segment.startElapsedMs),
            accumulatedSeconds = segment.accumulatedSeconds
        ).elapsedSeconds ?: 0L
        return ActiveUsageSnapshot(segment, elapsedSeconds, nowElapsed)
    }

    /**
     * 处理一次前台状态更新，返回需要落库的决策列表。
     * @param resetHour 每日重置小时（0..23，默认 0）
     * @param resetMinute 每日重置分钟（0..59，默认 0）
     */
    fun process(
        state: ForegroundState,
        resetHour: Int = 0,
        resetMinute: Int = 0
    ): List<TimerDecision> {
        val decisions = mutableListOf<TimerDecision>()
        val sampleWallMs = clock.wallClockMs()
        val sampleElapsedMs = clock.elapsedRealtimeMs()
        val wallMs = state.eventTimeMillis.takeIf { it > 0L } ?: sampleWallMs
        val elapsedMs = alignedElapsedMs(wallMs, sampleWallMs, sampleElapsedMs)
        val boundary = CycleKeys.boundaryOf(wallMs, resetHour, resetMinute)
        val zoneId = ZoneId.systemDefault().id
        val previousWall = lastSampleWallMs
        val previousElapsed = lastSampleElapsedMs
        val clockBasisChanged = previousWall != null && previousElapsed != null && (
            zoneId != lastSampleZoneId ||
                sampleElapsedMs < previousElapsed ||
                sampleWallMs < previousWall ||
                abs((sampleWallMs - previousWall) - (sampleElapsedMs - previousElapsed)) >
                    CLOCK_CHANGE_TOLERANCE_MILLIS
            )

        // Wall-clock/time-zone changes make the mapping from elapsed time to a
        // calendar cycle ambiguous. Close only through the last confirmed sample
        // (not through the uncertain interval), preserve that monotonic duration,
        // then let this sample establish a fresh session under the current cycle.
        if (clockBasisChanged) {
            val confirmedWall = previousWall ?: sampleWallMs
            val confirmedElapsed = previousElapsed ?: sampleElapsedMs
            active?.let {
                decisions += TimerDecision.CloseSession(
                    closeSegment(
                        segment = it,
                        endWallMs = maxOf(it.startWallMs, confirmedWall),
                        endElapsedMs = maxOf(it.startElapsedMs, confirmedElapsed),
                        reason = SessionEndReason.UNKNOWN,
                        status = SessionEndStatus.VALID,
                        resetHour = resetHour,
                        resetMinute = resetMinute
                    )
                )
            }
            active = null
        }
        lastSampleWallMs = sampleWallMs
        lastSampleElapsedMs = sampleElapsedMs
        lastSampleZoneId = zoneId

        val previousCycle = currentCycleId
        if (previousCycle != null && previousCycle != boundary.cycleId) {
            decisions += TimerDecision.CycleChanged(previousCycle, boundary)
            active?.let {
                decisions += TimerDecision.CloseSession(
                    closeSegment(
                        segment = it,
                        endWallMs = boundary.cycleStartMs,
                        endElapsedMs = alignedBoundaryElapsedMs(boundary.cycleStartMs, sampleWallMs, sampleElapsedMs),
                        reason = SessionEndReason.CYCLE_BOUNDARY,
                        status = SessionEndStatus.VALID,
                        resetHour = resetHour,
                        resetMinute = resetMinute
                    )
                )
            }
            active = null
        }
        currentCycleId = boundary.cycleId

        val effective = systemUiPolicy.effectiveForeground(state)
        if (effective == null) {
            active?.let {
                decisions += TimerDecision.CloseSession(
                    closeSegment(
                        segment = it,
                        endWallMs = wallMs,
                        endElapsedMs = elapsedMs,
                        reason = reasonFor(state),
                        status = SessionEndStatus.VALID,
                        resetHour = resetHour,
                        resetMinute = resetMinute
                    )
                )
            }
            active = null
            return decisions
        }

        val packageName = effective.packageName ?: return decisions
        if (!isEligible(packageName, boundary.cycleId)) {
            active?.let {
                decisions += TimerDecision.CloseSession(
                    closeSegment(
                        segment = it,
                        endWallMs = wallMs,
                        endElapsedMs = elapsedMs,
                        reason = SessionEndReason.APP_SWITCH,
                        status = SessionEndStatus.VALID,
                        resetHour = resetHour,
                        resetMinute = resetMinute
                    )
                )
            }
            active = null
            return decisions
        }

        val current = active
        if (current != null && current.packageName == packageName && current.cycleId == boundary.cycleId) {
            return decisions
        }
        if (current != null) {
            decisions += TimerDecision.CloseSession(
                closeSegment(
                    segment = current,
                    endWallMs = wallMs,
                    endElapsedMs = elapsedMs,
                    reason = SessionEndReason.APP_SWITCH,
                    status = SessionEndStatus.VALID,
                    resetHour = resetHour,
                    resetMinute = resetMinute
                )
            )
        }
        val segment = ActiveSegment(
            packageName = packageName,
            cycleId = boundary.cycleId,
            startWallMs = wallMs,
            startElapsedMs = elapsedMs
        )
        active = segment
        decisions += TimerDecision.OpenSession(segment)
        return decisions
    }

    /**
     * 监控中断时关闭当前会话为 INVALID，不计入不可确认区间（PRD 2.2 / 6.3）。
     *
     * 正常中断（权限撤销、服务停止）以当前时刻结算；进程冻结等采样停滞场景必须
     * 传入最后一次已确认采样时刻，避免把停滞区间写进周期与单调时长基准。
     */
    fun interrupt(
        reason: SessionEndReason,
        resetHour: Int = 0,
        resetMinute: Int = 0,
        confirmedWallMs: Long? = null,
        confirmedElapsedMs: Long? = null
    ): List<TimerDecision> {
        val segment = active ?: return emptyList()
        active = null
        return listOf(
            TimerDecision.CloseSession(
                closeSegment(
                    segment = segment,
                    endWallMs = confirmedWallMs ?: clock.wallClockMs(),
                    endElapsedMs = confirmedElapsedMs ?: clock.elapsedRealtimeMs(),
                    reason = reason,
                    status = SessionEndStatus.INVALID,
                    resetHour = resetHour,
                    resetMinute = resetMinute
                )
            )
        )
    }

    /** 进程重启恢复后清空内存状态，等待重新确认前台状态。 */
    fun reset() {
        active = null
        currentCycleId = null
        lastSampleWallMs = null
        lastSampleElapsedMs = null
        lastSampleZoneId = null
    }

    /**
     * 将事件墙上时刻对齐到单调时钟：UsageEvents 是历史事件，采样可能延迟；
     * 若直接用采样时刻的 elapsedRealtime 作为会话终点，会把延迟区间错误计入前台时长。
     * 差值仍由单调时钟提供，墙上时钟只用于确定事件滞后量，且滞后上限受控。
     */
    private fun alignedElapsedMs(
        eventWallMs: Long,
        sampleWallMs: Long,
        sampleElapsedMs: Long
    ): Long {
        val lag = (sampleWallMs - eventWallMs).coerceIn(0L, MAX_EVENT_LAG_MILLIS)
        return (sampleElapsedMs - lag).coerceAtLeast(0L)
    }

    /**
     * A cycle boundary is an exact wall-clock instant, not a possibly stale UsageEvent.
     * Do not cap this lag: if sampling resumes several minutes after midnight, the
     * previous cycle must end at midnight rather than at the two-minute cutoff.
     */
    private fun alignedBoundaryElapsedMs(
        boundaryWallMs: Long,
        sampleWallMs: Long,
        sampleElapsedMs: Long
    ): Long {
        val lag = (sampleWallMs - boundaryWallMs).coerceAtLeast(0L)
        return (sampleElapsedMs - lag).coerceAtLeast(0L)
    }

    private fun closeSegment(
        segment: ActiveSegment,
        endWallMs: Long,
        endElapsedMs: Long,
        reason: SessionEndReason,
        status: SessionEndStatus,
        resetHour: Int,
        resetMinute: Int
    ): SessionClose {
        val safeEndWall = maxOf(segment.startWallMs, endWallMs)
        val safeEndElapsed = maxOf(segment.startElapsedMs, endElapsedMs)
        val elapsedSeconds = MonotonicBasis(
            startElapsedMs = segment.startElapsedMs,
            endElapsedMs = safeEndElapsed,
            accumulatedSeconds = segment.accumulatedSeconds
        ).elapsedSeconds ?: 0L
        val boundary = CycleKeys.boundaryOf(segment.startWallMs, resetHour, resetMinute)
        return SessionClose(
            segment = segment,
            endWallMs = safeEndWall,
            endElapsedMs = safeEndElapsed,
            reason = reason,
            status = status,
            elapsedSeconds = elapsedSeconds,
            cycleStartMs = boundary.cycleStartMs,
            cycleEndMs = boundary.cycleEndMs
        )
    }

    private companion object {
        /** 超过该滞后量的事件由服务层按状态不明处理，不参与时长对齐。 */
        const val MAX_EVENT_LAG_MILLIS = 120_000L
        /** Ignore tiny wall/elapsed drift; larger divergence indicates a clock adjustment. */
        const val CLOCK_CHANGE_TOLERANCE_MILLIS = 5_000L
    }

    private fun reasonFor(state: ForegroundState): SessionEndReason = when (state.eventType) {
        "SCREEN_NON_INTERACTIVE" -> SessionEndReason.SCREEN_OFF
        "SCREEN_INTERACTIVE",
        "KEYGUARD_SHOWN",
        "KEYGUARD_HIDDEN" -> SessionEndReason.LOCKED
        "ACTIVITY_PAUSED",
        "MOVE_TO_BACKGROUND" -> SessionEndReason.BACKGROUND
        ForegroundBoundaryPolicy.SELF_FOREGROUND_EVENT,
        ForegroundBoundaryPolicy.RESTART_CONFIRMED_EVENT -> SessionEndReason.APP_SWITCH
        ForegroundEventReducer.AMBIGUOUS_MULTI_WINDOW,
        "NO_FOREGROUND_EVENT" -> SessionEndReason.UNKNOWN
        else -> if (systemUiPolicy.isSystemUi(state.packageName)) {
            SessionEndReason.SYSTEM_UI
        } else {
            SessionEndReason.UNKNOWN
        }
    }
}
