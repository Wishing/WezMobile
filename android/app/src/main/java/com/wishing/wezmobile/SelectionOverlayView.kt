package com.wishing.wezmobile

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.os.Handler
import android.os.Looper
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import kotlin.math.hypot

/**
 * Lightweight Canvas overlay that draws draggable Obsidian Cyan teardrop handles
 * for the active terminal selection, supporting handle flipping and edge auto-scroll.
 */
internal class SelectionOverlayView(context: Context) : View(context) {
    var onEdgeScroll: ((Int) -> Unit)? = null
    var onSelectionGeometryChanged: (() -> Unit)? = null
    var onDismissRequested: (() -> Unit)? = null

    private val density = context.resources.displayMetrics.density
    private val handleRadiusPx = 10f * density
    private val stemStrokePx = 2f * density
    private val hitRadiusPx = 44f * density
    private val fingerOffsetYPx = 16f * density
    private val edgeScrollZonePx = 48f * density

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = TerminalTheme.CYAN
        style = Paint.Style.FILL
    }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = TerminalTheme.OLED_BLACK
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * density
    }
    private val stemPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = TerminalTheme.CYAN
        style = Paint.Style.STROKE
        strokeWidth = stemStrokePx
    }
    private val teardropPath = Path()

    private var bounds: FloatArray? = null
    private var draggingStartHandle = false
    private var draggingEndHandle = false
    private var lastDragX = 0f
    private var lastDragY = 0f
    private val handler = Handler(Looper.getMainLooper())

    private val edgeScrollRunnable = object : Runnable {
        override fun run() {
            if (!draggingStartHandle && !draggingEndHandle) return
            val deltaRows = when {
                lastDragY < edgeScrollZonePx -> -1
                lastDragY > height - edgeScrollZonePx -> 1
                else -> 0
            }
            if (deltaRows != 0) {
                onEdgeScroll?.invoke(deltaRows)
                applyHandleDrag(lastDragX, lastDragY)
                handler.postDelayed(this, EDGE_SCROLL_INTERVAL_MS)
            }
        }
    }

    init {
        visibility = GONE
        isClickable = false
        isFocusable = false
    }

    fun refreshBounds() {
        bounds = NativeBridge.nativeSelectionBounds()
        if (bounds != null && bounds!!.size == 6) {
            visibility = VISIBLE
            invalidate()
        } else {
            hideOverlay()
        }
    }

    fun hideOverlay() {
        stopEdgeScroll()
        draggingStartHandle = false
        draggingEndHandle = false
        bounds = null
        visibility = GONE
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val b = bounds ?: return
        if (b.size < 6) return
        val startX = b[0]
        val startTop = b[1]
        val startBottom = b[2]
        val endX = b[3]
        val endTop = b[4]
        val endBottom = b[5]

        // Start handle: stem on left edge of start cell, teardrop angled below-left.
        canvas.drawLine(startX, startTop, startX, startBottom, stemPaint)
        drawTeardrop(canvas, startX, startBottom, isStart = true)

        // End handle: stem on right edge of end cell, teardrop angled below-right.
        canvas.drawLine(endX, endTop, endX, endBottom, stemPaint)
        drawTeardrop(canvas, endX, endBottom, isStart = false)
    }

    private fun drawTeardrop(canvas: Canvas, anchorX: Float, anchorY: Float, isStart: Boolean) {
        val r = handleRadiusPx
        val cx = if (isStart) anchorX - r * 0.72f else anchorX + r * 0.72f
        val cy = anchorY + r * 1.15f
        teardropPath.reset()
        teardropPath.addCircle(cx, cy, r, Path.Direction.CW)
        canvas.drawPath(teardropPath, fillPaint)
        canvas.drawPath(teardropPath, strokePaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val b = bounds ?: return false
        if (b.size < 6) return false

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val startCx = b[0] - handleRadiusPx * 0.72f
                val startCy = b[2] + handleRadiusPx * 1.15f
                val endCx = b[3] + handleRadiusPx * 0.72f
                val endCy = b[5] + handleRadiusPx * 1.15f
                val distStart = hypot(event.x - startCx, event.y - startCy)
                val distEnd = hypot(event.x - endCx, event.y - endCy)
                return when {
                    distStart <= hitRadiusPx && distStart <= distEnd -> {
                        draggingStartHandle = true
                        draggingEndHandle = false
                        lastDragX = event.x
                        lastDragY = event.y
                        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        parent?.requestDisallowInterceptTouchEvent(true)
                        true
                    }
                    distEnd <= hitRadiusPx -> {
                        draggingEndHandle = true
                        draggingStartHandle = false
                        lastDragX = event.x
                        lastDragY = event.y
                        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        parent?.requestDisallowInterceptTouchEvent(true)
                        true
                    }
                    else -> false
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (!draggingStartHandle && !draggingEndHandle) return false
                lastDragX = event.x
                lastDragY = event.y
                applyHandleDrag(event.x, event.y)
                scheduleEdgeScrollIfNeeded()
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (draggingStartHandle || draggingEndHandle) {
                    stopEdgeScroll()
                    draggingStartHandle = false
                    draggingEndHandle = false
                    parent?.requestDisallowInterceptTouchEvent(false)
                    onSelectionGeometryChanged?.invoke()
                    return true
                }
            }
        }
        return false
    }

    private fun applyHandleDrag(touchX: Float, touchY: Float) {
        val targetX = touchX.coerceIn(0f, width.toFloat().coerceAtLeast(1f) - 1f)
        val targetY = (touchY - fingerOffsetYPx).coerceIn(0f, height.toFloat().coerceAtLeast(1f) - 1f)
        val code = NativeBridge.nativeSelectionUpdateHandle(draggingStartHandle, targetX, targetY)
        if (code == 2) {
            val wasStart = draggingStartHandle
            draggingStartHandle = !wasStart
            draggingEndHandle = wasStart
            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        }
        if (code > 0) {
            refreshBounds()
            onSelectionGeometryChanged?.invoke()
        }
    }

    private fun scheduleEdgeScrollIfNeeded() {
        val nearEdge = lastDragY < edgeScrollZonePx || lastDragY > height - edgeScrollZonePx
        if (nearEdge) {
            handler.removeCallbacks(edgeScrollRunnable)
            handler.postDelayed(edgeScrollRunnable, EDGE_SCROLL_INTERVAL_MS)
        } else {
            stopEdgeScroll()
        }
    }

    private fun stopEdgeScroll() {
        handler.removeCallbacks(edgeScrollRunnable)
    }

    override fun onDetachedFromWindow() {
        stopEdgeScroll()
        super.onDetachedFromWindow()
    }

    companion object {
        private const val EDGE_SCROLL_INTERVAL_MS = 90L
    }
}
