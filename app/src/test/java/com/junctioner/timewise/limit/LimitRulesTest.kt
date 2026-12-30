package com.junctioner.timewise.limit

import com.junctioner.timewise.data.AuthorizationStatus
import com.junctioner.timewise.data.ExtraAuthorizationEntity
import com.junctioner.timewise.data.LimitRuleEntity
import com.junctioner.timewise.data.OverLimitStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LimitRulesTest {

    private fun auth(
        sequence: Int,
        granted: Long,
        consumed: Long = 0L,
        status: AuthorizationStatus = AuthorizationStatus.ACTIVE,
        cycleId: String = "2026-12-28"
    ) = ExtraAuthorizationEntity(
        authorizationId = sequence.toLong(),
        packageName = "com.example.app",
        cycleId = cycleId,
        dailySequence = sequence,
        grantedDurationSeconds = granted,
        consumedSeconds = consumed,
        remainingSeconds = granted - consumed,
        grantedAtMs = 1_000L,
        authorizationStatus = status
    )

    @Test
    fun extensionDurationsAreRestrictedToFiveOrTenMinutes() {
        assertEquals(1800L, LimitRules.DEFAULT_ACTIVE_LIMIT_SECONDS)
        assertTrue(LimitRules.isAllowedExtensionDuration(300L))
        assertTrue(LimitRules.isAllowedExtensionDuration(600L))
        assertFalse(LimitRules.isAllowedExtensionDuration(60L))
        assertFalse(LimitRules.isAllowedExtensionDuration(900L))
        assertFalse(LimitRules.isAllowedExtensionDuration(0L))
    }

    @Test
    fun newManagedAppStartsWithThirtyMinuteDefaultLimit() {
        val rule = LimitRules.defaultRule("com.example.app", 1234L)
        assertEquals("com.example.app", rule.packageName)
        assertEquals(1800L, rule.activeLimitSeconds)
        assertNull(rule.pendingLimitSeconds)
        assertNull(rule.pendingEffectiveDate)
        assertEquals(1234L, rule.createdAtMs)
        assertEquals(1234L, rule.updatedAtMs)
    }

    @Test
    fun limitChangeTakesEffectNextDayAndLastEditWins() {
        val first = LimitRules.scheduleLimitChange(null, "com.example.app", 1200L, "2026-12-28", 100L)
        assertEquals(1800L, first.activeLimitSeconds)
        assertEquals(1200L, first.pendingLimitSeconds)
        assertEquals("2026-12-29", first.pendingEffectiveDate)

        val second = LimitRules.scheduleLimitChange(first, "com.example.app", 900L, "2026-12-28", 200L)
        assertEquals(1800L, second.activeLimitSeconds)
        assertEquals(900L, second.pendingLimitSeconds)
        assertEquals("2026-12-29", second.pendingEffectiveDate)
        assertEquals(100L, second.createdAtMs)
        assertEquals(200L, second.updatedAtMs)
    }

    @Test
    fun pendingLimitRulesApplyOnlyWhenCycleIsReached() {
        val rule = LimitRuleEntity(
            packageName = "com.example.app",
            activeLimitSeconds = 1800L,
            pendingLimitSeconds = 900L,
            pendingEffectiveDate = "2026-12-29",
            createdAtMs = 100L,
            updatedAtMs = 100L
        )
        assertTrue(LimitRules.applyPendingLimitRules(listOf(rule), "2026-12-28").isEmpty())
        val applied = LimitRules.applyPendingLimitRules(listOf(rule), "2026-12-29")
        assertEquals(1, applied.size)
        assertEquals(900L, applied[0].activeLimitSeconds)
        assertNull(applied[0].pendingLimitSeconds)
        assertNull(applied[0].pendingEffectiveDate)
    }

    @Test
    fun authorizationsExpireWhenCycleChanges() {
        val staleActive = auth(1, 300L, cycleId = "2026-12-27")
        val currentActive = auth(1, 300L, cycleId = "2026-12-28")
        val staleExhausted = auth(2, 300L, consumed = 300L, status = AuthorizationStatus.EXHAUSTED, cycleId = "2026-12-27")
        val expired = LimitRules.expireAuthorizationsOutsideCycle(
            listOf(staleActive, currentActive, staleExhausted),
            "2026-12-28"
        )
        assertEquals(1, expired.size)
        assertEquals(AuthorizationStatus.CYCLE_EXPIRED, expired[0].authorizationStatus)
        assertEquals(0L, expired[0].remainingSeconds)
    }

    @Test
    fun consumptionFollowsSequenceAndNeverOverdrafts() {
        val authorizations = listOf(auth(1, 300L), auth(2, 600L))
        val result = LimitRules.allocateExtensionConsumption(authorizations, 450L)
        assertEquals(450L, result.consumedSeconds)
        assertEquals(2, result.updated.size)
        assertEquals(300L, result.updated[0].consumedSeconds)
        assertEquals(AuthorizationStatus.EXHAUSTED, result.updated[0].authorizationStatus)
        assertEquals(150L, result.updated[1].consumedSeconds)
        assertEquals(450L, result.updated[1].remainingSeconds)

        val overflow = LimitRules.allocateExtensionConsumption(result.updated, 500L)
        assertEquals(450L, overflow.consumedSeconds)
        assertEquals(1, overflow.updated.size)
        assertEquals(AuthorizationStatus.EXHAUSTED, overflow.updated[0].authorizationStatus)
    }

    @Test
    fun evaluationReflectsNormalExtensionAndLimitReachedStates() {
        val within = LimitRules.evaluate(1799L, 1800L, emptyList())
        assertEquals(OverLimitStatus.WITHIN_LIMIT, within.status)
        assertEquals(1L, within.remainingNormalSeconds)
        assertEquals(2, within.extensionsRemaining)

        val extended = LimitRules.evaluate(1800L, 1800L, listOf(auth(1, 300L, consumed = 100L)))
        assertEquals(OverLimitStatus.EXTENDED, extended.status)
        assertEquals(200L, extended.remainingExtensionSeconds)
        assertEquals(100L, extended.consumedExtensionSeconds)
        assertEquals(1, extended.extensionsRemaining)

        val reached = LimitRules.evaluate(1810L, 1800L, listOf(auth(1, 300L, consumed = 300L, status = AuthorizationStatus.EXHAUSTED)))
        assertEquals(OverLimitStatus.LIMIT_REACHED, reached.status)
        assertEquals(0L, reached.remainingExtensionSeconds)
        assertEquals(1, reached.extensionsRemaining)
    }
}
