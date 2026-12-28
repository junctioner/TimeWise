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
    fun m2SessionCycleRolloverDoesNotApplyM3LimitRulesOrWriteLimitStatistics(): Unit {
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
                // M2 daily usage is derived from VALID usage_sessions; M3 limit snapshots stay untouched.
                assertNull(database.dailyStatisticDao().get(cycle1, "test.package"))
                val unchangedRule = database.limitRuleDao().get("test.package")
                assertEquals(120L, unchangedRule?.pendingLimitSeconds)
                assertEquals(cycle2, unchangedRule?.pendingEffectiveDate)
                assertEquals(60L, unchangedRule?.activeLimitSeconds)
            } finally {
                database.close()
            }
        }
    }
}
