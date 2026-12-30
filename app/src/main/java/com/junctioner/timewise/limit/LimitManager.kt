package com.junctioner.timewise.limit

import com.junctioner.timewise.data.AuthorizationStatus
import com.junctioner.timewise.data.DailyStatisticDao
import com.junctioner.timewise.data.DailyStatisticEntity
import com.junctioner.timewise.data.ExtraAuthorizationDao
import com.junctioner.timewise.data.ExtraAuthorizationEntity
import com.junctioner.timewise.data.LimitRuleDao
import com.junctioner.timewise.data.ManagedAppDao
import com.junctioner.timewise.data.ManagementStatus
import com.junctioner.timewise.data.SessionEndStatus
import com.junctioner.timewise.timer.SessionClose

/**
 * M3 限额与临时延长的 Room 事务桥接层。
 *
 * 所有业务方法必须在事务中执行；[transact] 供 [com.junctioner.timewise.timer.TimerCoordinator]
 * 把会话落库、统计累加、延长消耗与周期切换放在同一数据库事务内。
 * 依赖 DAO 接口而非具体 RoomDatabase，便于 JVM 单测注入内存实现。
 */
class LimitManager(
    private val managedAppDao: ManagedAppDao,
    private val limitRuleDao: LimitRuleDao,
    private val extraAuthorizationDao: ExtraAuthorizationDao,
    private val dailyStatisticDao: DailyStatisticDao,
    private val runInTransaction: suspend (suspend () -> Unit) -> Unit
) {
    suspend fun transact(block: suspend () -> Unit) = runInTransaction(block)

    /** 周期切换：上一周期授权失效（不结转）、到期的次日待生效限额转为当前生效。 */
    suspend fun onCycleChangedInTransaction(newCycleId: String) {
        LimitRules.expireAuthorizationsOutsideCycle(
            extraAuthorizationDao.listActiveOutsideCycle(newCycleId),
            newCycleId
        ).forEach { extraAuthorizationDao.update(it) }

        LimitRules.applyPendingLimitRules(
            limitRuleDao.listDueForCycle(newCycleId),
            newCycleId
        ).forEach { limitRuleDao.upsert(it) }
    }

    /**
     * 结算一段有效前台使用：先填正常额度，超出部分按序从 ACTIVE 授权扣除；
     * 同步更新每日统计的超时状态与延长汇总。调用方须在事务中。
     */
    suspend fun applyValidUsageInTransaction(
        close: SessionClose,
        currentBootCount: Long = -1L
    ): LimitEvaluation {
        if (close.status != SessionEndStatus.VALID) {
            return evaluate(close.segment.packageName, close.segment.cycleId)
                ?: LimitRules.evaluate(0L, activeLimitInTransaction(close.segment.packageName), emptyList())
        }
        val cycleId = close.segment.cycleId
        val packageName = close.segment.packageName
        val statDao = dailyStatisticDao
        val existing = statDao.get(cycleId, packageName)
        val appliedLimit = existing?.appliedLimitSeconds ?: activeLimitInTransaction(packageName)
        val usedBefore = existing?.totalEffectiveSeconds ?: 0L
        val delta = close.elapsedSeconds.coerceAtLeast(0L)

        val authorizations = extraAuthorizationDao.listForCycleAndPackage(cycleId, packageName)
        val overageStartElapsedMs = overageStartElapsedMs(
            sessionStartElapsedMs = close.segment.startElapsedMs,
            accumulatedSeconds = close.segment.accumulatedSeconds,
            usedBefore = usedBefore,
            activeLimitSeconds = appliedLimit
        )
        val consumption = LimitRules.allocateSessionExtensionConsumption(
            authorizations = authorizations,
            sessionStartElapsedMs = close.segment.startElapsedMs,
            sessionEndElapsedMs = close.endElapsedMs,
            overageStartElapsedMs = overageStartElapsedMs,
            currentBootCount = currentBootCount
        )
        consumption.updated.forEach { extraAuthorizationDao.update(it) }

        val bySequence = consumption.updated.associateBy { it.dailySequence }
        val merged = authorizations.map { bySequence[it.dailySequence] ?: it }
        val evaluation = LimitRules.evaluate(usedBefore + delta, appliedLimit, merged)

        statDao.upsert(
            DailyStatisticEntity(
                cycleId = cycleId,
                cycleStartMs = close.cycleStartMs,
                cycleEndMs = close.cycleEndMs,
                packageName = packageName,
                totalEffectiveSeconds = usedBefore + delta,
                appliedLimitSeconds = appliedLimit,
                overLimitStatus = evaluation.status,
                summaryData = encodeSummary(evaluation.extensionCount, evaluation.consumedExtensionSeconds)
            )
        )
        return evaluation
    }

    /**
     * 只读评估当前活动会话：将未结算的单调时钟时长叠加到持久化统计基线上。
     * 不写 daily_statistics 或授权记录；会话关闭时由 applyValidUsageInTransaction 正式结算。
     */
    suspend fun evaluateProjectedUsage(
        packageName: String,
        cycleId: String,
        additionalSeconds: Long,
        sessionStartElapsedMs: Long,
        sessionEndElapsedMs: Long,
        accumulatedSeconds: Long,
        currentBootCount: Long
    ): LimitOutcome? {
        val app = managedAppDao.get(packageName) ?: return null
        if (app.managementStatus != ManagementStatus.ACTIVE || app.effectiveFromDate > cycleId) {
            return null
        }
        val existing = dailyStatisticDao.get(cycleId, packageName)
        val usedBefore = existing?.totalEffectiveSeconds ?: 0L
        val appliedLimit = existing?.appliedLimitSeconds ?: activeLimitInTransaction(packageName)
        val projectedUsed = usedBefore + additionalSeconds.coerceAtLeast(0L)
        // Project extension consumption only from the monotonic grant baseline;
        // this keeps the live result consistent with final session settlement.
        val authorizations = extraAuthorizationDao.listForCycleAndPackage(cycleId, packageName)
        val projectedAuthorizations = LimitRules.allocateSessionExtensionConsumption(
            authorizations = authorizations,
            sessionStartElapsedMs = sessionStartElapsedMs,
            sessionEndElapsedMs = sessionEndElapsedMs,
            overageStartElapsedMs = overageStartElapsedMs(
                sessionStartElapsedMs = sessionStartElapsedMs,
                accumulatedSeconds = accumulatedSeconds,
                usedBefore = usedBefore,
                activeLimitSeconds = appliedLimit
            ),
            currentBootCount = currentBootCount
        ).let { consumption ->
            val updatedBySequence = consumption.updated.associateBy { it.dailySequence }
            authorizations.map { updatedBySequence[it.dailySequence] ?: it }
        }
        val evaluation = LimitRules.evaluate(
            usedSeconds = projectedUsed,
            activeLimitSeconds = appliedLimit,
            authorizations = projectedAuthorizations
        )
        return LimitOutcome(cycleId, packageName, evaluation)
    }

    /** 用户创建 5 分钟或 10 分钟延长授权，当前统计周期内立即可用（PRD 3.2、4）。 */
    suspend fun grantExtension(
        packageName: String,
        durationSeconds: Long,
        cycleId: String,
        nowMs: Long,
        grantElapsedRealtimeMs: Long = -1L,
        grantBootCount: Long = -1L,
        effectiveUsedSeconds: Long
    ): ExtraAuthorizationEntity {
        require(LimitRules.isAllowedExtensionDuration(durationSeconds)) {
            "extension duration must be 300 or 600 seconds: $durationSeconds"
        }
        require(grantElapsedRealtimeMs >= -1L && grantBootCount >= -1L) {
            "grant monotonic baseline and boot count must be non-negative or unknown (-1)"
        }
        var created: ExtraAuthorizationEntity? = null
        transact {
            val app = managedAppDao.get(packageName)
                ?: throw IllegalArgumentException("not a managed app: $packageName")
            require(app.managementStatus == ManagementStatus.ACTIVE && app.effectiveFromDate <= cycleId) {
                "managed app not effective in cycle: $packageName / $cycleId"
            }
            val activeLimit = activeLimitInTransaction(packageName)
            require(effectiveUsedSeconds >= activeLimit) {
                "daily limit must be reached before granting an extension"
            }
            val count = extraAuthorizationDao.countForCycleAndPackage(cycleId, packageName)
            require(count < LimitRules.MAX_EXTENSIONS_PER_CYCLE) {
                "daily extension limit reached: $packageName / $cycleId"
            }
            val entity = ExtraAuthorizationEntity(
                packageName = packageName,
                cycleId = cycleId,
                dailySequence = count + 1,
                grantedDurationSeconds = durationSeconds,
                consumedSeconds = 0L,
                remainingSeconds = durationSeconds,
                grantedAtMs = nowMs,
                grantedElapsedRealtimeMs = grantElapsedRealtimeMs,
                grantedBootCount = grantBootCount,
                authorizationStatus = AuthorizationStatus.ACTIVE
            )
            val id = extraAuthorizationDao.insert(entity)
            created = entity.copy(authorizationId = id)
            val stat = dailyStatisticDao.get(cycleId, packageName)
            if (stat != null) {
                val consumed = extraAuthorizationDao.listForCycleAndPackage(cycleId, packageName)
                    .sumOf { it.consumedSeconds }
                dailyStatisticDao.upsert(
                    stat.copy(summaryData = encodeSummary(count + 1, consumed))
                )
            }
        }
        return requireNotNull(created)
    }

    /** 读取应用在当前周期的限额与延长状态；非受控应用返回 null。 */
    suspend fun evaluate(packageName: String, cycleId: String): LimitEvaluation? {
        val app = managedAppDao.get(packageName) ?: return null
        if (app.managementStatus != ManagementStatus.ACTIVE || app.effectiveFromDate > cycleId) return null
        val used = dailyStatisticDao.get(cycleId, packageName)?.totalEffectiveSeconds ?: 0L
        val limit = activeLimitInTransaction(packageName)
        val authorizations = extraAuthorizationDao.listForCycleAndPackage(cycleId, packageName)
        return LimitRules.evaluate(used, limit, authorizations)
    }

    private fun overageStartElapsedMs(
        sessionStartElapsedMs: Long,
        accumulatedSeconds: Long,
        usedBefore: Long,
        activeLimitSeconds: Long
    ): Long {
        val remainingNormalSeconds = (
            activeLimitSeconds - usedBefore - accumulatedSeconds
        ).coerceAtLeast(0L)
        val offsetMs = if (remainingNormalSeconds > Long.MAX_VALUE / 1_000L) {
            Long.MAX_VALUE
        } else {
            remainingNormalSeconds * 1_000L
        }
        return if (Long.MAX_VALUE - sessionStartElapsedMs < offsetMs) {
            Long.MAX_VALUE
        } else {
            sessionStartElapsedMs + offsetMs
        }
    }

    suspend fun activeLimitInTransaction(packageName: String): Long =
        limitRuleDao.get(packageName)?.activeLimitSeconds ?: LimitRules.DEFAULT_ACTIVE_LIMIT_SECONDS

    private fun encodeSummary(extensionCount: Int, extensionConsumedSeconds: Long): String =
        "{\"extensionCount\":$extensionCount,\"extensionConsumedSeconds\":$extensionConsumedSeconds}"
}
