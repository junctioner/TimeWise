package com.junctioner.timewise.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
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
    version = 1,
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

        private val SCHEMA_CALLBACK = object : Callback() {
            override fun onCreate(db: SupportSQLiteDatabase) {
                db.execSQL(ACTIVE_SESSION_INDEX)
            }

            override fun onOpen(db: SupportSQLiteDatabase) {
                // Remove the earlier ineffective NULL-key index if it exists.
                db.execSQL("DROP INDEX IF EXISTS idx_usage_sessions_active")
                db.execSQL(ACTIVE_SESSION_INDEX)
            }
        }

        fun build(context: Context): TimeWiseDatabase =
            Room.databaseBuilder(context.applicationContext, TimeWiseDatabase::class.java, DATABASE_NAME)
                .addCallback(SCHEMA_CALLBACK)
                .build()
    }
}
