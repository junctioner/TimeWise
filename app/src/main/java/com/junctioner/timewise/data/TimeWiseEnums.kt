package com.junctioner.timewise.data

import androidx.room.TypeConverter

/**
 * 枚举统一以大写下划线 ASCII 字符串存入 TEXT 列；未知字符串不得静默当作有效业务状态。
 */
enum class ManagementStatus {
    ACTIVE,
    REMOVED
}

enum class SessionEndReason {
    APP_SWITCH,
    SYSTEM_UI,
    SCREEN_OFF,
    LOCKED,
    BACKGROUND,
    PIP,
    UNKNOWN,
    CYCLE_BOUNDARY,
    MONITOR_UNAVAILABLE,
    PROCESS_RESTART,
    MONITOR_DISABLED,
    APP_REMOVED
}

enum class SessionEndStatus {
    VALID,
    INVALID
}

enum class AuthorizationStatus {
    ACTIVE,
    EXHAUSTED,
    CYCLE_EXPIRED
}

enum class OverLimitStatus {
    WITHIN_LIMIT,
    LIMIT_REACHED,
    EXTENDED
}

class TimeWiseConverters {

    @TypeConverter
    fun managementStatusToString(value: ManagementStatus?): String? = value?.name

    @TypeConverter
    fun stringToManagementStatus(value: String?): ManagementStatus? = value?.let { ManagementStatus.valueOf(it) }

    @TypeConverter
    fun endReasonToString(value: SessionEndReason?): String? = value?.name

    @TypeConverter
    fun stringToEndReason(value: String?): SessionEndReason? = value?.let { SessionEndReason.valueOf(it) }

    @TypeConverter
    fun endStatusToString(value: SessionEndStatus?): String? = value?.name

    @TypeConverter
    fun stringToEndStatus(value: String?): SessionEndStatus? = value?.let { SessionEndStatus.valueOf(it) }

    @TypeConverter
    fun authorizationStatusToString(value: AuthorizationStatus?): String? = value?.name

    @TypeConverter
    fun stringToAuthorizationStatus(value: String?): AuthorizationStatus? = value?.let { AuthorizationStatus.valueOf(it) }

    @TypeConverter
    fun overLimitStatusToString(value: OverLimitStatus?): String? = value?.name

    @TypeConverter
    fun stringToOverLimitStatus(value: String?): OverLimitStatus? = value?.let { OverLimitStatus.valueOf(it) }
}
