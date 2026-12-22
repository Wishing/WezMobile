package com.wishing.wezmobile

import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.slider.Slider
import com.google.android.material.divider.MaterialDivider
import com.google.android.material.textview.MaterialTextView

class SettingsActivity : AppCompatActivity() {
    private lateinit var languageButton: MaterialButton
    private var sshKeysListContainer: LinearLayout? = null
    private var clearKnownHostsButton: android.widget.Button? = null
    private var knownHostsSummaryText: MaterialTextView? = null
    private var updateBadgeText: MaterialTextView? = null
    private var updateStatusText: MaterialTextView? = null
    private var installUpdateButton: MaterialButton? = null
    private var keepAliveStatusText: MaterialTextView? = null
    private var keepAliveActionButton: MaterialButton? = null
    private var proxiesSummaryText: MaterialTextView? = null

    private val importKeyLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        SshKeyStore.importFromUri(this, uri)
            .onSuccess { refreshSshStatus() }
            .onFailure { error ->
                MaterialAlertDialogBuilder(this)
                    .setTitle(R.string.ssh_key_import_failed_title)
                    .setMessage(error.message ?: getString(R.string.ssh_key_unknown_error))
                    .setPositiveButton(android.R.string.ok, null)
                    .show()
            }
    }

    private fun formatByteSize(bytes: Long): String = when {
        bytes < 1024L -> "$bytes B"
        else -> String.format(java.util.Locale.US, "%.1f KB", bytes / 1024.0)
    }

    private fun refreshSshStatus() {
        val listContainer = sshKeysListContainer
        if (listContainer != null) {
            listContainer.removeAllViews()
            val infos = SshKeyStore.listKeyInfos(this)
            if (infos.isEmpty()) {
                listContainer.addView(
                    MaterialTextView(this).apply {
                        setText(R.string.settings_ssh_keys_none)
                        textSize = 12.5f
                        setTextColor(TerminalTheme.INK_MUTED)
                        setPadding(0, dp(2), 0, dp(4))
                    },
                )
            } else {
                infos.forEachIndexed { index, info ->
                    val row = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        background = TerminalTheme.borderedBoxBackground(
                            this@SettingsActivity,
                            fillColor = TerminalTheme.CANVAS,
                            strokeColor = TerminalTheme.BORDER,
                            radiusDp = 8f,
                        )
                        setPadding(dp(12), dp(10), dp(10), dp(10))
                    }
                    val metaColumn = LinearLayout(this).apply {
                        orientation = LinearLayout.VERTICAL
                        setOnClickListener { showKeyEditorDialog(info.name) }
                        addView(
                            MaterialTextView(this@SettingsActivity).apply {
                                text = info.name
                                textSize = 13.5f
                                typeface = android.graphics.Typeface.create(
                                    android.graphics.Typeface.MONOSPACE,
                                    android.graphics.Typeface.BOLD,
                                )
                                setTextColor(TerminalTheme.INK_PRIMARY)
                                isSingleLine = true
                                ellipsize = android.text.TextUtils.TruncateAt.END
                            },
                        )
                        addView(
                            MaterialTextView(this@SettingsActivity).apply {
                                text = getString(
                                    R.string.ssh_key_meta_format,
                                    info.formatLabel,
                                    formatByteSize(info.sizeBytes),
                                )
                                textSize = 11.5f
                                setTextColor(TerminalTheme.INK_MUTED)
                                setPadding(0, dp(2), 0, 0)
                            },
                        )
                    }
                    val editButton = android.widget.Button(this).apply {
                        setText(R.string.ssh_key_edit_action)
                        textSize = 11.5f
                        minHeight = 0
                        minWidth = 0
                        setPadding(dp(10), 0, dp(10), 0)
                        TerminalTheme.styleTacticalButton(this, mono = false)
                        setOnClickListener { showKeyEditorDialog(info.name) }
                    }
                    val deleteButton = android.widget.ImageButton(this).apply {
                        setImageResource(R.drawable.ic_delete_outline)
                        imageTintList = android.content.res.ColorStateList.valueOf(TerminalTheme.CRIMSON)
                        scaleType = android.widget.ImageView.ScaleType.CENTER_INSIDE
                        setPadding(dp(7), dp(7), dp(7), dp(7))
                        contentDescription = getString(R.string.ssh_key_delete_action)
                        background = TerminalTheme.borderedBoxBackground(
                            this@SettingsActivity,
                            fillColor = TerminalTheme.SURFACE,
                            strokeColor = TerminalTheme.BORDER,
                            radiusDp = 8f,
                        )
                        setOnClickListener { showDeleteKeyConfirmation(info.name) }
                    }
                    row.addView(
                        metaColumn,
                        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                            marginEnd = dp(8)
                        },
                    )
                    row.addView(
                        editButton,
                        LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(32)).apply {
                            marginEnd = dp(6)
                        },
                    )
                    row.addView(
                        deleteButton,
                        LinearLayout.LayoutParams(dp(32), dp(32)),
                    )
                    listContainer.addView(
                        row,
                        LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                        ).apply {
                            if (index < infos.lastIndex) bottomMargin = dp(8)
                        },
                    )
                }
            }
        }
        val hostsCount = SshKeyStore.knownHostsEntryCount(this)
        knownHostsSummaryText?.text = getString(R.string.settings_known_hosts_count, hostsCount)
        clearKnownHostsButton?.let { btn ->
            btn.isEnabled = hostsCount > 0
            btn.alpha = if (hostsCount > 0) 1f else 0.35f
        }
    }

    private fun showKeyEditorDialog(existingName: String? = null) {
        SshKeyDialogs.showEditorDialog(this, existingName) {
            refreshSshStatus()
        }
    }

    private fun showDeleteKeyConfirmation(keyName: String) {
        SshKeyDialogs.showDeleteConfirmation(this, keyName) {
            refreshSshStatus()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
        )

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(TerminalTheme.CANVAS)
        }
        root.addView(
            buildHeaderBar(),
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        root.addView(TerminalTheme.hairlineDivider(this))

        val scroll = ScrollView(this).apply {
            isFillViewport = true
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(20), dp(20), dp(32))
        }
        addLanguageSection(content)
        addTerminalZoomSection(content)
        addSshKeysSection(content)
        addProxiesSection(content)
        addKeepAliveSection(content)
        addUpdatesSection(content)
        addDeveloperSection(content)

        scroll.addView(
            content,
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        root.addView(
            scroll,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f,
            ),
        )

        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val safe = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or
                    WindowInsetsCompat.Type.displayCutout(),
            )
            view.setPadding(safe.left, safe.top, safe.right, safe.bottom)
            insets
        }
        setContentView(root)
        ViewCompat.requestApplyInsets(root)
        updateLanguageButton()
    }

    private fun buildHeaderBar(): LinearLayout {
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(TerminalTheme.CANVAS)
            setPadding(dp(12), dp(8), dp(16), dp(8))
        }
        header.addView(
            MaterialButton(this).apply {
                text = getString(R.string.settings_back)
                contentDescription = getString(R.string.settings_back_description)
                textSize = 15f
                minWidth = 0
                minHeight = 0
                setPadding(0, 0, 0, 0)
                TerminalTheme.styleTacticalButton(this, radiusDp = 8f)
                setOnClickListener { finish() }
            },
            LinearLayout.LayoutParams(dp(40), dp(36)).apply { marginEnd = dp(12) },
        )
        header.addView(
            MaterialTextView(this).apply {
                text = getString(R.string.settings_title)
                textSize = 18f
                typeface = android.graphics.Typeface.create(
                    android.graphics.Typeface.MONOSPACE,
                    android.graphics.Typeface.BOLD,
                )
                setTextColor(TerminalTheme.INK_PRIMARY)
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        return header
    }

    private fun addLanguageSection(content: LinearLayout) {
        content.addView(
            sectionTitle(R.string.settings_language_title).apply {
                setPadding(0, 0, 0, dp(10))
            },
        )
        val languageCard = MaterialCardView(this).also {
            TerminalTheme.styleObsidianCard(this, it)
        }
        val languageContent = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            addView(
                MaterialTextView(this@SettingsActivity).apply {
                    setText(R.string.settings_language_summary)
                    textSize = 13f
                    setTextColor(TerminalTheme.INK_MUTED)
                    setPadding(0, 0, 0, dp(10))
                },
            )
            languageButton = MaterialButton(
                this@SettingsActivity,
                null,
                com.google.android.material.R.attr.materialButtonOutlinedStyle,
            ).apply {
                isAllCaps = false
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                setTextColor(TerminalTheme.INK_PRIMARY)
                setOnClickListener { showLanguageDialog() }
            }
            addView(
                languageButton,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
        languageCard.addView(languageContent)
        content.addView(
            languageCard,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )

    }

    private fun addTerminalZoomSection(content: LinearLayout) {
        content.addView(
            sectionTitle(R.string.settings_terminal_zoom_title).apply {
                setPadding(0, dp(22), 0, dp(10))
            },
        )
        val zoomCard = MaterialCardView(this).also {
            TerminalTheme.styleObsidianCard(this, it)
        }
        val zoomContent = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            addView(
                MaterialTextView(this@SettingsActivity).apply {
                    setText(R.string.settings_terminal_zoom_summary)
                    textSize = 13f
                    setTextColor(TerminalTheme.INK_MUTED)
                    setPadding(0, 0, 0, dp(10))
                },
            )
        }

        val zoomPreview = TerminalGridPreviewView(this).apply {
            zoomPercent = TerminalZoom.load(this@SettingsActivity)
        }
        val zoomGridLabel = MaterialTextView(this).apply {
            textSize = 12f
            typeface = android.graphics.Typeface.MONOSPACE
            setTextColor(TerminalTheme.CYAN)
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(4))
        }
        fun updateZoomGridLabel() {
            val (columns, rows) = zoomPreview.gridDimensions()
            zoomGridLabel.text = getString(
                R.string.settings_terminal_zoom_grid,
                columns,
                rows,
                zoomPreview.zoomPercent,
            )
        }
        zoomPreview.onGridChanged = { _, _ -> updateZoomGridLabel() }
        zoomContent.addView(
            MaterialCardView(this).apply {
                setCardBackgroundColor(TerminalTheme.OLED_BLACK)
                strokeColor = TerminalTheme.BORDER
                strokeWidth = dp(1)
                radius = dp(8).toFloat()
                cardElevation = 0f
                addView(
                    zoomPreview,
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        dp(170),
                    ),
                )
            },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        zoomContent.addView(zoomGridLabel)
        zoomContent.addView(
            Slider(this).apply {
                valueFrom = TerminalZoom.MIN_PERCENT.toFloat()
                valueTo = TerminalZoom.MAX_PERCENT.toFloat()
                stepSize = TerminalZoom.STEP_PERCENT.toFloat()
                value = zoomPreview.zoomPercent.toFloat()
                addOnChangeListener { _, value, fromUser ->
                    if (!fromUser) return@addOnChangeListener
                    val percent = value.toInt()
                    zoomPreview.zoomPercent = percent
                    TerminalZoom.save(this@SettingsActivity, percent)
                    updateZoomGridLabel()
                }
            },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        zoomContent.addView(
            TerminalTheme.hairlineDivider(this).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    dp(1),
                ).apply {
                    topMargin = dp(8)
                    bottomMargin = dp(10)
                }
            },
        )
        zoomContent.addView(
            MaterialButton(
                this,
                null,
                com.google.android.material.R.attr.materialButtonOutlinedStyle,
            ).apply {
                setText(R.string.gesture_guide_title)
                isAllCaps = false
                setOnClickListener { showGestureGuideOverlay() }
            },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        zoomCard.addView(zoomContent)
        content.addView(
            zoomCard,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )

    }

    private fun addSshKeysSection(content: LinearLayout) {
        content.addView(
            sectionTitle(R.string.settings_ssh_keys_title).apply {
                setPadding(0, dp(22), 0, dp(10))
            },
        )
        val sshCard = MaterialCardView(this).also {
            TerminalTheme.styleObsidianCard(this, it)
        }
        val sshContent = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        val listContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, dp(10))
        }
        sshKeysListContainer = listContainer
        sshContent.addView(listContainer)
        val keyButtonsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(
                android.widget.Button(this@SettingsActivity).apply {
                    setText(R.string.ssh_key_import_file)
                    textSize = 12f
                    maxLines = 1
                    minHeight = 0
                    minWidth = 0
                    setPadding(dp(8), 0, dp(8), 0)
                    TerminalTheme.styleTacticalButton(this, mono = false)
                    setOnClickListener { importKeyLauncher.launch(arrayOf("*/*")) }
                },
                LinearLayout.LayoutParams(0, dp(38), 1f).apply { marginEnd = dp(5) },
            )
            addView(
                android.widget.Button(this@SettingsActivity).apply {
                    setText(R.string.ssh_key_paste)
                    textSize = 12f
                    maxLines = 1
                    minHeight = 0
                    minWidth = 0
                    setPadding(dp(8), 0, dp(8), 0)
                    TerminalTheme.styleTacticalButton(this, mono = false)
                    setOnClickListener { showKeyEditorDialog(existingName = null) }
                },
                LinearLayout.LayoutParams(0, dp(38), 1f).apply { marginStart = dp(5) },
            )
        }
        sshContent.addView(keyButtonsRow)
        sshContent.addView(
            TerminalTheme.hairlineDivider(this).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    dp(1),
                ).apply {
                    topMargin = dp(12)
                    bottomMargin = dp(10)
                }
            },
        )
        knownHostsSummaryText = MaterialTextView(this).apply {
            textSize = 12.5f
            typeface = android.graphics.Typeface.MONOSPACE
            setTextColor(TerminalTheme.INK_MUTED)
        }
        clearKnownHostsButton = android.widget.Button(this).apply {
            setText(R.string.settings_clear_known_hosts_short)
            textSize = 12f
            minHeight = 0
            minWidth = 0
            setPadding(dp(12), 0, dp(12), 0)
            TerminalTheme.styleTacticalButton(
                this,
                fillColor = TerminalTheme.SURFACE,
                strokeColor = TerminalTheme.BORDER,
                pressedColor = TerminalTheme.CRIMSON_TINT,
                textColor = TerminalTheme.CRIMSON,
                radiusDp = 6f,
                mono = false,
            )
            setOnClickListener {
                val confirmDialog = MaterialAlertDialogBuilder(this@SettingsActivity)
                    .setTitle(R.string.settings_clear_known_hosts_title)
                    .setMessage(R.string.settings_clear_known_hosts_message)
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(R.string.settings_clear_action) { _, _ ->
                        SshKeyStore.clearKnownHosts(this@SettingsActivity)
                        refreshSshStatus()
                    }
                    .create()
                confirmDialog.setOnShowListener {
                    confirmDialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE)
                        ?.setTextColor(TerminalTheme.CRIMSON)
                }
                confirmDialog.show()
            }
        }
        sshContent.addView(
            LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(
                    knownHostsSummaryText,
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginEnd = dp(8)
                    },
                )
                addView(
                    clearKnownHostsButton,
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(32)),
                )
            },
        )
        sshCard.addView(sshContent)
        content.addView(
            sshCard,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        refreshSshStatus()

    }

    private fun addKeepAliveSection(content: LinearLayout) {
        content.addView(
            sectionTitle(R.string.settings_keepalive_title).apply {
                setPadding(0, dp(22), 0, dp(10))
            },
        )
        val card = MaterialCardView(this).also {
            TerminalTheme.styleObsidianCard(this, it)
        }
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            addView(
                MaterialTextView(this@SettingsActivity).apply {
                    setText(R.string.settings_keepalive_summary)
                    textSize = 13f
                    setTextColor(TerminalTheme.INK_MUTED)
                    setPadding(0, 0, 0, dp(8))
                },
            )
            keepAliveStatusText = MaterialTextView(this@SettingsActivity).apply {
                textSize = 12.5f
                typeface = android.graphics.Typeface.create(
                    android.graphics.Typeface.MONOSPACE,
                    android.graphics.Typeface.BOLD,
                )
                setPadding(0, 0, 0, dp(10))
            }
            addView(keepAliveStatusText)
            keepAliveActionButton = MaterialButton(
                this@SettingsActivity,
                null,
                com.google.android.material.R.attr.materialButtonOutlinedStyle,
            ).apply {
                isAllCaps = false
                setOnClickListener {
                    BatteryOptimizationHelper.requestIgnoreBatteryOptimizations(this@SettingsActivity)
                }
            }
            addView(
                keepAliveActionButton,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
        card.addView(body)
        content.addView(
            card,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        refreshKeepAliveStatus()
    }

    private fun refreshKeepAliveStatus() {
        val unrestricted = BatteryOptimizationHelper.isIgnoringBatteryOptimizations(this)
        keepAliveStatusText?.apply {
            setText(
                if (unrestricted) {
                    R.string.settings_keepalive_status_unrestricted
                } else {
                    R.string.settings_keepalive_status_restricted
                },
            )
            setTextColor(if (unrestricted) TerminalTheme.CYAN else TerminalTheme.CRIMSON)
        }
        keepAliveActionButton?.setText(
            if (unrestricted) {
                R.string.settings_keepalive_manage_action
            } else {
                R.string.settings_keepalive_enable_action
            },
        )
    }

    private fun addUpdatesSection(content: LinearLayout) {
        content.addView(
            sectionTitle(R.string.settings_updates_title).apply {
                setPadding(0, dp(22), 0, dp(10))
            },
        )
        val updatesCard = MaterialCardView(this).also {
            TerminalTheme.styleObsidianCard(this, it)
        }
        val updatesContent = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(16), dp(18), dp(16))
            val headerRow = LinearLayout(this@SettingsActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(
                    MaterialTextView(this@SettingsActivity).apply {
                        text = getString(R.string.settings_version, appVersionName())
                        textSize = 16f
                        setTypeface(typeface, android.graphics.Typeface.BOLD)
                    },
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
                )
                updateBadgeText = MaterialTextView(this@SettingsActivity).apply {
                    setText(R.string.settings_updates_ready_badge)
                    textSize = 11f
                    typeface = android.graphics.Typeface.create(
                        android.graphics.Typeface.MONOSPACE,
                        android.graphics.Typeface.BOLD,
                    )
                    setTextColor(TerminalTheme.CYAN)
                    background = TerminalTheme.pillBadgeBackground(this@SettingsActivity)
                    setPadding(dp(8), dp(2), dp(8), dp(2))
                    visibility = View.GONE
                }
                addView(updateBadgeText)
            }
            addView(headerRow)
            updateStatusText = MaterialTextView(this@SettingsActivity).apply {
                textSize = 13f
                alpha = 0.72f
                setPadding(0, dp(6), 0, dp(12))
            }
            addView(updateStatusText)
            val actionsRow = LinearLayout(this@SettingsActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                installUpdateButton = MaterialButton(this@SettingsActivity).apply {
                    isAllCaps = false
                    visibility = View.GONE
                    setOnClickListener { AppUpdater.installDownloadedUpdate(this@SettingsActivity) }
                }
                addView(
                    installUpdateButton,
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginEnd = dp(8)
                    },
                )
                addView(
                    MaterialButton(
                        this@SettingsActivity,
                        null,
                        com.google.android.material.R.attr.materialButtonOutlinedStyle,
                    ).apply {
                        setText(R.string.settings_check_updates)
                        isAllCaps = false
                        setOnClickListener {
                            AppUpdater.checkForUpdate(this@SettingsActivity, manual = true) {
                                refreshUpdateStatus()
                            }
                        }
                    },
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
                )
            }
            addView(actionsRow)
        }
        updatesCard.addView(updatesContent)
        content.addView(
            updatesCard,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        refreshUpdateStatus()

    }

    private fun addDeveloperSection(content: LinearLayout) {
        content.addView(
            sectionTitle(R.string.settings_developer_title).apply {
                setPadding(0, dp(28), 0, dp(10))
            },
        )
        val developerCard = MaterialCardView(this).also {
            TerminalTheme.styleObsidianCard(this, it)
        }
        val developerContent = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(14))
            addView(
                MaterialTextView(this@SettingsActivity).apply {
                    text = getString(R.string.settings_developer_name)
                    textSize = 18f
                    typeface = android.graphics.Typeface.create(
                        android.graphics.Typeface.MONOSPACE,
                        android.graphics.Typeface.BOLD,
                    )
                    setTextColor(TerminalTheme.INK_PRIMARY)
                },
            )
            addView(
                MaterialTextView(this@SettingsActivity).apply {
                    setText(R.string.settings_developer_url)
                    textSize = 13f
                    setTextColor(resolveThemeColor(androidx.appcompat.R.attr.colorPrimary))
                    setPadding(0, dp(2), 0, 0)
                    setOnClickListener {
                        startActivity(
                            Intent(
                                Intent.ACTION_VIEW,
                                Uri.parse(getString(R.string.settings_developer_url)),
                            ),
                        )
                    }
                },
            )
            addView(
                MaterialTextView(this@SettingsActivity).apply {
                    setText(R.string.settings_developer_description)
                    textSize = 14f
                    alpha = 0.78f
                    setPadding(0, dp(8), 0, dp(8))
                },
            )
            addView(
                MaterialButton(this@SettingsActivity).apply {
                    setText(R.string.settings_open_source)
                    isAllCaps = false
                    gravity = Gravity.START or Gravity.CENTER_VERTICAL
                    setOnClickListener { openProjectSource() }
                },
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
        developerCard.addView(developerContent)
        content.addView(
            developerCard,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
    }


    private fun addProxiesSection(parent: LinearLayout) {
        parent.addView(sectionTitle(R.string.settings_proxies_section))
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = TerminalTheme.borderedBoxBackground(
                this@SettingsActivity,
                fillColor = TerminalTheme.SURFACE,
                strokeColor = TerminalTheme.BORDER,
                radiusDp = 12f,
            )
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        val summary = MaterialTextView(this).apply {
            textSize = 12.5f
            setTextColor(TerminalTheme.INK_MUTED)
            setPadding(0, 0, 0, dp(10))
        }
        proxiesSummaryText = summary
        val manageButton = MaterialButton(
            this,
            null,
            com.google.android.material.R.attr.materialButtonOutlinedStyle,
        ).apply {
            setText(R.string.proxy_manage_action)
            setOnClickListener {
                ProxyManageDialog.showListDialog(this@SettingsActivity) {
                    refreshProxiesStatus()
                }
            }
        }
        card.addView(summary)
        card.addView(
            manageButton,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        parent.addView(
            card,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(18) },
        )
        refreshProxiesStatus()
    }

    private fun refreshProxiesStatus() {
        val count = ProxyStore.load(ProfileStore.preferences(this)).size
        proxiesSummaryText?.text = if (count == 0) {
            getString(R.string.settings_proxies_summary_empty)
        } else {
            getString(R.string.settings_proxies_summary_count, count)
        }
    }

    override fun onResume() {
        super.onResume()
        if (::languageButton.isInitialized) updateLanguageButton()
        AppUpdater.resumePendingInstall(this)
        refreshProxiesStatus()
        refreshKeepAliveStatus()
        refreshUpdateStatus()
    }

    private fun refreshUpdateStatus() {
        val downloaded = AppUpdater.getDownloadedUpdate(this)
        if (downloaded != null) {
            val sizeMb = downloaded.sizeBytes / (1024.0 * 1024.0)
            updateBadgeText?.visibility = View.VISIBLE
            updateStatusText?.text = getString(
                R.string.settings_updates_downloaded_summary,
                downloaded.tagName,
                sizeMb,
            )
            updateStatusText?.setTextColor(TerminalTheme.EMERALD)
            updateStatusText?.alpha = 1f
            installUpdateButton?.text = getString(
                R.string.settings_updates_install_action,
                downloaded.tagName,
            )
            installUpdateButton?.visibility = View.VISIBLE
        } else {
            updateBadgeText?.visibility = View.GONE
            updateStatusText?.setText(R.string.settings_updates_idle_summary)
            updateStatusText?.setTextColor(TerminalTheme.INK_MUTED)
            updateStatusText?.alpha = 1f
            installUpdateButton?.visibility = View.GONE
        }
    }

    private fun showLanguageDialog() {
        val languages = AppLanguage.entries
        val labels = languages.map(::languageLabel).toTypedArray()
        val selected = currentLanguage()
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.settings_language_title)
            .setSingleChoiceItems(labels, languages.indexOf(selected)) { dialog, which ->
                val language = languages[which]
                dialog.dismiss()
                window.decorView.post {
                    AppCompatDelegate.setApplicationLocales(
                        if (language == AppLanguage.SYSTEM) {
                            LocaleListCompat.getEmptyLocaleList()
                        } else {
                            LocaleListCompat.forLanguageTags(language.languageTag)
                        },
                    )
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun updateLanguageButton() {
        languageButton.text = languageLabel(currentLanguage())
    }

    private fun currentLanguage(): AppLanguage =
        AppLanguage.fromLanguageTags(
            AppCompatDelegate.getApplicationLocales().toLanguageTags(),
        )

    private fun languageLabel(language: AppLanguage): String =
        getString(
            when (language) {
                AppLanguage.SYSTEM -> R.string.settings_language_system
                AppLanguage.ENGLISH -> R.string.settings_language_english
                AppLanguage.SIMPLIFIED_CHINESE -> R.string.settings_language_simplified_chinese
            },
        )

    private fun sectionTitle(textResource: Int): TextView =
        MaterialTextView(this).apply {
            setText(textResource)
            isAllCaps = true
            textSize = 11f
            letterSpacing = 0.10f
            typeface = android.graphics.Typeface.create(
                android.graphics.Typeface.MONOSPACE,
                android.graphics.Typeface.BOLD,
            )
            setTextColor(TerminalTheme.CYAN)
        }

    private fun showGestureGuideOverlay() {
        val host = findViewById<ViewGroup>(android.R.id.content) ?: return
        val existingTag = "gesture_guide_overlay"
        if (host.findViewWithTag<View>(existingTag) != null) return
        var overlayRef: GestureHintOverlay? = null
        val overlay = GestureHintOverlay(this) {
            overlayRef?.let(host::removeView)
        }.apply {
            tag = existingTag
        }
        overlayRef = overlay
        host.addView(
            overlay,
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
    }

    private fun openProjectSource() {
        startActivity(
            Intent(Intent.ACTION_VIEW, Uri.parse(getString(R.string.settings_project_url))),
        )
    }

    @Suppress("DEPRECATION")
    private fun appVersionName(): String =
        packageManager.getPackageInfo(packageName, 0).versionName ?: "—"

    private fun resolveThemeColor(attribute: Int): Int {
        val value = android.util.TypedValue()
        return if (theme.resolveAttribute(attribute, value, true)) value.data else Color.BLACK
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()
}
