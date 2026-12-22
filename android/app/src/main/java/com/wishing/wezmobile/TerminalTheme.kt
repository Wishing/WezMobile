package com.wishing.wezmobile

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import com.google.android.material.card.MaterialCardView
import com.google.android.material.textfield.TextInputLayout

/**
 * Shared Tactical Obsidian Terminal design tokens and flat 1dp component
 * stylings used across MainActivity, SettingsActivity, and TerminalKeyboardView.
 */
internal object TerminalTheme {
    const val OLED_BLACK = 0xFF000000.toInt()
    const val CANVAS = 0xFF0B0E14.toInt()
    const val BAR_SECONDARY = 0xFF0D1117.toInt()
    const val SURFACE = 0xFF11161F.toInt()
    const val MODAL = 0xFF151B26.toInt()
    const val ACTIVE_FILL = 0xFF1B2432.toInt()
    const val BORDER = 0xFF232B38.toInt()

    const val INK_PRIMARY = 0xFFE6EDF3.toInt()
    const val INK_MUTED = 0xFF7D8590.toInt()
    const val INK_ON_ACCENT = 0xFF061014.toInt()

    const val CYAN = 0xFF39C5CF.toInt()
    const val CYAN_DIM = 0xFF1E4C52.toInt()
    const val CYAN_TINT = 0x1F39C5CF
    const val EMERALD = 0xFF3FB950.toInt()
    const val AMBER = 0xFFD29922.toInt()
    const val CRIMSON = 0xFFF85149.toInt()
    const val CRIMSON_TINT = 0x1FF85149

    private fun dp(context: Context, value: Float): Int =
        (value * context.resources.displayMetrics.density).toInt().coerceAtLeast(1)

    fun hairlineDivider(context: Context): View = View(context).apply {
        setBackgroundColor(BORDER)
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            dp(context, 1f),
        )
    }

    fun dotDrawable(color: Int): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(color)
    }

    fun keycapBackground(
        context: Context,
        fillColor: Int = SURFACE,
        strokeColor: Int = BORDER,
        pressedColor: Int = ACTIVE_FILL,
        radiusDp: Float = 6f,
    ): StateListDrawable {
        val radius = dp(context, radiusDp).toFloat()
        val stroke = dp(context, 1f)
        val pressed = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radius
            setColor(pressedColor)
            setStroke(stroke, strokeColor)
        }
        val disabled = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radius
            setColor(CANVAS)
            setStroke(stroke, BORDER)
        }
        val normal = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radius
            setColor(fillColor)
            setStroke(stroke, strokeColor)
        }
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), pressed)
            addState(intArrayOf(-android.R.attr.state_enabled), disabled)
            addState(intArrayOf(), normal)
        }
    }

    fun pillBadgeBackground(
        context: Context,
        fillColor: Int = CYAN_TINT,
        strokeColor: Int = CYAN,
        radiusDp: Float = 999f,
    ): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(context, radiusDp).toFloat()
        setColor(fillColor)
        setStroke(dp(context, 1f), strokeColor)
    }

    fun borderedBoxBackground(
        context: Context,
        fillColor: Int = OLED_BLACK,
        strokeColor: Int = BORDER,
        radiusDp: Float = 8f,
    ): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(context, radiusDp).toFloat()
        setColor(fillColor)
        setStroke(dp(context, 1f), strokeColor)
    }

    fun styleObsidianCard(context: Context, card: MaterialCardView) {
        card.setCardBackgroundColor(SURFACE)
        card.strokeColor = BORDER
        card.strokeWidth = dp(context, 1f)
        card.radius = dp(context, 12f).toFloat()
        card.cardElevation = 0f
    }

    fun styleTacticalButton(
        button: Button,
        fillColor: Int = SURFACE,
        strokeColor: Int = BORDER,
        pressedColor: Int = ACTIVE_FILL,
        textColor: Int = INK_PRIMARY,
        radiusDp: Float = 6f,
        mono: Boolean = true,
    ) {
        button.backgroundTintList = null
        button.background = keycapBackground(
            context = button.context,
            fillColor = fillColor,
            strokeColor = strokeColor,
            pressedColor = pressedColor,
            radiusDp = radiusDp,
        )
        button.setTextColor(textColor)
        button.isAllCaps = false
        button.stateListAnimator = null
        if (mono) {
            button.typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        }
    }

    fun styleInputLayout(layout: TextInputLayout) {
        layout.boxBackgroundColor = CANVAS
        layout.setBoxStrokeColorStateList(
            ColorStateList(
                arrayOf(
                    intArrayOf(android.R.attr.state_focused),
                    intArrayOf(),
                ),
                intArrayOf(CYAN, BORDER),
            ),
        )
        layout.defaultHintTextColor = ColorStateList.valueOf(INK_MUTED)
        layout.hintTextColor = ColorStateList.valueOf(CYAN)
        layout.editText?.apply {
            setTextColor(INK_PRIMARY)
            setHintTextColor(INK_MUTED)
        }
    }
}
