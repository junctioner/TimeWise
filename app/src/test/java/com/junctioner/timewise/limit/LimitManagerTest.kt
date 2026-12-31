package com.junctioner.timewise.limit

import com.junctioner.timewise.data.AuthorizationStatus
import com.junctioner.timewise.data.DailyStatisticDao
import com.junctioner.timewise.data.DailyStatisticEntity
import com.junctioner.timewise.data.ExtraAuthorizationDao
import com.junctioner.timewise.data.ExtraAuthorizationEntity
import com.junctioner.timewise.data.LimitRuleDao
import com.junctioner.timewise.data.LimitRuleEntity
import com.junctioner.timewise.data.ManagedAppDao
import com.junctioner.timewise.data.ManagedAppEntity
import com.junctioner.timewise.data.ManagementStatus
import com.junctioner.timewise.data.OverLimitStatus
import com.junctioner.timewise.data.SessionEndReason
import com.junctioner.timewise.data.SessionEndStatus
import com.junctioner.timewise.timer.ActiveSegment
import com.junctioner.timewise.timer.SessionClose
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import kotlinx.coroutines.runBlocking

class LimitManagerTest {

    private class FakeManagedAppDao : ManagedAppDao {
        val items = mutableMapOf<String, ManagedAppEntity>()
        override suspend fun get(packageName: String): ManagedAppEntity? = items[packageName]
        override suspend fun listActive(): List<ManagedAppEntity> =
            items.values.filter { it.managementStatus == ManagementStatus.ACTIVE }
        override suspend fun listAll(): List<ManagedAppEntity> =
            items.values.sortedBy { it.appLabel.lowercase() }
        override suspend fun upsert(entity: ManagedAppEntity) { items[entity.packageName] = entity }
    }

    private class FakeLimitRuleDao : LimitRuleDao {
        val items = mutableMapOf<String, LimitRuleEntity>()
        override suspend fun get(packageName: String): LimitRuleEntity? = items[packageName]
        override suspend fun listDueForCycle(cycleId: String): List<LimitRuleEntity> =
            items.values.filter { it.pendingEffectiveDate != null && it.pendingEffectiveDate <= cycleId }
        override suspend fun upsert(entity: LimitRuleEntity) { items[entity.packageName] = entity }
    }

    private class FakeExtraAuthorizationDao : ExtraAuthorizationDao {
        val items = mutableListOf<ExtraAuthorizationEntity>()
        private var nextId = 1L
        override suspend fun insert(entity: ExtraAuthorizationEntity): Long {
            val id = nextId++
            items += entity.copy(authorizationId = id)
            return id
        }
        override suspend fun update(entity: ExtraAuthorizationEntity) {
            val index = items.indexOfFirst { it.authorizationId == entity.authorizationId }
            if (index >= 0) items[index] = entity
        }
        override suspend fun countForCycleAndPackage(cycleId: String, packageName: String): Int =
            items.count { it.cycleId == cycleId && it.packageName == packageName }
        override suspend fun listForCycleAndPackage(cycleId: String, packageName: String): List<ExtraAuthorizationEntity> =
            items.filter { it.cycleId == cycleId && it.packageName == packageName }.sortedBy { it.dailySequence }
        override suspend fun listActiveForCycle(cycleId: String): List<ExtraAuthorizationEntity> =
            items.filter { it.cycleId == cycleId && it.authorizationStatus.name == "ACTIVE" }
        override suspend fun listActiveOutsideCycle(cycleId: String): List<ExtraAuthorizationEntity> =
            items.filter { it.cycleId != cycleId && it.authorizationStatus.name == "ACTIVE" }
    }

