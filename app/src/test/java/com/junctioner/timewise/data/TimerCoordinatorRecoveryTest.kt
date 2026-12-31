package com.junctioner.timewise.data

import android.content.Context
import androidx.room.withTransaction
import com.junctioner.timewise.ForegroundState
import com.junctioner.timewise.timer.TimerClock
import com.junctioner.timewise.timer.TimerCoordinator
import java.time.LocalDate
import java.time.ZoneId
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
class TimerCoordinatorRecoveryTest {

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
    fun failedSessionInsertRestoresEngineBeforeRetryingSameForegroundState(): Unit {
        runBlocking {
            val database = TimeWiseDatabase.build(context)
            try {
                val wallNow = LocalDate.now().atTime(12, 0)
                    .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
                val cycleId = LocalDate.now().toString()
                database.managedAppDao().upsert(
                    ManagedAppEntity(
                        packageName = "test.package",
                        appLabel = "Test",
                        addedAtMs = wallNow,
                        effectiveFromDate = cycleId
                    )
                )

                val clock = object : TimerClock {
                    override fun elapsedRealtimeMs(): Long = 50_000L
                    override fun wallClockMs(): Long = wallNow
                }
                val coordinator = TimerCoordinator(database, clock)
                val state = ForegroundState("test.package", "ACTIVITY_RESUMED", wallNow)

                database.openHelper.writableDatabase.execSQL(
                    "CREATE TRIGGER fail_usage_session_insert BEFORE INSERT ON usage_sessions " +
                        "BEGIN SELECT RAISE(ABORT, 'injected persistence failure'); END"
                )
                val failure = runCatching { coordinator.onForegroundState(state) }.exceptionOrNull()
                assertNotNull("the injected write failure must escape the transaction", failure)
                assertNull(database.usageSessionDao().getActive())

                database.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_usage_session_insert")

                coordinator.onForegroundState(state)
                val active = database.usageSessionDao().getActive()
                assertNotNull("the same foreground state must be retried after recovery", active)
                assertEquals("test.package", active?.packageName)
                assertEquals(1, database.usageSessionDao()
                    .listForCycleAndPackage(cycleId, "test.package")
                    .count { it.sessionEndMs == null })
            } finally {
                database.close()
            }
        }
    }

    @Test
    fun restoreInvalidatesSingleLegacyActiveSessionAndPreservesOnlyKnownAccumulatedTime(): Unit {
        runBlocking {
            val database = TimeWiseDatabase.build(context)
            try {
                val now = LocalDate.now()
                val cycleId = now.toString()
                var wallNow = now.atTime(12, 0).atZone(ZoneId.systemDefault())
                    .toInstant().toEpochMilli()
                var elapsedNow = 90_000L
                val clock = object : TimerClock {
                    override fun elapsedRealtimeMs(): Long = elapsedNow
                    override fun wallClockMs(): Long = wallNow
                }
                listOf("valid.package", "broken.package").forEach { packageName ->
                    database.managedAppDao().upsert(
                        ManagedAppEntity(
                            packageName = packageName,
                            appLabel = packageName,
                            addedAtMs = wallNow,
                            effectiveFromDate = cycleId
                        )
                    )
                }

                database.usageSessionDao().insert(
                    UsageSessionEntity(
                        packageName = "valid.package",
                        cycleId = cycleId,
                        // Simulate the clock being rolled back while the process was stopped.
                        sessionStartMs = wallNow + 60_000L,
                        monotonicBasis = MonotonicBasis(
                            startElapsedMs = 10_000L,
                            accumulatedSeconds = 37L
                        ).encode()
                    )
                )
                val coordinator = TimerCoordinator(database, clock)
                coordinator.restore()

                val restoredValid = database.usageSessionDao()
                    .listForCycleAndPackage(cycleId, "valid.package").single()
                assertEquals(restoredValid.sessionStartMs, restoredValid.sessionEndMs)
                assertEquals(SessionEndReason.PROCESS_RESTART, restoredValid.endReason)
                assertEquals(SessionEndStatus.INVALID, restoredValid.endStatus)
                val validBasis = MonotonicBasis.decode(restoredValid.monotonicBasis)
                assertEquals(37L, validBasis.elapsedSeconds)
                assertEquals(10_000L, validBasis.endElapsedMs)
                assertNull(database.usageSessionDao().getActive())

                // A single malformed legacy row bypasses duplicate-row DB-open
                // cleanup, so TimerCoordinator.restore must safely invalidate it.
                wallNow += 1_000L
                elapsedNow += 1_000L
                database.usageSessionDao().insert(
                    UsageSessionEntity(
                        packageName = "broken.package",
                        cycleId = cycleId,
                        sessionStartMs = wallNow + 30_000L,
                        monotonicBasis = "{malformed"
                    )
                )
                coordinator.restore()

                val restoredBroken = database.usageSessionDao()
                    .listForCycleAndPackage(cycleId, "broken.package").single()
                assertEquals(restoredBroken.sessionStartMs, restoredBroken.sessionEndMs)
                assertEquals(SessionEndReason.PROCESS_RESTART, restoredBroken.endReason)
                assertEquals(SessionEndStatus.INVALID, restoredBroken.endStatus)
                assertEquals(0L, MonotonicBasis.decode(restoredBroken.monotonicBasis).elapsedSeconds)
                assertNull(database.usageSessionDao().getActive())

                // Move the test clock to the recovered audit boundary. Recovery
                // never resumes the old row implicitly; only a fresh foreground
                // confirmation may create a new active row.
                wallNow = restoredBroken.sessionEndMs!!
                coordinator.onForegroundState(
                    ForegroundState("broken.package", "ACTIVITY_RESUMED", wallNow)
                )
                val newActive = database.usageSessionDao().getActive()
                assertNotNull(newActive)
                assertEquals("broken.package", newActive?.packageName)
                assertEquals(wallNow, newActive?.sessionStartMs)
                assertEquals(elapsedNow, MonotonicBasis.decode(newActive!!.monotonicBasis).startElapsedMs)
            } finally {
                database.close()
            }
        }
    }

