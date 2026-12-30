package com.junctioner.timewise

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ForegroundBoundaryPolicyTest {
    @Test
    fun selfResumeClearsRetainedAppOnFirstOccurrenceOnly() {
        val retained = ForegroundState("app.a", "ACTIVITY_RESUMED", 100L)
        val first = ForegroundBoundaryPolicy.applySelfResume(
            state = retained,
            selfResumeTimeMillis = 500L,
            handledSelfResumeTimeMillis = 0L,
            nowMillis = 600L
        )

        assertTrue(first.triggered)
        assertEquals(500L, first.handledSelfResumeTimeMillis)
        assertEquals(null, first.state.packageName)
        assertEquals(ForegroundBoundaryPolicy.SELF_FOREGROUND_EVENT, first.state.eventType)
        assertEquals(600L, first.state.eventTimeMillis)

        val replay = ForegroundBoundaryPolicy.applySelfResume(
            state = first.state,
            selfResumeTimeMillis = 500L,
            handledSelfResumeTimeMillis = first.handledSelfResumeTimeMillis,
            nowMillis = 800L
        )
        assertFalse(replay.triggered)
        assertEquals(first.state, replay.state)
    }

    @Test
    fun unlockConfirmationRestoresPreLockAppFromUnlockSampleOnly() {
        val unknown = ForegroundState(null, "KEYGUARD_HIDDEN", 300L)
        val events = listOf(
            ProbeEvent(null, ProbeEventKind.SCREEN_NON_INTERACTIVE, 200L),
            ProbeEvent(null, ProbeEventKind.KEYGUARD_HIDDEN, 300L)
        )
        val result = ForegroundBoundaryPolicy.resolveUnlockConfirmation(
            state = unknown,
            events = events,
            candidatePackage = "app.a",
            lockBoundaryTimeMillis = 200L,
            nowMillis = 320L
        )

        assertEquals("app.a", result.packageName)
        assertEquals(ForegroundBoundaryPolicy.UNLOCK_CONFIRMED_EVENT, result.eventType)
        assertEquals(320L, result.eventTimeMillis)
    }

    @Test
    fun unlockConfirmationRejectsPauseOrDifferentAppResume() {
        val unknown = ForegroundState(null, "KEYGUARD_HIDDEN", 300L)
        val paused = ForegroundBoundaryPolicy.resolveUnlockConfirmation(
            state = unknown,
            events = listOf(ProbeEvent("app.a", ProbeEventKind.ACTIVITY_PAUSED, 250L)),
            candidatePackage = "app.a",
            lockBoundaryTimeMillis = 200L,
            nowMillis = 320L
        )
        assertEquals(unknown, paused)

        val otherApp = ForegroundBoundaryPolicy.resolveUnlockConfirmation(
            state = unknown,
            events = listOf(ProbeEvent("app.b", ProbeEventKind.ACTIVITY_RESUMED, 280L)),
            candidatePackage = "app.a",
            lockBoundaryTimeMillis = 200L,
            nowMillis = 320L
        )
        assertEquals(unknown, otherApp)
    }

    @Test
    fun unlockConfirmationRequiresUnlockBoundaryAndCandidate() {
        val unknown = ForegroundState(null, "NO_FOREGROUND_EVENT", 300L)
        assertEquals(
            unknown,
            ForegroundBoundaryPolicy.resolveUnlockConfirmation(
                state = unknown,
                events = emptyList(),
                candidatePackage = "app.a",
                lockBoundaryTimeMillis = 200L,
                nowMillis = 320L
            )
        )
        assertEquals(
            unknown,
            ForegroundBoundaryPolicy.resolveUnlockConfirmation(
                state = unknown,
                events = emptyList(),
                candidatePackage = null,
                lockBoundaryTimeMillis = 200L,
                nowMillis = 320L
            )
        )
        val otherForeground = ForegroundState("app.b", "ACTIVITY_RESUMED", 300L)
        assertEquals(
            otherForeground,
            ForegroundBoundaryPolicy.resolveUnlockConfirmation(
                state = otherForeground,
                events = emptyList(),
                candidatePackage = "app.a",
                lockBoundaryTimeMillis = 200L,
                nowMillis = 320L
            )
        )
    }

    @Test
    fun restartConfirmationRestoresUnpausedAppFromCurrentSampleOnly() {
        val unknown = ForegroundState(null, "NO_FOREGROUND_EVENT", 0L)
        val events = listOf(
            ProbeEvent("app.a", ProbeEventKind.ACTIVITY_RESUMED, 100L),
            ProbeEvent(null, ProbeEventKind.SCREEN_NON_INTERACTIVE, 150L),
            ProbeEvent(null, ProbeEventKind.KEYGUARD_SHOWN, 160L),
            ProbeEvent(null, ProbeEventKind.KEYGUARD_HIDDEN, 200L)
        )
        val result = ForegroundBoundaryPolicy.resolveRestartConfirmation(
            state = unknown,
            events = events,
            ownPackageName = "com.junctioner.timewise",
            systemUiPackages = SystemUiPackagePolicy.DEFAULT_SYSTEM_UI_PACKAGES,
            windowStartTimeMillis = 0L,
            nowMillis = 320L
        )
        assertEquals(unknown, result)
    }

    @Test
    fun restartConfirmationRejectsPausedAppOrDifferentAppResume() {
        val unknown = ForegroundState(null, "NO_FOREGROUND_EVENT", 0L)
        val paused = listOf(
            ProbeEvent("app.a", ProbeEventKind.ACTIVITY_RESUMED, 100L),
            ProbeEvent("app.a", ProbeEventKind.ACTIVITY_PAUSED, 180L)
        )
        assertEquals(
            unknown,
            ForegroundBoundaryPolicy.resolveRestartConfirmation(
                state = unknown,
                events = paused,
                ownPackageName = "com.junctioner.timewise",
                systemUiPackages = SystemUiPackagePolicy.DEFAULT_SYSTEM_UI_PACKAGES,
                windowStartTimeMillis = 0L,
                nowMillis = 320L
            )
        )
        val otherApp = listOf(
            ProbeEvent("app.a", ProbeEventKind.ACTIVITY_RESUMED, 100L),
            ProbeEvent("app.b", ProbeEventKind.ACTIVITY_RESUMED, 180L)
        )
        assertEquals(
            ForegroundState("app.b", ForegroundBoundaryPolicy.RESTART_CONFIRMED_EVENT, 320L),
            ForegroundBoundaryPolicy.resolveRestartConfirmation(
                state = unknown,
                events = otherApp,
                ownPackageName = "com.junctioner.timewise",
                systemUiPackages = SystemUiPackagePolicy.DEFAULT_SYSTEM_UI_PACKAGES,
                windowStartTimeMillis = 0L,
                nowMillis = 320L
            )
        )
    }

    @Test
    fun restartConfirmationClearsCandidateOnOwnOrSystemUiResume() {
        val unknown = ForegroundState(null, "NO_FOREGROUND_EVENT", 0L)
        // A self RESUMED means the user opened TimeWise, so the previous
        // third-party app is no longer foreground (consistent with applySelfResume).
        val events = listOf(
            ProbeEvent("app.a", ProbeEventKind.ACTIVITY_RESUMED, 100L),
            ProbeEvent("com.junctioner.timewise", ProbeEventKind.ACTIVITY_RESUMED, 180L)
        )
        assertEquals(
            unknown,
            ForegroundBoundaryPolicy.resolveRestartConfirmation(
                state = unknown,
                events = events,
                ownPackageName = "com.junctioner.timewise",
                systemUiPackages = SystemUiPackagePolicy.DEFAULT_SYSTEM_UI_PACKAGES,
                windowStartTimeMillis = 0L,
                nowMillis = 320L
            )
        )
        val systemUiOnly = listOf(
            ProbeEvent("app.a", ProbeEventKind.ACTIVITY_RESUMED, 100L),
            ProbeEvent("com.huawei.android.launcher", ProbeEventKind.ACTIVITY_RESUMED, 180L)
        )
        assertEquals(
            unknown,
            ForegroundBoundaryPolicy.resolveRestartConfirmation(
                state = unknown,
                events = systemUiOnly,
                ownPackageName = "com.junctioner.timewise",
                systemUiPackages = SystemUiPackagePolicy.DEFAULT_SYSTEM_UI_PACKAGES,
                windowStartTimeMillis = 0L,
                nowMillis = 320L
            )
        )
    }

    @Test
    fun restartConfirmationIgnoresPreBootResumeOutsideEvidenceWindow() {
        val unknown = ForegroundState(null, "NO_FOREGROUND_EVENT", 0L)
        // Shutdown emits no ACTIVITY_PAUSED, so a pre-boot RESUMED looks active
        // in the 24h lookback but must be excluded from the post-start window.
        val preBoot = listOf(
            ProbeEvent("app.a", ProbeEventKind.ACTIVITY_RESUMED, 100L),
            ProbeEvent(null, ProbeEventKind.SCREEN_INTERACTIVE, 260L)
        )
        assertEquals(
            unknown,
            ForegroundBoundaryPolicy.resolveRestartConfirmation(
                state = unknown,
                events = preBoot,
                ownPackageName = "com.junctioner.timewise",
                systemUiPackages = SystemUiPackagePolicy.DEFAULT_SYSTEM_UI_PACKAGES,
                windowStartTimeMillis = 250L,
                nowMillis = 320L
            )
        )
        val postBoot = preBoot + ProbeEvent("app.b", ProbeEventKind.ACTIVITY_RESUMED, 280L)
        assertEquals(
            ForegroundState("app.b", ForegroundBoundaryPolicy.RESTART_CONFIRMED_EVENT, 320L),
            ForegroundBoundaryPolicy.resolveRestartConfirmation(
                state = unknown,
                events = postBoot,
                ownPackageName = "com.junctioner.timewise",
                systemUiPackages = SystemUiPackagePolicy.DEFAULT_SYSTEM_UI_PACKAGES,
                windowStartTimeMillis = 250L,
                nowMillis = 320L
            )
        )
    }

    @Test
    fun restartConfirmationDoesNotOverrideKnownForeground() {
        val known = ForegroundState("app.b", "ACTIVITY_RESUMED", 100L)
        assertEquals(
            known,
            ForegroundBoundaryPolicy.resolveRestartConfirmation(
                state = known,
                events = listOf(ProbeEvent("app.a", ProbeEventKind.ACTIVITY_RESUMED, 90L)),
                ownPackageName = "com.junctioner.timewise",
                systemUiPackages = SystemUiPackagePolicy.DEFAULT_SYSTEM_UI_PACKAGES,
                windowStartTimeMillis = 0L,
                nowMillis = 320L
            )
        )
    }

    @Test
    fun boundaryClassificationMatchesScreenEvents() {
        assertTrue(ForegroundBoundaryPolicy.isScreenOffBoundary("SCREEN_NON_INTERACTIVE"))
        assertTrue(ForegroundBoundaryPolicy.isScreenOffBoundary("KEYGUARD_SHOWN"))
        assertTrue(ForegroundBoundaryPolicy.isUnlockBoundary("SCREEN_INTERACTIVE"))
        assertTrue(ForegroundBoundaryPolicy.isUnlockBoundary("KEYGUARD_HIDDEN"))
        assertFalse(ForegroundBoundaryPolicy.isUnlockBoundary("ACTIVITY_RESUMED"))
    }
}
