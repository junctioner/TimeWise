package com.junctioner.timewise

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MonitoringServiceReminderTest {

    @Test
    fun failedPendingPersistenceStopsReminderPublicationPath() {
        var persistAttempts = 0
        val persisted = isPendingReminderPersisted {
            persistAttempts += 1
            false
        }

        assertFalse(persisted)
        assertTrue(persistAttempts == 1)
        // MonitoringService returns immediately when this gate is false, before
        // notification permission checks, notify(), or reached-latch persistence.
    }

    @Test
    fun successfulPendingPersistenceAllowsReminderPublicationPath() {
        var persistAttempts = 0
        val persisted = isPendingReminderPersisted {
            persistAttempts += 1
            true
        }

        assertTrue(persisted)
        assertTrue(persistAttempts == 1)
    }
}