    private class FakeDailyStatisticDao : DailyStatisticDao {
        val items = mutableMapOf<Pair<String, String>, DailyStatisticEntity>()
        override suspend fun get(cycleId: String, packageName: String): DailyStatisticEntity? =
            items[cycleId to packageName]
        override suspend fun listForCycle(cycleId: String): List<DailyStatisticEntity> =
            items.values.filter { it.cycleId == cycleId }.sortedBy { it.packageName }
        override suspend fun upsert(entity: DailyStatisticEntity) {
            items[entity.cycleId to entity.packageName] = entity
        }
    }

    private val pkg = "com.example.managed"
    private val cycle = "2026-12-28"
    private val managedAppDao = FakeManagedAppDao()
    private val limitRuleDao = FakeLimitRuleDao()
    private val authDao = FakeExtraAuthorizationDao()
    private val statDao = FakeDailyStatisticDao()
    private val manager = LimitManager(
        managedAppDao, limitRuleDao, authDao, statDao,
        runInTransaction = { block -> block() }
    )

    @Before
    fun setup() = runBlocking {
        managedAppDao.upsert(
            ManagedAppEntity(
                packageName = pkg,
                appLabel = "Example",
                addedAtMs = 1_000L,
                effectiveFromDate = "2026-12-27"
            )
        )
        limitRuleDao.upsert(
            LimitRuleEntity(
                packageName = pkg,
                activeLimitSeconds = 100L,
                createdAtMs = 1_000L,
                updatedAtMs = 1_000L
            )
        )
    }

    private fun close(seconds: Long, cycleId: String = cycle): SessionClose = SessionClose(
        segment = ActiveSegment(pkg, cycleId, 1L, 1L),
        endWallMs = 1L + seconds * 1000L,
        endElapsedMs = 1L + seconds * 1000L,
        reason = SessionEndReason.APP_SWITCH,
        status = SessionEndStatus.VALID,
        elapsedSeconds = seconds,
        cycleStartMs = 0L,
        cycleEndMs = 86_400_000L
    )

    @Test
    fun extensionConsumesOnlyValidForegroundBeyondNormalLimit() = runBlocking {
        manager.transact { manager.applyValidUsageInTransaction(close(100L)) }
        manager.grantExtension(pkg, 300L, cycle, 2_000L, effectiveUsedSeconds = 100L)
        assertEquals(OverLimitStatus.EXTENDED, manager.evaluate(pkg, cycle)?.status)

        manager.transact { manager.applyValidUsageInTransaction(close(20L)) }
        val evaluation = manager.evaluate(pkg, cycle)!!
        assertEquals(120L, evaluation.usedSeconds)
        assertEquals(OverLimitStatus.EXTENDED, evaluation.status)
        assertEquals(20L, evaluation.consumedExtensionSeconds)
        assertEquals(280L, evaluation.remainingExtensionSeconds)
        assertEquals("{\"extensionCount\":1,\"extensionConsumedSeconds\":20}",
            statDao.get(cycle, pkg)?.summaryData)
    }

    @Test
    fun extensionIsPausedWhenUsageIsInterrupted() = runBlocking {
        manager.transact { manager.applyValidUsageInTransaction(close(100L)) }
        manager.grantExtension(pkg, 300L, cycle, 2_000L, effectiveUsedSeconds = 100L)
        // INVALID 中断区间不结算、不消耗授权
        manager.transact {
            manager.applyValidUsageInTransaction(
                close(50L).copy(status = SessionEndStatus.INVALID, reason = SessionEndReason.PROCESS_RESTART)
            )
        }
        assertEquals(300L, manager.evaluate(pkg, cycle)?.remainingExtensionSeconds)
        manager.transact { manager.applyValidUsageInTransaction(close(30L)) }
        assertEquals(270L, manager.evaluate(pkg, cycle)?.remainingExtensionSeconds)
    }

