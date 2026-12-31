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
class MonitorEnabledStoreTest {

    private val context: Context = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        context.getSharedPreferences("monitor_enabled", Context.MODE_PRIVATE)
            .edit().clear().commit()
    }

    @Test
    fun monitoringIsEnabledByDefaultToPreserveExistingFirstRunBehavior() {
        assertTrue(MonitorEnabledStore.isEnabled(context))
    }

    @Test
    fun explicitDisablePersistsAcrossStoreReadsAndProcessLikeRecreation() {
        assertTrue(MonitorEnabledStore.setEnabled(context, false))

        assertFalse(MonitorEnabledStore.isEnabled(context))
        // A new read after the write models a fresh Activity/Service process entry.
        assertFalse(MonitorEnabledStore.isEnabled(context.applicationContext))
    }

    @Test
    fun onlyAnExplicitEnableRestoresMonitoring() {
        MonitorEnabledStore.setEnabled(context, false)
        assertFalse(MonitorEnabledStore.isEnabled(context))

        assertTrue(MonitorEnabledStore.setEnabled(context, true))
        assertTrue(MonitorEnabledStore.isEnabled(context))
    }
}
