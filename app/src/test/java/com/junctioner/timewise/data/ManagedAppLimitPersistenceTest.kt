package com.junctioner.timewise.data

import android.content.Context
import android.os.SystemClock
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
import com.junctioner.timewise.timer.ActiveSegment
import com.junctioner.timewise.timer.SessionClose
import com.junctioner.timewise.data.SessionEndReason
import com.junctioner.timewise.data.SessionEndStatus
import com.junctioner.timewise.limit.LimitManager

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
    @Test
    fun productionRepositoryRejectsUnsettledActiveSessionForExtensionEligibility(): Unit {
        runBlocking {
            val database = TimeWiseDatabase.build(context)
            try {
                val now = System.currentTimeMillis()
                val cycleId = CycleKeys.boundaryOf(now).cycleId
                val packageName = "limit-persistence.active-extension"
                ManagedAppLimitRepository.upsertManagedApp(
                    database,
                    ManagedAppEntity(
                        packageName = packageName,
                        appLabel = "Active extension app",
                        addedAtMs = now,
                        managementStatus = ManagementStatus.ACTIVE,
                        effectiveFromDate = cycleId
                    ),
                    now
                )
                val grantElapsedNow = SystemClock.elapsedRealtime()
                database.usageSessionDao().insert(
                    UsageSessionEntity(
                        packageName = packageName,
                        cycleId = cycleId,
                        sessionStartMs = now - 1_800_000L,
                        monotonicBasis = MonotonicBasis(
                            startElapsedMs = grantElapsedNow,
                            endElapsedMs = null,
                            accumulatedSeconds = 1_800L
                        ).encode()
                    )
                )

                var rejectedUnsettledUsage = false
                try {
                    ManagedAppLimitRepository.grantExtension(
                        database = database,
                        packageName = packageName,
                        durationSeconds = 300L,
                        cycleId = cycleId,
                        nowMs = now,
                        grantBootCount = 4L
                    )
                } catch (_: IllegalArgumentException) {
                    rejectedUnsettledUsage = true
                }
                assertEquals(true, rejectedUnsettledUsage)
                assertEquals(
                    0,
                    database.extraAuthorizationDao()
                        .listForCycleAndPackage(cycleId, packageName).size
                )
            } finally {
                database.close()
            }
        }
    }

    @Test
    fun persistedAuthorizationSurvivesDatabaseReopenAndConsumesFromNewBootSession() {
        runBlocking {
            val now = System.currentTimeMillis()
            val cycleId = CycleKeys.boundaryOf(now).cycleId
            val packageName = "limit-persistence.reboot-recovery"
            val grantBootCount = 41L
            var grantElapsedRealtimeMs = -1L

            val firstOpen = TimeWiseDatabase.build(context)
            try {
                ManagedAppLimitRepository.upsertManagedApp(
                    firstOpen,
                    ManagedAppEntity(
                        packageName = packageName,
                        appLabel = "Reboot recovery app",
                        addedAtMs = now,
                        managementStatus = ManagementStatus.ACTIVE,
                        effectiveFromDate = cycleId
                    ),
                    now
                )
                firstOpen.limitRuleDao().upsert(
                    LimitRuleEntity(
                        packageName = packageName,
                        activeLimitSeconds = 100L,
                        createdAtMs = now,
                        updatedAtMs = now
                    )
                )
                firstOpen.dailyStatisticDao().upsert(
                    DailyStatisticEntity(
                        cycleId = cycleId,
                        cycleStartMs = now - 86_400_000L,
                        cycleEndMs = now + 86_400_000L,
                        packageName = packageName,
                        totalEffectiveSeconds = 100L,
                        appliedLimitSeconds = 100L,
                        overLimitStatus = OverLimitStatus.LIMIT_REACHED,
                        summaryData = """{"extensionCount":0,"extensionConsumedSeconds":0}"""
                    )
                )

                ManagedAppLimitRepository.grantExtension(
                    database = firstOpen,
                    packageName = packageName,
                    durationSeconds = 300L,
                    cycleId = cycleId,
                    nowMs = now,
                    grantBootCount = grantBootCount
                )
                val stored = firstOpen.extraAuthorizationDao()
                    .listForCycleAndPackage(cycleId, packageName).single()
                grantElapsedRealtimeMs = stored.grantedElapsedRealtimeMs
                assertEquals(grantBootCount, stored.grantedBootCount)
                assertEquals(true, grantElapsedRealtimeMs > 0L)
            } finally {
                firstOpen.close()
            }

            // Reopening the real Room database simulates process recovery. The
            // changed boot count below represents a subsequent device boot.
            val reopened = TimeWiseDatabase.build(context)
            try {
                val restored = reopened.extraAuthorizationDao()
                    .listForCycleAndPackage(cycleId, packageName).single()
                assertEquals(grantElapsedRealtimeMs, restored.grantedElapsedRealtimeMs)
                assertEquals(grantBootCount, restored.grantedBootCount)
                assertEquals(300L, restored.remainingSeconds)

                val manager = LimitManager(
                    managedAppDao = reopened.managedAppDao(),
                    limitRuleDao = reopened.limitRuleDao(),
                    extraAuthorizationDao = reopened.extraAuthorizationDao(),
                    dailyStatisticDao = reopened.dailyStatisticDao(),
                    runInTransaction = { block -> reopened.withTransaction { block() } }
                )
                val sessionStartElapsedMs = grantElapsedRealtimeMs + 10_000L
                val sessionEndElapsedMs = sessionStartElapsedMs + 150_000L
                val close = SessionClose(
                    segment = ActiveSegment(
                        packageName = packageName,
                        cycleId = cycleId,
                        startWallMs = now,
                        startElapsedMs = sessionStartElapsedMs,
                        accumulatedSeconds = 0L
                    ),
                    endWallMs = now + 150_000L,
                    endElapsedMs = sessionEndElapsedMs,
                    reason = SessionEndReason.APP_SWITCH,
                    status = SessionEndStatus.VALID,
                    elapsedSeconds = 150L,
                    cycleStartMs = now - 86_400_000L,
                    cycleEndMs = now + 86_400_000L
                )

                manager.transact {
                    manager.applyValidUsageInTransaction(
                        close = close,
                        currentBootCount = grantBootCount + 1L
                    )
                }

                val settled = reopened.extraAuthorizationDao()
                    .listForCycleAndPackage(cycleId, packageName).single()
                assertEquals(150L, settled.consumedSeconds)
                assertEquals(150L, settled.remainingSeconds)
                assertEquals(OverLimitStatus.EXTENDED, manager.evaluate(packageName, cycleId)?.status)
            } finally {
                reopened.close()
            }
        }
    }

    @Test
    fun productionRepositoryPersistsMonotonicExtensionGrantAndEnforcesDailyCount(): Unit {
        runBlocking {
            val database = TimeWiseDatabase.build(context)
            try {
                val now = LocalDate.now().atTime(12, 0)
                    .atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
                val cycleId = CycleKeys.boundaryOf(now).cycleId
                val packageName = "limit-persistence.extension"
                ManagedAppLimitRepository.upsertManagedApp(
                    database,
                    ManagedAppEntity(
                        packageName = packageName,
                        appLabel = "Extension app",
                        addedAtMs = now,
                        managementStatus = ManagementStatus.ACTIVE,
                        effectiveFromDate = cycleId
                    ),
                    now
                )

                val initial = ManagedAppLimitRepository.extensionAvailability(
                    database, packageName, cycleId
                )
                assertEquals(0, initial.grantedCount)
                assertEquals(2, initial.remainingGrants)

                // A caller cannot authorize an extension by supplying a fabricated
                // used-seconds value: the production repository requires DB evidence.
                var rejectedWithoutUsage = false
                try {
                    ManagedAppLimitRepository.grantExtension(
                        database, packageName, 300L, cycleId, now, 4L
                    )
                } catch (_: IllegalArgumentException) {
                    rejectedWithoutUsage = true
                }
                assertEquals(true, rejectedWithoutUsage)

                database.dailyStatisticDao().upsert(
                    DailyStatisticEntity(
                        cycleId = cycleId,
                        cycleStartMs = now - 86_400_000L,
                        cycleEndMs = now + 86_400_000L,
                        packageName = packageName,
                        totalEffectiveSeconds = 1800L,
                        appliedLimitSeconds = 1800L,
                        overLimitStatus = OverLimitStatus.LIMIT_REACHED,
                        summaryData = "{\"extensionCount\":0,\"extensionConsumedSeconds\":0}"
                    )
                )

                ManagedAppLimitRepository.grantExtension(
                    database = database,
                    packageName = packageName,
                    durationSeconds = 300L,
                    cycleId = cycleId,
                    nowMs = now,
                    grantBootCount = 4L
                )
                val first = database.extraAuthorizationDao()
                    .listForCycleAndPackage(cycleId, packageName).single()
                assertEquals(true, first.grantedElapsedRealtimeMs > 0L)
                assertEquals(4L, first.grantedBootCount)

                ManagedAppLimitRepository.grantExtension(
                    database = database,
                    packageName = packageName,
                    durationSeconds = 600L,
                    cycleId = cycleId,
                    nowMs = now + 1L,
                    grantBootCount = 4L
                )
                val availability = ManagedAppLimitRepository.extensionAvailability(
                    database, packageName, cycleId
                )
                assertEquals(2, availability.grantedCount)
                assertEquals(0, availability.remainingGrants)
                assertEquals(900L, availability.remainingActiveSeconds)

                var rejectedThird = false
                try {
                    ManagedAppLimitRepository.grantExtension(
                        database = database,
                        packageName = packageName,
                        durationSeconds = 300L,
                        cycleId = cycleId,
                        nowMs = now + 2L,
                        grantBootCount = 4L
                    )
                } catch (_: IllegalArgumentException) {
                    rejectedThird = true
                }
                assertEquals(true, rejectedThird)
            } finally {
                database.close()
            }
        }
    }

    @Test
    fun repositoryRejectsExtensionsForRemovedOrNotYetEffectiveApps() {
        runBlocking {
            val database = TimeWiseDatabase.build(context)
            try {
                val now = LocalDate.now().atTime(12, 0)
                    .atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
                val cycleId = CycleKeys.boundaryOf(now).cycleId
                val tomorrowId = CycleKeys.nextLocalDate(cycleId)
                val removedPackage = "limit-persistence.removed-extension"
                val futurePackage = "limit-persistence.future-extension"

                val removedApp = ManagedAppEntity(
                    packageName = removedPackage,
                    appLabel = "Removed app",
                    addedAtMs = now,
                    managementStatus = ManagementStatus.ACTIVE,
                    effectiveFromDate = cycleId
                )
                val futureApp = ManagedAppEntity(
                    packageName = futurePackage,
                    appLabel = "Future app",
                    addedAtMs = now,
                    managementStatus = ManagementStatus.ACTIVE,
                    effectiveFromDate = tomorrowId
                )
                ManagedAppLimitRepository.upsertManagedApp(database, removedApp, now)
                ManagedAppLimitRepository.upsertManagedApp(database, futureApp, now)
                database.managedAppDao().upsert(
                    removedApp.copy(managementStatus = ManagementStatus.REMOVED)
                )

                for (packageName in listOf(removedPackage, futurePackage)) {
                    database.dailyStatisticDao().upsert(
                        DailyStatisticEntity(
                            cycleId = cycleId,
                            cycleStartMs = now - 86_400_000L,
                            cycleEndMs = now + 86_400_000L,
                            packageName = packageName,
                            totalEffectiveSeconds = 1800L,
                            appliedLimitSeconds = 1800L,
                            overLimitStatus = OverLimitStatus.LIMIT_REACHED,
                            summaryData = """{"extensionCount":0,"extensionConsumedSeconds":0}"""
                        )
                    )
                    var rejected = false
                    try {
                        ManagedAppLimitRepository.grantExtension(
                            database = database,
                            packageName = packageName,
                            durationSeconds = 300L,
                            cycleId = cycleId,
                            nowMs = now,
                            grantBootCount = 4L
                        )
                    } catch (_: IllegalArgumentException) {
                        rejected = true
                    }
                    assertEquals(true, rejected)
                    assertEquals(
                        0,
                        database.extraAuthorizationDao()
                            .listForCycleAndPackage(cycleId, packageName).size
                    )
                }
            } finally {
                database.close()
            }
        }
    }


}
