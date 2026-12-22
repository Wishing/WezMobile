package com.wishing.wezmobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MuxReconnectControllerTest {
    @Test
    fun delayForAttemptFollowsExponentialBackoffAndClamps() {
        assertEquals(1_000L, MuxReconnectController.delayForAttempt(-1))
        assertEquals(1_000L, MuxReconnectController.delayForAttempt(0))
        assertEquals(2_000L, MuxReconnectController.delayForAttempt(1))
        assertEquals(4_000L, MuxReconnectController.delayForAttempt(2))
        assertEquals(8_000L, MuxReconnectController.delayForAttempt(3))
        assertEquals(15_000L, MuxReconnectController.delayForAttempt(4))
        assertEquals(30_000L, MuxReconnectController.delayForAttempt(5))
        assertEquals(30_000L, MuxReconnectController.delayForAttempt(99))
    }

    @Test
    fun scheduleDeduplicatesAndFiresCallback() {
        val scheduled = mutableListOf<Pair<Long, Runnable>>()
        val cancelled = mutableListOf<Runnable>()
        val controller = MuxReconnectController(
            scheduleDelayed = { delay, action -> scheduled += delay to action },
            cancelScheduled = { action -> cancelled += action },
        )

        var fired = 0
        assertEquals(1_000L, controller.schedule { fired += 1 })
        assertTrue(controller.isScheduled)
        assertTrue(controller.isActive)
        assertEquals(1, controller.attempt)
        assertNull(controller.schedule { fired += 1 })
        assertEquals(1, scheduled.size)

        scheduled.first().second.run()
        assertEquals(1, fired)
        assertFalse(controller.isScheduled)
        assertEquals(1, controller.attempt)
        assertEquals(2_000L, controller.schedule { fired += 1 })
        assertEquals(2, controller.attempt)
    }

    @Test
    fun cancelPendingKeepsAttemptWhileResetClearsEverything() {
        val cancelled = mutableListOf<Runnable>()
        val controller = MuxReconnectController(
            scheduleDelayed = { _, _ -> },
            cancelScheduled = { action -> cancelled += action },
        )

        controller.schedule {}
        controller.cancelPending()
        assertFalse(controller.isScheduled)
        assertEquals(1, controller.attempt)
        assertEquals(1, cancelled.size)

        controller.markStarting()
        assertTrue(controller.isStarting)
        assertTrue(controller.isActive)
        controller.markStartFinished()
        assertFalse(controller.isStarting)

        controller.schedule {}
        controller.reset()
        assertFalse(controller.isScheduled)
        assertFalse(controller.isStarting)
        assertFalse(controller.isActive)
        assertEquals(0, controller.attempt)
    }
}