    @Test
    fun onlyFiveOrTenMinutesAllowedAndAtMostTwoPerCycle() = runBlocking {
        var rejectedInvalidDuration = false
        try {
            manager.grantExtension(pkg, 60L, cycle, 2_000L, effectiveUsedSeconds = 100L)
        } catch (_: IllegalArgumentException) {
            rejectedInvalidDuration = true
        }
        assertTrue(rejectedInvalidDuration)

        val first = manager.grantExtension(pkg, 300L, cycle, 2_000L, effectiveUsedSeconds = 100L)
        val second = manager.grantExtension(pkg, 600L, cycle, 3_000L, effectiveUsedSeconds = 100L)
        assertEquals(1, first.dailySequence)
        assertEquals(2, second.dailySequence)

        var rejectedThird = false
        try {
            manager.grantExtension(pkg, 300L, cycle, 4_000L, effectiveUsedSeconds = 100L)
        } catch (_: IllegalArgumentException) {
            rejectedThird = true
        }
        assertTrue(rejectedThird)
        assertEquals(2, manager.evaluate(pkg, cycle)?.extensionCount)
        assertEquals(0, manager.evaluate(pkg, cycle)?.extensionsRemaining)
    }

    @Test
    fun extensionStateRecoversFromPersistentDaoAfterRestart() = runBlocking {
        manager.transact { manager.applyValidUsageInTransaction(close(100L)) }
        manager.grantExtension(pkg, 300L, cycle, 2_000L, effectiveUsedSeconds = 100L)
        manager.transact { manager.applyValidUsageInTransaction(close(45L)) }

        val restarted = LimitManager(
            managedAppDao, limitRuleDao, authDao, statDao,
            runInTransaction = { block -> block() }
        )
        val evaluation = restarted.evaluate(pkg, cycle)!!
        assertEquals(145L, evaluation.usedSeconds)
        assertEquals(45L, evaluation.consumedExtensionSeconds)
        assertEquals(255L, evaluation.remainingExtensionSeconds)
        assertEquals(OverLimitStatus.EXTENDED, evaluation.status)
    }

    @Test
    fun cycleChangeExpiresAuthorizationAndAppliesPendingLimit() = runBlocking {
        val pending = LimitRules.scheduleLimitChange(
            limitRuleDao.get(pkg), pkg, 200L, cycle, 2_000L
        )
        limitRuleDao.upsert(pending)
        manager.transact { manager.applyValidUsageInTransaction(close(120L)) }
        manager.grantExtension(pkg, 300L, cycle, 2_000L, effectiveUsedSeconds = 100L)
        manager.transact { manager.applyValidUsageInTransaction(close(50L)) }
        assertEquals(250L, manager.evaluate(pkg, cycle)?.remainingExtensionSeconds)

        val nextCycle = "2026-12-29"
        manager.transact { manager.onCycleChangedInTransaction(nextCycle) }
        assertEquals(200L, limitRuleDao.get(pkg)?.activeLimitSeconds)
        assertNull(limitRuleDao.get(pkg)?.pendingLimitSeconds)
        assertEquals(AuthorizationStatus.CYCLE_EXPIRED,
            authDao.items.single { it.cycleId == cycle && it.dailySequence == 1 }.authorizationStatus)
        assertEquals(0, manager.evaluate(pkg, nextCycle)?.extensionCount)
        assertEquals(0L, manager.evaluate(pkg, nextCycle)?.usedSeconds)
        assertEquals(OverLimitStatus.WITHIN_LIMIT, manager.evaluate(pkg, nextCycle)?.status)
    }

