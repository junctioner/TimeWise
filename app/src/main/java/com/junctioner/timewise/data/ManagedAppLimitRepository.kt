package com.junctioner.timewise.data

import android.os.SystemClock
import androidx.room.withTransaction
import com.junctioner.timewise.limit.LimitManager
import com.junctioner.timewise.limit.LimitRules

/**
 * Transactional persistence boundary for managed-app limit rules.
 *
 * Keeping these operations outside the UI makes the exact production path
 * independently testable with Room/Robolectric.
 */
object ManagedAppLimitRepository {

    data class ExtensionAvailability(
        val grantedCount: Int,
        val remainingGrants: Int,
        val remainingActiveSeconds: Long
    )

    suspend fun extensionAvailability(
        database: TimeWiseDatabase,
        packageName: String,
        cycleId: String
    ): ExtensionAvailability {
        val authorizations = database.extraAuthorizationDao()
            .listForCycleAndPackage(cycleId, packageName)
        return ExtensionAvailability(
            grantedCount = authorizations.size,
            remainingGrants = (LimitRules.MAX_EXTENSIONS_PER_CYCLE - authorizations.size).coerceAtLeast(0),
            remainingActiveSeconds = authorizations
                .filter { it.authorizationStatus == AuthorizationStatus.ACTIVE }
                .sumOf { it.remainingSeconds }
        )
    }

    suspend fun grantExtension(
        database: TimeWiseDatabase,
        packageName: String,
        durationSeconds: Long,
        cycleId: String,
        nowMs: Long,
        grantBootCount: Long
    ): ExtraAuthorizationEntity {
        require(CycleKeys.boundaryOf(nowMs).cycleId == cycleId) {
            "extension authorization cannot be granted outside the current cycle"
        }
        return database.withTransaction {
            // The notification extras are display-only. Grant eligibility is based
            // exclusively on usage already settled into daily_statistics. An open
            // session is deliberately excluded: after a process/service interruption
            // its elapsedRealtime interval may include unobserved downtime. If the
            // target session has not yet been closed by the next monitor sample, the
            // request fails safely and the user can retry after settlement.
            val grantElapsedRealtimeMs = SystemClock.elapsedRealtime()
            val statistic = database.dailyStatisticDao().get(cycleId, packageName)
            val effectiveUsedSeconds = statistic?.totalEffectiveSeconds ?: 0L
            val manager = LimitManager(
                managedAppDao = database.managedAppDao(),
                limitRuleDao = database.limitRuleDao(),
                extraAuthorizationDao = database.extraAuthorizationDao(),
                dailyStatisticDao = database.dailyStatisticDao(),
                runInTransaction = { block -> database.withTransaction { block() } }
            )
            manager.grantExtension(
                packageName = packageName,
                durationSeconds = durationSeconds,
                cycleId = cycleId,
                nowMs = nowMs,
                grantElapsedRealtimeMs = grantElapsedRealtimeMs,
                grantBootCount = grantBootCount,
                effectiveUsedSeconds = effectiveUsedSeconds
            )
        }
    }

    suspend fun ensureDefaultRulesForActiveApps(
        database: TimeWiseDatabase,
        nowMs: Long
    ) {
        database.withTransaction {
            database.managedAppDao().listActive().forEach { app ->
                if (database.limitRuleDao().get(app.packageName) == null) {
                    database.limitRuleDao().upsert(
                        LimitRules.defaultRule(app.packageName, nowMs)
                    )
                }
            }
        }
    }

    suspend fun upsertManagedApp(
        database: TimeWiseDatabase,
        app: ManagedAppEntity,
        nowMs: Long
    ) {
        database.withTransaction {
            database.managedAppDao().upsert(app)
            if (app.managementStatus == ManagementStatus.ACTIVE &&
                database.limitRuleDao().get(app.packageName) == null
            ) {
                database.limitRuleDao().upsert(
                    LimitRules.defaultRule(app.packageName, nowMs)
                )
            }
        }
    }

    suspend fun scheduleLimitChange(
        database: TimeWiseDatabase,
        packageName: String,
        newLimitMinutes: Long,
        nowMs: Long
    ) {
        require(newLimitMinutes > 0L && newLimitMinutes <= Long.MAX_VALUE / 60L) {
            "daily limit must be a positive number of minutes"
        }
        val todayCycleId = CycleKeys.boundaryOf(nowMs).cycleId
        database.withTransaction {
            val scheduled = LimitRules.scheduleLimitChange(
                existing = database.limitRuleDao().get(packageName),
                packageName = packageName,
                newLimitSeconds = newLimitMinutes * 60L,
                todayCycleId = todayCycleId,
                nowMs = nowMs
            )
            database.limitRuleDao().upsert(scheduled)
        }
    }
}
