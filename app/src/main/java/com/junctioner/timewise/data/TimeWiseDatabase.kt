package com.junctioner.timewise.data

import android.content.Context
import android.os.SystemClock
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.room.TypeConverters
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * 本地 Room 数据库；版本 1 为初始结构。
 * 后续变更只通过显式 Migration 升级，不使用 fallbackToDestructiveMigration，避免丢失历史统计。
 */
@Database(
    entities = [
        ManagedAppEntity::class,
        LimitRuleEntity::class,
        UsageSessionEntity::class,
        ExtraAuthorizationEntity::class,
        DailyStatisticEntity::class
    ],
    version = 2,
    exportSchema = true
)
@TypeConverters(TimeWiseConverters::class)
abstract class TimeWiseDatabase : RoomDatabase() {

    abstract fun managedAppDao(): ManagedAppDao
    abstract fun limitRuleDao(): LimitRuleDao
    abstract fun usageSessionDao(): UsageSessionDao
    abstract fun extraAuthorizationDao(): ExtraAuthorizationDao
    abstract fun dailyStatisticDao(): DailyStatisticDao

    companion object {
        const val DATABASE_NAME = "timewise.db"

        /**
         * SQLite 部分唯一表达式索引：全表至多一条活跃会话。
         *
         * 不能直接对可空的 session_end_ms 建唯一索引：SQLite 将多个 NULL 视为互不冲突，
         * 因而原索引并不能限制活跃行数量。这里仅索引活跃行，并将表达式固定为 true，
         * 第二条活跃行会与第一条产生相同索引键而触发唯一约束。
         *
         * Room @Index 不支持 WHERE 表达式，因此在创建与打开时显式保证。
         * 此索引不出现在导出的 1.json schema 中，后续迁移须保留此回调。
         */
        private const val ACTIVE_SESSION_INDEX =
            "CREATE UNIQUE INDEX IF NOT EXISTS idx_usage_sessions_single_active " +
                "ON usage_sessions((session_end_ms IS NULL)) WHERE session_end_ms IS NULL"

        /**
         * Add the same-process monotonic grant baseline without discarding local history.
         * Existing authorizations keep an unknown (-1) boot baseline. A process-boundary
         * restore invalidates any active session, so the next session starts after
         * migration and treats legacy grants as predating that session.
         */
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // Older builds installed the partial unique index through SCHEMA_CALLBACK.onOpen,
                // so it is not part of the exported 1.json schema. Room's post-migration
                // validation rejects unexpected indices; drop both legacy names here and let
                // SCHEMA_CALLBACK.onOpen reinstall the current invariant afterwards.
                db.execSQL("DROP INDEX IF EXISTS idx_usage_sessions_single_active")
                db.execSQL("DROP INDEX IF EXISTS idx_usage_sessions_active")
                db.execSQL(
                    "ALTER TABLE extra_authorizations ADD COLUMN granted_elapsed_realtime_ms " +
                        "INTEGER NOT NULL DEFAULT -1"
                )
                db.execSQL(
                    "ALTER TABLE extra_authorizations ADD COLUMN granted_boot_count " +
                        "INTEGER NOT NULL DEFAULT -1"
                )
            }
        }

        private val SCHEMA_CALLBACK = object : Callback() {
            override fun onCreate(db: SupportSQLiteDatabase) {
                db.execSQL(ACTIVE_SESSION_INDEX)
            }

            override fun onOpen(db: SupportSQLiteDatabase) {
                // Remove the earlier ineffective NULL-key index if it exists.
                db.execSQL("DROP INDEX IF EXISTS idx_usage_sessions_active")
                closeDuplicateActiveSessions(db)
                db.execSQL(ACTIVE_SESSION_INDEX)
            }
        }

        /**
         * A database created by an earlier build may already contain multiple active rows:
         * the old UNIQUE(session_end_ms) index did not reject multiple NULL values.
         * Preserve every row, but invalidate all overlapping active rows before installing
         * the stronger invariant. Their elapsedRealtime basis cannot be trusted after a
         * process boundary, so no unconfirmed interval is counted.
         */
        private fun closeDuplicateActiveSessions(db: SupportSQLiteDatabase) {
            val activeRows = mutableListOf<Triple<Long, String, Long>>()
            db.query(
                "SELECT session_id, monotonic_basis, session_start_ms FROM usage_sessions WHERE session_end_ms IS NULL"
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    activeRows += Triple(cursor.getLong(0), cursor.getString(1), cursor.getLong(2))
                }
            }
            if (activeRows.size <= 1) return

            val nowWallMs = System.currentTimeMillis()
            val nowElapsedMs = SystemClock.elapsedRealtime()
            db.beginTransaction()
            try {
                for ((sessionId, rawBasis, sessionStartMs) in activeRows) {
                    val decoded = runCatching { MonotonicBasis.decode(rawBasis) }.getOrNull()
                    // These legacy active rows cross a process boundary. Preserve
                    // only known accumulated time; do not count elapsedRealtime since
                    // the old process stopped as usage.
                    val closedBasis = decoded?.let {
                        it.copy(endElapsedMs = it.startElapsedMs)
                    } ?: MonotonicBasis(
                        startElapsedMs = nowElapsedMs,
                        endElapsedMs = nowElapsedMs,
                        accumulatedSeconds = 0
                    )
                    db.execSQL(
                        "UPDATE usage_sessions SET session_end_ms = ?, monotonic_basis = ?, " +
                            "end_reason = 'PROCESS_RESTART', end_status = 'INVALID' " +
                            "WHERE session_id = ? AND session_end_ms IS NULL",
                        arrayOf(maxOf(sessionStartMs, nowWallMs), closedBasis.encode(), sessionId)
                    )
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }

        fun build(context: Context): TimeWiseDatabase =
            Room.databaseBuilder(context.applicationContext, TimeWiseDatabase::class.java, DATABASE_NAME)
                .addMigrations(MIGRATION_1_2)
                .addCallback(SCHEMA_CALLBACK)
                .build()
    }
}
