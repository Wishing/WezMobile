package com.wishing.wezmobile

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.TextView
import androidx.viewpager.widget.PagerAdapter
import androidx.viewpager.widget.ViewPager

internal data class TerminalModifiers(
    val ctrl: Boolean = false,
    val alt: Boolean = false,
    val shift: Boolean = false,
)

internal class TerminalComposerDrafts {
    private val drafts = mutableMapOf<String, String>()
    private var activeContext: String? = null

    fun switchContext(context: String?): String {
        activeContext = context
        return context?.let { drafts[it] }.orEmpty()
    }

    fun updateActive(text: String) {
        activeContext?.let { drafts[it] = text }
    }

    fun clearActive() {
        activeContext?.let(drafts::remove)
    }

    fun snapshot(): Map<String, String> = drafts.toMap()

    fun restore(restored: Map<String, String>) {
        drafts.clear()
        drafts.putAll(restored)
        activeContext = null
    }

    fun clear() {
        drafts.clear()
        activeContext = null
    }
}

/**
 * Pixel-faithful Termux 2-page swipeable extra keys toolbar:
 * - Page 0: 2×8 pure-black borderless extra keys grid
 *   (`ESC SHIF ALT — HOME ↑ END PGUP` / `TAB CTRL DEL / ← ↓ → PGDN`),
 *   with long-press lock on SHIF/CTRL/ALT, key repeat on DEL/arrows/paging,
 *   and dual-legend corner hints for swipe-up popups (`~`, `:`, `|`, `?`, `\`).
 * - Page 1: Pure-black Text Input box (swipe right for keys).
 */
internal class TerminalKeyboardView(context: Context) : LinearLayout(context) {
    var onKeyRequested: ((keyCode: Int, unicodeCodePoint: Int, metaState: Int) -> Unit)? = null
    var onTextRequested: ((String) -> String?)? = null
    var onInputError: ((String) -> Unit)? = null
    var onInputSent: ((Int) -> Unit)? = null
    var onDismissRequested: (() -> Unit)? = null
    var onTerminalFocusRequested: (() -> Unit)? = null
    var onComposerDraftsChanged: ((Map<String, String>) -> Unit)? = null
    var onPasteRequested: (() -> Unit)? = null
    var onToggleImeRequested: (() -> Unit)? = null
    var onShowImeRequested: (() -> Unit)? = null
    var onHideImeRequested: (() -> Unit)? = null

    private val handler = Handler(Looper.getMainLooper())
    private val longPressTimeout = ViewConfiguration.getLongPressTimeout().toLong()
    private val repeatDelayMs = 80L

    private data class KeyCell(
        val root: FrameLayout,
        val primaryText: TextView,
    )

    private val keyViews = mutableListOf<View>()
    private var ctrlView: KeyCell? = null
    private var altView: KeyCell? = null
    private var shiftView: KeyCell? = null
    private var textInputEditText: EditText? = null
    private var popupWindow: PopupWindow? = null

    private var ctrlActive = false
    private var ctrlLocked = false
    private var altActive = false
    private var altLocked = false
    private var shiftActive = false
    private var shiftLocked = false

    private var terminalReady: Boolean? = null
    private val composerDrafts = TerminalComposerDrafts()
    private val viewPager: ViewPager

    private data class KeySpec(
        val label: String,
        val keyCode: Int = KeyEvent.KEYCODE_UNKNOWN,
        val text: String? = null,
        val repeat: Boolean = false,
        val isCtrl: Boolean = false,
        val isAlt: Boolean = false,
        val isShift: Boolean = false,
        val popupLabel: String? = null,
        val popupText: String? = null,
        val popupKeyCode: Int = KeyEvent.KEYCODE_UNKNOWN,
        val popupMeta: Int = 0,
        val popupPaste: Boolean = false,
        val cornerHint: String? = null,
    )

