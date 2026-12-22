package com.wishing.wezmobile

import android.graphics.Typeface
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/**
 * Collapsible Tactical Obsidian routing section for [ConnectionDialog]:
 * selects a reusable proxy preset and an ordered chain of profile-referenced SSH jump hosts.
 */
internal class RouteSectionView(
    private val activity: AppCompatActivity,
    private val onProxiesChanged: () -> Unit = {},
) {
    private val density = activity.resources.displayMetrics.density
    private fun dp(value: Int): Int = (value * density).toInt()

    var selectedProxyId: String = ""
        private set
    val selectedJumpProfileIds: MutableList<String> = mutableListOf()

    private var editingProfileId: String? = null
    private var allProfiles: List<ConnectionProfile> = emptyList()
    private var proxies: List<ProxyProfile> = emptyList()
    private var expanded: Boolean = false

    private val directLabel = activity.getString(R.string.proxy_none_direct)
    private val summaryBadge = TextView(activity).apply {
        textSize = 10.5f
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        setPadding(dp(6), dp(2), dp(6), dp(2))
    }
    private val chevron = TextView(activity).apply {
        textSize = 13f
        setTextColor(TerminalTheme.INK_MUTED)
        setPadding(dp(6), 0, 0, 0)
    }
    private val previewBanner = TextView(activity).apply {
        textSize = 11f
        typeface = Typeface.MONOSPACE
        setTextColor(TerminalTheme.CYAN)
        setPadding(dp(8), dp(6), dp(8), dp(6))
        background = TerminalTheme.borderedBoxBackground(
            activity,
            fillColor = TerminalTheme.ACTIVE_FILL,
            strokeColor = TerminalTheme.BORDER,
            radiusDp = 6f,
        )
        visibility = View.GONE
    }
    private val proxyField = ObsidianFormFields.dropdownField(
        context = activity,
        label = activity.getString(R.string.route_proxy_label),
        items = listOf(directLabel),
        value = directLabel,
        editable = false,
        inputType = InputType.TYPE_NULL,
        mono = false,
    )
    private val jumpListContainer = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
    }
    private val addJumpButton = Button(activity).apply {
        setText(R.string.route_jump_add)
        textSize = 12f
        minHeight = 0
        minWidth = 0
        setPadding(dp(10), dp(4), dp(10), dp(4))
        TerminalTheme.styleTacticalButton(this, mono = false)
    }
    private val bodyContainer = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(0, dp(10), 0, 0)
    }

    val rootView: LinearLayout = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        background = TerminalTheme.borderedBoxBackground(
            activity,
            fillColor = TerminalTheme.CANVAS,
            strokeColor = TerminalTheme.BORDER,
            radiusDp = 10f,
        )
        setPadding(dp(12), dp(10), dp(12), dp(10))
    }

    init {
        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(
                TextView(activity).apply {
                    setText(R.string.route_section_title)
                    textSize = 12f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(TerminalTheme.INK_PRIMARY)
                },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
            )
            addView(summaryBadge)
            addView(chevron)
            setOnClickListener {
                expanded = !expanded
                applyExpandedState()
            }
        }

        val manageProxyButton = Button(activity).apply {
            setText(R.string.proxy_manage_action)
            textSize = 11.5f
            maxLines = 1
            minHeight = 0
            minWidth = 0
            setPadding(dp(10), 0, dp(10), 0)
            TerminalTheme.styleTacticalButton(this, mono = false)
            setOnClickListener {
                ProxyManageDialog.showListDialog(activity) {
                    refreshProxies(allProfiles)
                    onProxiesChanged()
                }
            }
        }
        val proxyRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
            addView(proxyField.container, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(6)
            })
            addView(manageProxyButton, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(38)))
        }

        val jumpLabel = TextView(activity).apply {
            setText(R.string.route_jump_label)
            textSize = 11f
            setTextColor(TerminalTheme.INK_MUTED)
            setPadding(dp(2), dp(10), 0, dp(4))
        }

        proxyField.input.setOnItemClickListener { _, _, position, _ ->
            selectedProxyId = if (position == 0) "" else proxies.getOrNull(position - 1)?.id.orEmpty()
            updateSummaryAndPreview()
        }
        addJumpButton.setOnClickListener { showJumpPicker() }

        bodyContainer.addView(
            previewBanner,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(8)
            },
        )
        bodyContainer.addView(proxyRow)
        bodyContainer.addView(jumpLabel)
        bodyContainer.addView(jumpListContainer)
        bodyContainer.addView(
            addJumpButton,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(36)).apply {
                topMargin = dp(6)
            },
        )

        rootView.addView(header)
        rootView.addView(bodyContainer)
        applyExpandedState()
    }

    fun bind(
        editingProfileId: String?,
        proxyId: String,
        jumpProfileIds: List<String>,
        allProfiles: List<ConnectionProfile>,
    ) {
        this.editingProfileId = editingProfileId
        this.allProfiles = allProfiles
        this.selectedProxyId = proxyId
        this.selectedJumpProfileIds.clear()
        this.selectedJumpProfileIds.addAll(jumpProfileIds)
        this.expanded = proxyId.isNotBlank() || jumpProfileIds.isNotEmpty()
        refreshProxies(allProfiles)
        rebuildJumpRows()
        applyExpandedState()
    }

    fun refreshProxies(allProfiles: List<ConnectionProfile>) {
        this.allProfiles = allProfiles
        proxies = ProxyStore.load(ProfileStore.preferences(activity))
        if (selectedProxyId.isNotBlank() && proxies.none { it.id == selectedProxyId }) {
            selectedProxyId = ""
        }
        val labels = listOf(directLabel) + proxies.map { proxy ->
            val kindTag = if (proxy.kind == ProxyKind.SOCKS5) "SOCKS5" else "HTTP"
            "${proxy.name} [$kindTag]"
        }
        proxyField.input.setAdapter(
            ArrayAdapter(activity, android.R.layout.simple_dropdown_item_1line, labels),
        )
        val selectedIndex = proxies.indexOfFirst { it.id == selectedProxyId }
        proxyField.input.setText(if (selectedIndex >= 0) labels[selectedIndex + 1] else directLabel, false)
        updateSummaryAndPreview()
    }

    private fun applyExpandedState() {
        bodyContainer.visibility = if (expanded) View.VISIBLE else View.GONE
        chevron.text = if (expanded) "▾" else "▸"
    }

    private fun updateSummaryAndPreview() {
        val activeProxy = ProxyStore.findById(proxies, selectedProxyId)
        val jumpCount = selectedJumpProfileIds.size
        val summaryParts = mutableListOf<String>()
        if (activeProxy != null) {
            summaryParts.add(if (activeProxy.kind == ProxyKind.SOCKS5) "SOCKS5" else "HTTP")
        }
        if (jumpCount > 0) {
            summaryParts.add(activity.getString(R.string.route_badge_jump, jumpCount))
        }
        if (summaryParts.isEmpty()) {
            summaryBadge.setText(R.string.route_summary_direct)
            summaryBadge.setTextColor(TerminalTheme.INK_MUTED)
            summaryBadge.background = TerminalTheme.borderedBoxBackground(
                activity, TerminalTheme.SURFACE, TerminalTheme.BORDER, 4f,
            )
            previewBanner.visibility = View.GONE
        } else {
            summaryBadge.text = summaryParts.joinToString(" · ")
            summaryBadge.setTextColor(TerminalTheme.CYAN)
            summaryBadge.background = TerminalTheme.borderedBoxBackground(
                activity, TerminalTheme.ACTIVE_FILL, TerminalTheme.CYAN, 4f,
            )
            val profilesById = allProfiles.associateBy { it.id }
            val chain = mutableListOf(activity.getString(R.string.route_preview_local))
            if (activeProxy != null) {
                val kind = if (activeProxy.kind == ProxyKind.SOCKS5) "SOCKS5" else "HTTP"
                chain.add("[$kind]")
            }
            selectedJumpProfileIds.forEach { id ->
                chain.add(profilesById[id]?.name ?: id)
            }
            chain.add(activity.getString(R.string.route_preview_target))
            previewBanner.text = chain.joinToString(" → ")
            previewBanner.visibility = View.VISIBLE
        }
    }

    private fun rebuildJumpRows() {
        jumpListContainer.removeAllViews()
        val profilesById = allProfiles.associateBy { it.id }
        if (selectedJumpProfileIds.isEmpty()) {
            jumpListContainer.addView(
                TextView(activity).apply {
                    setText(R.string.route_jump_empty_hint)
                    textSize = 11.5f
                    setTextColor(TerminalTheme.INK_MUTED)
                    setPadding(dp(2), dp(2), 0, dp(2))
                },
            )
        } else {
            selectedJumpProfileIds.forEachIndexed { index, jumpId ->
                val hop = profilesById[jumpId]
                val row = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = TerminalTheme.borderedBoxBackground(
                        activity, TerminalTheme.SURFACE, TerminalTheme.BORDER, 6f,
                    )
                    setPadding(dp(8), dp(6), dp(6), dp(6))
                }
                val info = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(
                        TextView(activity).apply {
                            text = "#${index + 1} ${hop?.name ?: jumpId}"
                            textSize = 12.5f
                            typeface = Typeface.DEFAULT_BOLD
                            setTextColor(TerminalTheme.INK_PRIMARY)
                            isSingleLine = true
                            ellipsize = TextUtils.TruncateAt.END
                        },
                    )
                    if (hop != null) {
                        addView(
                            TextView(activity).apply {
                                text = "${hop.user}@${hop.host}:${hop.port}"
                                textSize = 10.5f
                                typeface = Typeface.MONOSPACE
                                setTextColor(TerminalTheme.INK_MUTED)
                                isSingleLine = true
                                ellipsize = TextUtils.TruncateAt.END
                            },
                        )
                    }
                }
                fun compactAction(label: String, enabled: Boolean, color: Int, onClick: () -> Unit): TextView =
                    TextView(activity).apply {
                        text = label
                        textSize = 13f
                        typeface = Typeface.DEFAULT_BOLD
                        gravity = Gravity.CENTER
                        setTextColor(color)
                        alpha = if (enabled) 1f else 0.3f
                        isEnabled = enabled
                        setPadding(dp(8), dp(4), dp(8), dp(4))
                        setOnClickListener { onClick() }
                    }

                row.addView(info, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                row.addView(compactAction("↑", index > 0, TerminalTheme.INK_PRIMARY) {
                    val tmp = selectedJumpProfileIds[index - 1]
                    selectedJumpProfileIds[index - 1] = selectedJumpProfileIds[index]
                    selectedJumpProfileIds[index] = tmp
                    rebuildJumpRows()
                })
                row.addView(compactAction("↓", index < selectedJumpProfileIds.lastIndex, TerminalTheme.INK_PRIMARY) {
                    val tmp = selectedJumpProfileIds[index + 1]
                    selectedJumpProfileIds[index + 1] = selectedJumpProfileIds[index]
                    selectedJumpProfileIds[index] = tmp
                    rebuildJumpRows()
                })
                row.addView(compactAction("×", true, TerminalTheme.CRIMSON) {
                    selectedJumpProfileIds.removeAt(index)
                    rebuildJumpRows()
                })
                jumpListContainer.addView(
                    row,
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        bottomMargin = dp(4)
                    },
                )
            }
        }
        addJumpButton.isEnabled = selectedJumpProfileIds.size < TransportResolver.MAX_JUMP_HOPS
        addJumpButton.alpha = if (addJumpButton.isEnabled) 1f else 0.45f
        updateSummaryAndPreview()
    }

    private fun showJumpPicker() {
        val targetId = editingProfileId ?: "__new__"
        val candidates = allProfiles.filter { candidate ->
            candidate.id != editingProfileId &&
                TransportResolver.canAddAsJump(targetId, candidate.id, selectedJumpProfileIds, allProfiles)
        }
        if (candidates.isEmpty()) {
            MaterialAlertDialogBuilder(activity)
                .setTitle(R.string.route_jump_picker_title)
                .setMessage(R.string.route_jump_empty_candidates)
                .setPositiveButton(android.R.string.ok, null)
                .show()
            return
        }
        val labels = candidates.map { "${it.name}  (${it.user}@${it.host}:${it.port})" }.toTypedArray()
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.route_jump_picker_title)
            .setItems(labels) { _, which ->
                val chosen = candidates.getOrNull(which) ?: return@setItems
                selectedJumpProfileIds.add(chosen.id)
                rebuildJumpRows()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }
}
