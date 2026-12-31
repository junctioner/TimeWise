package com.junctioner.timewise.limit

import com.junctioner.timewise.data.CycleKeys
import com.junctioner.timewise.data.ExtraAuthorizationEntity
import com.junctioner.timewise.data.AuthorizationStatus
import com.junctioner.timewise.data.LimitRuleEntity
import com.junctioner.timewise.data.OverLimitStatus

/**
 * M3 每日限额与临时延长纯规则层（PRD 2.1.4、2.4、3.1、3.2、4、8.11、8.12）。
 *
 * - 新添加受控应用初始每日额度建议值 30 分钟（1800 秒）。
 * - 限额修改次日生效，同日多次修改以最后一次作为待生效规则；周期切换时待生效规则转为当前生效。
 * - 临时延长仅 5 分钟（300 秒）或 10 分钟（600 秒），每应用每周期最多 2 次。
 * - 延长仅在目标应用有效前台且超出正常额度的秒数中消耗；暂停、中断、跨周期均不补扣、不结转。
 * - 不实施防卸载、设备管理员锁定或强制锁机（PRD 3.3 普通限制）。
 */
object LimitRules {

    const val DEFAULT_ACTIVE_LIMIT_SECONDS: Long = 1800L
    const val EXTENSION_5_MINUTES_SECONDS: Long = 300L
    const val EXTENSION_10_MINUTES_SECONDS: Long = 600L
    const val MAX_EXTENSIONS_PER_CYCLE: Int = 2

    fun isAllowedExtensionDuration(seconds: Long): Boolean =
        seconds == EXTENSION_5_MINUTES_SECONDS || seconds == EXTENSION_10_MINUTES_SECONDS

    /** 新受控应用的初始每日额度（PRD 2.1.4）。 */
    fun defaultRule(packageName: String, nowMs: Long): LimitRuleEntity = LimitRuleEntity(
        packageName = packageName,
        activeLimitSeconds = DEFAULT_ACTIVE_LIMIT_SECONDS,
        createdAtMs = nowMs,
        updatedAtMs = nowMs
    )

    /** 计划一次限额修改：当前生效规则不变，次日待生效规则覆盖为本次值。 */
    fun scheduleLimitChange(
        existing: LimitRuleEntity?,
        packageName: String,
        newLimitSeconds: Long,
        todayCycleId: String,
        nowMs: Long
    ): LimitRuleEntity {
        require(newLimitSeconds > 0L) { "limit must be positive: $newLimitSeconds" }
        return LimitRuleEntity(
            packageName = packageName,
            activeLimitSeconds = existing?.activeLimitSeconds ?: DEFAULT_ACTIVE_LIMIT_SECONDS,
            pendingLimitSeconds = newLimitSeconds,
            pendingEffectiveDate = CycleKeys.nextLocalDate(todayCycleId),
            createdAtMs = existing?.createdAtMs ?: nowMs,
            updatedAtMs = nowMs
        )
    }

    /** 周期切换时把已到期的待生效规则转为当前生效；未到期规则原样保留。 */
    fun applyPendingLimitRules(
        rules: List<LimitRuleEntity>,
        cycleId: String
    ): List<LimitRuleEntity> = rules.mapNotNull { rule ->
        val pendingDate = rule.pendingEffectiveDate
        val pendingSeconds = rule.pendingLimitSeconds
        if (pendingDate != null && pendingSeconds != null && pendingDate <= cycleId) {
            rule.copy(
                activeLimitSeconds = pendingSeconds,
                pendingLimitSeconds = null,
                pendingEffectiveDate = null
            )
        } else {
            null
        }
    }

    /** 跨周期失效：上一周期仍 ACTIVE 的授权标记为 CYCLE_EXPIRED，不结转到新周期。 */
    fun expireAuthorizationsOutsideCycle(
        authorizations: List<ExtraAuthorizationEntity>,
        cycleId: String
    ): List<ExtraAuthorizationEntity> = authorizations.mapNotNull { auth ->
        if (auth.cycleId != cycleId && auth.authorizationStatus == AuthorizationStatus.ACTIVE) {
            auth.copy(authorizationStatus = AuthorizationStatus.CYCLE_EXPIRED, remainingSeconds = 0L)
        } else {
            null
        }
    }

    /**
     * 按 daily_sequence 顺序从当前周期的 ACTIVE 授权中扣除有效前台超额秒数。
     * 只消耗可用剩余，不超扣；返回被更新的授权与实际消耗秒数。
     */
    fun allocateExtensionConsumption(
        authorizations: List<ExtraAuthorizationEntity>,
        secondsToConsume: Long
    ): ExtensionConsumption {
        if (secondsToConsume <= 0L) return ExtensionConsumption(emptyList(), 0L)
        var remainingToConsume = secondsToConsume
        val updated = mutableListOf<ExtraAuthorizationEntity>()
        for (auth in authorizations.sortedBy { it.dailySequence }) {
            if (remainingToConsume <= 0L) break
            if (auth.authorizationStatus != AuthorizationStatus.ACTIVE || auth.remainingSeconds <= 0L) continue
            val consumed = minOf(remainingToConsume, auth.remainingSeconds)
            val nextRemaining = auth.remainingSeconds - consumed
            updated += auth.copy(
                consumedSeconds = auth.consumedSeconds + consumed,
                remainingSeconds = nextRemaining,
                authorizationStatus = if (nextRemaining == 0L) {
                    AuthorizationStatus.EXHAUSTED
                } else {
                    AuthorizationStatus.ACTIVE
                }
            )
            remainingToConsume -= consumed
        }
        return ExtensionConsumption(updated, secondsToConsume - remainingToConsume)
    }