    @Test
    fun wallClockRollbackPersistsOnlyTheLastConfirmedSessionTimeAndReopensInCurrentCycle(): Unit {
        runBlocking {
            val database = TimeWiseDatabase.build(context)
            try {
                val zone = ZoneId.systemDefault()
                val nextDay = LocalDate.now().plusDays(1)
                val previousCycle = nextDay.minusDays(1).toString()
                val currentCycle = nextDay.toString()
                val startWall = nextDay.atTime(0, 1).atZone(zone).toInstant().toEpochMilli()
                var wallNow = startWall
                var elapsedNow = 10_000L
                database.managedAppDao().upsert(
                    ManagedAppEntity(
                        packageName = "test.package",
                        appLabel = "Test",
                        addedAtMs = startWall,
                        effectiveFromDate = previousCycle
                    )
                )
                val clock = object : TimerClock {
                    override fun elapsedRealtimeMs(): Long = elapsedNow
                    override fun wallClockMs(): Long = wallNow
                }
                val coordinator = TimerCoordinator(database, clock)
                coordinator.onForegroundState(
                    ForegroundState("test.package", "ACTIVITY_RESUMED", wallNow)
                )

                elapsedNow += 30_000L
                wallNow += 30_000L
                coordinator.onForegroundState(
                    ForegroundState("test.package", "ACTIVITY_RESUMED", wallNow)
                )
                val lastConfirmedWall = wallNow
                val lastConfirmedElapsed = elapsedNow

                // Roll back across the local cycle boundary. The next two seconds
                // are not assigned to either cycle because their calendar mapping
                // cannot be trusted after the wall-clock adjustment.
                elapsedNow += 2_000L
                wallNow = nextDay.atStartOfDay(zone).toInstant().toEpochMilli() - 60_000L
                coordinator.onForegroundState(
                    ForegroundState("test.package", "ACTIVITY_RESUMED", wallNow)
                )

                val previousSessions = database.usageSessionDao()
                    .listForCycleAndPackage(currentCycle, "test.package")
                val closed = previousSessions.single { it.sessionEndMs != null }
                assertEquals(lastConfirmedWall, closed.sessionEndMs)
                assertEquals(SessionEndStatus.VALID, closed.endStatus)
                assertEquals(30L, MonotonicBasis.decode(closed.monotonicBasis).elapsedSeconds)
                assertEquals(lastConfirmedElapsed, MonotonicBasis.decode(closed.monotonicBasis).endElapsedMs)

                val active = database.usageSessionDao().getActive()
                assertNotNull(active)
                assertEquals(previousCycle, active?.cycleId)
                assertEquals(wallNow, active?.sessionStartMs)
                assertEquals(elapsedNow, MonotonicBasis.decode(active!!.monotonicBasis).startElapsedMs)
                assertEquals(0, previousSessions.count { it.sessionEndMs == null })
                assertEquals(1, database.usageSessionDao()
                    .listForCycleAndPackage(previousCycle, "test.package")
                    .count { it.sessionEndMs == null })
            } finally {
                database.close()
            }
        }
    }

