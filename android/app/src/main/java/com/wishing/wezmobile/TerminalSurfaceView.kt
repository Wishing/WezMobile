package com.wishing.wezmobile

import android.content.Context
import android.graphics.Rect
import android.graphics.PixelFormat
import android.util.Log
import android.text.Editable
import android.text.InputType
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import android.widget.OverScroller
import kotlin.math.abs

/**
 * Android owns this view and its Surface lifecycle. Rust owns only the renderer
 * attached to the current Surface; destroying a Surface must never imply that a
 * future terminal session is destroyed.
 */
internal class TerminalSurfaceView(context: Context) : SurfaceView(context), SurfaceHolder.Callback2 {
    var onRendererStatusChanged: ((Boolean, String) -> Unit)? = null
    var onSurfaceGeometryChanged: (() -> Unit)? = null
    var onTerminalTapped: (() -> Unit)? = null
    var onSelectionStarted: (() -> Unit)? = null
    var onEmptyInputPasteRequested: (() -> Unit)? = null
    var onInputBoxSelectionStarted: (() -> Unit)? = null
    var onSelectionChanged: (() -> Unit)? = null
    var onSelectionExitRequested: (() -> Unit)? = null
    var onViewportOffsetChanged: ((Int) -> Unit)? = null
    var onImeTextCommitted: ((String) -> Unit)? = null
    var onZoomChanged: ((Int) -> Unit)? = null
    var onZoomCommitted: ((Int) -> Unit)? = null
    var readAndConsumeSpecialModifiers: (() -> TerminalModifiers)? = null

    private var activeInputConnection: TerminalInputConnection? = null

    private var nativeSurfaceAttached = false
    private var selectionActive = false
    private var pasteOnlyActive = false
    private var forceHistoryGestureActive = false
    private var pinchZoomActive = false
    private var suppressScrollUntilPointerUp = false
    private var pinchStartPercent = TerminalZoom.DEFAULT_PERCENT
    private var pinchCumulativeScale = 1f
    private var lastAppliedPinchPercent = TerminalZoom.DEFAULT_PERCENT
    private var viewportOffset = 0
    private var selectionX = 0f
    private var selectionY = 0f
    private var currentZoomScale = 1f
    private val scroller = OverScroller(context)
    private var flingActive = false
    private var flingForceHistory = false
    private var lastFlingY = 0
    private var flingAnchorX = 0f
    private var flingAnchorY = 0f
    private val terminalCellHeightPx: Float
        get() = 21f * resources.displayMetrics.density * currentZoomScale
    private val scrollAccumulator by lazy {
        TerminalScrollAccumulator(terminalCellHeightPx)
    }

    private val flingRunnable: Runnable = object : Runnable {
        override fun run() {
            if (!flingActive || !nativeSurfaceAttached || selectionActive) {
                stopFling()
                return
            }
            if (!scroller.computeScrollOffset()) {
                stopFling()
                return
            }
            val currY = scroller.currY
            val deltaY = (currY - lastFlingY).toFloat()
            lastFlingY = currY
            if (deltaY != 0f) {
                // OverScroller currY moves in the finger velocity direction;
                // GestureDetector distanceY has the opposite sign.
                val distanceY = -deltaY
                if (flingForceHistory || viewportOffset > 0) {
                    val steps = scrollAccumulator.consume(distanceY, TerminalScrollDestination.HISTORY)
                    if (steps != 0) {
                        val before = viewportOffset
                        dispatchScrollRows(steps)
                        if (viewportOffset == before) {
                            stopFling()
                            return
                        }
                    }
                } else {
                    val steps = scrollAccumulator.consume(distanceY, TerminalScrollDestination.REMOTE)
                    if (steps != 0 && !dispatchRemoteWheel(flingAnchorX, flingAnchorY, steps)) {
                        val before = viewportOffset
                        dispatchScrollRows(-steps)
                        if (viewportOffset == before) {
                            stopFling()
                            return
                        }
                    }
                }
            }
            if (!scroller.isFinished) {
                postOnAnimation(this)
            } else {
                stopFling()
            }
        }
    }

    private fun stopFling() {
        flingActive = false
        removeCallbacks(flingRunnable)
        if (!scroller.isFinished) {
            scroller.forceFinished(true)
        }
    }

