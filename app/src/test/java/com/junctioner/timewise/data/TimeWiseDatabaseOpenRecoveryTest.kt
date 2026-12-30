package com.junctioner.timewise.data

import android.database.sqlite.SQLiteConstraintException
import android.database.sqlite.SQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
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
                sessionStartMs = 1_000L,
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
            assertEquals(2, recovered.size)
            assertFalse(recovered.any { it.sessionEndMs == null })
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

    @Test
    fun migrationOneToTwoPreservesExistingAuthorizationsAndAddsUnknownMonotonicBaseline(): Unit {
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name("timewise-migration-test.db")
                .callback(object : SupportSQLiteOpenHelper.Callback(1) {
                    override fun onCreate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                        db.execSQL(
                            "CREATE TABLE extra_authorizations (" +
                                "authorization_id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                                "package_name TEXT NOT NULL, cycle_id TEXT NOT NULL, daily_sequence INTEGER NOT NULL, " +
                                "granted_duration_seconds INTEGER NOT NULL, consumed_seconds INTEGER NOT NULL, " +
                                "remaining_seconds INTEGER NOT NULL, granted_at_ms INTEGER NOT NULL, " +
                                "authorization_status TEXT NOT NULL)"
                        )
                        db.execSQL(
                            "INSERT INTO extra_authorizations(authorization_id, package_name, cycle_id, daily_sequence, " +
                                "granted_duration_seconds, consumed_seconds, remaining_seconds, granted_at_ms, " +
                                "authorization_status) VALUES(1, 'legacy.package', '2026-12-28', 1, 300, 45, 255, 123456, 'ACTIVE')"
                        )
                    }
                    override fun onUpgrade(db: androidx.sqlite.db.SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                })
                .build()
        )
        try {
            val raw = helper.writableDatabase
            TimeWiseDatabase.MIGRATION_1_2.migrate(raw)

            raw.query(
                "SELECT package_name, cycle_id, daily_sequence, granted_duration_seconds, consumed_seconds, " +
                    "remaining_seconds, granted_at_ms, authorization_status, granted_elapsed_realtime_ms, " +
                    "granted_boot_count FROM extra_authorizations WHERE authorization_id = 1",
                emptyArray<Any?>()
            ).use { cursor ->
                assertEquals(true, cursor.moveToFirst())
                assertEquals("legacy.package", cursor.getString(0))
                assertEquals("2026-12-28", cursor.getString(1))
                assertEquals(1, cursor.getInt(2))
                assertEquals(300L, cursor.getLong(3))
                assertEquals(45L, cursor.getLong(4))
                assertEquals(255L, cursor.getLong(5))
                assertEquals(123456L, cursor.getLong(6))
                assertEquals("ACTIVE", cursor.getString(7))
                assertEquals(-1L, cursor.getLong(8))
                assertEquals(-1L, cursor.getLong(9))
            }
        } finally {
            helper.close()
            context.deleteDatabase("timewise-migration-test.db")
        }
    }

}
