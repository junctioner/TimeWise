package com.junctioner.timewise.data

import android.database.sqlite.SQLiteConstraintException
import android.database.sqlite.SQLiteDatabase
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class TimeWiseDatabaseOpenRecoveryTest {

    private val context = RuntimeEnvironment.getApplication()

    @Before
    fun cleanDatabaseBefore() {
        context.deleteDatabase(TimeWiseDatabase.DATABASE_NAME)
    }

    @After
    fun cleanDatabaseAfter() {
        context.deleteDatabase(TimeWiseDatabase.DATABASE_NAME)
    }

    @Test
    fun openingLegacyDatabaseClosesDuplicateActiveRowsAndInstallsUniqueIndex(): Unit {
        runBlocking {
        val firstBuild = TimeWiseDatabase.build(context)
        firstBuild.managedAppDao().upsert(
            ManagedAppEntity(
                packageName = "test.package",
                appLabel = "Test",
                addedAtMs = 1L,
                effectiveFromDate = "2026-01-01"
            )
        )
        firstBuild.usageSessionDao().insert(
            UsageSessionEntity(
                packageName = "test.package",
                cycleId = "2026-12-28",
                // Future-dated row simulates a wall-clock rollback during downtime.
                sessionStartMs = 4_000_000_000_000L,
                monotonicBasis = MonotonicBasis(
                    startElapsedMs = 1_000L,
                    endElapsedMs = null,
                    accumulatedSeconds = 37L
                ).encode()
            )
        )
        firstBuild.close()

        // Simulate a legacy database created before the expression index existed.
        val raw = SQLiteDatabase.openDatabase(
            context.getDatabasePath(TimeWiseDatabase.DATABASE_NAME).path,
            null,
            SQLiteDatabase.OPEN_READWRITE
        )
        try {
            raw.execSQL("DROP INDEX IF EXISTS idx_usage_sessions_single_active")
            raw.execSQL(
                "INSERT INTO usage_sessions(package_name, cycle_id, session_start_ms, session_end_ms, " +
                    "monotonic_basis, end_reason, end_status) VALUES(?, ?, ?, NULL, ?, NULL, NULL)",
                arrayOf("test.package", "2026-12-28", 2_000L, "{}")
            )
        } finally {
            raw.close()
        }

        val reopened = TimeWiseDatabase.build(context)
        try {
            assertNull(reopened.usageSessionDao().getActive())
            val recovered = reopened.usageSessionDao()
                .listForCycleAndPackage("2026-12-28", "test.package")
            println("RECOVERY_DEBUG rows=" + recovered.joinToString { "id=${it.sessionId},start=${it.sessionStartMs},end=${it.sessionEndMs},reason=${it.endReason},status=${it.endStatus},basis=${it.monotonicBasis}" })
            println("RECOVERY_DEBUG indexes=" + reopened.openHelper.readableDatabase.query("SELECT name FROM sqlite_master WHERE type='index'").use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.getString(0)) } })

            assertEquals(2, recovered.size)
            assertFalse(recovered.any { it.sessionEndMs == null })
            assertEquals("first duplicate row must not end before its future start marker",
                recovered[0].sessionStartMs, recovered[0].sessionEndMs)
            assertEquals("second duplicate row must not end before its future start marker",
                recovered[1].sessionStartMs, recovered[1].sessionEndMs)
            assertEquals(2, recovered.count { it.endReason == SessionEndReason.PROCESS_RESTART })
            assertEquals(2, recovered.count { it.endStatus == SessionEndStatus.INVALID })
            assertEquals(37L, MonotonicBasis.decode(recovered[0].monotonicBasis).elapsedSeconds)
            assertEquals(0L, MonotonicBasis.decode(recovered[1].monotonicBasis).elapsedSeconds)

            val firstNewActive = UsageSessionEntity(
                packageName = "test.package",
                cycleId = "2026-12-28",
                sessionStartMs = 3_000L,
                monotonicBasis = MonotonicBasis(3_000L, null, 0L).encode()
            )
            val secondNewActive = firstNewActive.copy(sessionStartMs = 4_000L)
            reopened.usageSessionDao().insert(firstNewActive)
            assertThrows(SQLiteConstraintException::class.java) {
                runBlocking { reopened.usageSessionDao().insert(secondNewActive) }
            }
        } finally {
            reopened.close()
        }
        }
    }
}