    @Test
    fun samplingGapInvalidatesActiveSessionAtLastConfirmedSampleAndRequiresFreshForeground(): Unit {
        runBlocking {
            val database = TimeWiseDatabase.build(context)
            try {
                val now = LocalDate.now()
                val cycleId = now.toString()
                var wallNow = now.atTime(12, 0).atZone(ZoneId.systemDefault())
                    .toInstant().toEpochMilli()
                var elapsedNow = 10_000L
                val clock = object : TimerClock {
                    override fun elapsedRealtimeMs(): Long = elapsedNow
                    override fun wallClockMs(): Long = wallNow
                }
                database.managedAppDao().upsert(
                    ManagedAppEntity(
                        packageName = "test.package",
                        appLabel = "Test",
                        addedAtMs = wallNow,
                        effectiveFromDate = cycleId
                    )
                )
                database.limitRuleDao().upsert(
                    LimitRuleEntity(
                        packageName = "test.package",
                        activeLimitSeconds = 1L,
                        createdAtMs = wallNow,
                        updatedAtMs = wallNow
                    )
                )
                database.extraAuthorizationDao().insert(
                    ExtraAuthorizationEntity(
                        packageName = "test.package",
                        cycleId = cycleId,
                        dailySequence = 1,
                        grantedDurationSeconds = 300L,
                        remainingSeconds = 300L,
                        grantedAtMs = wallNow
                    )
                )
                val coordinator = TimerCoordinator(database, clock)
                coordinator.onForegroundState(
                    ForegroundState("test.package", "ACTIVITY_RESUMED", wallNow)
                )
                elapsedNow += 4_000L
                wallNow += 4_000L
                coordinator.onForegroundState(
                    ForegroundState("test.package", "ACTIVITY_RESUMED", wallNow)
                )
                val lastConfirmedWall = wallNow
                val lastConfirmedElapsed = elapsedNow

                // Vendor freezer suspends all samples for a minute without restarting the process.
                elapsedNow += 60_000L
                wallNow += 60_000L
                coordinator.onSamplingGap(
                    reason = SessionEndReason.MONITOR_UNAVAILABLE,
                    lastConfirmedWallMs = lastConfirmedWall,
                    lastConfirmedElapsedMs = lastConfirmedElapsed
                )

                val invalid = database.usageSessionDao()
                    .listForCycleAndPackage(cycleId, "test.package").single()
                assertEquals(lastConfirmedWall, invalid.sessionEndMs)
                assertEquals(SessionEndReason.MONITOR_UNAVAILABLE, invalid.endReason)
                assertEquals(SessionEndStatus.INVALID, invalid.endStatus)
                assertEquals(4L, MonotonicBasis.decode(invalid.monotonicBasis).elapsedSeconds)
                assertNull(database.usageSessionDao().getActive())
                assertNull(
                    "INVALID sampling gaps must never contribute to daily limit statistics",
                    database.dailyStatisticDao().get(cycleId, "test.package")
                )
                val authorization = database.extraAuthorizationDao()
                    .listForCycleAndPackage(cycleId, "test.package").single()
                assertEquals(AuthorizationStatus.ACTIVE, authorization.authorizationStatus)
                assertEquals(0L, authorization.consumedSeconds)
                assertEquals(300L, authorization.remainingSeconds)

                // Stale replayed events must not reopen the old session; only a
                // fresh foreground confirmation may start a new one.
                coordinator.onForegroundState(
                    ForegroundState("test.package", "ACTIVITY_RESUMED", wallNow)
                )
                val fresh = database.usageSessionDao().getActive()
                assertNotNull(fresh)
                assertEquals(wallNow, fresh?.sessionStartMs)
                assertEquals(lastConfirmedElapsed + 60_000L,
                    MonotonicBasis.decode(fresh!!.monotonicBasis).startElapsedMs)
            } finally {
                database.close()
            }
        }
    }

