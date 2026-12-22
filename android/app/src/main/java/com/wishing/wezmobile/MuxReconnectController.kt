package com.wishing.wezmobile

/**
 * Pure-Kotlin exponential backoff state machine for automatic SSHMUX reconnection.
 */
internal class MuxReconnectController(
    private val scheduleDelayed: (delayMs: Long, action: Runnable) -> Unit,
    private val cancelScheduled: (action: Runnable) -> Unit,
) {
    var attempt: Int = 0
        private set
    var isScheduled: Boolean = false
        private set
    var isStarting: Boolean = false
        private set
    val isActive: Boolean
        get() = isScheduled || isStarting

    private var pendingRunnable: Runnable? = null

    fun schedule(onTrigger: () -> Unit): Long? {
        if (isScheduled) return null
        val delayMs = delayForAttempt(attempt)
        attempt += 1
        isScheduled = true
        cancelPendingRunnable()
        val runnable = Runnable {
            isScheduled = false
            pendingRunnable = null
            onTrigger()
        }
        pendingRunnable = runnable
        scheduleDelayed(delayMs, runnable)
        return delayMs
    }

    fun markStarting() {
        isStarting = true
        isScheduled = false
        cancelPendingRunnable()
    }

    fun markStartFinished() {
        isStarting = false
    }

    fun cancelPending() {
        cancelPendingRunnable()
        isScheduled = false
    }

    fun reset() {
        cancelPendingRunnable()
        isScheduled = false
        isStarting = false
        attempt = 0
    }

    private fun cancelPendingRunnable() {
        pendingRunnable?.let(cancelScheduled)
        pendingRunnable = null
    }

    companion object {
        private val BACKOFF_DELAYS_MS = longArrayOf(
            1_000L, 2_000L, 4_000L, 8_000L, 15_000L, 30_000L,
        )

        fun delayForAttempt(attempt: Int): Long =
            BACKOFF_DELAYS_MS[attempt.coerceIn(0, BACKOFF_DELAYS_MS.lastIndex)]
    }
}