    private val scaleGestureDetector =
        ScaleGestureDetector(
            context,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                    if (selectionActive || !nativeSurfaceAttached) return false
                    pinchStartPercent = TerminalZoom.load(context)
                    lastAppliedPinchPercent = pinchStartPercent
                    pinchCumulativeScale = 1f
                    pinchZoomActive = false
                    return true
                }

                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    pinchCumulativeScale *= detector.scaleFactor
                    if (!pinchZoomActive && abs(pinchCumulativeScale - 1f) >= 0.05f) {
                        pinchZoomActive = true
                        suppressScrollUntilPointerUp = true
                        stopFling()
                        scrollAccumulator.reset()
                    }
                    if (pinchZoomActive) {
                        val targetPercent = TerminalZoom.scalePercent(
                            pinchStartPercent,
                            pinchCumulativeScale,
                        )
                        if (targetPercent != lastAppliedPinchPercent) {
                            lastAppliedPinchPercent = targetPercent
                            currentZoomScale = (targetPercent / 100f).coerceIn(0.5f, 2.5f)
                            scrollAccumulator.updateStepPixels(terminalCellHeightPx)
                            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                            onZoomChanged?.invoke(targetPercent)
                        }
                    }
                    return true
                }

                override fun onScaleEnd(detector: ScaleGestureDetector) {
                    if (pinchZoomActive) {
                        onZoomCommitted?.invoke(lastAppliedPinchPercent)
                    }
                    pinchZoomActive = false
                }
            },
        )

    private val gestureDetector =
        GestureDetector(
            context,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onDown(event: MotionEvent): Boolean {
                    requestFocus()
                    stopFling()
                    currentZoomScale = (TerminalZoom.load(context) / 100f).coerceIn(0.5f, 2.5f)
                    scrollAccumulator.updateStepPixels(terminalCellHeightPx)
                    scrollAccumulator.reset()
                    return true
                }

                override fun onSingleTapUp(event: MotionEvent): Boolean {
                    if (pasteOnlyActive) {
                        pasteOnlyActive = false
                        onSelectionExitRequested?.invoke()
                        requestFocus()
                        showSoftInput()
                        onTerminalTapped?.invoke()
                    } else if (selectionActive) {
                        onSelectionExitRequested?.invoke()
                    } else if (!forceHistoryGestureActive) {
                        requestFocus()
                        showSoftInput()
                        onTerminalTapped?.invoke()
                    }
                    return true
                }

                override fun onLongPress(event: MotionEvent) {
                    if (!nativeSurfaceAttached || forceHistoryGestureActive) return
                    val inputCtx = NativeBridge.nativeSelectionInputContext(event.x, event.y)
                    if (inputCtx == 1) {
                        pasteOnlyActive = true
                        selectionActive = false
                        selectionX = event.x
                        selectionY = event.y
                        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                        onEmptyInputPasteRequested?.invoke()
                        return
                    }
                    if (inputCtx == 2 && NativeBridge.nativeSelectionStartInputBox(event.x, event.y)) {
                        selectionActive = true
                        pasteOnlyActive = false
                        selectionX = event.x
                        selectionY = event.y
                        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                        onInputBoxSelectionStarted?.invoke()
                        return
                    }
                    if (NativeBridge.nativeSelectionStart(event.x, event.y)) {
                        selectionActive = true
                        pasteOnlyActive = false
                        selectionX = event.x
                        selectionY = event.y
                        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                        onSelectionStarted?.invoke()
                    }
                }

                override fun onScroll(
                    first: MotionEvent?,
                    current: MotionEvent,
                    distanceX: Float,
                    distanceY: Float,
                ): Boolean {
                    if (pasteOnlyActive) {
                        pasteOnlyActive = false
                        onSelectionExitRequested?.invoke()
                    }
                    if (selectionActive || !nativeSurfaceAttached || pinchZoomActive || suppressScrollUntilPointerUp) return true
                    // Smart single-finger scroll (like desktop WezTerm):
                    // - Two fingers or already scrolled in history -> local scrollback.
                    // - Single finger at live bottom -> ask remote pane if it grabs
                    //   mouse / uses alt-screen (agy, vim, lazygit); otherwise fall
                    //   back seamlessly to local scrollback history.
                    if (forceHistoryGestureActive || current.pointerCount >= 2 || viewportOffset > 0) {
                        val steps = scrollAccumulator.consume(distanceY, TerminalScrollDestination.HISTORY)
                        if (steps != 0) dispatchScrollRows(steps)
                    } else {
                        val steps = scrollAccumulator.consume(distanceY, TerminalScrollDestination.REMOTE)
                        if (steps != 0 && !dispatchRemoteWheel(current.x, current.y, steps)) {
                            dispatchScrollRows(-steps)
                        }
                    }
                    return true
                }

                override fun onFling(
                    first: MotionEvent?,
                    current: MotionEvent,
                    velocityX: Float,
                    velocityY: Float,
                ): Boolean {
                    if (selectionActive || !nativeSurfaceAttached || pinchZoomActive || suppressScrollUntilPointerUp) return true
                    stopFling()
                    scrollAccumulator.reset()
                    flingForceHistory = forceHistoryGestureActive || current.pointerCount >= 2 || viewportOffset > 0
                    flingAnchorX = current.x
                    flingAnchorY = current.y
                    lastFlingY = 0
                    flingActive = true
                    scroller.fling(0, 0, 0, velocityY.toInt(), 0, 0, Int.MIN_VALUE, Int.MAX_VALUE)
                    postOnAnimation(flingRunnable)
                    return true
                }
            },
        )

    init {
        holder.setFormat(PixelFormat.OPAQUE)
        holder.addCallback(this)
        isFocusable = true
        isFocusableInTouchMode = true
        contentDescription = context.getString(R.string.terminal_surface_description)
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        val frame = holder.surfaceFrame
        Log.d(TAG, "surfaceCreated ${frame.width()}x${frame.height()} attached=$nativeSurfaceAttached")
        attachNativeSurface(
            holder,
            frame.width().coerceAtLeast(1),
            frame.height().coerceAtLeast(1),
        )
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        Log.d(TAG, "surfaceChanged ${width}x${height} attached=$nativeSurfaceAttached")
        if (!nativeSurfaceAttached) {
            attachNativeSurface(holder, width, height)
        } else if (width > 0 && height > 0) {
            nativeSurfaceAttached = NativeBridge.nativeSurfaceChanged(width, height)
            if (!nativeSurfaceAttached) {
                onRendererStatusChanged?.invoke(false, context.getString(R.string.renderer_resize_retrying))
                // A failed native resize drops its renderer. Retry after this
                // SurfaceView callback so the producer hand-off has settled.
                post { attachNativeSurface(holder, width, height) }
            } else {
                onSurfaceGeometryChanged?.invoke()
            }
        }
    }

    override fun surfaceRedrawNeeded(holder: SurfaceHolder) {
        if (nativeSurfaceAttached) {
            NativeBridge.nativeSurfaceRedrawNeeded()
        }
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        Log.d(TAG, "surfaceDestroyed attached=$nativeSurfaceAttached")
        stopFling()
        // This JNI call is intentionally idempotent. Do not gate it on the
        // Kotlin flag: a prior remote-resize error used to desynchronize that
        // flag from an actually live native renderer.
        NativeBridge.nativeSurfaceDestroyed()
        nativeSurfaceAttached = false
        onRendererStatusChanged?.invoke(false, context.getString(R.string.renderer_surface_unavailable))
    }

    override fun onDetachedFromWindow() {
        stopFling()
        super.onDetachedFromWindow()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                stopFling()
                forceHistoryGestureActive = false
                pinchZoomActive = false
                suppressScrollUntilPointerUp = false
                scrollAccumulator.reset()
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                if (event.pointerCount >= 2) {
                    forceHistoryGestureActive = true
                    scrollAccumulator.reset()
                }
            }
        }
        scaleGestureDetector.onTouchEvent(event)
        if (!pinchZoomActive && !suppressScrollUntilPointerUp) {
            gestureDetector.onTouchEvent(event)
        }
        if (selectionActive && event.actionMasked == MotionEvent.ACTION_MOVE) {
            selectionX = event.x.coerceIn(0f, width.toFloat().coerceAtLeast(1f) - 1f)
            selectionY = event.y.coerceIn(0f, height.toFloat().coerceAtLeast(1f) - 1f)
            NativeBridge.nativeSelectionUpdate(selectionX, selectionY)
            onSelectionChanged?.invoke()
        }
        if (event.actionMasked == MotionEvent.ACTION_UP ||
            event.actionMasked == MotionEvent.ACTION_CANCEL
        ) {
            forceHistoryGestureActive = false
            pinchZoomActive = false
            suppressScrollUntilPointerUp = false
            scrollAccumulator.reset()
        }
        return true
    }

    override fun onCheckIsTextEditor(): Boolean = true

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection {
        outAttrs.inputType = InputType.TYPE_NULL
        outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_FULLSCREEN
        return TerminalInputConnection(this).also { activeInputConnection = it }
    }

    fun showSoftInput() {
        requestFocus()
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.showSoftInput(this, InputMethodManager.SHOW_IMPLICIT)
    }

    fun hideSoftInput() {
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(windowToken, 0)
    }

    fun toggleSoftInput() {
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            ?: return
        requestFocus()
        if (!imm.isActive(this)) {
            imm.showSoftInput(this, InputMethodManager.SHOW_IMPLICIT)
        } else {
            @Suppress("DEPRECATION")
            imm.toggleSoftInputFromWindow(windowToken, InputMethodManager.SHOW_IMPLICIT, 0)
        }
    }

    private fun sendTextToTerminal(text: CharSequence?) {
        if (text.isNullOrEmpty()) return
        if (selectionActive) onSelectionExitRequested?.invoke()
        val mods = readAndConsumeSpecialModifiers?.invoke() ?: TerminalModifiers()
        val ctrlDown = mods.ctrl
        val altDown = mods.alt
        val shiftDown = mods.shift
        val raw = text.toString()
        val payload = if (!ctrlDown && !altDown && !shiftDown) {
            raw
        } else if (shiftDown && !ctrlDown && !altDown && (raw == "\n" || raw == "\r" || raw == "\r\n")) {
            "\u001B[13;2u"
        } else {
            val out = StringBuilder(raw.length + 2)
            var i = 0
            var first = true
            while (i < raw.length) {
                val cp = raw.codePointAt(i)
                i += Character.charCount(cp)
                if (first) {
                    first = false
                    var result = cp
                    if (ctrlDown) {
                        result = when (cp) {
                            in 'a'.code..'z'.code -> cp - 'a'.code + 1
                            in 'A'.code..'Z'.code -> cp - 'A'.code + 1
                            ' '.code, '@'.code, '2'.code -> 0
                            '['.code, '3'.code -> 27
                            '\\'.code, '4'.code -> 28
                            ']'.code, '5'.code -> 29
                            '^'.code, '6'.code -> 30
                            '_'.code, '7'.code, '/'.code -> 31
                            '8'.code, '?'.code -> 127
                            else -> cp
                        }
                    } else if (shiftDown && cp in 'a'.code..'z'.code) {
                        result = cp - 'a'.code + 'A'.code
                    }
                    if (altDown) out.append('\u001B')
                    out.appendCodePoint(result)
                } else {
                    out.appendCodePoint(cp)
                }
            }
            out.toString()
        }
        val callback = onImeTextCommitted
        if (callback != null) {
            callback(payload)
        } else {
            NativeBridge.nativeSshWriteText(payload)
        }
        noteInputReturnedToLiveBottom()
    }

    private class TerminalInputConnection(
        private val targetView: TerminalSurfaceView,
    ) : BaseInputConnection(targetView, true) {

        override fun finishComposingText(): Boolean {
            super.finishComposingText()
            targetView.sendTextToTerminal(editable)
            editable?.clear()
            return true
        }

        override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
            super.commitText(text, newCursorPosition)
            targetView.sendTextToTerminal(editable)
            editable?.clear()
            return true
        }

        override fun deleteSurroundingText(leftLength: Int, rightLength: Int): Boolean {
            val deleteKey = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL)
            repeat(leftLength.coerceAtLeast(0)) {
                sendKeyEvent(deleteKey)
            }
            return super.deleteSurroundingText(leftLength, rightLength)
        }

        override fun sendKeyEvent(event: KeyEvent): Boolean {
            return when (event.action) {
                KeyEvent.ACTION_DOWN -> targetView.onKeyDown(event.keyCode, event)
                KeyEvent.ACTION_UP -> targetView.onKeyUp(event.keyCode, event)
                else -> super.sendKeyEvent(event)
            }
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (selectionActive) onSelectionExitRequested?.invoke()
        val mods = readAndConsumeSpecialModifiers?.invoke() ?: TerminalModifiers()
        var meta = event.metaState
        if (mods.ctrl) meta = meta or KeyEvent.META_CTRL_ON
        if (mods.alt) meta = meta or KeyEvent.META_ALT_ON
        if (mods.shift) meta = meta or KeyEvent.META_SHIFT_ON
        NativeBridge.nativeKeyEvent(keyCode, event.unicodeChar, meta, true)
        noteInputReturnedToLiveBottom()
        return true
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        NativeBridge.nativeKeyEvent(keyCode, event.unicodeChar, event.metaState, false)
        return true
    }

    fun clearSelectionMode() {
        pasteOnlyActive = false
        if (!selectionActive) return
        selectionActive = false
        NativeBridge.nativeSelectionClear()
        onSelectionChanged?.invoke()
    }

    fun selectAllVisible(): Boolean =
        NativeBridge.nativeSelectionSelectAll().also { selected ->
            if (selected) {
                selectionActive = true
                selectionX = width / 2f
                selectionY = height / 2f
                onSelectionChanged?.invoke()
            }
        }

    fun scrollByRowsForSelection(deltaRows: Int) {
        val offset = NativeBridge.nativeScrollForSelection(deltaRows)
        if (offset >= 0) notifyViewportOffset(offset)
    }

    fun selectionContentRect(outRect: Rect) {
        val bounds = NativeBridge.nativeSelectionBounds()
        if (bounds != null && bounds.size == 6) {
            val left = minOf(bounds[0], bounds[3]).toInt().coerceIn(0, width.coerceAtLeast(1) - 1)
            val top = minOf(bounds[1], bounds[4]).toInt().coerceIn(0, height.coerceAtLeast(1) - 1)
            val right = maxOf(bounds[0], bounds[3]).toInt().coerceIn(left + 1, width.coerceAtLeast(1))
            val bottom = maxOf(bounds[2], bounds[5]).toInt().coerceIn(top + 1, height.coerceAtLeast(1))
            outRect.set(left, top, right, bottom)
            return
        }
        val radius = (32f * resources.displayMetrics.density).toInt().coerceAtLeast(1)
        val centerX = selectionX.toInt().coerceIn(0, width.coerceAtLeast(1) - 1)
        val centerY = selectionY.toInt().coerceIn(0, height.coerceAtLeast(1) - 1)
        outRect.set(
            (centerX - radius).coerceAtLeast(0),
            (centerY - radius).coerceAtLeast(0),
            (centerX + radius).coerceAtMost(width),
            (centerY + radius).coerceAtMost(height),
        )
    }

    fun scrollToBottom() {
        val offset = NativeBridge.nativeScrollToBottom()
        if (offset >= 0) notifyViewportOffset(offset)
    }

    fun noteInputReturnedToLiveBottom() {
        if (viewportOffset == 0) return
        viewportOffset = 0
        onViewportOffsetChanged?.invoke(0)
    }

    private fun dispatchRemoteWheel(x: Float, y: Float, steps: Int): Boolean {
        if (steps == 0) return false
        val handled = NativeBridge.nativeRemoteMouseWheel(x, y, steps)
        if (handled) noteInputReturnedToLiveBottom()
        return handled
    }

    private fun dispatchScrollRows(rows: Int) {
        val offset = NativeBridge.nativeScrollByRows(rows)
        if (offset >= 0) notifyViewportOffset(offset)
    }

    private fun notifyViewportOffset(offset: Int) {
        viewportOffset = offset.coerceAtLeast(0)
        onViewportOffsetChanged?.invoke(viewportOffset)
    }

    private fun attachNativeSurface(holder: SurfaceHolder, width: Int, height: Int) {
        if (!holder.surface.isValid || width <= 0 || height <= 0) {
            return
        }
        nativeSurfaceAttached = NativeBridge.nativeSurfaceCreated(
            holder.surface,
            width,
            height,
            resources.displayMetrics.densityDpi,
        )
        onRendererStatusChanged?.invoke(
            nativeSurfaceAttached,
            if (nativeSurfaceAttached) "WezTerm + HarfBuzz/FreeType / wgpu Vulkan" else context.getString(R.string.renderer_check_logs),
        )
        if (nativeSurfaceAttached) {
            onSurfaceGeometryChanged?.invoke()
        }
    }

    private companion object {
        const val TAG = "WezTermSurface"
    }

}