    @Test
    fun extensionGrantedAfterOverageDoesNotBackdateConsumption() = runBlocking {
        manager.transact { manager.applyValidUsageInTransaction(close(150L)) }
        assertEquals(OverLimitStatus.LIMIT_REACHED, manager.evaluate(pkg, cycle)?.status)

        manager.grantExtension(pkg, 300L, cycle, 2_000L, effectiveUsedSeconds = 100L)
        val evaluation = manager.evaluate(pkg, cycle)!!
        assertEquals(OverLimitStatus.EXTENDED, evaluation.status)
        assertEquals(0L, evaluation.consumedExtensionSeconds)

        manager.transact { manager.applyValidUsageInTransaction(close(10L)) }
        assertEquals(10L, manager.evaluate(pkg, cycle)?.consumedExtensionSeconds)
    }
    @Test
    fun grantDuringActiveSessionConsumesOnlyTimeAfterGrantBaseline() = runBlocking {
        val startElapsed = 10_000L
        val endElapsed = 160_000L
        manager.grantExtension(
            packageName = pkg,
            durationSeconds = 300L,
            cycleId = cycle,
            nowMs = 130_000L,
            grantElapsedRealtimeMs = 130_000L,
            grantBootCount = 7L,
            effectiveUsedSeconds = 100L
        )
        val projected = manager.evaluateProjectedUsage(
            packageName = pkg,
            cycleId = cycle,
            additionalSeconds = 150L,
            sessionStartElapsedMs = startElapsed,
            sessionEndElapsedMs = endElapsed,
            accumulatedSeconds = 0L,
            currentBootCount = 7L
        )!!.evaluation
        assertEquals(30L, projected.consumedExtensionSeconds)
        assertEquals(270L, projected.remainingExtensionSeconds)

        val activeClose = SessionClose(
            segment = ActiveSegment(pkg, cycle, 1L, startElapsed),
            endWallMs = 151_000L,
            endElapsedMs = endElapsed,
            reason = SessionEndReason.APP_SWITCH,
            status = SessionEndStatus.VALID,
            elapsedSeconds = 150L,
            cycleStartMs = 0L,
            cycleEndMs = 86_400_000L
        )
        manager.transact {
            manager.applyValidUsageInTransaction(activeClose, currentBootCount = 7L)
        }
        val settled = manager.evaluate(pkg, cycle)!!
        assertEquals(30L, settled.consumedExtensionSeconds)
        assertEquals(270L, settled.remainingExtensionSeconds)
    }

    @Test
    fun authorizationFromPreviousBootIsEligibleFromNewSessionStart() = runBlocking {
        manager.grantExtension(
            packageName = pkg,
            durationSeconds = 300L,
            cycleId = cycle,
            nowMs = 1_000L,
            grantElapsedRealtimeMs = 500_000L,
            grantBootCount = 6L,
            effectiveUsedSeconds = 100L
        )
        val activeClose = SessionClose(
            segment = ActiveSegment(pkg, cycle, 1L, 10_000L),
            endWallMs = 151_000L,
            endElapsedMs = 160_000L,
            reason = SessionEndReason.APP_SWITCH,
            status = SessionEndStatus.VALID,
            elapsedSeconds = 150L,
            cycleStartMs = 0L,
            cycleEndMs = 86_400_000L
        )
        manager.transact {
            manager.applyValidUsageInTransaction(activeClose, currentBootCount = 7L)
        }
        // The first 100 seconds fill the normal limit; the remaining 50 seconds
        // belong to the authorization because its old-boot baseline predates
        // this newly confirmed session.
        assertEquals(50L, manager.evaluate(pkg, cycle)?.consumedExtensionSeconds)
    }

    @Test
    fun unknownBootIdentityNeverBackdatesAnExtensionGrant() = runBlocking {
        manager.grantExtension(
            packageName = pkg,
            durationSeconds = 300L,
            cycleId = cycle,
            nowMs = 120_000L,
            grantElapsedRealtimeMs = 120_000L,
            grantBootCount = -1L,
            effectiveUsedSeconds = 100L
        )
        val activeClose = SessionClose(
            segment = ActiveSegment(pkg, cycle, 1L, 10_000L),
            endWallMs = 151_000L,
            endElapsedMs = 160_000L,
            reason = SessionEndReason.APP_SWITCH,
            status = SessionEndStatus.VALID,
            elapsedSeconds = 150L,
            cycleStartMs = 0L,
            cycleEndMs = 86_400_000L
        )
        manager.transact {
            manager.applyValidUsageInTransaction(activeClose, currentBootCount = -1L)
        }
        assertEquals(0L, manager.evaluate(pkg, cycle)?.consumedExtensionSeconds)
        assertEquals(300L, manager.evaluate(pkg, cycle)?.remainingExtensionSeconds)
    }

