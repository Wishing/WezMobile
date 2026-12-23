package com.wishing.wezmobile

import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.ListPopupWindow
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/**
 * Tactical Obsidian multi-host connection dialog backed by [ProfileStore] and [SshKeyStore].
 */
internal object ConnectionDialog {
    fun show(
        activity: AppCompatActivity,
        onImportKeyFromFile: (onImported: (String) -> Unit) -> Unit,
        onKeyImported: (String) -> Unit,
        onConnect: (ConnectionProfile) -> Boolean,
    ) {
        val density = activity.resources.displayMetrics.density
        fun dp(value: Int): Int = (value * density).toInt()

        val preferences = ProfileStore.preferences(activity)
        val profiles = ProfileStore.load(preferences)
        val selectedProfile = ProfileStore.selectProfile(
            profiles,
            ProfileStore.selectedKey(preferences),
        )
        var editingProfileId: String? = selectedProfile?.id
        var selectedUseMux = selectedProfile?.useMux ?: true
        val savedUser = selectedProfile?.user
            ?: preferences.getString(ProfileStore.PREFERENCE_USER, "").orEmpty()
        val savedHost = selectedProfile?.host
            ?: preferences.getString(ProfileStore.PREFERENCE_HOST, "").orEmpty()
        val savedPort = selectedProfile?.port
            ?: preferences.getInt(ProfileStore.PREFERENCE_PORT, ProfileStore.DEFAULT_PORT)
        val savedProfileName = selectedProfile?.name.orEmpty()
        val defaultRemoteWezterm = ProfileStore.DEFAULT_REMOTE_WEZTERM_PATH
        val savedRemoteWezterm = selectedProfile?.remoteWeztermPath?.ifBlank { null }
            ?: preferences.getString(ProfileStore.PREFERENCE_REMOTE_WEZTERM, defaultRemoteWezterm)
                .orEmpty()
                .ifBlank { defaultRemoteWezterm }

        val nameLabelView = TextView(activity).apply {
            setText(R.string.host_profile_name_label)
            textSize = 11f
            setTextColor(TerminalTheme.INK_MUTED)
            setPadding(dp(2), 0, 0, dp(4))
        }
        val nameBox = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = TerminalTheme.borderedBoxBackground(
                activity,
                fillColor = TerminalTheme.CANVAS,
                strokeColor = TerminalTheme.BORDER,
                radiusDp = 8f,
            )
        }
        val nameEditText = EditText(activity).apply {
            setText(savedProfileName)
            setHint(R.string.host_alias_placeholder)
            setHintTextColor(0x807D8590.toInt())
            setTextColor(TerminalTheme.INK_PRIMARY)
            textSize = 13.5f
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT
            background = null
            setPadding(dp(10), dp(9), dp(4), dp(9))
            setOnFocusChangeListener { _, hasFocus ->
                nameBox.background = TerminalTheme.borderedBoxBackground(
                    activity,
                    fillColor = TerminalTheme.CANVAS,
                    strokeColor = if (hasFocus) TerminalTheme.CYAN else TerminalTheme.BORDER,
                    radiusDp = 8f,
                )
            }
        }
        val dropdownArrow = TextView(activity).apply {
            text = "▾"
            textSize = 13f
            setTextColor(TerminalTheme.INK_MUTED)
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(8), dp(10), dp(8))
        }
        nameBox.addView(nameEditText, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        nameBox.addView(dropdownArrow)

        val addProfileButton = Button(activity).apply {
            text = "+"
            textSize = 17f
            minHeight = 0
            minWidth = 0
            setPadding(0, 0, 0, 0)
            contentDescription = activity.getString(R.string.host_profile_add_desc)
            TerminalTheme.styleTacticalButton(this, mono = true)
        }
        val deleteProfileButton = ImageButton(activity).apply {
            setImageResource(R.drawable.ic_delete_outline)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(9), dp(9), dp(9), dp(9))
            contentDescription = activity.getString(R.string.host_profile_delete_desc)
            background = TerminalTheme.borderedBoxBackground(
                activity,
                fillColor = TerminalTheme.SURFACE,
                strokeColor = TerminalTheme.BORDER,
                radiusDp = 8f,
            )
        }
        val nameActionRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(nameBox, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(6)
            })
            addView(addProfileButton, LinearLayout.LayoutParams(dp(38), dp(40)).apply {
                marginEnd = dp(5)
            })
            addView(deleteProfileButton, LinearLayout.LayoutParams(dp(38), dp(40)))
        }
        val profileHeaderContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(nameLabelView)
            addView(nameActionRow)
        }

        val hostInput = ObsidianFormFields.textField(
            context = activity,
            label = activity.getString(R.string.ssh_host),
            value = savedHost,
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI,
            mono = true,
        )
        val portInput = ObsidianFormFields.textField(
            context = activity,
            label = activity.getString(R.string.ssh_port),
            value = savedPort.toString(),
            inputType = InputType.TYPE_CLASS_NUMBER,
            mono = true,
        )
        val userInput = ObsidianFormFields.textField(
            context = activity,
            label = activity.getString(R.string.ssh_user),
            value = savedUser,
            inputType = InputType.TYPE_CLASS_TEXT,
            mono = true,
        )
        lateinit var remoteWeztermInput: ObsidianTextField
        remoteWeztermInput = ObsidianFormFields.textField(
            context = activity,
            label = activity.getString(R.string.mux_remote_wezterm_path),
            value = savedRemoteWezterm,
            placeholder = defaultRemoteWezterm,
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI,
            mono = true,
            helpContentDescription = activity.getString(R.string.mux_remote_wezterm_help_desc),
            onHelpClick = {
                MaterialAlertDialogBuilder(activity)
                    .setTitle(R.string.mux_remote_wezterm_help_title)
                    .setMessage(R.string.mux_remote_wezterm_help_body)
                    .setNeutralButton(R.string.mux_remote_wezterm_use_default) { _, _ ->
                        remoteWeztermInput.input.setText(defaultRemoteWezterm)
                        remoteWeztermInput.errorText.visibility = View.GONE
                    }
                    .setPositiveButton(R.string.gesture_guide_dismiss, null)
                    .show()
            },
        )

        val noKeyLabel = activity.getString(R.string.ssh_key_none_password)
        val availableKeys = SshKeyStore.listKeyNames(activity)
        var selectedKeyName = (
            selectedProfile?.identityKeyName?.ifBlank { null }
                ?: preferences.getString(ProfileStore.PREFERENCE_IDENTITY_KEY, "").orEmpty().ifBlank { null }
                ?: if (selectedProfile == null) availableKeys.singleOrNull() else null
            )?.takeIf { it in availableKeys }
        fun keyOptions(): List<ObsidianPickerOption> =
            listOf(ObsidianPickerOption(id = "", title = noKeyLabel)) +
                SshKeyStore.listKeyNames(activity).map { ObsidianPickerOption(id = it, title = it) }
        lateinit var keyField: ObsidianPickerField
        fun showKeyPicker() {
            ObsidianFormFields.showOptionPickerDialog(
                activity = activity,
                title = activity.getString(R.string.ssh_key_field_label),
                options = keyOptions(),
                selectedId = selectedKeyName.orEmpty(),
                onSelected = { option ->
                    selectedKeyName = option.id.ifBlank { null }
                    keyField.valueView.text = selectedKeyName ?: noKeyLabel
                },
            )
        }
        keyField = ObsidianFormFields.pickerField(
            context = activity,
            label = activity.getString(R.string.ssh_key_field_label),
            value = selectedKeyName ?: noKeyLabel,
            mono = true,
            onClick = { showKeyPicker() },
        )
        fun refreshKeyDropdown(selectName: String?) {
            selectedKeyName = selectName?.ifBlank { null }
            keyField.valueView.text = selectedKeyName ?: noKeyLabel
        }
        fun rememberImportedKey(imported: String) {
            preferences.edit()
                .putString(ProfileStore.PREFERENCE_IDENTITY_KEY, imported)
                .apply()
            refreshKeyDropdown(imported)
        }

        val keyActionsRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, 0)
            addView(
                Button(activity).apply {
                    setText(R.string.ssh_key_import_file)
                    textSize = 12f
                    maxLines = 1
                    minHeight = 0
                    minWidth = 0
                    setPadding(dp(8), 0, dp(8), 0)
                    TerminalTheme.styleTacticalButton(this, mono = false)
                    setOnClickListener {
                        onImportKeyFromFile { imported -> rememberImportedKey(imported) }
                    }
                },
                LinearLayout.LayoutParams(0, dp(36), 1f).apply { marginEnd = dp(5) },
            )
            addView(
                Button(activity).apply {
                    setText(R.string.ssh_key_paste)
                    textSize = 12f
                    maxLines = 1
                    minHeight = 0
                    minWidth = 0
                    setPadding(dp(8), 0, dp(8), 0)
                    TerminalTheme.styleTacticalButton(this, mono = false)
                    setOnClickListener {
                        SshKeyDialogs.showEditorDialog(activity, existingName = null) { imported ->
                            onKeyImported(imported)
                            rememberImportedKey(imported)
                        }
                    }
                },
                LinearLayout.LayoutParams(0, dp(36), 1f).apply { marginStart = dp(5) },
            )
        }

        val keyPane = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = TerminalTheme.borderedBoxBackground(
                activity,
                fillColor = TerminalTheme.CANVAS,
                strokeColor = TerminalTheme.BORDER,
                radiusDp = 10f,
            )
            setPadding(dp(12), dp(10), dp(12), dp(12))
            addView(keyField.container)
            addView(keyActionsRow)
        }

        val muxSegment = TextView(activity).apply {
            text = "MUX"
            textSize = 12f
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }
        val sshSegment = TextView(activity).apply {
            text = "SSH"
            textSize = 12f
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }
        val modeGroup = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            background = TerminalTheme.borderedBoxBackground(
                activity,
                fillColor = TerminalTheme.CANVAS,
                strokeColor = TerminalTheme.BORDER,
                radiusDp = 8f,
            )
            setPadding(dp(3), dp(3), dp(3), dp(3))
            addView(muxSegment, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(sshSegment, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        fun styleModeSegments(useMux: Boolean) {
            if (useMux) {
                muxSegment.background = TerminalTheme.borderedBoxBackground(
                    activity,
                    fillColor = TerminalTheme.ACTIVE_FILL,
                    strokeColor = TerminalTheme.CYAN,
                    radiusDp = 6f,
                )
                muxSegment.setTextColor(TerminalTheme.CYAN)
                sshSegment.background = null
                sshSegment.setTextColor(TerminalTheme.INK_MUTED)
            } else {
                sshSegment.background = TerminalTheme.borderedBoxBackground(
                    activity,
                    fillColor = TerminalTheme.ACTIVE_FILL,
                    strokeColor = TerminalTheme.CYAN,
                    radiusDp = 6f,
                )
                sshSegment.setTextColor(TerminalTheme.CYAN)
                muxSegment.background = null
                muxSegment.setTextColor(TerminalTheme.INK_MUTED)
            }
        }
        styleModeSegments(selectedUseMux)

        val hostPortRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(
                hostInput.container,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 2.9f).apply {
                    marginEnd = dp(8)
                },
            )
            addView(
                portInput.container,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.1f),
            )
        }
        val hudIcon = TextView(activity).apply {
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, dp(8), 0)
        }
        val hudText = TextView(activity).apply {
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(TerminalTheme.INK_PRIMARY)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        val hudToast = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = false
            isFocusable = false
            elevation = dp(8).toFloat()
            setPadding(dp(16), dp(10), dp(18), dp(10))
            visibility = View.GONE
            addView(hudIcon)
            addView(hudText)
        }
        var hideHudRunnable: Runnable? = null
        fun showHudToast(
            message: String,
            accentColor: Int = TerminalTheme.EMERALD,
            icon: String = "✓",
        ) {
            hideHudRunnable?.let { hudToast.removeCallbacks(it) }
            hudToast.animate().cancel()
            hudIcon.text = icon
            hudIcon.setTextColor(accentColor)
            hudText.text = message
            hudToast.background = TerminalTheme.borderedBoxBackground(
                activity,
                fillColor = Color.argb(242, 18, 22, 28),
                strokeColor = accentColor,
                radiusDp = 12f,
            )
            hudToast.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            hudToast.alpha = 0f
            hudToast.scaleX = 0.92f
            hudToast.scaleY = 0.92f
            hudToast.visibility = View.VISIBLE
            hudToast.animate()
                .alpha(1f)
                .scaleX(1f)
                .scaleY(1f)
                .setDuration(150L)
                .start()
            val dismiss = Runnable {
                hudToast.animate()
                    .alpha(0f)
                    .scaleX(0.96f)
                    .scaleY(0.96f)
                    .setDuration(280L)
                    .withEndAction { hudToast.visibility = View.GONE }
                    .start()
            }
            hideHudRunnable = dismiss
            hudToast.postDelayed(dismiss, 1350L)
        }

        val scrollView = ScrollView(activity).apply {
            isVerticalFadingEdgeEnabled = true
            setFadingEdgeLength(dp(20))
            isScrollbarFadingEnabled = false
        }
        val routeSection = RouteSectionView(
            activity = activity,
            onContentExpanded = { sectionRoot ->
                scrollView.post {
                    val targetY = (sectionRoot.bottom - scrollView.height + dp(12)).coerceAtLeast(0)
                    if (targetY > scrollView.scrollY) {
                        scrollView.smoothScrollTo(0, targetY)
                    }
                }
            },
        )
        routeSection.bind(
            editingProfileId = editingProfileId,
            proxyId = selectedProfile?.proxyId.orEmpty(),
            jumpProfileIds = selectedProfile?.jumpProfileIds.orEmpty(),
            allProfiles = profiles,
        )

        remoteWeztermInput.container.visibility = if (selectedUseMux) View.VISIBLE else View.GONE
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(10), dp(20), dp(4))
            addView(
                profileHeaderContainer,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = dp(12) },
            )
            addView(
                modeGroup,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = dp(12) },
            )
            addView(
                hostPortRow,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = dp(8) },
            )
            addView(
                userInput.container,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = dp(8) },
            )
            addView(
                remoteWeztermInput.container,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = dp(10) },
            )
            addView(keyPane)
            addView(
                routeSection.rootView,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(10) },
            )
        }

        fun applyModeUi(useMux: Boolean) {
            selectedUseMux = useMux
            styleModeSegments(useMux)
            remoteWeztermInput.container.visibility = if (useMux) View.VISIBLE else View.GONE
            if (!useMux) {
                remoteWeztermInput.errorText.visibility = View.GONE
            }
        }

        fun setFieldError(errorView: TextView, message: String?) {
            if (message.isNullOrBlank()) {
                errorView.visibility = View.GONE
            } else {
                errorView.text = message
                errorView.visibility = View.VISIBLE
            }
        }

        fun updateProfileActionStates() {
            val canDelete = editingProfileId != null && profiles.any { it.id == editingProfileId }
            deleteProfileButton.isEnabled = canDelete
            deleteProfileButton.imageTintList = ColorStateList.valueOf(
                if (canDelete) TerminalTheme.CRIMSON else TerminalTheme.INK_MUTED,
            )
            deleteProfileButton.alpha = if (canDelete) 1f else 0.35f
            val hasProfiles = profiles.isNotEmpty()
            dropdownArrow.isEnabled = hasProfiles
            dropdownArrow.alpha = if (hasProfiles) 1f else 0.35f
        }
        updateProfileActionStates()

        fun populateFormFromProfile(profile: ConnectionProfile) {
            editingProfileId = profile.id
            nameEditText.setText(profile.name)
            hostInput.input.setText(profile.host)
            setFieldError(hostInput.errorText, null)
            userInput.input.setText(profile.user)
            setFieldError(userInput.errorText, null)
            portInput.input.setText(profile.port.toString())
            setFieldError(portInput.errorText, null)
            remoteWeztermInput.input.setText(profile.remoteWeztermPath.ifBlank { defaultRemoteWezterm })
            setFieldError(remoteWeztermInput.errorText, null)
            applyModeUi(profile.useMux)
            refreshKeyDropdown(profile.identityKeyName)
            routeSection.bind(profile.id, profile.proxyId, profile.jumpProfileIds, profiles)
            ProfileStore.setSelectedId(preferences, profile.id)
            updateProfileActionStates()
        }

        fun enterNewProfileMode(showHint: Boolean) {
            editingProfileId = null
            nameEditText.setText("")
            hostInput.input.setText("")
            portInput.input.setText(ProfileStore.DEFAULT_PORT.toString())
            setFieldError(hostInput.errorText, null)
            setFieldError(userInput.errorText, null)
            setFieldError(portInput.errorText, null)
            setFieldError(remoteWeztermInput.errorText, null)
            if (remoteWeztermInput.input.text.toString().isBlank()) {
                remoteWeztermInput.input.setText(defaultRemoteWezterm)
            }
            applyModeUi(true)
            routeSection.bind(null, "", emptyList(), profiles)
            nameEditText.requestFocus()
            if (showHint) {
                showHudToast(
                    activity.getString(R.string.host_profile_new_mode),
                    accentColor = TerminalTheme.CYAN,
                    icon = "+",
                )
            }
            updateProfileActionStates()
        }

        fun showProfilePicker() {
            if (profiles.isEmpty()) return
            val imm = activity.getSystemService(AppCompatActivity.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.hideSoftInputFromWindow(nameEditText.windowToken, 0)
            nameEditText.clearFocus()
            val popup = ListPopupWindow(activity)
            val adapter = object : BaseAdapter() {
                override fun getCount(): Int = profiles.size
                override fun getItem(position: Int): ConnectionProfile = profiles[position]
                override fun getItemId(position: Int): Long = position.toLong()
                override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                    val profile = getItem(position)
                    val isSelected = profile.id == editingProfileId
                    val row = LinearLayout(activity).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(dp(12), dp(9), dp(12), dp(9))
                        setBackgroundColor(if (isSelected) TerminalTheme.ACTIVE_FILL else Color.TRANSPARENT)
                    }
                    val topLine = LinearLayout(activity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                    }
                    val title = TextView(activity).apply {
                        text = profile.name
                        textSize = 13.5f
                        typeface = Typeface.DEFAULT_BOLD
                        setTextColor(TerminalTheme.INK_PRIMARY)
                        isSingleLine = true
                        ellipsize = TextUtils.TruncateAt.END
                    }
                    val badge = TextView(activity).apply {
                        text = if (profile.useMux) "MUX" else "SSH"
                        textSize = 10f
                        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                        setTextColor(if (profile.useMux) TerminalTheme.CYAN else TerminalTheme.INK_MUTED)
                        setPadding(dp(6), dp(1), dp(6), dp(1))
                        background = TerminalTheme.borderedBoxBackground(
                            activity,
                            fillColor = if (profile.useMux) TerminalTheme.ACTIVE_FILL else TerminalTheme.CANVAS,
                            strokeColor = if (profile.useMux) TerminalTheme.CYAN else TerminalTheme.BORDER,
                            radiusDp = 4f,
                        )
                    }
                    topLine.addView(title, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginEnd = dp(8)
                    })
                    if (profile.proxyId.isNotBlank() || profile.jumpProfileIds.isNotEmpty()) {
                        val routeTags = mutableListOf<String>()
                        if (profile.proxyId.isNotBlank()) {
                            val proxy = ProxyStore.findById(ProxyStore.load(preferences), profile.proxyId)
                            if (proxy != null) {
                                routeTags.add(if (proxy.kind == ProxyKind.SOCKS5) "SOCKS5" else "HTTP")
                            }
                        }
                        if (profile.jumpProfileIds.isNotEmpty()) {
                            routeTags.add(activity.getString(R.string.route_badge_jump, profile.jumpProfileIds.size))
                        }
                        if (routeTags.isNotEmpty()) {
                            val routeBadge = TextView(activity).apply {
                                text = routeTags.joinToString(" · ")
                                textSize = 9.5f
                                typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                                setTextColor(TerminalTheme.INK_MUTED)
                                setPadding(dp(5), dp(1), dp(5), dp(1))
                                background = TerminalTheme.borderedBoxBackground(
                                    activity,
                                    fillColor = TerminalTheme.CANVAS,
                                    strokeColor = TerminalTheme.BORDER,
                                    radiusDp = 4f,
                                )
                            }
                            topLine.addView(
                                routeBadge,
                                LinearLayout.LayoutParams(
                                    ViewGroup.LayoutParams.WRAP_CONTENT,
                                    ViewGroup.LayoutParams.WRAP_CONTENT,
                                ).apply { marginEnd = dp(4) },
                            )
                        }
                    }
                    topLine.addView(badge)
                    val subtitle = TextView(activity).apply {
                        text = "${profile.user}@${profile.host}:${profile.port}"
                        textSize = 11.5f
                        typeface = Typeface.MONOSPACE
                        setTextColor(TerminalTheme.INK_MUTED)
                        isSingleLine = true
                        ellipsize = TextUtils.TruncateAt.END
                        setPadding(0, dp(2), 0, 0)
                    }
                    row.addView(topLine)
                    row.addView(subtitle)
                    return row
                }
            }
            popup.setAdapter(adapter)
            popup.anchorView = nameBox
            popup.width = nameBox.width.takeIf { it > 0 } ?: ViewGroup.LayoutParams.WRAP_CONTENT
            popup.isModal = true
            popup.setBackgroundDrawable(
                TerminalTheme.borderedBoxBackground(
                    activity,
                    fillColor = TerminalTheme.SURFACE,
                    strokeColor = TerminalTheme.BORDER,
                    radiusDp = 10f,
                ),
            )
            popup.setOnItemClickListener { _, _, position, _ ->
                popup.dismiss()
                val chosen = profiles.getOrNull(position) ?: return@setOnItemClickListener
                populateFormFromProfile(chosen)
            }
            popup.show()
        }

        fun currentProfileOrShowErrors(): ConnectionProfile? {
            val result = ProfileStore.validateAndBuild(
                existingId = editingProfileId,
                rawName = nameEditText.text.toString(),
                rawHost = hostInput.input.text.toString(),
                rawUser = userInput.input.text.toString(),
                rawPort = portInput.input.text.toString(),
                rawRemotePath = remoteWeztermInput.input.text.toString(),
                identityKeyName = selectedKeyName.orEmpty(),
                useMux = selectedUseMux,
                proxyId = routeSection.selectedProxyId,
                jumpProfileIds = routeSection.selectedJumpProfileIds.toList(),
            )
            return when (result) {
                is ProfileStore.ValidationResult.Invalid -> {
                    setFieldError(
                        hostInput.errorText,
                        activity.getString(R.string.mux_profile_required).takeIf { result.hostBlank },
                    )
                    setFieldError(
                        userInput.errorText,
                        activity.getString(R.string.mux_profile_required).takeIf { result.userBlank },
                    )
                    setFieldError(
                        portInput.errorText,
                        activity.getString(R.string.ssh_invalid_port).takeIf { result.portInvalid },
                    )
                    setFieldError(remoteWeztermInput.errorText, null)
                    null
                }
                is ProfileStore.ValidationResult.Valid -> {
                    setFieldError(hostInput.errorText, null)
                    setFieldError(userInput.errorText, null)
                    setFieldError(portInput.errorText, null)
                    setFieldError(remoteWeztermInput.errorText, null)
                    result.profile
                }
            }
        }

        fun upsertCurrentProfile(profile: ConnectionProfile): ConnectionProfile {
            val updated = ProfileStore.upsert(profiles, profile)
            profiles.clear()
            profiles.addAll(updated)
            editingProfileId = profile.id
            ProfileStore.persist(preferences, profiles)
            ProfileStore.setSelectedId(preferences, profile.id)
            updateProfileActionStates()
            return profile
        }

        scrollView.addView(content)
        val dialogBody = FrameLayout(activity).apply {
            addView(
                scrollView,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
            addView(
                hudToast,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.CENTER,
                ).apply {
                    marginStart = dp(24)
                    marginEnd = dp(24)
                },
            )
        }
        val saveButton = Button(activity).apply {
            setText(R.string.mux_profile_save)
            textSize = 12.5f
            isAllCaps = false
            maxLines = 1
            minHeight = 0
            minWidth = 0
            setPadding(dp(12), dp(6), dp(12), dp(6))
            TerminalTheme.styleTacticalButton(this, mono = false)
        }
        val cancelButton = TextView(activity).apply {
            setText(android.R.string.cancel)
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(TerminalTheme.INK_MUTED)
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }
        val connectButton = TextView(activity).apply {
            setText(R.string.connect_action)
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(TerminalTheme.INK_ON_ACCENT)
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            setPadding(dp(16), dp(8), dp(16), dp(8))
            background = TerminalTheme.borderedBoxBackground(
                activity,
                fillColor = TerminalTheme.CYAN,
                strokeColor = TerminalTheme.CYAN,
                radiusDp = 8f,
            )
        }
        val footerRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(12))
            addView(saveButton, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(36)))
            addView(View(activity), LinearLayout.LayoutParams(0, 0, 1f))
            addView(cancelButton, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(6)
            })
            addView(connectButton, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        val dialogRoot = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(
                dialogBody,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    0,
                    1f,
                ),
            )
            addView(
                TerminalTheme.hairlineDivider(activity),
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)),
            )
            addView(
                footerRow,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
        val dialog = MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.mux_connection_title)
            .setView(dialogRoot)
            .create()
        dialog.setOnShowListener {
            dropdownArrow.setOnClickListener { showProfilePicker() }
            addProfileButton.setOnClickListener { enterNewProfileMode(showHint = true) }
            deleteProfileButton.setOnClickListener deleteClick@{
                val activeId = editingProfileId ?: return@deleteClick
                val target = profiles.firstOrNull { it.id == activeId } ?: return@deleteClick
                val confirmDialog = MaterialAlertDialogBuilder(activity)
                    .setTitle(R.string.host_profile_delete_title)
                    .setMessage(activity.getString(R.string.host_profile_delete_message, target.name))
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(R.string.ssh_key_delete_action) { _, _ ->
                        val deleteResult = ProfileStore.delete(profiles, activeId)
                        val (cleanedProfiles, _) = ProfileStore.removeJumpReference(
                            deleteResult.profiles,
                            activeId,
                        )
                        profiles.clear()
                        profiles.addAll(cleanedProfiles)
                        ProfileStore.persist(preferences, profiles)
                        val next = deleteResult.nextSelected
                        if (next != null) {
                            populateFormFromProfile(next)
                        } else {
                            ProfileStore.setSelectedId(preferences, null)
                            enterNewProfileMode(showHint = false)
                        }
                        showHudToast(activity.getString(R.string.host_profile_deleted, target.name))
                    }
                    .create()
                confirmDialog.setOnShowListener {
                    confirmDialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setTextColor(TerminalTheme.CRIMSON)
                }
                confirmDialog.show()
            }
            muxSegment.setOnClickListener { applyModeUi(true) }
            sshSegment.setOnClickListener { applyModeUi(false) }
            cancelButton.setOnClickListener { dialog.dismiss() }
            saveButton.setOnClickListener saveClick@{
                val profile = currentProfileOrShowErrors() ?: return@saveClick
                upsertCurrentProfile(profile)
                if (nameEditText.text.toString().isBlank()) {
                    nameEditText.setText(profile.name)
                }
                showHudToast(activity.getString(R.string.mux_profile_saved, profile.name))
            }
            connectButton.setOnClickListener attachClick@{
                val profile = currentProfileOrShowErrors() ?: return@attachClick
                upsertCurrentProfile(profile)
                if (onConnect(profile)) {
                    dialog.dismiss()
                }
            }
        }
        dialog.show()
    }
}
