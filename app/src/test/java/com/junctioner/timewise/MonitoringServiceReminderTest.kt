package com.junctioner.timewise

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MonitoringServiceReminderTest {

    @Test
    fun failedPendingPersistenceSkipsSystemNotificationAndReachedLatch() {
        var persistAttempts = 0
        var publishAttempts = 0

        val published = publishReminderOnlyIfPersisted(
            persistPending = {
                persistAttempts += 1
                false
            },
            publish = { publishAttempts += 1 }
        )

        assertFalse(published)
        assertEquals(1, persistAttempts)
        assertEquals(0, publishAttempts)
    }

    @Test
    fun successfulPendingPersistenceAllowsExactlyOnePublication() {
        var persistAttempts = 0
        var publishAttempts = 0

        val published = publishReminderOnlyIfPersisted(
            persistPending = {
                persistAttempts += 1
                true
            },
            publish = { publishAttempts += 1 }
        )

        assertTrue(published)
        assertEquals(1, persistAttempts)
        assertEquals(1, publishAttempts)
    }
}
