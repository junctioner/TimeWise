package com.junctioner.timewise.data

/**
 * DataStore 应用设置格式契约（PRD 7.6；对应留空清单第 6 项）。
 *
 * 存储位置：`/data/user/0/com.junctioner.timewise/files/datastore/timewise_preferences.preferences_pb`
 * 仅存轻量应用设置，结构化业务数据一律在 Room，不联网、不共享。
 *
 * - daily_reset_hour：Int，0..23，默认 0（PRD 2.3 默认本地 00:00）。
 * - daily_reset_minute：Int，0..59，默认 0。
 * - monitoring_enabled：Boolean，默认 true（PRD 3.3 用户可主动关闭监控/限制）。
 * 本轮仅定格式，不引入 DataStore 依赖与读写实现。
 */
object TimeWiseSettingsFormat {
    const val DATA_STORE_NAME = "timewise_preferences"
    const val KEY_DAILY_RESET_HOUR = "daily_reset_hour"
    const val KEY_DAILY_RESET_MINUTE = "daily_reset_minute"
    const val KEY_MONITORING_ENABLED = "monitoring_enabled"
    const val DEFAULT_DAILY_RESET_HOUR = 0
    const val DEFAULT_DAILY_RESET_MINUTE = 0
    const val DEFAULT_MONITORING_ENABLED = true
}
