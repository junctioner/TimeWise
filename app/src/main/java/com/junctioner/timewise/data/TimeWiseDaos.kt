package com.junctioner.timewise.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Update
import androidx.room.Upsert

@Dao
interface ManagedAppDao {
    @Query("SELECT * FROM managed_apps WHERE package_name = :packageName")
    suspend fun get(packageName: String): ManagedAppEntity?

    @Query("SELECT * FROM managed_apps WHERE management_status = 'ACTIVE' ORDER BY package_name")
    suspend fun listActive(): List<ManagedAppEntity>

    @Query("SELECT * FROM managed_apps ORDER BY app_label COLLATE NOCASE, package_name")
    suspend fun listAll(): List<ManagedAppEntity>

    @Upsert
    suspend fun upsert(entity: ManagedAppEntity)
}

@Dao
interface LimitRuleDao {
    @Query("SELECT * FROM limit_rules WHERE package_name = :packageName")
    suspend fun get(packageName: String): LimitRuleEntity?

    @Query("SELECT * FROM limit_rules WHERE pending_effective_date IS NOT NULL AND pending_effective_date <= :cycleId")
    suspend fun listDueForCycle(cycleId: String): List<LimitRuleEntity>

    @Upsert
    suspend fun upsert(entity: LimitRuleEntity)
}

@Dao
interface UsageSessionDao {
    @Insert
    suspend fun insert(entity: UsageSessionEntity): Long

    @Update
    suspend fun update(entity: UsageSessionEntity)

    @Query("SELECT * FROM usage_sessions WHERE session_end_ms IS NULL LIMIT 1")
    suspend fun getActive(): UsageSessionEntity?

    @Query("SELECT * FROM usage_sessions ORDER BY session_start_ms DESC, session_id DESC")
    suspend fun listAllForInspector(): List<UsageSessionEntity>

    @Query("SELECT * FROM usage_sessions WHERE cycle_id = :cycleId AND package_name = :packageName ORDER BY session_start_ms")
    suspend fun listForCycleAndPackage(cycleId: String, packageName: String): List<UsageSessionEntity>
}

@Dao
interface ExtraAuthorizationDao {
    @Insert
    suspend fun insert(entity: ExtraAuthorizationEntity): Long

    @Update
    suspend fun update(entity: ExtraAuthorizationEntity)

    @Query("SELECT COUNT(*) FROM extra_authorizations WHERE cycle_id = :cycleId AND package_name = :packageName")
    suspend fun countForCycleAndPackage(cycleId: String, packageName: String): Int

    @Query("SELECT * FROM extra_authorizations WHERE cycle_id = :cycleId AND package_name = :packageName ORDER BY daily_sequence")
    suspend fun listForCycleAndPackage(cycleId: String, packageName: String): List<ExtraAuthorizationEntity>

    @Query("SELECT * FROM extra_authorizations WHERE cycle_id = :cycleId AND authorization_status = 'ACTIVE'")
    suspend fun listActiveForCycle(cycleId: String): List<ExtraAuthorizationEntity>

    @Query("SELECT * FROM extra_authorizations WHERE cycle_id <> :cycleId AND authorization_status = 'ACTIVE'")
    suspend fun listActiveOutsideCycle(cycleId: String): List<ExtraAuthorizationEntity>
}

@Dao
interface DailyStatisticDao {
    @Query("SELECT * FROM daily_statistics WHERE cycle_id = :cycleId AND package_name = :packageName")
    suspend fun get(cycleId: String, packageName: String): DailyStatisticEntity?

    @Query("SELECT * FROM daily_statistics WHERE cycle_id = :cycleId ORDER BY package_name")
    suspend fun listForCycle(cycleId: String): List<DailyStatisticEntity>

    @Upsert
    suspend fun upsert(entity: DailyStatisticEntity)
}
