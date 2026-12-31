package com.junctioner.timewise

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class LimitNotificationStoreTest {

    private val context: Context = RuntimeEnvironment.getApplication()
    private lateinit var store: LimitNotificationStore

    @Before
    fun setUp() {
        context.getSharedPreferences("timewise_limit_notifications", Context.MODE_PRIVATE)
            .edit().clear().commit()
        store = LimitNotificationStore(context)
    }

    @Test
    fun reachedEpisodeIsNotifiedOnlyOnceAcrossRepeatedSamples() {
        assertTrue(store.shouldNotify("2026-12-30", "sample.package"))

        store.markReachedNotified("2026-12-30", "sample.package")
        // A new store instance represents a service/process restart.
        store = LimitNotificationStore(context)

        assertFalse(store.shouldNotify("2026-12-30", "sample.package"))
        assertFalse(store.shouldNotify("2026-12-30", "sample.package"))
    }

    @Test
    fun extendedStateCanRearmTheNextReachedEpisode() {
        store.markReachedNotified("2026-12-30", "sample.package")
        store.clearReached("2026-12-30", "sample.package")

        assertTrue(store.shouldNotify("2026-12-30", "sample.package"))
        store.markReachedNotified("2026-12-30", "sample.package")
        assertFalse(store.shouldNotify("2026-12-30", "sample.package"))
    }

    @Test
    fun notificationEpisodesAreIsolatedByPackageAndCycle() {
        store.markReachedNotified("2026-12-30", "first.package")

        assertTrue(store.shouldNotify("2026-12-30", "second.package"))
        assertTrue(store.shouldNotify("2026-12-31", "first.package"))
        assertFalse(store.shouldNotify("2026-12-30", "first.package"))
    }

    @Test
    fun clearingAnUnnotifiedEpisodeIsSafe() {
        store.clearReached("2026-12-30", "sample.package")

        assertTrue(store.shouldNotify("2026-12-30", "sample.package"))
    }
    @Test
    fun pendingReminderSurvivesStoreRecreationUntilAcknowledged() {
        assertTrue(
            store.savePending(
                cycleId = "2026-12-30",
                packageName = "sample.package",
                appLabel = "Sample",
                usedSeconds = 1900L,
                limitSeconds = 1800L,
                nowMs = 1000L
            )
        )

        store = LimitNotificationStore(context)
        val pending = store.latestPending()
        assertTrue(pending != null)
        assertTrue(pending?.packageName == "sample.package")
        assertTrue(pending?.usedSeconds == 1900L)
        assertTrue(store.clearPending("2026-12-30", "sample.package"))
        assertTrue(store.latestPending() == null)
    }

    @Test
    fun latestPendingReminderIsSelectedAndAcknowledgementIsIsolated() {
        store.savePending("2026-12-30", "first.package", "First", 1800L, 1800L, 1000L)
        store.savePending("2026-12-30", "second.package", "Second", 2000L, 1800L, 2000L)

        assertTrue(store.latestPending()?.packageName == "second.package")
        store.clearPending("2026-12-30", "first.package")
        assertTrue(store.latestPending()?.packageName == "second.package")
    }

    @Test
    fun successfulExtensionClearsPendingReminderAndReachedLatchTogether() {
        store.savePending(
            cycleId = "2026-12-30",
            packageName = "sample.package",
            appLabel = "Sample",
            usedSeconds = 1800L,
            limitSeconds = 1800L,
            nowMs = 1000L
        )
        store.markReachedNotified("2026-12-30", "sample.package")
        store.savePending(
            cycleId = "2026-12-30",
            packageName = "other.package",
            appLabel = "Other",
            usedSeconds = 1800L,
            limitSeconds = 1800L,
            nowMs = 2000L
        )
        store.markReachedNotified("2026-12-30", "other.package")

        assertTrue(store.clearForExtension("2026-12-30", "sample.package"))

        assertTrue(store.latestPending()?.packageName == "other.package")
        assertTrue(store.shouldNotify("2026-12-30", "sample.package"))
        assertFalse(store.shouldNotify("2026-12-30", "other.package"))
    }

    @Test
    fun extensionReminderCleanupFailureIsReportedWithoutUndoingGrant() {
        var cleanupAttempts = 0

        val cleared = clearExtensionReminderState {
            cleanupAttempts += 1
            false
        }

        assertFalse(cleared)
        assertEquals(1, cleanupAttempts)
    }

    @Test
    fun extensionReminderCleanupSuccessIsReported() {
        var cleanupAttempts = 0

        val cleared = clearExtensionReminderState {
            cleanupAttempts += 1
            true
        }

        assertTrue(cleared)
        assertEquals(1, cleanupAttempts)
    }

    @Test
    fun previousCyclePendingReminderIsNotRestored() {
        store.savePending("2026-12-29", "old.package", "Old", 1900L, 1800L, 1000L)
        store.savePending("2026-12-30", "today.package", "Today", 1900L, 1800L, 2000L)

        assertTrue(store.latestPending("2026-12-30")?.packageName == "today.package")
        assertTrue(store.latestPending("2026-12-31") == null)
    }

}
