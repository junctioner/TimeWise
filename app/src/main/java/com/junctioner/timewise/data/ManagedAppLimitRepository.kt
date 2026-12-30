package com.junctioner.timewise.data

import androidx.room.withTransaction
import com.junctioner.timewise.limit.LimitRules

/**
 * Transactional persistence boundary for managed-app limit rules.
 *
 * Keeping these operations outside the UI makes the exact production path
 * independently testable with Room/Robolectric.
 */
object ManagedAppLimitRepository {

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
