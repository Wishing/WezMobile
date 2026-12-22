package com.wishing.wezmobile

import android.text.InputType
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import org.json.JSONArray

internal data class AuthPrompt(val label: String, val echo: Boolean)

/**
 * Coordinates SSH/MUX host verification, interactive authentication, and fatal error dialogs
 * while ensuring at most one challenge dialog is displayed at a time.
 */
internal class AuthChallengeController(
    private val activity: AppCompatActivity,
    private val onStatusMessage: (String) -> Unit,
) {
    private var activeDialog: AlertDialog? = null

    val isShowing: Boolean
        get() = activeDialog != null

    fun dismissActive() {
        activeDialog?.dismiss()
        activeDialog = null
    }

    fun showHostVerification(
        message: String,
        onBeforeShow: () -> Unit = {},
        onDecision: (Boolean) -> Unit,
    ) {
        if (activity.isFinishing || activity.isDestroyed || activeDialog != null) return
        onBeforeShow()
        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.ssh_host_verification_title)
            .setMessage(message)
            .setCancelable(false)
            .setNegativeButton(R.string.ssh_reject_host) { _, _ -> onDecision(false) }
            .setPositiveButton(R.string.ssh_trust_host) { _, _ -> onDecision(true) }
            .create()
        dialog.setOnDismissListener { activeDialog = null }
        activeDialog = dialog
        dialog.show()
    }

    fun showAuthentication(
        username: String,
        instructions: String,
        prompts: List<AuthPrompt>,
        onBeforeShow: () -> Unit = {},
        onCancel: () -> Unit,
        onSubmit: (JSONArray) -> String?,
        onAccepted: () -> Unit = {},
    ) {
        if (activity.isFinishing || activity.isDestroyed || activeDialog != null) return
        onBeforeShow()
        val density = activity.resources.displayMetrics.density
        fun dp(value: Int): Int = (value * density).toInt()

        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(4))
        }
        if (instructions.isNotBlank()) {
            content.addView(
                TextView(activity).apply {
                    text = instructions
                    textSize = 12.5f
                    setTextColor(TerminalTheme.INK_MUTED)
                    setPadding(0, 0, 0, dp(10))
                },
            )
        }
        val inputs = mutableListOf<ObsidianTextField>()
        prompts.forEach { prompt ->
            val field = ObsidianFormFields.textField(
                context = activity,
                label = prompt.label,
                value = "",
                inputType = if (prompt.echo) {
                    InputType.TYPE_CLASS_TEXT
                } else {
                    InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                },
                mono = true,
            )
            inputs += field
            content.addView(
                field.container,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = dp(8) },
            )
        }
        val title = if (username.isBlank()) {
            activity.getString(R.string.ssh_authentication_title)
        } else {
            activity.getString(R.string.ssh_authentication_title_user, username)
        }
        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(title)
            .setView(ScrollView(activity).apply { addView(content) })
            .setCancelable(false)
            .setNegativeButton(android.R.string.cancel) { _, _ -> onCancel() }
            .setPositiveButton(R.string.ssh_submit, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val answers = JSONArray()
                inputs.forEach { field -> answers.put(field.input.text.toString()) }
                val error = onSubmit(answers)
                inputs.forEach { field -> field.input.text?.clear() }
                if (error != null) {
                    onStatusMessage(error)
                    return@setOnClickListener
                }
                onAccepted()
                dialog.dismiss()
            }
        }
        dialog.setOnDismissListener { activeDialog = null }
        activeDialog = dialog
        dialog.show()
        inputs.firstOrNull()?.input?.requestFocus()
    }

    fun showFatalError(
        titleResId: Int,
        message: String,
        onAcknowledge: () -> Unit,
    ) {
        if (activity.isFinishing || activity.isDestroyed || activeDialog != null) return
        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(titleResId)
            .setMessage(message)
            .setPositiveButton(android.R.string.ok) { _, _ -> onAcknowledge() }
            .setCancelable(false)
            .create()
        dialog.setOnDismissListener { activeDialog = null }
        activeDialog = dialog
        dialog.show()
    }
}
