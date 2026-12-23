package com.wishing.wezmobile

import android.content.Context
import android.graphics.Typeface
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder

internal data class ObsidianTextField(
    val container: LinearLayout,
    val input: EditText,
    val errorText: TextView,
)

internal data class ObsidianPickerOption(
    val id: String,
    val title: String,
    val subtitle: String? = null,
    val badge: String? = null,
)

internal data class ObsidianPickerField(
    val container: LinearLayout,
    val valueView: TextView,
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

    fun pickerField(
        context: Context,
        label: String,
        value: String,
        mono: Boolean = false,
        onClick: () -> Unit,
    ): ObsidianPickerField {
        val density = context.resources.displayMetrics.density
        fun dp(px: Int): Int = (px * density).toInt()

        val labelView = TextView(context).apply {
            text = label
            textSize = 11f
            setTextColor(TerminalTheme.INK_MUTED)
            setPadding(dp(2), 0, 0, dp(4))
        }
        val valueView = TextView(context).apply {
            text = value
            setTextColor(TerminalTheme.INK_PRIMARY)
            textSize = 13.5f
            if (mono) typeface = Typeface.MONOSPACE
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(10), dp(9), dp(4), dp(9))
        }
        val arrow = TextView(context).apply {
            text = "▾"
            textSize = 13f
            setTextColor(TerminalTheme.INK_MUTED)
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(8), dp(10), dp(8))
        }
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            isFocusable = true
            background = TerminalTheme.borderedBoxBackground(
                context,
                fillColor = TerminalTheme.CANVAS,
                strokeColor = TerminalTheme.BORDER,
                radiusDp = 8f,
            )
            addView(valueView, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(arrow)
            setOnClickListener { onClick() }
        }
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
        return ObsidianPickerField(container, valueView, errorView)
    }

    fun showOptionPickerDialog(
        activity: AppCompatActivity,
        title: String,
        options: List<ObsidianPickerOption>,
        selectedId: String?,
        neutralActionLabel: String? = null,
        onNeutralAction: (() -> Unit)? = null,
        onSelected: (ObsidianPickerOption) -> Unit,
    ) {
        val density = activity.resources.displayMetrics.density
        fun dp(px: Int): Int = (px * density).toInt()

        val listContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(4))
        }
        val builder = MaterialAlertDialogBuilder(activity)
            .setTitle(title)
            .setView(ScrollView(activity).apply { addView(listContainer) })
            .setNegativeButton(android.R.string.cancel, null)
        if (neutralActionLabel != null && onNeutralAction != null) {
            builder.setNeutralButton(neutralActionLabel) { _, _ -> onNeutralAction() }
        }
        val dialog = builder.create()
        options.forEachIndexed { index, option ->
            val isSelected = selectedId != null && option.id == selectedId
            val itemRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                isClickable = true
                isFocusable = true
                setPadding(dp(12), dp(10), dp(12), dp(10))
                background = TerminalTheme.borderedBoxBackground(
                    activity,
                    fillColor = if (isSelected) TerminalTheme.ACTIVE_FILL else TerminalTheme.SURFACE,
                    strokeColor = if (isSelected) TerminalTheme.CYAN else TerminalTheme.BORDER,
                    radiusDp = 8f,
                )
            }
            val textColumn = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
            }
            val titleRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(
                    TextView(activity).apply {
                        text = option.title
                        textSize = 13.5f
                        typeface = Typeface.DEFAULT_BOLD
                        setTextColor(if (isSelected) TerminalTheme.CYAN else TerminalTheme.INK_PRIMARY)
                        isSingleLine = true
                        ellipsize = TextUtils.TruncateAt.END
                    },
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
                )
                if (!option.badge.isNullOrBlank()) {
                    addView(
                        TextView(activity).apply {
                            text = option.badge
                            textSize = 9.5f
                            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                            setTextColor(if (isSelected) TerminalTheme.CYAN else TerminalTheme.INK_MUTED)
                            setPadding(dp(5), dp(1), dp(5), dp(1))
                            background = TerminalTheme.borderedBoxBackground(
                                activity,
                                fillColor = TerminalTheme.CANVAS,
                                strokeColor = if (isSelected) TerminalTheme.CYAN else TerminalTheme.BORDER,
                                radiusDp = 4f,
                            )
                        },
                        LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                        ).apply { marginStart = dp(6) },
                    )
                }
            }
            textColumn.addView(titleRow)
            if (!option.subtitle.isNullOrBlank()) {
                textColumn.addView(
                    TextView(activity).apply {
                        text = option.subtitle
                        textSize = 11f
                        typeface = Typeface.MONOSPACE
                        setTextColor(TerminalTheme.INK_MUTED)
                        isSingleLine = true
                        ellipsize = TextUtils.TruncateAt.END
                        setPadding(0, dp(2), 0, 0)
                    },
                )
            }
            itemRow.addView(textColumn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            if (isSelected) {
                itemRow.addView(
                    TextView(activity).apply {
                        text = "✓"
                        textSize = 14f
                        typeface = Typeface.DEFAULT_BOLD
                        setTextColor(TerminalTheme.CYAN)
                        setPadding(dp(8), 0, 0, 0)
                    },
                )
            }
            itemRow.setOnClickListener {
                dialog.dismiss()
                onSelected(option)
            }
            listContainer.addView(
                itemRow,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply {
                    if (index < options.lastIndex) bottomMargin = dp(6)
                },
            )
        }
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.setTextColor(TerminalTheme.CYAN)
        }
        dialog.show()
    }
}