    @Test
    fun cycleRolloverSettlesOldCycleLimitBeforeApplyingNextCycleRule(): Unit {
        runBlocking {
            val database = TimeWiseDatabase.build(context)
            try {
                val zone = ZoneId.systemDefault()
                val firstDay = LocalDate.now().minusDays(1)
                val nextDay = firstDay.plusDays(1)
                val firstWall = firstDay.atTime(23, 59)
                    .atZone(zone).toInstant().toEpochMilli()
                val nextWall = nextDay.atTime(0, 1)
                    .atZone(zone).toInstant().toEpochMilli()
                var wallNow = firstWall
                var elapsedNow = 10_000L
                val cycle1 = firstDay.toString()
                val cycle2 = nextDay.toString()
                database.managedAppDao().upsert(
                    ManagedAppEntity(
                        packageName = "test.package",
                        appLabel = "Test",
                        addedAtMs = firstWall,
                        effectiveFromDate = cycle1
                    )
                )
                database.limitRuleDao().upsert(
                    LimitRuleEntity(
                        packageName = "test.package",
                        activeLimitSeconds = 60L,
                        pendingLimitSeconds = 120L,
                        pendingEffectiveDate = cycle2,
                        createdAtMs = firstWall,
                        updatedAtMs = firstWall
                    )
                )
                val clock = object : TimerClock {
                    override fun elapsedRealtimeMs(): Long = elapsedNow
                    override fun wallClockMs(): Long = wallNow
                }
                val coordinator = TimerCoordinator(database, clock)
                coordinator.onForegroundState(
                    ForegroundState("test.package", "ACTIVITY_RESUMED", firstWall)
                )
                wallNow = nextWall
                elapsedNow += 120_000L
                coordinator.onForegroundState(
                    ForegroundState(null, "NO_FOREGROUND_EVENT", nextWall)
                )

                val closed = database.usageSessionDao()
                    .listForCycleAndPackage(cycle1, "test.package")
                    .single()
                assertEquals(SessionEndStatus.VALID, closed.endStatus)
                assertEquals(60L, MonotonicBasis.decode(closed.monotonicBasis).elapsedSeconds)
                // The old cycle is settled against its old 60-second rule before the
                // next cycle's pending 120-second rule becomes active.
                val statistic = database.dailyStatisticDao().get(cycle1, "test.package")
                assertNotNull(statistic)
                assertEquals(60L, statistic?.totalEffectiveSeconds)
                assertEquals(60L, statistic?.appliedLimitSeconds)
                assertEquals(OverLimitStatus.LIMIT_REACHED, statistic?.overLimitStatus)
                val nextRule = database.limitRuleDao().get("test.package")
                assertEquals(120L, nextRule?.activeLimitSeconds)
                assertNull(nextRule?.pendingLimitSeconds)
                assertNull(nextRule?.pendingEffectiveDate)
            } finally {
                database.close()
            }
        }
    }
    @Test
    fun switchingAwayAfterCrossingLimitPublishesClosedSessionOutcomeExactlyOnce(): Unit {
        runBlocking {
            val database = TimeWiseDatabase.build(context)
            try {
                val zone = ZoneId.systemDefault()
                var wallNow = LocalDate.now().atTime(12, 0).atZone(zone)
                    .toInstant().toEpochMilli()
                var elapsedNow = 30_000L
                val cycleId = CycleKeys.boundaryOf(wallNow).cycleId
                val packageName = "limit-crossed.package"
                database.managedAppDao().upsert(
                    ManagedAppEntity(
                        packageName = packageName,
                        appLabel = "Limit crossed",
                        addedAtMs = wallNow,
                        effectiveFromDate = cycleId
                    )
                )
                database.limitRuleDao().upsert(
                    LimitRuleEntity(
                        packageName = packageName,
                        activeLimitSeconds = 60L,
                        createdAtMs = wallNow,
                        updatedAtMs = wallNow
                    )
                )
                val clock = object : TimerClock {
                    override fun elapsedRealtimeMs(): Long = elapsedNow
                    override fun wallClockMs(): Long = wallNow
                }
                val coordinator = TimerCoordinator(database, clock)
                coordinator.onForegroundState(
                    ForegroundState(packageName, "ACTIVITY_RESUMED", wallNow)
                )

                // The target app crosses its limit between samples, then the next
                // successful sample confirms that an unmanaged app is foreground.
                elapsedNow += 61_000L
                wallNow += 61_000L
                val outcomes = coordinator.onForegroundStateOutcomes(
                    ForegroundState("unmanaged.package", "ACTIVITY_RESUMED", wallNow)
                )

                assertEquals(1, outcomes.size)
                assertEquals(packageName, outcomes.single().packageName)
                assertEquals(cycleId, outcomes.single().cycleId)
                assertEquals(61L, outcomes.single().evaluation.usedSeconds)
                assertEquals(OverLimitStatus.LIMIT_REACHED, outcomes.single().evaluation.status)

                val closed = database.usageSessionDao()
                    .listForCycleAndPackage(cycleId, packageName).single()
                assertEquals(SessionEndStatus.VALID, closed.endStatus)
                assertEquals(61L, MonotonicBasis.decode(closed.monotonicBasis).elapsedSeconds)
                val statistic = database.dailyStatisticDao().get(cycleId, packageName)
                assertNotNull(statistic)
                assertEquals(61L, statistic?.totalEffectiveSeconds)
                assertEquals(OverLimitStatus.LIMIT_REACHED, statistic?.overLimitStatus)

                // The closed session is reported once; later samples of the
                // unmanaged app cannot re-emit or re-settle the same outcome.
                elapsedNow += 2_000L
                wallNow += 2_000L
                assertEquals(
                    emptyList<Any>(),
                    coordinator.onForegroundStateOutcomes(
                        ForegroundState("unmanaged.package", "ACTIVITY_RESUMED", wallNow)
                    )
                )
                assertEquals(
                    61L,
                    database.dailyStatisticDao().get(cycleId, packageName)?.totalEffectiveSeconds
                )
            } finally {
                database.close()
            }
        }
    }

