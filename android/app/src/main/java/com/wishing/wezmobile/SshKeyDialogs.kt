package com.wishing.wezmobile

import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textview.MaterialTextView

/**
 * Shared Tactical Obsidian dialogs for importing, editing, and deleting SSH private keys.
 */
internal object SshKeyDialogs {
    fun showEditorDialog(
        activity: AppCompatActivity,
        existingName: String? = null,
        onSaved: (String) -> Unit,
    ) {
        val density = activity.resources.displayMetrics.density
        fun dp(value: Int): Int = (value * density).toInt()

        val isEditing = existingName != null
        val existingContent = existingName?.let { SshKeyStore.readKeyContent(activity, it) }.orEmpty()

        val nameLabel = MaterialTextView(activity).apply {
            setText(R.string.host_profile_name_label)
            textSize = 11f
            setTextColor(TerminalTheme.INK_MUTED)
            setPadding(dp(2), 0, 0, dp(4))
        }
        val nameInput = EditText(activity).apply {
            hint = activity.getString(R.string.ssh_key_name_hint)
            setHintTextColor(0x807D8590.toInt())
            setText(existingName.orEmpty())
            setTextColor(TerminalTheme.INK_PRIMARY)
            textSize = 13.5f
            typeface = android.graphics.Typeface.MONOSPACE
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT
            background = TerminalTheme.borderedBoxBackground(
                activity,
                fillColor = TerminalTheme.CANVAS,
                strokeColor = TerminalTheme.BORDER,
                radiusDp = 8f,
            )
            setPadding(dp(10), dp(9), dp(10), dp(9))
        }
        val pemLabel = MaterialTextView(activity).apply {
            setText(R.string.ssh_key_content_label)
            textSize = 11f
            setTextColor(TerminalTheme.INK_MUTED)
            setPadding(dp(2), dp(10), 0, dp(4))
        }
        val pemInput = EditText(activity).apply {
            hint = "-----BEGIN OPENSSH PRIVATE KEY-----"
            setHintTextColor(0x807D8590.toInt())
            setText(existingContent)
            setTextColor(TerminalTheme.INK_PRIMARY)
            textSize = 12f
            typeface = android.graphics.Typeface.MONOSPACE
            minLines = 5
            maxLines = 10
            gravity = Gravity.TOP or Gravity.START
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            background = TerminalTheme.borderedBoxBackground(
                activity,
                fillColor = TerminalTheme.CANVAS,
                strokeColor = TerminalTheme.BORDER,
                radiusDp = 8f,
            )
            setPadding(dp(10), dp(9), dp(10), dp(9))
        }
        val errorText = MaterialTextView(activity).apply {
            textSize = 11.5f
            setTextColor(TerminalTheme.CRIMSON)
            setPadding(dp(2), dp(6), 0, 0)
            visibility = View.GONE
        }
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(10), dp(20), dp(4))
            addView(nameLabel)
            addView(
                nameInput,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
            addView(pemLabel)
            addView(
                pemInput,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
            addView(errorText)
        }
        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(if (isEditing) R.string.ssh_key_edit_title else R.string.ssh_key_paste_title)
            .setView(ScrollView(activity).apply { addView(box) })
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(if (isEditing) R.string.ssh_key_save_action else R.string.ssh_key_import_action, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setOnClickListener {
                val result = if (existingName != null) {
                    SshKeyStore.updateKey(
                        activity,
                        existingName,
                        nameInput.text.toString(),
                        pemInput.text.toString(),
                    )
                } else {
                    SshKeyStore.importFromText(
                        activity,
                        nameInput.text.toString(),
                        pemInput.text.toString(),
                    )
                }
                result
                    .onSuccess { savedName ->
                        onSaved(savedName)
                        dialog.dismiss()
                    }
                    .onFailure { error ->
                        errorText.text = error.message ?: activity.getString(R.string.ssh_key_unknown_error)
                        errorText.visibility = View.VISIBLE
                    }
            }
        }
        dialog.show()
    }

    fun showDeleteConfirmation(
        activity: AppCompatActivity,
        keyName: String,
        onDeleted: () -> Unit,
    ) {
        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.ssh_key_delete_title)
            .setMessage(activity.getString(R.string.ssh_key_delete_message, keyName))
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.ssh_key_delete_action) { _, _ ->
                SshKeyStore.deleteKeyAndCleanupRefs(activity, keyName)
                onDeleted()
            }
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setTextColor(TerminalTheme.CRIMSON)
        }
        dialog.show()
    }
}
