package com.wishing.wezmobile

import android.os.Handler
import android.os.Looper

/**
 * Repeats edge auto-scroll ticks while a selection handle stays inside the
 * comfortable top or bottom trigger zone.
 *
 * Unlike a naive `removeCallbacks + postDelayed` inside `ACTION_MOVE`, this
 * class keeps the active timer running as long as the finger stays in the zone
 * so tiny finger jitter never starves the scroll callback.
 */
internal class EdgeAutoScroller(
    density: Float,
    private val onScrollTick: (deltaRows: Int) -> Unit,
) {
    private val triggerZonePx = 96f * density
    private val fastZonePx = 40f * density
    private val handler = Handler(Looper.getMainLooper())

    private var running = false
    private var lastY = 0f
    private var viewHeight = 0

    private val tickRunnable = object : Runnable {
        override fun run() {
            if (!running) return
            val delta = computeDeltaRows()
            if (delta == 0) {
                running = false
                return
            }
            onScrollTick(delta)
            handler.postDelayed(this, computeIntervalMs())
        }
    }

    /** Updates the current pointer Y; starts scrolling if needed without resetting an active timer. */
    fun update(y: Float, height: Int) {
        lastY = y
        viewHeight = height
        if (computeDeltaRows() == 0) {
            stop()
        } else if (!running) {
            running = true
            handler.postDelayed(tickRunnable, INITIAL_DELAY_MS)
        }
    }

    fun stop() {
        running = false
        handler.removeCallbacks(tickRunnable)
    }

    /** Positive = scroll UP into history; negative = scroll DOWN toward live bottom. */
    private fun computeDeltaRows(): Int = when {
        viewHeight <= 0 -> 0
        lastY < triggerZonePx -> 1
        lastY > viewHeight - triggerZonePx -> -1
        else -> 0
    }

    private fun computeIntervalMs(): Long = when {
        lastY < fastZonePx || lastY > viewHeight - fastZonePx -> FAST_INTERVAL_MS
        else -> SLOW_INTERVAL_MS
    }

    companion object {
        private const val INITIAL_DELAY_MS = 80L
        private const val SLOW_INTERVAL_MS = 130L
        private const val FAST_INTERVAL_MS = 55L
    }
}
