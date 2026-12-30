package com.junctioner.timewise

import android.content.Context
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
}