    @Test
    fun activeSessionProjectionReachesLimitWithoutPersistingOrWaitingForAppSwitch(): Unit {
        runBlocking {
            val database = TimeWiseDatabase.build(context)
            try {
                val zone = ZoneId.systemDefault()
                val today = LocalDate.now()
                var wallNow = today.atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
                var elapsedNow = 20_000L
                val cycleId = today.toString()
                database.managedAppDao().upsert(
                    ManagedAppEntity(
                        packageName = "projection.package",
                        appLabel = "Projection",
                        addedAtMs = wallNow,
                        effectiveFromDate = cycleId
                    )
                )
                database.limitRuleDao().upsert(
                    LimitRuleEntity(
                        packageName = "projection.package",
                        activeLimitSeconds = 60L,
                        createdAtMs = wallNow,
                        updatedAtMs = wallNow
                    )
                )
                val clock = object : TimerClock {
                    override fun elapsedRealtimeMs(): Long = elapsedNow
                    override fun wallClockMs(): Long = wallNow
                }
                val coordinator = TimerCoordinator(database, clock)
                coordinator.onForegroundState(
                    ForegroundState("projection.package", "ACTIVITY_RESUMED", wallNow)
                )

                elapsedNow += 61_000L
                wallNow += 61_000L
                val outcome = coordinator.onForegroundState(
                    ForegroundState("projection.package", "ACTIVITY_RESUMED", wallNow)
                )

                assertNotNull("active foreground usage must be evaluated before session close", outcome)
                assertEquals(61L, outcome?.evaluation?.usedSeconds)
                assertEquals(OverLimitStatus.LIMIT_REACHED, outcome?.evaluation?.status)
                assertNull(
                    "projection must not be persisted and counted again at session close",
                    database.dailyStatisticDao().get(cycleId, "projection.package")
                )

                // Repeated two-second samples must move the projection forward
                // without writing any part of it into the persistent statistic.
                elapsedNow += 2_000L
                wallNow += 2_000L
                val repeated = coordinator.onForegroundState(
                    ForegroundState("projection.package", "ACTIVITY_RESUMED", wallNow)
                )
                assertEquals(63L, repeated?.evaluation?.usedSeconds)
                assertEquals(OverLimitStatus.LIMIT_REACHED, repeated?.evaluation?.status)
                assertNull(database.dailyStatisticDao().get(cycleId, "projection.package"))

                elapsedNow += 1_000L
                wallNow += 1_000L
                coordinator.onForegroundState(
                    ForegroundState(null, "NO_FOREGROUND_EVENT", wallNow)
                )
                val persisted = database.dailyStatisticDao().get(cycleId, "projection.package")
                assertEquals(64L, persisted?.totalEffectiveSeconds)
                assertEquals(OverLimitStatus.LIMIT_REACHED, persisted?.overLimitStatus)
            } finally {
                database.close()
            }
        }
    }

