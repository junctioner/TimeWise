package com.junctioner.timewise.data

import android.content.Context
import androidx.room.withTransaction
import java.time.LocalDate
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class ManagedAppLimitPersistenceTest {

    private val context: Context = RuntimeEnvironment.getApplication()

    @Before
    fun cleanDatabaseBefore() {
        context.deleteDatabase(TimeWiseDatabase.DATABASE_NAME)
    }

    @After
    fun cleanDatabaseAfter() {
        context.deleteDatabase(TimeWiseDatabase.DATABASE_NAME)
    }

    @Test
    fun productionRepositoryPersistsDefaultLimitAndScheduledEditsAreLastWriteWins(): Unit {
        runBlocking {
            val database = TimeWiseDatabase.build(context)
            try {
                val today = LocalDate.now()
                val todayId = CycleKeys.boundaryOf(
                    today.atTime(12, 0).atZone(java.time.ZoneId.systemDefault())
                        .toInstant().toEpochMilli()
                ).cycleId
                val tomorrowId = CycleKeys.nextLocalDate(todayId)
                val now = today.atTime(12, 0).atZone(java.time.ZoneId.systemDefault())
                    .toInstant().toEpochMilli()
                val packageName = "limit-persistence.new"

                ManagedAppLimitRepository.upsertManagedApp(
                    database = database,
                    app = ManagedAppEntity(
                        packageName = packageName,
                        appLabel = "New app",
                        addedAtMs = now,
                        managementStatus = ManagementStatus.ACTIVE,
                        effectiveFromDate = tomorrowId
                    ),
                    nowMs = now
                )

                val initial = database.limitRuleDao().get(packageName)
                assertNotNull(initial)
                assertEquals(1800L, initial?.activeLimitSeconds)
                assertNull(initial?.pendingLimitSeconds)

                ManagedAppLimitRepository.scheduleLimitChange(
                    database = database,
                    packageName = packageName,
                    newLimitMinutes = 20L,
                    nowMs = now + 1L
                )
                ManagedAppLimitRepository.scheduleLimitChange(
                    database = database,
                    packageName = packageName,
                    newLimitMinutes = 15L,
                    nowMs = now + 2L
                )

                val scheduled = database.limitRuleDao().get(packageName)
                assertEquals(1800L, scheduled?.activeLimitSeconds)
                assertEquals(900L, scheduled?.pendingLimitSeconds)
                assertEquals(tomorrowId, scheduled?.pendingEffectiveDate)
                assertEquals(now, scheduled?.createdAtMs)
                assertEquals(now + 2L, scheduled?.updatedAtMs)

                assertEquals(
                    0,
                    com.junctioner.timewise.limit.LimitRules
                        .applyPendingLimitRules(listOf(scheduled!!), todayId).size
                )
                val nextDay = com.junctioner.timewise.limit.LimitRules
                    .applyPendingLimitRules(listOf(scheduled), tomorrowId)
                assertEquals(1, nextDay.size)
                assertEquals(900L, nextDay.single().activeLimitSeconds)
                assertNull(nextDay.single().pendingLimitSeconds)
                assertNull(nextDay.single().pendingEffectiveDate)
            } finally {
                database.close()
            }
        }
    }

    @Test
    fun productionRepositoryPreservesExistingRuleWhenRemovedAppIsReadded(): Unit {
        runBlocking {
            val database = TimeWiseDatabase.build(context)
            try {
                val today = LocalDate.now()
                val now = today.atTime(12, 0).atZone(java.time.ZoneId.systemDefault())
                    .toInstant().toEpochMilli()
                val packageName = "limit-persistence.readded"
                val tomorrowId = today.plusDays(1).toString()

                database.withTransaction {
                    database.managedAppDao().upsert(
                        ManagedAppEntity(
                            packageName = packageName,
                            appLabel = "Previously managed",
                            addedAtMs = now - 86_400_000L,
                            managementStatus = ManagementStatus.REMOVED,
                            effectiveFromDate = today.toString()
                        )
                    )
                    database.limitRuleDao().upsert(
                        LimitRuleEntity(
                            packageName = packageName,
                            activeLimitSeconds = 600L,
                            pendingLimitSeconds = 300L,
                            pendingEffectiveDate = tomorrowId,
                            createdAtMs = now - 86_400_000L,
                            updatedAtMs = now - 1L
                        )
                    )
                }

                ManagedAppLimitRepository.upsertManagedApp(
                    database = database,
                    app = ManagedAppEntity(
                        packageName = packageName,
                        appLabel = "Re-added app",
                        addedAtMs = now,
                        managementStatus = ManagementStatus.ACTIVE,
                        effectiveFromDate = tomorrowId
                    ),
                    nowMs = now
                )

                val managed = database.managedAppDao().get(packageName)
                val rule = database.limitRuleDao().get(packageName)
                assertEquals(ManagementStatus.ACTIVE, managed?.managementStatus)
                assertEquals(tomorrowId, managed?.effectiveFromDate)
                assertEquals(600L, rule?.activeLimitSeconds)
                assertEquals(300L, rule?.pendingLimitSeconds)
                assertEquals(tomorrowId, rule?.pendingEffectiveDate)
                assertEquals(now - 86_400_000L, rule?.createdAtMs)
            } finally {
                database.close()
            }
        }
    }

    @Test
    fun defaultRuleBackfillIsIdempotentAndDoesNotOverwriteExistingRules(): Unit {
        runBlocking {
            val database = TimeWiseDatabase.build(context)
            try {
                val now = System.currentTimeMillis()
                val missingRulePackage = "limit-persistence.backfill"
                val existingRulePackage = "limit-persistence.existing"

                database.withTransaction {
                    database.managedAppDao().upsert(
                        ManagedAppEntity(
                            packageName = missingRulePackage,
                            appLabel = "Missing rule",
                            addedAtMs = now,
                            managementStatus = ManagementStatus.ACTIVE,
                            effectiveFromDate = LocalDate.now().toString()
                        )
                    )
                    database.managedAppDao().upsert(
                        ManagedAppEntity(
                            packageName = existingRulePackage,
                            appLabel = "Existing rule",
                            addedAtMs = now,
                            managementStatus = ManagementStatus.ACTIVE,
                            effectiveFromDate = LocalDate.now().toString()
                        )
                    )
                    database.limitRuleDao().upsert(
                        LimitRuleEntity(
                            packageName = existingRulePackage,
                            activeLimitSeconds = 720L,
                            createdAtMs = now - 100L,
                            updatedAtMs = now - 50L
                        )
                    )
                }

                ManagedAppLimitRepository.ensureDefaultRulesForActiveApps(database, now)
                ManagedAppLimitRepository.ensureDefaultRulesForActiveApps(database, now + 1L)

                val created = database.limitRuleDao().get(missingRulePackage)
                val preserved = database.limitRuleDao().get(existingRulePackage)
                assertEquals(1800L, created?.activeLimitSeconds)
                assertEquals(now, created?.createdAtMs)
                assertEquals(720L, preserved?.activeLimitSeconds)
                assertEquals(now - 100L, preserved?.createdAtMs)
                assertEquals(now - 50L, preserved?.updatedAtMs)
            } finally {
                database.close()
            }
        }
    }

    @Test
    fun invalidDailyLimitMinutesAreRejectedBeforePersistence(): Unit {
        runBlocking {
            val database = TimeWiseDatabase.build(context)
            try {
                val packageName = "limit-persistence.invalid"
                val now = System.currentTimeMillis()
                var rejectedZero = false
                try {
                    ManagedAppLimitRepository.scheduleLimitChange(database, packageName, 0L, now)
                } catch (_: IllegalArgumentException) {
                    rejectedZero = true
                }
                var rejectedOverflow = false
                try {
                    ManagedAppLimitRepository.scheduleLimitChange(
                        database,
                        packageName,
                        Long.MAX_VALUE,
                        now
                    )
                } catch (_: IllegalArgumentException) {
                    rejectedOverflow = true
                }
                assertEquals(true, rejectedZero)
                assertEquals(true, rejectedOverflow)
                assertNull(database.limitRuleDao().get(packageName))
            } finally {
                database.close()
            }
        }
    }
}
