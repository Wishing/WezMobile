package com.wishing.wezmobile

import android.content.Context
import android.graphics.Typeface
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.AutoCompleteTextView
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView

internal data class ObsidianTextField(
    val container: LinearLayout,
    val input: EditText,
    val errorText: TextView,
)

internal data class ObsidianDropdownField(
    val container: LinearLayout,
    val input: AutoCompleteTextView,
    val errorText: TextView,
)

/**
 * Shared Tactical Obsidian form field builders used by connection and authentication dialogs.
 */
internal object ObsidianFormFields {
    fun textField(
        context: Context,
        label: String,
        value: String,
        placeholder: String = "",
        inputType: Int,
        mono: Boolean,
        helpContentDescription: String? = null,
        onHelpClick: (() -> Unit)? = null,
    ): ObsidianTextField {
        val density = context.resources.displayMetrics.density
        fun dp(px: Int): Int = (px * density).toInt()

        val labelView = TextView(context).apply {
            text = label
            textSize = 11f
            setTextColor(TerminalTheme.INK_MUTED)
            setPadding(dp(2), 0, 0, if (onHelpClick != null) 0 else dp(4))
        }
        val headerView: View = if (onHelpClick != null) {
            LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(2), 0, 0, dp(2))
                addView(labelView)
                val badge = TextView(context).apply {
                    text = "?"
                    textSize = 10f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(TerminalTheme.CYAN)
                    gravity = Gravity.CENTER
                    background = TerminalTheme.borderedBoxBackground(
                        context,
                        fillColor = TerminalTheme.ACTIVE_FILL,
                        strokeColor = TerminalTheme.CYAN,
                        radiusDp = 8f,
                    )
                }
                val hitTarget = FrameLayout(context).apply {
                    contentDescription = helpContentDescription
                    setOnClickListener { onHelpClick() }
                    addView(badge, FrameLayout.LayoutParams(dp(16), dp(16), Gravity.CENTER))
                }
                addView(hitTarget, LinearLayout.LayoutParams(dp(32), dp(24)))
            }
        } else {
            labelView
        }
        val input = EditText(context).apply {
            setText(value)
            if (placeholder.isNotBlank()) hint = placeholder
            setHintTextColor(0x807D8590.toInt())
            setTextColor(TerminalTheme.INK_PRIMARY)
            textSize = 13.5f
            if (mono) typeface = Typeface.MONOSPACE
            this.inputType = inputType
            isSingleLine = true
            background = TerminalTheme.borderedBoxBackground(
                context,
                fillColor = TerminalTheme.CANVAS,
                strokeColor = TerminalTheme.BORDER,
                radiusDp = 8f,
            )
            setPadding(dp(10), dp(9), dp(10), dp(9))
            setOnFocusChangeListener { v, hasFocus ->
                v.background = TerminalTheme.borderedBoxBackground(
                    context,
                    fillColor = TerminalTheme.CANVAS,
                    strokeColor = if (hasFocus) TerminalTheme.CYAN else TerminalTheme.BORDER,
                    radiusDp = 8f,
                )
            }
        }
        val errorView = TextView(context).apply {
            textSize = 11f
            setTextColor(TerminalTheme.CRIMSON)
            setPadding(dp(2), dp(2), 0, 0)
            visibility = View.GONE
        }
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(headerView)
            addView(
                input,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
            addView(errorView)
        }
        return ObsidianTextField(container, input, errorView)
    }

    fun dropdownField(
        context: Context,
        label: String,
        items: List<String>,
        value: String,
        editable: Boolean,
        inputType: Int,
        mono: Boolean,
    ): ObsidianDropdownField {
        val density = context.resources.displayMetrics.density
        fun dp(px: Int): Int = (px * density).toInt()

        val labelView = TextView(context).apply {
            text = label
            textSize = 11f
            setTextColor(TerminalTheme.INK_MUTED)
            setPadding(dp(2), 0, 0, dp(4))
        }
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = TerminalTheme.borderedBoxBackground(
                context,
                fillColor = TerminalTheme.CANVAS,
                strokeColor = TerminalTheme.BORDER,
                radiusDp = 8f,
            )
        }
        val input = AutoCompleteTextView(context).apply {
            setAdapter(
                ArrayAdapter(context, android.R.layout.simple_dropdown_item_1line, items),
            )
            threshold = 0
            setText(value, false)
            setTextColor(TerminalTheme.INK_PRIMARY)
            textSize = 13.5f
            if (mono) typeface = Typeface.MONOSPACE
            isSingleLine = true
            background = null
            setPadding(dp(10), dp(9), dp(4), dp(9))
            if (editable) {
                this.inputType = inputType
            } else {
                this.inputType = InputType.TYPE_NULL
                isFocusable = false
                isCursorVisible = false
            }
            setOnFocusChangeListener { _, hasFocus ->
                row.background = TerminalTheme.borderedBoxBackground(
                    context,
                    fillColor = TerminalTheme.CANVAS,
                    strokeColor = if (hasFocus) TerminalTheme.CYAN else TerminalTheme.BORDER,
                    radiusDp = 8f,
                )
            }
            setOnClickListener { showDropDown() }
        }
        val arrow = TextView(context).apply {
            text = "▾"
            textSize = 13f
            setTextColor(TerminalTheme.INK_MUTED)
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(8), dp(10), dp(8))
            setOnClickListener {
                input.requestFocus()
                input.showDropDown()
            }
        }
        row.addView(input, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(arrow)
        val errorView = TextView(context).apply {
            textSize = 11f
            setTextColor(TerminalTheme.CRIMSON)
            setPadding(dp(2), dp(2), 0, 0)
            visibility = View.GONE
        }
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(labelView)
            addView(
                row,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
            addView(errorView)
        }
        return ObsidianDropdownField(container, input, errorView)
    }
}
