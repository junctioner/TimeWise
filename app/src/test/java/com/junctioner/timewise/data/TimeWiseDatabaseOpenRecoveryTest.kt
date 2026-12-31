package com.junctioner.timewise.data

import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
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
            val raw = android.database.sqlite.SQLiteDatabase.openDatabase(
                context.getDatabasePath(TimeWiseDatabase.DATABASE_NAME).path,
                null,
                android.database.sqlite.SQLiteDatabase.OPEN_READWRITE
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
                assertThrows(android.database.sqlite.SQLiteConstraintException::class.java) {
                    runBlocking { reopened.usageSessionDao().insert(secondNewActive) }
                }
            } finally {
                reopened.close()
            }
        }
    }

    private fun createVersionOneDatabase(vararg extraIndexSql: String) {
        val databaseName = TimeWiseDatabase.DATABASE_NAME
        val schemaText = javaClass.classLoader!!
            .getResourceAsStream("com.junctioner.timewise.data.TimeWiseDatabase/1.json")!!
            .bufferedReader()
            .use { it.readText() }
        val databaseSchema = JSONObject(schemaText).getJSONObject("database")

        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(databaseName)
                .callback(object : SupportSQLiteOpenHelper.Callback(1) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        val entities = databaseSchema.getJSONArray("entities")
                        for (i in 0 until entities.length()) {
                            val entity = entities.getJSONObject(i)
                            val tableName = entity.getString("tableName")
                            db.execSQL(entity.getString("createSql").replace("${'$'}{TABLE_NAME}", tableName))
                            val indices = entity.getJSONArray("indices")
                            for (j in 0 until indices.length()) {
                                val index = indices.getJSONObject(j)
                                db.execSQL(index.getString("createSql").replace("${'$'}{TABLE_NAME}", tableName))
                            }
                        }
                        db.execSQL(
                            "INSERT INTO managed_apps(package_name, app_label, icon_info, added_at_ms, " +
                                "management_status, effective_from_date) " +
                                "VALUES('legacy.package', 'Legacy app', NULL, 123, 'ACTIVE', '2026-12-28')"
                        )
                        db.execSQL(
                            "INSERT INTO extra_authorizations(authorization_id, package_name, cycle_id, daily_sequence, " +
                                "granted_duration_seconds, consumed_seconds, remaining_seconds, granted_at_ms, " +
                                "authorization_status) " +
                                "VALUES(1, 'legacy.package', '2026-12-28', 1, 300, 45, 255, 123456, 'ACTIVE')"
                        )
                        for (sql in extraIndexSql) {
                            db.execSQL(sql)
                        }
                        val setupQueries = databaseSchema.getJSONArray("setupQueries")
                        for (i in 0 until setupQueries.length()) {
                            db.execSQL(setupQueries.getString(i))
                        }
                    }

                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                })
                .build()
        )
        helper.writableDatabase
        helper.close()
    }

    @Test
    fun roomOpensVersionOneSchemaThroughMigrationAndPreservesAuthorization(): Unit {
        createVersionOneDatabase()

        val migrated = TimeWiseDatabase.build(context)
        try {
            val authorizations = runBlocking {
                migrated.extraAuthorizationDao().listForCycleAndPackage("2026-12-28", "legacy.package")
            }
            assertEquals(1, authorizations.size)
            val legacy = authorizations.single()
            assertEquals(1L, legacy.authorizationId)
            assertEquals("legacy.package", legacy.packageName)
            assertEquals("2026-12-28", legacy.cycleId)
            assertEquals(1, legacy.dailySequence)
            assertEquals(300L, legacy.grantedDurationSeconds)
            assertEquals(45L, legacy.consumedSeconds)
            assertEquals(255L, legacy.remainingSeconds)
            assertEquals(123456L, legacy.grantedAtMs)
            assertEquals(AuthorizationStatus.ACTIVE, legacy.authorizationStatus)
            assertEquals(-1L, legacy.grantedElapsedRealtimeMs)
            assertEquals(-1L, legacy.grantedBootCount)
            assertEquals("Legacy app", runBlocking { migrated.managedAppDao().get("legacy.package") }!!.appLabel)
        } finally {
            migrated.close()
            context.deleteDatabase(TimeWiseDatabase.DATABASE_NAME)
        }
    }

    @Test
    fun roomMigratesVersionOneDatabaseWithLegacyCallbackIndices(): Unit {
        createVersionOneDatabase(
            "CREATE UNIQUE INDEX IF NOT EXISTS idx_usage_sessions_single_active " +
                "ON usage_sessions((session_end_ms IS NULL)) WHERE session_end_ms IS NULL",
            "CREATE UNIQUE INDEX IF NOT EXISTS idx_usage_sessions_active ON usage_sessions(session_end_ms)"
        )

        val migrated = TimeWiseDatabase.build(context)
        try {
            val legacy = runBlocking {
                migrated.extraAuthorizationDao().listForCycleAndPackage("2026-12-28", "legacy.package").single()
            }
            assertEquals(-1L, legacy.grantedElapsedRealtimeMs)
            assertEquals(-1L, legacy.grantedBootCount)

            val firstActive = UsageSessionEntity(
                packageName = "legacy.package",
                cycleId = "2026-12-28",
                sessionStartMs = 1_000L,
                monotonicBasis = MonotonicBasis(1_000L, null, 0L).encode()
            )
            runBlocking { migrated.usageSessionDao().insert(firstActive) }
            assertThrows(android.database.sqlite.SQLiteConstraintException::class.java) {
                runBlocking {
                    migrated.usageSessionDao().insert(firstActive.copy(sessionStartMs = 2_000L))
                }
            }
        } finally {
            migrated.close()
            context.deleteDatabase(TimeWiseDatabase.DATABASE_NAME)
        }
    }
}