    @Test
    fun firstSampleAfterProcessRecoveryAppliesDueLimitRuleBeforeOpeningSession(): Unit {
        runBlocking {
            val database = TimeWiseDatabase.build(context)
            try {
                val zone = ZoneId.systemDefault()
                val today = LocalDate.now()
                val wallNow = today.atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
                val cycleId = today.toString()
                database.managedAppDao().upsert(
                    ManagedAppEntity(
                        packageName = "recovery-limit.package",
                        appLabel = "Recovery Limit",
                        addedAtMs = wallNow,
                        effectiveFromDate = cycleId
                    )
                )
                database.limitRuleDao().upsert(
                    LimitRuleEntity(
                        packageName = "recovery-limit.package",
                        activeLimitSeconds = 60L,
                        pendingLimitSeconds = 120L,
                        pendingEffectiveDate = cycleId,
                        createdAtMs = wallNow - 86_400_000L,
                        updatedAtMs = wallNow - 86_400_000L
                    )
                )
                val clock = object : TimerClock {
                    override fun elapsedRealtimeMs(): Long = 50_000L
                    override fun wallClockMs(): Long = wallNow
                }
                val coordinator = TimerCoordinator(database, clock)

                // Simulate a fresh process: there is no in-memory previous cycle baseline.
                coordinator.restore()
                coordinator.onForegroundState(
                    ForegroundState("recovery-limit.package", "ACTIVITY_RESUMED", wallNow)
                )

                val rule = database.limitRuleDao().get("recovery-limit.package")
                assertEquals(120L, rule?.activeLimitSeconds)
                assertNull(rule?.pendingLimitSeconds)
                assertNull(rule?.pendingEffectiveDate)
                val active = database.usageSessionDao().getActive()
                assertNotNull(active)
                assertEquals("recovery-limit.package", active?.packageName)
                assertEquals(cycleId, active?.cycleId)
            } finally {
                database.close()
            }
        }
    }


    @Test
    fun failedLimitSettlementRollsBackAndRecoveryInvalidatesUncommittedSession(): Unit {
        runBlocking {
            val database = TimeWiseDatabase.build(context)
            try {
                val zone = ZoneId.systemDefault()
                var wallNow = LocalDate.now().atTime(12, 0).atZone(zone)
                    .toInstant().toEpochMilli()
                var elapsedNow = 50_000L
                val cycleId = CycleKeys.boundaryOf(wallNow).cycleId
                database.managedAppDao().upsert(
                    ManagedAppEntity(
                        packageName = "settlement-failure.package",
                        appLabel = "Settlement failure",
                        addedAtMs = wallNow,
                        effectiveFromDate = cycleId
                    )
                )
                database.limitRuleDao().upsert(
                    LimitRuleEntity(
                        packageName = "settlement-failure.package",
                        activeLimitSeconds = 60L,
                        createdAtMs = wallNow,
                        updatedAtMs = wallNow
                    )
                )
                val clock = object : TimerClock {
                    override fun elapsedRealtimeMs(): Long = elapsedNow
                    override fun wallClockMs(): Long = wallNow
                }
                val coordinator = TimerCoordinator(database, clock)
                val activeState = ForegroundState(
                    "settlement-failure.package",
                    "ACTIVITY_RESUMED",
                    wallNow
                )
                coordinator.onForegroundState(activeState)

                elapsedNow += 61_000L
                wallNow += 61_000L
                database.openHelper.writableDatabase.execSQL(
                    "CREATE TRIGGER fail_daily_statistic_insert BEFORE INSERT ON daily_statistics " +
                        "BEGIN SELECT RAISE(ABORT, 'injected limit settlement failure'); END"
                )
                val failure = runCatching {
                    coordinator.onForegroundState(
                        ForegroundState(null, "NO_FOREGROUND_EVENT", wallNow)
                    )
                }.exceptionOrNull()
                assertNotNull("the injected statistics failure must escape the transaction", failure)

                // The session update and statistics insert share one Room transaction:
                // the failed statistics write must roll back the session close as well.
                val stillActive = database.usageSessionDao().getActive()
                assertNotNull(stillActive)
                assertNull(database.dailyStatisticDao().get(cycleId, "settlement-failure.package"))

                database.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_daily_statistic_insert")
                elapsedNow += 2_000L
                wallNow += 2_000L
                coordinator.onForegroundState(
                    ForegroundState(
                        "settlement-failure.package",
                        "ACTIVITY_RESUMED",
                        wallNow
                    )
                )

                val sessions = database.usageSessionDao()
                    .listForCycleAndPackage(cycleId, "settlement-failure.package")
                val invalidated = sessions.single { it.sessionEndMs != null }
                assertEquals(SessionEndReason.PROCESS_RESTART, invalidated.endReason)
                assertEquals(SessionEndStatus.INVALID, invalidated.endStatus)
                assertNull(database.dailyStatisticDao().get(cycleId, "settlement-failure.package"))
                val recoveredActive = database.usageSessionDao().getActive()
                assertNotNull(recoveredActive)
                assertEquals("settlement-failure.package", recoveredActive?.packageName)
                assertEquals(1, sessions.count { it.sessionEndMs == null })
            } finally {
                database.close()
            }
        }
    }


