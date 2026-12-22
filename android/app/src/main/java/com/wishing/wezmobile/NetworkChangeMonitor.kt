package com.wishing.wezmobile

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Handler
import android.util.Log

internal enum class NetworkTransport {
    WIFI,
    CELLULAR,
    VPN,
    ETHERNET,
    OTHER,
}

internal data class NetworkSignature(
    val defaultNetworkId: Long?,
    val defaultTransports: Set<NetworkTransport>,
    val vpnNetworkIds: Set<Long>,
) {
    val hasConnectivity: Boolean
        get() = defaultNetworkId != null || vpnNetworkIds.isNotEmpty()
}

/**
 * Pure-Kotlin transition detector that suppresses initial registration callbacks and
 * fires only when a settled network or VPN topology actually changes to a connected state.
 */
internal class NetworkTransitionTracker {
    private var baseline: NetworkSignature? = null
    private var lastReported: NetworkSignature? = null

    fun onSettledSignature(signature: NetworkSignature): Boolean {
        if (baseline == null) {
            baseline = signature
            lastReported = signature
            return false
        }
        if (signature == lastReported) return false
        lastReported = signature
        return signature.hasConnectivity
    }

    fun reset() {
        baseline = null
        lastReported = null
    }
}

/**
 * Watches default network transitions (Wi-Fi <-> cellular/ethernet) and VPN
 * connect/disconnect/switch events (including split-tunnel VPNs that do not replace the default network).
 */
internal class NetworkChangeMonitor(
    context: Context,
    private val mainHandler: Handler,
    private val debounceMs: Long = 600L,
    private val onNetworkChanged: (NetworkSignature) -> Unit,
) {
    private val connectivityManager =
        context.applicationContext.getSystemService(ConnectivityManager::class.java)
    private val tracker = NetworkTransitionTracker()
    private val activeVpnNetworkIds = LinkedHashSet<Long>()
    private var currentDefaultNetworkId: Long? = null
    private var currentDefaultTransports: Set<NetworkTransport> = emptySet()
    private var started = false

    private val evaluateRunnable = Runnable {
        if (!started) return@Runnable
        val snapshot = NetworkSignature(
            defaultNetworkId = currentDefaultNetworkId,
            defaultTransports = currentDefaultTransports.toSet(),
            vpnNetworkIds = activeVpnNetworkIds.toSet(),
        )
        if (tracker.onSettledSignature(snapshot)) {
            onNetworkChanged(snapshot)
        }
    }

    private val defaultCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            mainHandler.post {
                if (!started) return@post
                currentDefaultNetworkId = network.networkHandle
                currentDefaultTransports = extractTransports(
                    connectivityManager?.getNetworkCapabilities(network),
                )
                scheduleEvaluate()
            }
        }

        override fun onCapabilitiesChanged(
            network: Network,
            networkCapabilities: NetworkCapabilities,
        ) {
            mainHandler.post {
                if (!started) return@post
                currentDefaultNetworkId = network.networkHandle
                currentDefaultTransports = extractTransports(networkCapabilities)
                scheduleEvaluate()
            }
        }

        override fun onLost(network: Network) {
            mainHandler.post {
                if (!started) return@post
                if (currentDefaultNetworkId == network.networkHandle) {
                    currentDefaultNetworkId = null
                    currentDefaultTransports = emptySet()
                }
                scheduleEvaluate()
            }
        }
    }

    private val vpnCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            mainHandler.post {
                if (!started) return@post
                activeVpnNetworkIds.add(network.networkHandle)
                scheduleEvaluate()
            }
        }

        override fun onCapabilitiesChanged(
            network: Network,
            networkCapabilities: NetworkCapabilities,
        ) {
            mainHandler.post {
                if (!started) return@post
                activeVpnNetworkIds.add(network.networkHandle)
                scheduleEvaluate()
            }
        }

        override fun onLost(network: Network) {
            mainHandler.post {
                if (!started) return@post
                activeVpnNetworkIds.remove(network.networkHandle)
                scheduleEvaluate()
            }
        }
    }

    fun start() {
        val cm = connectivityManager ?: return
        if (started) return
        started = true
        tracker.reset()
        activeVpnNetworkIds.clear()

        val initialNetwork = runCatching { cm.activeNetwork }.getOrNull()
        if (initialNetwork != null) {
            currentDefaultNetworkId = initialNetwork.networkHandle
            currentDefaultTransports = extractTransports(
                runCatching { cm.getNetworkCapabilities(initialNetwork) }.getOrNull(),
            )
        } else {
            currentDefaultNetworkId = null
            currentDefaultTransports = emptySet()
        }

        runCatching {
            cm.registerDefaultNetworkCallback(defaultCallback)
        }.onFailure { failure ->
            Log.w("WezMobile", "Failed to register default network callback", failure)
        }

        val vpnRequest = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_VPN)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        runCatching {
            cm.registerNetworkCallback(vpnRequest, vpnCallback)
        }.onFailure { failure ->
            Log.w("WezMobile", "Failed to register VPN network callback", failure)
        }

        scheduleEvaluate()
    }

    fun stop() {
        if (!started) return
        started = false
        mainHandler.removeCallbacks(evaluateRunnable)
        connectivityManager?.let { cm ->
            runCatching { cm.unregisterNetworkCallback(defaultCallback) }
            runCatching { cm.unregisterNetworkCallback(vpnCallback) }
        }
        activeVpnNetworkIds.clear()
        currentDefaultNetworkId = null
        currentDefaultTransports = emptySet()
        tracker.reset()
    }

    private fun scheduleEvaluate() {
        mainHandler.removeCallbacks(evaluateRunnable)
        mainHandler.postDelayed(evaluateRunnable, debounceMs)
    }

    private fun extractTransports(caps: NetworkCapabilities?): Set<NetworkTransport> {
        if (caps == null) return emptySet()
        val transports = LinkedHashSet<NetworkTransport>()
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) transports.add(NetworkTransport.WIFI)
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) transports.add(NetworkTransport.CELLULAR)
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) transports.add(NetworkTransport.VPN)
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) transports.add(NetworkTransport.ETHERNET)
        if (transports.isEmpty()) transports.add(NetworkTransport.OTHER)
        return transports
    }
}