    private val rows: List<List<KeySpec>> = listOf(
        listOf(
            KeySpec(label = "ESC", keyCode = KeyEvent.KEYCODE_ESCAPE, popupLabel = "~", popupText = "~", cornerHint = "~"),
            KeySpec(label = "SHIF", isShift = true),
            KeySpec(label = "ALT", isAlt = true),
            KeySpec(label = "—", text = "-", popupLabel = "|", popupText = "|", cornerHint = "|"),
            KeySpec(label = "HOME", keyCode = KeyEvent.KEYCODE_MOVE_HOME, popupLabel = "\\", popupText = "\\", cornerHint = "\\"),
            KeySpec(label = "↑", keyCode = KeyEvent.KEYCODE_DPAD_UP, repeat = true),
            KeySpec(label = "END", keyCode = KeyEvent.KEYCODE_MOVE_END),
            KeySpec(label = "PGUP", keyCode = KeyEvent.KEYCODE_PAGE_UP, repeat = true),
        ),
        listOf(
            KeySpec(
                label = "TAB",
                keyCode = KeyEvent.KEYCODE_TAB,
                popupLabel = ":",
                popupText = ":",
                cornerHint = ":",
            ),
            KeySpec(label = "CTRL", isCtrl = true),
            KeySpec(label = "DEL", keyCode = KeyEvent.KEYCODE_FORWARD_DEL, repeat = true, popupLabel = "PASTE", popupPaste = true, cornerHint = "⌘V"),
            KeySpec(label = "/", text = "/", popupLabel = "?", popupText = "?", cornerHint = "?"),
            KeySpec(label = "←", keyCode = KeyEvent.KEYCODE_DPAD_LEFT, repeat = true),
            KeySpec(label = "↓", keyCode = KeyEvent.KEYCODE_DPAD_DOWN, repeat = true),
            KeySpec(label = "→", keyCode = KeyEvent.KEYCODE_DPAD_RIGHT, repeat = true),
            KeySpec(label = "PGDN", keyCode = KeyEvent.KEYCODE_PAGE_DOWN, repeat = true),
        ),
    )

