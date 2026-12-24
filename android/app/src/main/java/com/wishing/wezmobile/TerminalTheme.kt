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
    const val OLED_BLACK = SharedThemeTokens.OLED_BLACK
    const val CANVAS = SharedThemeTokens.CANVAS
    const val BAR_SECONDARY = SharedThemeTokens.BAR_SECONDARY
    const val SURFACE = SharedThemeTokens.SURFACE
    const val MODAL = SharedThemeTokens.MODAL
    const val ACTIVE_FILL = SharedThemeTokens.ACTIVE_FILL
    const val BORDER = SharedThemeTokens.BORDER

    const val INK_PRIMARY = SharedThemeTokens.INK_PRIMARY
    const val INK_MUTED = SharedThemeTokens.INK_MUTED
    const val INK_ON_ACCENT = SharedThemeTokens.INK_ON_ACCENT

    const val CYAN = SharedThemeTokens.CYAN
    const val CYAN_DIM = SharedThemeTokens.CYAN_DIM
    const val CYAN_TINT = SharedThemeTokens.CYAN_TINT
    const val EMERALD = SharedThemeTokens.EMERALD
    const val AMBER = SharedThemeTokens.AMBER
    const val CRIMSON = SharedThemeTokens.CRIMSON
    const val CRIMSON_TINT = SharedThemeTokens.CRIMSON_TINT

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
        radiusDp: Float = SharedThemeTokens.BUTTON_CORNER_RADIUS_DP,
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
        radiusDp: Float = SharedThemeTokens.BOX_CORNER_RADIUS_DP,
    ): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(context, radiusDp).toFloat()
        setColor(fillColor)
        setStroke(dp(context, 1f), strokeColor)
    }

    fun styleObsidianCard(context: Context, card: MaterialCardView) {
        card.setCardBackgroundColor(SURFACE)
        card.strokeColor = BORDER
        card.strokeWidth = dp(context, SharedThemeTokens.BORDER_WIDTH_DP)
        card.radius = dp(context, SharedThemeTokens.CARD_CORNER_RADIUS_DP).toFloat()
        card.cardElevation = 0f
    }

    fun styleTacticalButton(
        button: Button,
        fillColor: Int = SURFACE,
        strokeColor: Int = BORDER,
        pressedColor: Int = ACTIVE_FILL,
        textColor: Int = INK_PRIMARY,
        radiusDp: Float = SharedThemeTokens.BUTTON_CORNER_RADIUS_DP,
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
