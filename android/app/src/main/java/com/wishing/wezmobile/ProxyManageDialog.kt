package com.wishing.wezmobile

import android.graphics.Typeface
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/**
 * Tactical Obsidian dialogs for managing reusable SOCKS5 / HTTP CONNECT proxy presets.
 */
internal object ProxyManageDialog {
    fun showListDialog(
        activity: AppCompatActivity,
        onChanged: () -> Unit = {},
    ) {
        val density = activity.resources.displayMetrics.density
        fun dp(value: Int): Int = (value * density).toInt()

        val prefs = ProfileStore.preferences(activity)
        val proxies = ProxyStore.load(prefs)
        val listContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(4))
        }

        fun rebuildList() {
            listContainer.removeAllViews()
            if (proxies.isEmpty()) {
                listContainer.addView(
                    TextView(activity).apply {
                        setText(R.string.proxy_empty_list)
                        textSize = 12.5f
                        setTextColor(TerminalTheme.INK_MUTED)
                        setPadding(0, dp(8), 0, dp(12))
                    },
                )
                return
            }
            proxies.forEach { proxy ->
                val card = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    background = TerminalTheme.borderedBoxBackground(
                        activity,
                        fillColor = TerminalTheme.CANVAS,
                        strokeColor = TerminalTheme.BORDER,
                        radiusDp = 10f,
                    )
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                }
                val topRow = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                val nameView = TextView(activity).apply {
                    text = proxy.name
                    textSize = 13.5f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(TerminalTheme.INK_PRIMARY)
                    isSingleLine = true
                    ellipsize = TextUtils.TruncateAt.END
                }
                val kindBadge = TextView(activity).apply {
                    text = if (proxy.kind == ProxyKind.SOCKS5) "SOCKS5" else "HTTP"
                    textSize = 10f
                    typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                    setTextColor(TerminalTheme.CYAN)
                    setPadding(dp(6), dp(1), dp(6), dp(1))
                    background = TerminalTheme.borderedBoxBackground(
                        activity,
                        fillColor = TerminalTheme.ACTIVE_FILL,
                        strokeColor = TerminalTheme.CYAN,
                        radiusDp = 4f,
                    )
                }
                topRow.addView(nameView, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(6)
                })
                topRow.addView(kindBadge)
                if (proxy.username.isNotBlank() || proxy.password.isNotBlank()) {
                    val authBadge = TextView(activity).apply {
                        setText(R.string.proxy_auth_badge)
                        textSize = 10f
                        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                        setTextColor(TerminalTheme.EMERALD)
                        setPadding(dp(6), dp(1), dp(6), dp(1))
                        background = TerminalTheme.borderedBoxBackground(
                            activity,
                            fillColor = TerminalTheme.SURFACE,
                            strokeColor = TerminalTheme.BORDER,
                            radiusDp = 4f,
                        )
                    }
                    topRow.addView(
                        authBadge,
                        LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                        ).apply { marginStart = dp(4) },
                    )
                }
                val detailView = TextView(activity).apply {
                    text = "${proxy.host}:${proxy.port}"
                    textSize = 11.5f
                    typeface = Typeface.MONOSPACE
                    setTextColor(TerminalTheme.INK_MUTED)
                    setPadding(0, dp(3), 0, dp(8))
                }
                val actionsRow = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.END
                }
                val editButton = Button(activity).apply {
                    setText(R.string.proxy_edit_action)
                    textSize = 11.5f
                    minHeight = 0
                    minWidth = 0
                    setPadding(dp(12), dp(4), dp(12), dp(4))
                    TerminalTheme.styleTacticalButton(this, mono = false)
                    setOnClickListener {
                        showEditorDialog(activity, existing = proxy) { saved ->
                            val updated = ProxyStore.upsert(proxies, saved)
                            proxies.clear()
                            proxies.addAll(updated)
                            rebuildList()
                            onChanged()
                        }
                    }
                }
                val deleteButton = Button(activity).apply {
                    setText(R.string.ssh_key_delete_action)
                    textSize = 11.5f
                    minHeight = 0
                    minWidth = 0
                    setPadding(dp(12), dp(4), dp(12), dp(4))
                    TerminalTheme.styleTacticalButton(this, mono = false)
                    setTextColor(TerminalTheme.CRIMSON)
                    setOnClickListener {
                        val confirm = MaterialAlertDialogBuilder(activity)
                            .setTitle(R.string.proxy_delete_title)
                            .setMessage(activity.getString(R.string.proxy_delete_message, proxy.name))
                            .setNegativeButton(android.R.string.cancel, null)
                            .setPositiveButton(R.string.ssh_key_delete_action) { _, _ ->
                                val result = ProxyStore.delete(proxies, proxy.id)
                                proxies.clear()
                                proxies.addAll(result.proxies)
                                ProxyStore.persist(prefs, proxies)
                                val profiles = ProfileStore.load(prefs)
                                val (cleaned, changed) = ProfileStore.clearProxyReference(profiles, proxy.id)
                                if (changed) ProfileStore.persist(prefs, cleaned)
                                rebuildList()
                                onChanged()
                            }
                            .create()
                        confirm.setOnShowListener {
                            confirm.getButton(AlertDialog.BUTTON_POSITIVE)?.setTextColor(TerminalTheme.CRIMSON)
                        }
                        confirm.show()
                    }
                }
                actionsRow.addView(editButton, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    dp(32),
                ).apply { marginEnd = dp(6) })
                actionsRow.addView(deleteButton, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    dp(32),
                ))
                card.addView(topRow)
                card.addView(detailView)
                card.addView(actionsRow)
                listContainer.addView(
                    card,
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { bottomMargin = dp(8) },
                )
            }
        }
        rebuildList()

        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.proxy_manage_title)
            .setView(ScrollView(activity).apply { addView(listContainer) })
            .setNeutralButton(R.string.proxy_add_action, null)
            .setPositiveButton(android.R.string.ok, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.setOnClickListener {
                showEditorDialog(activity, existing = null) { saved ->
                    val updated = ProxyStore.upsert(proxies, saved)
                    proxies.clear()
                    proxies.addAll(updated)
                    rebuildList()
                    onChanged()
                }
            }
        }
        dialog.show()
    }

    fun showEditorDialog(
        activity: AppCompatActivity,
        existing: ProxyProfile?,
        onSaved: (ProxyProfile) -> Unit,
    ) {
        val density = activity.resources.displayMetrics.density
        fun dp(value: Int): Int = (value * density).toInt()

        var selectedKind = existing?.kind ?: ProxyKind.SOCKS5
        val socksSegment = TextView(activity).apply {
            text = "SOCKS5"
            textSize = 12f
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }
        val httpSegment = TextView(activity).apply {
            text = "HTTP"
            textSize = 12f
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }
        val kindGroup = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            background = TerminalTheme.borderedBoxBackground(
                activity,
                fillColor = TerminalTheme.CANVAS,
                strokeColor = TerminalTheme.BORDER,
                radiusDp = 8f,
            )
            setPadding(dp(3), dp(3), dp(3), dp(3))
            addView(socksSegment, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(httpSegment, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        fun styleKind(kind: ProxyKind) {
            selectedKind = kind
            val isSocks = kind == ProxyKind.SOCKS5
            socksSegment.background = if (isSocks) {
                TerminalTheme.borderedBoxBackground(activity, TerminalTheme.ACTIVE_FILL, TerminalTheme.CYAN, 6f)
            } else null
            socksSegment.setTextColor(if (isSocks) TerminalTheme.CYAN else TerminalTheme.INK_MUTED)
            httpSegment.background = if (!isSocks) {
                TerminalTheme.borderedBoxBackground(activity, TerminalTheme.ACTIVE_FILL, TerminalTheme.CYAN, 6f)
            } else null
            httpSegment.setTextColor(if (!isSocks) TerminalTheme.CYAN else TerminalTheme.INK_MUTED)
        }
        styleKind(selectedKind)
        socksSegment.setOnClickListener { styleKind(ProxyKind.SOCKS5) }
        httpSegment.setOnClickListener { styleKind(ProxyKind.HTTP_CONNECT) }

        val nameInput = ObsidianFormFields.textField(
            context = activity,
            label = activity.getString(R.string.proxy_name_label),
            value = existing?.name.orEmpty(),
            placeholder = activity.getString(R.string.proxy_name_placeholder),
            inputType = InputType.TYPE_CLASS_TEXT,
            mono = false,
        )
        val hostInput = ObsidianFormFields.textField(
            context = activity,
            label = activity.getString(R.string.proxy_host_label),
            value = existing?.host.orEmpty(),
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI,
            mono = true,
        )
        val portInput = ObsidianFormFields.textField(
            context = activity,
            label = activity.getString(R.string.proxy_port_label),
            value = (existing?.port ?: 7890).toString(),
            inputType = InputType.TYPE_CLASS_NUMBER,
            mono = true,
        )
        val hostPortRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(hostInput.container, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 2.9f).apply {
                marginEnd = dp(8)
            })
            addView(portInput.container, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.1f))
        }
        val userInput = ObsidianFormFields.textField(
            context = activity,
            label = activity.getString(R.string.proxy_username_label),
            value = existing?.username.orEmpty(),
            inputType = InputType.TYPE_CLASS_TEXT,
            mono = true,
        )
        val passInput = ObsidianFormFields.textField(
            context = activity,
            label = activity.getString(R.string.proxy_password_label),
            value = existing?.password.orEmpty(),
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
            mono = true,
        )

        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(4))
            addView(kindGroup, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(10)
            })
            addView(nameInput.container, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(8)
            })
            addView(hostPortRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(8)
            })
            addView(userInput.container, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(8)
            })
            addView(passInput.container)
        }

        fun setError(view: TextView, msg: String?) {
            if (msg.isNullOrBlank()) view.visibility = View.GONE
            else {
                view.text = msg
                view.visibility = View.VISIBLE
            }
        }

        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(if (existing == null) R.string.proxy_new_title else R.string.proxy_edit_title)
            .setView(ScrollView(activity).apply { addView(content) })
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.mux_profile_save, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val result = ProxyStore.validateAndBuild(
                    existingId = existing?.id,
                    rawName = nameInput.input.text.toString(),
                    kind = selectedKind,
                    rawHost = hostInput.input.text.toString(),
                    rawPort = portInput.input.text.toString(),
                    rawUsername = userInput.input.text.toString(),
                    rawPassword = passInput.input.text.toString(),
                )
                when (result) {
                    is ProxyStore.ValidationResult.Invalid -> {
                        setError(hostInput.errorText, activity.getString(R.string.mux_profile_required).takeIf { result.hostBlank })
                        setError(portInput.errorText, activity.getString(R.string.ssh_invalid_port).takeIf { result.portInvalid })
                        setError(passInput.errorText, activity.getString(R.string.proxy_credentials_invalid).takeIf { result.credentialsInvalid })
                    }
                    is ProxyStore.ValidationResult.Valid -> {
                        val prefs = ProfileStore.preferences(activity)
                        val updated = ProxyStore.upsert(ProxyStore.load(prefs), result.proxy)
                        ProxyStore.persist(prefs, updated)
                        onSaved(result.proxy)
                        dialog.dismiss()
                    }
                }
            }
        }
        dialog.show()
    }
}