    init {
        orientation = VERTICAL
        setBackgroundColor(BG_BLACK)
        elevation = 0f
        contentDescription = context.getString(R.string.keyboard_panel_description)

        viewPager = ViewPager(context).apply {
            adapter = ToolbarPagerAdapter()
            addOnPageChangeListener(
                object : ViewPager.SimpleOnPageChangeListener() {
                    override fun onPageSelected(position: Int) {
                        if (position == 0) {
                            onTerminalFocusRequested?.invoke()
                        } else {
                            textInputEditText?.requestFocus()
                        }
                    }
                },
            )
        }
        addView(TerminalTheme.hairlineDivider(context))
        addView(
            viewPager,
            LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(TOOLBAR_HEIGHT_DP)),
        )
        setTerminalReady(false)
    }

    /** Returns active (ctrl, alt, shift) and consumes non-locked one-shot modifiers. */
    fun readAndConsumeModifiers(): TerminalModifiers {
        val c = ctrlActive || ctrlLocked
        val a = altActive || altLocked
        val s = shiftActive || shiftLocked
        if (ctrlActive && !ctrlLocked) ctrlActive = false
        if (altActive && !altLocked) altActive = false
        if (shiftActive && !shiftLocked) shiftActive = false
        if (c || a || s) updateModifierAppearance()
        return TerminalModifiers(ctrl = c, alt = a, shift = s)
    }

    fun setTerminalReady(ready: Boolean) {
        if (terminalReady == ready) return
        terminalReady = ready
        keyViews.forEach { v ->
            v.isEnabled = ready
            v.alpha = if (ready) 1f else 0.38f
        }
        textInputEditText?.isEnabled = ready
        if (!ready) {
            ctrlActive = false
            ctrlLocked = false
            altActive = false
            altLocked = false
            shiftActive = false
            shiftLocked = false
            updateModifierAppearance()
        }
    }

    fun showPanel() {
        visibility = View.VISIBLE
    }

    fun hidePanel() {
        dismissPopup()
        ctrlActive = false
        ctrlLocked = false
        altActive = false
        altLocked = false
        shiftActive = false
        shiftLocked = false
        updateModifierAppearance()
        visibility = View.GONE
        onTerminalFocusRequested?.invoke()
    }

    fun togglePanel() {
        if (visibility == View.VISIBLE) hidePanel() else showPanel()
    }

    fun isPanelVisible(): Boolean = visibility == View.VISIBLE

    fun switchComposerContext(context: String?) {
        composerDrafts.switchContext(context)
    }

    fun restoreComposerDrafts(drafts: Map<String, String>) {
        composerDrafts.restore(drafts)
    }

    fun composerDraftSnapshot(): Map<String, String> = composerDrafts.snapshot()

    fun clearComposerDrafts() {
        composerDrafts.clear()
    }

    private fun buildExtraKeysPage(): View {
        val grid = LinearLayout(context).apply {
            orientation = VERTICAL
            setBackgroundColor(BG_BLACK)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }
        rows.forEach { rowSpecs ->
            val row = LinearLayout(context).apply {
                orientation = HORIZONTAL
            }
            rowSpecs.forEachIndexed { colIndex, spec ->
                val cell = createKeyCell(spec, colIndex)
                if (spec.isCtrl) ctrlView = cell
                if (spec.isAlt) altView = cell
                if (spec.isShift) shiftView = cell
                keyViews.add(cell.root)
                row.addView(cell.root, LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
            }
            grid.addView(row, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        }
        updateModifierAppearance()
        return grid
    }

    private fun buildTextInputPage(): View {
        val edit = EditText(context).apply {
            hint = context.getString(R.string.keyboard_composer_hint)
            setHintTextColor(Color.argb(140, 255, 255, 255))
            setTextColor(Color.WHITE)
            setBackgroundColor(BG_BLACK)
            textSize = 15f
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_NORMAL
            imeOptions = EditorInfo.IME_ACTION_SEND or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            setPadding(dp(14), 0, dp(14), 0)
            setOnEditorActionListener { _, _, _ ->
                val payload = text.toString().ifEmpty { "\r" }
                val error = onTextRequested?.invoke(payload)
                if (error != null) {
                    onInputError?.invoke(error)
                } else {
                    onInputSent?.invoke(payload.length)
                }
                setText("")
                true
            }
        }
        textInputEditText = edit
        return edit
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun createKeyCell(spec: KeySpec, colIndex: Int): KeyCell {
        val isImeZone = colIndex >= SharedThemeTokens.EXTRA_KEYS_IME_ZONE_START_COLUMN
        val baseBg = if (isImeZone) TerminalTheme.CANVAS else Color.TRANSPARENT
        val primaryText = TextView(context).apply {
            text = spec.label
            setTextColor(Color.WHITE)
            textSize = 12.5f
            maxLines = 1
            gravity = Gravity.CENTER
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.NORMAL)
        }
        val root = FrameLayout(context).apply {
            setBackgroundColor(baseBg)
            if (colIndex == SharedThemeTokens.EXTRA_KEYS_IME_ZONE_START_COLUMN) {
                addView(
                    View(context).apply {
                        setBackgroundColor(0x55232B38)
                    },
                    FrameLayout.LayoutParams(
                        dp(1).coerceAtLeast(1),
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        Gravity.START,
                    ),
                )
            }
            addView(
                primaryText,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                ),
            )
            if (spec.cornerHint != null) {
                val hintView = TextView(context).apply {
                    text = spec.cornerHint
                    textSize = 8.5f
                    setTextColor(TerminalTheme.INK_MUTED)
                    typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                    includeFontPadding = false
                }
                addView(
                    hintView,
                    FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        Gravity.TOP or Gravity.END,
                    ).apply {
                        topMargin = dp(2)
                        marginEnd = dp(4)
                    },
                )
            }

            val swipeThresholdPx = dp(32)
            var downX = 0f
            var downY = 0f
            var popupShown = false
            var longPressed = false
            var imeSwipeTriggered = false

            val longPressRunnable = Runnable {
                longPressed = true
                when {
                    spec.isCtrl -> {
                        ctrlLocked = !ctrlLocked
                        ctrlActive = ctrlLocked
                        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                        updateModifierAppearance()
                    }
                    spec.isAlt -> {
                        altLocked = !altLocked
                        altActive = altLocked
                        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                        updateModifierAppearance()
                    }
                    spec.isShift -> {
                        shiftLocked = !shiftLocked
                        shiftActive = shiftLocked
                        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                        updateModifierAppearance()
                    }
                    spec.repeat -> {
                        dispatchKey(spec)
                        scheduleRepeat(spec)
                    }
                }
            }

            setOnTouchListener { view, event ->
                if (!view.isEnabled) return@setOnTouchListener false
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downX = event.rawX
                        downY = event.rawY
                        popupShown = false
                        longPressed = false
                        imeSwipeTriggered = false
                        view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                        view.setBackgroundColor(PRESSED_BG)
                        if (spec.isCtrl || spec.isAlt || spec.isShift || spec.repeat) {
                            handler.postDelayed(longPressRunnable, longPressTimeout)
                        }
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = event.rawX - downX
                        val dy = event.rawY - downY
                        if (!imeSwipeTriggered && isImeZone && dy < -swipeThresholdPx && kotlin.math.abs(dy) > kotlin.math.abs(dx) * 1.2f) {
                            imeSwipeTriggered = true
                            handler.removeCallbacks(longPressRunnable)
                            cancelRepeat()
                            dismissPopup()
                            view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                            onShowImeRequested?.invoke()
                        } else if (!imeSwipeTriggered && dy > swipeThresholdPx && kotlin.math.abs(dy) > kotlin.math.abs(dx) * 1.2f) {
                            imeSwipeTriggered = true
                            handler.removeCallbacks(longPressRunnable)
                            cancelRepeat()
                            dismissPopup()
                            view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                            onHideImeRequested?.invoke()
                        } else if (!imeSwipeTriggered && spec.popupLabel != null && dy < -swipeThresholdPx) {
                            if (!popupShown) {
                                popupShown = true
                                view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                handler.removeCallbacks(longPressRunnable)
                                cancelRepeat()
                                showPopup(view, spec.popupLabel)
                            }
                        } else if (popupShown && dy >= -swipeThresholdPx) {
                            popupShown = false
                            dismissPopup()
                        }
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        handler.removeCallbacks(longPressRunnable)
                        cancelRepeat()
                        dismissPopup()
                        view.setBackgroundColor(baseBg)
                        updateModifierAppearance()

                        if (imeSwipeTriggered) {
                            // Handled as IME show/hide swipe.
                        } else if (popupShown) {
                            dispatchPopup(spec)
                        } else if (!longPressed) {
                            when {
                                spec.isCtrl -> {
                                    if (ctrlLocked) {
                                        ctrlLocked = false
                                        ctrlActive = false
                                    } else {
                                        ctrlActive = !ctrlActive
                                    }
                                    updateModifierAppearance()
                                }
                                spec.isAlt -> {
                                    if (altLocked) {
                                        altLocked = false
                                        altActive = false
                                    } else {
                                        altActive = !altActive
                                    }
                                    updateModifierAppearance()
                                }
                                spec.isShift -> {
                                    if (shiftLocked) {
                                        shiftLocked = false
                                        shiftActive = false
                                    } else {
                                        shiftActive = !shiftActive
                                    }
                                    updateModifierAppearance()
                                }
                                else -> dispatchKey(spec)
                            }
                        }
                        true
                    }
                    MotionEvent.ACTION_CANCEL -> {
                        handler.removeCallbacks(longPressRunnable)
                        cancelRepeat()
                        dismissPopup()
                        view.setBackgroundColor(baseBg)
                        updateModifierAppearance()
                        true
                    }
                    else -> false
                }
            }
        }
        return KeyCell(root, primaryText)
    }

    private var activeRepeatRunnable: Runnable? = null

    private fun scheduleRepeat(spec: KeySpec) {
        cancelRepeat()
        val runnable = object : Runnable {
            override fun run() {
                dispatchKey(spec)
                handler.postDelayed(this, repeatDelayMs)
            }
        }
        activeRepeatRunnable = runnable
        handler.postDelayed(runnable, repeatDelayMs)
    }

    private fun cancelRepeat() {
        activeRepeatRunnable?.let(handler::removeCallbacks)
        activeRepeatRunnable = null
    }

    private fun dispatchKey(spec: KeySpec) {
        val mods = readAndConsumeModifiers()
        var meta = 0
        if (mods.ctrl) meta = meta or KeyEvent.META_CTRL_ON
        if (mods.alt) meta = meta or KeyEvent.META_ALT_ON
        if (mods.shift) meta = meta or KeyEvent.META_SHIFT_ON

        if (spec.text != null) {
            if (mods.ctrl || mods.alt || mods.shift) {
                val ch = spec.text[0]
                onKeyRequested?.invoke(KeyEvent.KEYCODE_UNKNOWN, ch.code, meta)
            } else {
                val error = onTextRequested?.invoke(spec.text)
                if (error != null) onInputError?.invoke(error)
            }
        } else if (spec.keyCode != KeyEvent.KEYCODE_UNKNOWN) {
            onKeyRequested?.invoke(spec.keyCode, 0, meta)
        }
    }

    private fun dispatchPopup(spec: KeySpec) {
        when {
            spec.popupPaste -> onPasteRequested?.invoke()
            spec.popupText != null -> {
                val error = onTextRequested?.invoke(spec.popupText)
                if (error != null) onInputError?.invoke(error)
            }
            spec.popupKeyCode != KeyEvent.KEYCODE_UNKNOWN -> {
                onKeyRequested?.invoke(spec.popupKeyCode, 0, spec.popupMeta)
            }
        }
    }

    private fun updateModifierAppearance() {
        ctrlView?.let { cell ->
            cell.primaryText.setTextColor(if (ctrlActive || ctrlLocked) ACTIVE_CYAN else Color.WHITE)
            cell.root.setBackgroundColor(if (ctrlLocked) LOCKED_BG else Color.TRANSPARENT)
        }
        altView?.let { cell ->
            cell.primaryText.setTextColor(if (altActive || altLocked) ACTIVE_CYAN else Color.WHITE)
            cell.root.setBackgroundColor(if (altLocked) LOCKED_BG else Color.TRANSPARENT)
        }
        shiftView?.let { cell ->
            cell.primaryText.setTextColor(if (shiftActive || shiftLocked) ACTIVE_CYAN else Color.WHITE)
            cell.root.setBackgroundColor(if (shiftLocked) LOCKED_BG else Color.TRANSPARENT)
        }
    }

    private fun showPopup(anchor: View, label: String) {
        dismissPopup()
        val tv = TextView(context).apply {
            text = label
            setTextColor(TerminalTheme.INK_PRIMARY)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            textSize = 14f
            gravity = Gravity.CENTER
            background = TerminalTheme.borderedBoxBackground(
                context,
                fillColor = TerminalTheme.MODAL,
                strokeColor = TerminalTheme.CYAN,
                radiusDp = 6f,
            )
            setPadding(dp(14), dp(8), dp(14), dp(8))
        }
        val pw = PopupWindow(
            tv,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            false,
        ).apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            isTouchable = false
        }
        tv.measure(MeasureSpec.UNSPECIFIED, MeasureSpec.UNSPECIFIED)
        val xOff = (anchor.width - tv.measuredWidth) / 2
        val yOff = -(anchor.height + tv.measuredHeight + dp(6))
        pw.showAsDropDown(anchor, xOff, yOff)
        popupWindow = pw
    }

    private fun dismissPopup() {
        popupWindow?.dismiss()
        popupWindow = null
    }

    private inner class ToolbarPagerAdapter : PagerAdapter() {
        override fun getCount(): Int = 2

        override fun isViewFromObject(view: View, obj: Any): Boolean = view === obj

        override fun instantiateItem(container: ViewGroup, position: Int): Any {
            val view = if (position == 0) buildExtraKeysPage() else buildTextInputPage()
            container.addView(view)
            return view
        }

        override fun destroyItem(container: ViewGroup, position: Int, obj: Any) {
            container.removeView(obj as View)
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private companion object {
        val TOOLBAR_HEIGHT_DP = SharedThemeTokens.EXTRA_KEYS_HEIGHT_DP.toInt()
        val BG_BLACK = TerminalTheme.OLED_BLACK
        val ACTIVE_CYAN = TerminalTheme.CYAN
        val PRESSED_BG = TerminalTheme.MODAL
        val LOCKED_BG = TerminalTheme.CYAN_TINT
    }
}
