package com.junctioner.timewise.data

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

/**
 * 统计周期标识与边界算法（PRD 2.3：默认本地 00:00 重置，可自定义；8.7/8.8 时间与时区变化）。
 *
 * - [cycleId] 为周期起点所在的本地日期 `yyyy-MM-dd`。
 * - 周期区间为左闭右开 `[cycleStartMs, cycleEndMs)`，边界由本地重置时刻换算为 epoch ms。
 * - 自定义重置时间时，同一本地日期的周期起点为该日 resetHour:resetMinute。
 */
data class CycleBoundary(
    val cycleId: String,
    val cycleStartMs: Long,
    val cycleEndMs: Long
)

object CycleKeys {

    private val DATE_FORMAT = DateTimeFormatter.ISO_LOCAL_DATE

    fun requireValidResetTime(hour: Int, minute: Int) {
        require(hour in 0..23) { "reset hour out of range: $hour" }
        require(minute in 0..59) { "reset minute out of range: $minute" }
    }

    /** 次日生效用的本地日期 +1（PRD 2.1.2 / 2.4.2）。 */
    fun nextLocalDate(isoDate: String): String =
        LocalDate.parse(isoDate, DATE_FORMAT).plusDays(1).format(DATE_FORMAT)

    /** 本地当前日期 `yyyy-MM-dd`。 */
    fun localDateOf(epochMs: Long, zoneId: ZoneId = ZoneId.systemDefault()): String =
        Instant.ofEpochMilli(epochMs).atZone(zoneId).toLocalDate().format(DATE_FORMAT)

    /** 计算给定时刻所属统计周期的标识与精确起止边界。 */
    fun boundaryOf(
        epochMs: Long,
        resetHour: Int = 0,
        resetMinute: Int = 0,
        zoneId: ZoneId = ZoneId.systemDefault()
    ): CycleBoundary {
        requireValidResetTime(resetHour, resetMinute)
        val instant = Instant.ofEpochMilli(epochMs)
        val localZdt = instant.atZone(zoneId)
        var start = atReset(localZdt.toLocalDate(), resetHour, resetMinute, zoneId)
        if (localZdt.isBefore(start)) {
            start = atReset(start.toLocalDate().minusDays(1), resetHour, resetMinute, zoneId)
        }
        val end = atReset(start.toLocalDate().plusDays(1), resetHour, resetMinute, zoneId)
        return CycleBoundary(
            cycleId = start.toLocalDate().format(DATE_FORMAT),
            cycleStartMs = start.toInstant().toEpochMilli(),
            cycleEndMs = end.toInstant().toEpochMilli()
        )
    }

    private fun atReset(date: LocalDate, hour: Int, minute: Int, zoneId: ZoneId): ZonedDateTime =
        date.atTime(hour, minute).atZone(zoneId)
}
