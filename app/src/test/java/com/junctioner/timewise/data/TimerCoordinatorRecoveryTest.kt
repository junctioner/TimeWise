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
}