    /**
     * Allocate extension consumption only to elapsed time after both the normal
     * limit was reached and each authorization's monotonic grant timestamp.
     *
     * The cursor makes grants sequential: later authorizations cannot consume
     * the same elapsed interval as an earlier authorization. A legacy -1 grant
     * baseline is treated as predating this session; migration leaves old rows
     * at -1 and process recovery invalidates any session that crossed the upgrade.
     */
    fun allocateSessionExtensionConsumption(
        authorizations: List<ExtraAuthorizationEntity>,
        sessionStartElapsedMs: Long,
        sessionEndElapsedMs: Long,
        overageStartElapsedMs: Long,
        currentBootCount: Long
    ): ExtensionConsumption {
        if (sessionEndElapsedMs <= sessionStartElapsedMs) {
            return ExtensionConsumption(emptyList(), 0L)
        }
        var cursorElapsedMs = maxOf(sessionStartElapsedMs, overageStartElapsedMs)
        var totalConsumed = 0L
        val updated = mutableListOf<ExtraAuthorizationEntity>()

        for (authorization in authorizations.sortedBy { it.dailySequence }) {
            if (cursorElapsedMs >= sessionEndElapsedMs) break
            if (authorization.authorizationStatus != AuthorizationStatus.ACTIVE ||
                authorization.remainingSeconds <= 0L
            ) continue

            val grantElapsedMs = when {
                // Legacy grants have no monotonic baseline; process recovery makes
                // any session spanning the migration INVALID, so a new confirmed
                // session may treat the legacy grant as already available.
                authorization.grantedElapsedRealtimeMs < 0L -> sessionStartElapsedMs
                // A timestamp without a trustworthy boot identity cannot be
                // compared with this session's elapsedRealtime clock. Fail closed.
                currentBootCount < 0L || authorization.grantedBootCount < 0L ->
                    sessionEndElapsedMs
                authorization.grantedBootCount == currentBootCount ->
                    authorization.grantedElapsedRealtimeMs
                else -> sessionStartElapsedMs // known grant from a previous device boot
            }
            val eligibleStartMs = maxOf(cursorElapsedMs, sessionStartElapsedMs, grantElapsedMs)
            if (eligibleStartMs >= sessionEndElapsedMs) {
                cursorElapsedMs = eligibleStartMs
                continue
            }

            val eligibleSeconds = (sessionEndElapsedMs - eligibleStartMs) / 1_000L
            val consumed = minOf(eligibleSeconds, authorization.remainingSeconds)
            if (consumed <= 0L) continue

            val remaining = authorization.remainingSeconds - consumed
            updated += authorization.copy(
                consumedSeconds = authorization.consumedSeconds + consumed,
                remainingSeconds = remaining,
                authorizationStatus = if (remaining == 0L) {
                    AuthorizationStatus.EXHAUSTED
                } else {
                    AuthorizationStatus.ACTIVE
                }
            )
            totalConsumed += consumed
            cursorElapsedMs = eligibleStartMs + consumed * 1_000L
        }
        return ExtensionConsumption(updated, totalConsumed)
    }

    /**
     * 评估应用在当前周期的限额状态。
     * 正常额度用尽后，若存在仍有剩余的 ACTIVE 授权则为 EXTENDED，否则为 LIMIT_REACHED。
     */
    fun evaluate(
        usedSeconds: Long,
        activeLimitSeconds: Long,
        authorizations: List<ExtraAuthorizationEntity>
    ): LimitEvaluation {
        val active = authorizations.filter {
            it.authorizationStatus == AuthorizationStatus.ACTIVE && it.remainingSeconds > 0L
        }
        val remainingExtensionSeconds = active.sumOf { it.remainingSeconds }
        val remainingNormalSeconds = (activeLimitSeconds - usedSeconds).coerceAtLeast(0L)
        val status = when {
            usedSeconds < activeLimitSeconds -> OverLimitStatus.WITHIN_LIMIT
            remainingExtensionSeconds > 0L -> OverLimitStatus.EXTENDED
            else -> OverLimitStatus.LIMIT_REACHED
        }
        return LimitEvaluation(
            usedSeconds = usedSeconds,
            activeLimitSeconds = activeLimitSeconds,
            remainingNormalSeconds = remainingNormalSeconds,
            extensionCount = authorizations.size,
            extensionsRemaining = (MAX_EXTENSIONS_PER_CYCLE - authorizations.size).coerceAtLeast(0),
            remainingExtensionSeconds = remainingExtensionSeconds,
            consumedExtensionSeconds = authorizations.sumOf { it.consumedSeconds },
            status = status
        )
    }
}

data class ExtensionConsumption(
    val updated: List<ExtraAuthorizationEntity>,
    val consumedSeconds: Long
)

data class LimitEvaluation(
    val usedSeconds: Long,
    val activeLimitSeconds: Long,
    val remainingNormalSeconds: Long,
    val extensionCount: Int,
    val extensionsRemaining: Int,
    val remainingExtensionSeconds: Long,
    val consumedExtensionSeconds: Long,
    val status: OverLimitStatus
)

/** 一次有效前台结算后的限额结果，供超时提醒消费（不受结算瞬间前台已切换影响）。 */
data class LimitOutcome(
    val cycleId: String,
    val packageName: String,
    val evaluation: LimitEvaluation
)