    @Test
    fun unknownGrantBootIdentityWithKnownCurrentBootDoesNotBackdateConsumption() = runBlocking {
        manager.grantExtension(
            packageName = pkg,
            durationSeconds = 300L,
            cycleId = cycle,
            nowMs = 120_000L,
            grantElapsedRealtimeMs = 120_000L,
            grantBootCount = -1L,
            effectiveUsedSeconds = 100L
        )
        val activeClose = SessionClose(
            segment = ActiveSegment(pkg, cycle, 1L, 10_000L),
            endWallMs = 151_000L,
            endElapsedMs = 160_000L,
            reason = SessionEndReason.APP_SWITCH,
            status = SessionEndStatus.VALID,
            elapsedSeconds = 150L,
            cycleStartMs = 0L,
            cycleEndMs = 86_400_000L
        )
        manager.transact {
            manager.applyValidUsageInTransaction(activeClose, currentBootCount = 7L)
        }
        assertEquals(0L, manager.evaluate(pkg, cycle)?.consumedExtensionSeconds)
        assertEquals(300L, manager.evaluate(pkg, cycle)?.remainingExtensionSeconds)
    }

    @Test
    fun sequentialGrantsDoNotConsumeBeforeEachGrantOrDoubleCountElapsedTime() = runBlocking {
        authDao.insert(
            ExtraAuthorizationEntity(
                packageName = pkg,
                cycleId = cycle,
                dailySequence = 1,
                grantedDurationSeconds = 300L,
                consumedSeconds = 280L,
                remainingSeconds = 20L,
                grantedAtMs = 110_000L,
                grantedElapsedRealtimeMs = 110_000L,
                grantedBootCount = 7L
            )
        )
        manager.grantExtension(
            packageName = pkg,
            durationSeconds = 300L,
            cycleId = cycle,
            nowMs = 150_000L,
            grantElapsedRealtimeMs = 150_000L,
            grantBootCount = 7L,
            effectiveUsedSeconds = 100L
        )
        val activeClose = SessionClose(
            segment = ActiveSegment(pkg, cycle, 1L, 10_000L),
            endWallMs = 191_000L,
            endElapsedMs = 200_000L,
            reason = SessionEndReason.APP_SWITCH,
            status = SessionEndStatus.VALID,
            elapsedSeconds = 190L,
            cycleStartMs = 0L,
            cycleEndMs = 86_400_000L
        )
        manager.transact {
            manager.applyValidUsageInTransaction(activeClose, currentBootCount = 7L)
        }

        val evaluation = manager.evaluate(pkg, cycle)!!
        val authorizations = authDao.listForCycleAndPackage(cycle, pkg)
        assertEquals(300L, authorizations[0].consumedSeconds)
        assertEquals(50L, authorizations[1].consumedSeconds)
        assertEquals(350L, evaluation.consumedExtensionSeconds)
        assertEquals(250L, evaluation.remainingExtensionSeconds)
    }

    @Test
    fun extensionGrantIsRejectedBeforeEffectiveDailyLimitIsReached() = runBlocking {
        var rejected = false
        try {
            manager.grantExtension(
                packageName = pkg,
                durationSeconds = 300L,
                cycleId = cycle,
                nowMs = 2_000L,
                effectiveUsedSeconds = 99L
            )
        } catch (_: IllegalArgumentException) {
            rejected = true
        }
        assertTrue(rejected)
        assertEquals(0, manager.evaluate(pkg, cycle)?.extensionCount)
    }

}
