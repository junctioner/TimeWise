package com.junctioner.timewise.data

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * M2 Room 数据格式约定（PRD 第 7 节，业务规则未改）：
 *
 * - 所有 `*_ms` 列：Long，Unix epoch 毫秒（UTC，来自 System.currentTimeMillis()），
 *   仅用于统计周期边界、展示与会话起止标记，不参与时长差计算。
 * - 所有 `*_seconds` 列：Long，秒（PRD 2.2 内部按秒累计）；时长差由
 *   SystemClock.elapsedRealtime() 单调时钟毫秒差向下取整得到，负值归零。
 * - 所有 `*_date` 与 `cycle_id` 列：String，ISO-8601 本地日期 `yyyy-MM-dd`，
 *   按设备默认时区计算（PRD 2.3 每日重置按本地时间）。
 * - 枚举列：TEXT，大写下划线 ASCII 字符串，由 [TimeWiseConverters] 映射。
 * - `summary_data` / `monotonic_basis`：TEXT，严格 JSON 对象字符串（UTF-8）。
 * - 受控应用移除采用软删除（management_status = REMOVED），保留历史统计（PRD 2.1.3）。
 * - 数据库不写入外部存储，不联网，不采集聊天内容、通知、定位或联系人。
 */

@Entity(
    tableName = "managed_apps",
    indices = [
        Index("management_status"),
        Index("effective_from_date")
    ]
)
data class ManagedAppEntity(
    /** Android 包名，PackageManager 原样精确字符串，自然主键。 */
    @PrimaryKey @ColumnInfo(name = "package_name") val packageName: String,
    /** 添加时的应用显示名快照，UTF-8。 */
    @ColumnInfo(name = "app_label") val appLabel: String,
    /** 图标所需信息：`res:<十进制资源 ID>`；解析失败为 null，不存图片二进制。 */
    @ColumnInfo(name = "icon_info") val iconInfo: String? = null,
    /** 添加时刻，epoch ms。 */
    @ColumnInfo(name = "added_at_ms") val addedAtMs: Long,
    /** ACTIVE / REMOVED（软删除）。 */
    @ColumnInfo(name = "management_status") val managementStatus: ManagementStatus = ManagementStatus.ACTIVE,
    /** 次日生效的本地日期 `yyyy-MM-dd`（添加当日 + 1 天，PRD 2.1.2）。 */
    @ColumnInfo(name = "effective_from_date") val effectiveFromDate: String
)

@Entity(
    tableName = "limit_rules",
    foreignKeys = [
        ForeignKey(
            entity = ManagedAppEntity::class,
            parentColumns = ["package_name"],
            childColumns = ["package_name"],
            onDelete = ForeignKey.NO_ACTION
        )
    ],
    indices = [Index("pending_effective_date")]
)
data class LimitRuleEntity(
    @PrimaryKey @ColumnInfo(name = "package_name") val packageName: String,
    /** 当前生效额度，秒，>= 0；初始值由 M3 按 PRD 2.1.4 建议值设置。 */
    @ColumnInfo(name = "active_limit_seconds") val activeLimitSeconds: Long,
    /** 待生效额度，秒，> 0；null 表示无待生效变更。 */
    @ColumnInfo(name = "pending_limit_seconds") val pendingLimitSeconds: Long? = null,
    /** 待生效日期 `yyyy-MM-dd`（修改当日 + 1 天，PRD 2.4.2）；同日多次修改覆盖此值（PRD 2.4.3）。 */
    @ColumnInfo(name = "pending_effective_date") val pendingEffectiveDate: String? = null,
    @ColumnInfo(name = "created_at_ms") val createdAtMs: Long,
    @ColumnInfo(name = "updated_at_ms") val updatedAtMs: Long
)

@Entity(
    tableName = "usage_sessions",
    foreignKeys = [
        ForeignKey(
            entity = ManagedAppEntity::class,
            parentColumns = ["package_name"],
            childColumns = ["package_name"],
            onDelete = ForeignKey.NO_ACTION
        )
    ],
    indices = [
        Index("cycle_id", "package_name"),
        Index("session_end_ms")
    ]
)
data class UsageSessionEntity(
    /** 自增主键，从 1 开始，不复用。 */
    @PrimaryKey(autoGenerate = true) @ColumnInfo(name = "session_id") val sessionId: Long = 0,
    @ColumnInfo(name = "package_name", index = true) val packageName: String,
    /** 所属统计周期起始本地日期 `yyyy-MM-dd`。 */
    @ColumnInfo(name = "cycle_id") val cycleId: String,
    /** 会话开始墙上时刻，epoch ms（仅展示与审计，不用于时长差）。 */
    @ColumnInfo(name = "session_start_ms") val sessionStartMs: Long,
    /** 会话结束墙上时刻，epoch ms；null 表示活跃会话。全表至多一条活跃会话。 */
    @ColumnInfo(name = "session_end_ms") val sessionEndMs: Long? = null,
    /**
     * 单调时钟计时依据，严格 JSON：
     * `{"startElapsedMs":<Long>,"endElapsedMs":<Long|null>,"accumulatedSeconds":<Long>}`
     * 见 [MonotonicBasis]。跨进程重启后单调基准失效，旧会话须以 INVALID 关闭。
     */
    @ColumnInfo(name = "monotonic_basis") val monotonicBasis: String,
    /** 结束原因枚举；活跃会话为 null。 */
    @ColumnInfo(name = "end_reason") val endReason: SessionEndReason? = null,
    /** VALID 计入统计；INVALID 为无法确认区间，不计入（PRD 2.2 / 6.3）；活跃会话为 null。 */
    @ColumnInfo(name = "end_status") val endStatus: SessionEndStatus? = null
)

