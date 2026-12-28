package com.junctioner.timewise.timer

import android.os.SystemClock

/**
 * 计时时钟抽象：单调时钟用于时长差，墙上时钟仅用于统计周期边界与展示（PRD 2.2 / 6.3）。
 */
interface TimerClock {
    fun elapsedRealtimeMs(): Long
    fun wallClockMs(): Long
}

object AndroidTimerClock : TimerClock {
    override fun elapsedRealtimeMs(): Long = SystemClock.elapsedRealtime()
    override fun wallClockMs(): Long = System.currentTimeMillis()
}
