package com.wishing.wezmobile

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkChangeMonitorTest {
    @Test
    fun baselineAndDuplicateSignaturesDoNotTrigger() {
        val tracker = NetworkTransitionTracker()
        val wifi = NetworkSignature(
            defaultNetworkId = 100L,
            defaultTransports = setOf(NetworkTransport.WIFI),
            vpnNetworkIds = emptySet(),
        )
        assertFalse(tracker.onSettledSignature(wifi))
        assertFalse(tracker.onSettledSignature(wifi))
    }

    @Test
    fun wifiToCellularAndVpnTransitionsTrigger() {
        val tracker = NetworkTransitionTracker()
        val wifi = NetworkSignature(100L, setOf(NetworkTransport.WIFI), emptySet())
        val cellular = NetworkSignature(101L, setOf(NetworkTransport.CELLULAR), emptySet())
        val cellularWithVpn = NetworkSignature(101L, setOf(NetworkTransport.CELLULAR), setOf(200L))
        val cellularWithNewVpn = NetworkSignature(101L, setOf(NetworkTransport.CELLULAR), setOf(201L))

        assertFalse(tracker.onSettledSignature(wifi))
        assertTrue(tracker.onSettledSignature(cellular))
        assertTrue(tracker.onSettledSignature(cellularWithVpn))
        assertTrue(tracker.onSettledSignature(cellularWithNewVpn))
        assertTrue(tracker.onSettledSignature(cellular))
    }

    @Test
    fun losingAllConnectivityDoesNotTriggerButRecoveryDoes() {
        val tracker = NetworkTransitionTracker()
        val wifi = NetworkSignature(100L, setOf(NetworkTransport.WIFI), emptySet())
        val offline = NetworkSignature(null, emptySet(), emptySet())
        val recoveredWifi = NetworkSignature(100L, setOf(NetworkTransport.WIFI), emptySet())

        assertFalse(tracker.onSettledSignature(wifi))
        assertFalse(tracker.onSettledSignature(offline))
        assertTrue(tracker.onSettledSignature(recoveredWifi))
    }

    @Test
    fun resetClearsBaseline() {
        val tracker = NetworkTransitionTracker()
        val wifi = NetworkSignature(100L, setOf(NetworkTransport.WIFI), emptySet())
        val cellular = NetworkSignature(101L, setOf(NetworkTransport.CELLULAR), emptySet())

        assertFalse(tracker.onSettledSignature(wifi))
        tracker.reset()
        assertFalse(tracker.onSettledSignature(cellular))
    }
}