    @Test
    fun newlyManagedAppLimitBecomesEligibleOnNextCycleWithoutReadding(): Unit {
        runBlocking {
            val database = TimeWiseDatabase.build(context)
            try {
                val zone = ZoneId.systemDefault()
                val today = LocalDate.now()
                var wallNow = today.atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
                var elapsedNow = 100_000L
                val todayCycleId = CycleKeys.boundaryOf(wallNow).cycleId
                val tomorrowCycleId = CycleKeys.nextLocalDate(todayCycleId)
                val tomorrowWall = LocalDate.parse(tomorrowCycleId).atTime(12, 0)
                    .atZone(zone).toInstant().toEpochMilli()
                val packageName = "next-day-limit.package"

                ManagedAppLimitRepository.upsertManagedApp(
                    database = database,
                    app = ManagedAppEntity(
                        packageName = packageName,
                        appLabel = "Next-day limit",
                        addedAtMs = wallNow,
                        managementStatus = ManagementStatus.ACTIVE,
                        effectiveFromDate = tomorrowCycleId
                    ),
                    nowMs = wallNow
                )
                assertEquals(
                    1800L,
                    database.limitRuleDao().get(packageName)?.activeLimitSeconds
                )

                val clock = object : TimerClock {
                    override fun elapsedRealtimeMs(): Long = elapsedNow
                    override fun wallClockMs(): Long = wallNow
                }
                val coordinator = TimerCoordinator(database, clock)

                val todayOutcome = coordinator.onForegroundState(
                    ForegroundState(packageName, "ACTIVITY_RESUMED", wallNow)
                )
                assertNull("the add day must not create a usage session", database.usageSessionDao().getActive())
                assertNull("the add day must not create a limit outcome", todayOutcome)
                assertNull(database.dailyStatisticDao().get(todayCycleId, packageName))

                // Advance both clocks to the next local cycle while the same app
                // remains foreground; no remove/re-add or manual refresh is involved.
                elapsedNow += tomorrowWall - wallNow
                wallNow = tomorrowWall
                val tomorrowOutcome = coordinator.onForegroundState(
                    ForegroundState(packageName, "ACTIVITY_RESUMED", wallNow)
                )

                val active = database.usageSessionDao().getActive()
                assertNotNull("the first next-cycle sample must open the session", active)
                assertEquals(packageName, active?.packageName)
                assertEquals(tomorrowCycleId, active?.cycleId)
                assertNotNull("the limit engine must evaluate the newly eligible app", tomorrowOutcome)
                assertEquals(0L, tomorrowOutcome?.evaluation?.usedSeconds)
                assertEquals(1800L, tomorrowOutcome?.evaluation?.activeLimitSeconds)
                assertEquals(OverLimitStatus.WITHIN_LIMIT, tomorrowOutcome?.evaluation?.status)
                assertNull(
                    "the active projection must not be persisted before session close",
                    database.dailyStatisticDao().get(tomorrowCycleId, packageName)
                )
            } finally {
                database.close()
            }
        }
    }

}
