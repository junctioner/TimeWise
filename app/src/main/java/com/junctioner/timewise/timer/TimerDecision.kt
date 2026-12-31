package com.junctioner.timewise.timer

import com.junctioner.timewise.data.CycleBoundary
import com.junctioner.timewise.data.SessionEndReason
import com.junctioner.timewise.data.SessionEndStatus

/**
 * 一段已确认的有效前台计时段（进程内单调时钟基准）。
 * 注意：单调时钟在进程重启后归零，[startElapsedMs] 不得跨进程复用。
 */
data class ActiveSegment(
    val packageName: String,
    val cycleId: String,
    val startWallMs: Long,
    val startElapsedMs: Long,
    val accumulatedSeconds: Long = 0
)

/** 会话关闭决策，携带单调时钟结算依据与归属周期边界。 */
data class SessionClose(
    val segment: ActiveSegment,
    val endWallMs: Long,
    val endElapsedMs: Long,
    val reason: SessionEndReason,
    val status: SessionEndStatus,
    val elapsedSeconds: Long,
    val cycleStartMs: Long,
    val cycleEndMs: Long
)

/** 计时引擎输出的落库决策，不含任何 Room 依赖。 */
sealed class TimerDecision {
    data class OpenSession(val segment: ActiveSegment) : TimerDecision()
    data class CloseSession(val close: SessionClose) : TimerDecision()
    data class CycleChanged(val fromCycleId: String, val boundary: CycleBoundary) : TimerDecision()
    object None : TimerDecision()
}


/** 当前活动会话基于单调时钟的只读使用量快照，不代表已持久化结算。 */
data class ActiveUsageSnapshot(
    val segment: ActiveSegment,
    val elapsedSeconds: Long,
    val currentElapsedMs: Long
)