@Entity(
    tableName = "extra_authorizations",
    foreignKeys = [
        ForeignKey(
            entity = ManagedAppEntity::class,
            parentColumns = ["package_name"],
            childColumns = ["package_name"],
            onDelete = ForeignKey.NO_ACTION
        )
    ],
    indices = [
        Index(value = ["cycle_id", "package_name", "daily_sequence"], unique = true),
        Index("authorization_status")
    ]
)
data class ExtraAuthorizationEntity(
    @PrimaryKey(autoGenerate = true) @ColumnInfo(name = "authorization_id") val authorizationId: Long = 0,
    @ColumnInfo(name = "package_name", index = true) val packageName: String,
    /** 所属统计周期起始本地日期 `yyyy-MM-dd`；不跨周期结转（PRD 3.2.5）。 */
    @ColumnInfo(name = "cycle_id") val cycleId: String,
    /** 当周期第几次授权，取值 1 或 2（PRD 3.2.2 每天最多 2 次）。 */
    @ColumnInfo(name = "daily_sequence") val dailySequence: Int,
    /** 授权时长，秒，取值 300（5 分钟）或 600（10 分钟，PRD 3.2.1）。 */
    @ColumnInfo(name = "granted_duration_seconds") val grantedDurationSeconds: Long,
    /** 已消耗时长，秒；仅在目标应用有效前台状态消耗（PRD 3.2.3/3.2.4）。 */
    @ColumnInfo(name = "consumed_seconds") val consumedSeconds: Long = 0,
    /** 剩余时长，秒 = granted_duration_seconds - consumed_seconds，同一事务内同步。 */
    @ColumnInfo(name = "remaining_seconds") val remainingSeconds: Long,
    /** 授权时刻，epoch ms。 */
    /** 授权时刻，epoch ms，仅用于展示与审计，不参与时长差计算。 */
    @ColumnInfo(name = "granted_at_ms") val grantedAtMs: Long,
    /**
     * 授权时刻的 SystemClock.elapsedRealtime() 毫秒，与当前进程内会话基准同源。
     * -1 表示旧版本数据/未知基准；迁移时 ACTIVE 授权会被安全重置到迁移时刻。
     */
    @ColumnInfo(name = "granted_elapsed_realtime_ms", defaultValue = "-1")
    val grantedElapsedRealtimeMs: Long = -1L,
    /** Android BOOT_COUNT；跨重启后单调时钟基线不可直接比较。-1 表示旧数据/未知。 */
    @ColumnInfo(name = "granted_boot_count", defaultValue = "-1")
    val grantedBootCount: Long = -1L,
    /** ACTIVE / EXHAUSTED / CYCLE_EXPIRED。 */
    @ColumnInfo(name = "authorization_status") val authorizationStatus: AuthorizationStatus = AuthorizationStatus.ACTIVE
)

@Entity(
    tableName = "daily_statistics",
    primaryKeys = ["cycle_id", "package_name"],
    foreignKeys = [
        ForeignKey(
            entity = ManagedAppEntity::class,
            parentColumns = ["package_name"],
            childColumns = ["package_name"],
            onDelete = ForeignKey.NO_ACTION
        )
    ],
    indices = [
        Index("cycle_start_ms"),
        Index("package_name")
    ]
)
data class DailyStatisticEntity(
    /** 统计周期起始本地日期 `yyyy-MM-dd`。 */
    @ColumnInfo(name = "cycle_id") val cycleId: String,
    /** 周期起点，epoch ms，左闭。 */
    @ColumnInfo(name = "cycle_start_ms") val cycleStartMs: Long,
    /** 周期终点，epoch ms，右开。 */
    @ColumnInfo(name = "cycle_end_ms") val cycleEndMs: Long,
    @ColumnInfo(name = "package_name") val packageName: String,
    /** 本周期有效前台总时长，秒，仅累计 end_status = VALID 的会话。 */
    @ColumnInfo(name = "total_effective_seconds") val totalEffectiveSeconds: Long = 0,
    /** 本周期生效的限额快照，秒（周期内不随次日待生效规则变化）。 */
    @ColumnInfo(name = "applied_limit_seconds") val appliedLimitSeconds: Long,
    /** WITHIN_LIMIT / LIMIT_REACHED / EXTENDED。 */
    @ColumnInfo(name = "over_limit_status") val overLimitStatus: OverLimitStatus = OverLimitStatus.WITHIN_LIMIT,
    /**
     * 汇总扩展 JSON：`{"extensionCount":<Int>,"extensionConsumedSeconds":<Long>}`；
     * 仅存本产品必要汇总，不含额外数据采集。
     */
    @ColumnInfo(name = "summary_data") val summaryData: String = "{\"extensionCount\":0,\"extensionConsumedSeconds\":0}"
)
