package com.wishing.wezmobile

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.SharedPreferences
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.text.InputType
import android.view.ActionMode
import android.view.Gravity
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.MaterialAutoCompleteTextView
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread
import kotlin.math.max

private data class ObsidianTextField(
    val container: LinearLayout,
    val input: EditText,
    val errorText: TextView,
)

private data class ObsidianDropdownField(
    val container: LinearLayout,
    val input: android.widget.AutoCompleteTextView,
    val errorText: TextView,
)

private data class MuxConnectionProfile(
    val id: String = java.util.UUID.randomUUID().toString(),
    val name: String,
    val host: String,
    val user: String,
    val port: Int,
    val remoteWeztermPath: String,
    val identityKeyName: String = "",
    val useMux: Boolean = true,
)

class MainActivity : AppCompatActivity() {
    private lateinit var statusText: TextView
    private var statusDot: View? = null
    private lateinit var connectButton: Button
    private lateinit var historyBottomButton: Button
    private lateinit var muxPreviousButton: Button
    private lateinit var muxNextButton: Button
    private lateinit var muxNewButton: Button
    private lateinit var muxCloseButton: Button
    private lateinit var muxTabControlsGroup: LinearLayout
    private lateinit var muxTabCounter: TextView
    private lateinit var topBarSpacer: View
    private lateinit var terminalContainer: FrameLayout
    private lateinit var terminalSurface: TerminalSurfaceView
    private lateinit var terminalKeyboard: TerminalKeyboardView
    private var gestureHintOverlay: GestureHintOverlay? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private var rendererDetail = ""
    private var activeSshSessionLabel: String? = null
    private var pollPausedForChallenge = false
    private var activeChallengeDialog: AlertDialog? = null
    private var remoteWasReady = false
    private var muxTabCount = 0
    private var activeMuxTabIndex = 1
    private var muxCommandInFlight = false
    private var activeMuxRemoteTabId: Long? = null
    private var pendingMuxRestoreRemoteTabId: Long? = null
    private var appliedTerminalZoom = Int.MIN_VALUE
    private var rendererReady = false
    private var activityStarted = false
    private var selectionActionMode: ActionMode? = null
    private var muxReconnectAttempt = 0
    private var muxReconnectScheduled = false
    private var muxAutoReconnectStarting = false
    private var lastViewportOffset = 0
    private var pendingViewportSaveAfterPermission = false
    private var keepAliveServiceRunning = false
    private var lastKeepAliveSummary = ""
    private var notificationPermissionRequested = false
    private var onKeyImportedCallback: ((String) -> Unit)? = null

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { }

    private val importKeyLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        SshKeyStore.importFromUri(this, uri)
            .onSuccess { keyName ->
                statusText.text = getString(R.string.ssh_key_imported_status, keyName)
                onKeyImportedCallback?.invoke(keyName)
            }
            .onFailure { error ->
                statusText.text = getString(
                    R.string.ssh_key_import_failed_status,
                    error.message ?: getString(R.string.ssh_key_unknown_error),
                )
            }
    }

    private val retryMuxConnection = Runnable {
        muxReconnectScheduled = false
        maybeAutoReconnectMux()
    }

    private val terminalSelectionCallback =
        object : ActionMode.Callback2() {
            override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
                menu.add(0, ACTION_COPY, 0, R.string.selection_copy)
                    .setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
                menu.add(0, ACTION_PASTE, 1, R.string.selection_paste)
                    .setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
                menu.add(0, ACTION_SELECT_ALL, 2, R.string.selection_select_all)
                    .setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM)
                menu.add(0, ACTION_SAVE, 3, R.string.selection_save)
                    .setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
                menu.add(0, ACTION_CANCEL, 4, R.string.selection_cancel)
                    .setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM)
                return true
            }

            override fun onPrepareActionMode(mode: ActionMode, menu: Menu): Boolean {
                menu.findItem(ACTION_PASTE)?.isEnabled = clipboardText() != null
                return true
            }

            override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean =
                when (item.itemId) {
                    ACTION_COPY -> {
                        copyTerminalSelection()
                        true
                    }
                    ACTION_PASTE -> {
                        pasteClipboardIntoTerminal()
                        true
                    }
                    ACTION_SELECT_ALL -> {
                        if (terminalSurface.selectAllVisible()) mode.invalidateContentRect()
                        true
                    }
                    ACTION_SAVE -> {
                        saveTerminalViewport()
                        true
                    }
                    ACTION_CANCEL -> {
                        mode.finish()
                        true
                    }
                    else -> false
                }

            override fun onDestroyActionMode(mode: ActionMode) {
                if (selectionActionMode === mode) selectionActionMode = null
                terminalSurface.clearSelectionMode()
            }

            override fun onGetContentRect(
                mode: ActionMode,
                view: View,
                outRect: Rect,
            ) {
                terminalSurface.selectionContentRect(outRect)
            }
        }

    private val pollSshEvents =
        object : Runnable {
            override fun run() {
                if (NativeBridge.nativeSshHasSession() && !pollPausedForChallenge) {
                    NativeBridge.nativeSshPumpTerminal()
                    NativeBridge.nativeSshPollEvent()?.let(::handleSshEvent)
                }
                if (NativeBridge.nativeMuxHasSession()) {
                    NativeBridge.nativeMuxPollEvent()?.let(::handleMuxEvent)
                    if (NativeBridge.nativeMuxReady()) {
                        NativeBridge.nativeMuxPumpTerminal()
                    }
                }
                updateTerminalInputState()
                updateConnectionControls()
                mainHandler.postDelayed(this, SSH_POLL_INTERVAL_MS)
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
        )

        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
        }
        val contentColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        root.addView(
            contentColumn,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )

        // The keyboard is a normal child below this weighted container.  It
        // therefore consumes layout height instead of covering terminal rows.
        // SurfaceView receives surfaceChanged whenever that split moves, and
        // the native side resizes both its WezTerm model and the remote PTY.
        terminalContainer = FrameLayout(this)
        contentColumn.addView(
            terminalContainer,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f,
            ),
        )
        terminalSurface = TerminalSurfaceView(this)
        terminalContainer.addView(
            terminalSurface,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )

        terminalKeyboard = TerminalKeyboardView(this).apply {
            visibility = android.view.View.GONE
            onKeyRequested = { keyCode, unicodeCodePoint, metaState ->
                finishTerminalSelection()
                NativeBridge.nativeKeyEvent(keyCode, unicodeCodePoint, metaState, true)
                terminalSurface.noteInputReturnedToLiveBottom()
            }
            onTextRequested = { text ->
                finishTerminalSelection()
                val error = NativeBridge.nativeSshWriteText(text)
                terminalSurface.noteInputReturnedToLiveBottom()
                error
            }
            onInputError = { error ->
                statusText.text = getString(R.string.keyboard_send_failed, error)
            }
            onDismissRequested = { hideTerminalKeyboard() }
            onTerminalFocusRequested = { terminalSurface.requestFocus() }
            onPasteRequested = { pasteClipboardIntoTerminal() }
            onToggleImeRequested = { terminalSurface.toggleSoftInput() }
        }
        terminalKeyboard.restoreComposerDrafts(loadComposerDrafts())
        terminalKeyboard.onComposerDraftsChanged = { drafts -> persistComposerDrafts(drafts) }
        applyTerminalZoomFromPreferences()
        terminalSurface.onTerminalTapped = {
            if (remoteTerminalReady()) {
                showTerminalKeyboard()
                terminalSurface.showSoftInput()
            }
        }
        terminalSurface.onImeTextCommitted = { text ->
            finishTerminalSelection()
            val error = NativeBridge.nativeSshWriteText(text)
            if (error != null) {
                statusText.text = getString(R.string.keyboard_send_failed, error)
            }
        }
        terminalSurface.readAndConsumeSpecialModifiers = {
            terminalKeyboard.readAndConsumeModifiers()
        }
        terminalSurface.onSelectionStarted = { startTerminalSelection() }
        terminalSurface.onSelectionExitRequested = { finishTerminalSelection() }
        terminalSurface.onViewportOffsetChanged = { offset -> updateViewportStatus(offset) }

        val statusBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(TerminalTheme.CANVAS)
            setPadding(dp(8), dp(6), dp(8), dp(6))
        }
        statusDot = View(this).apply {
            background = TerminalTheme.dotDrawable(TerminalTheme.INK_MUTED)
        }
        statusText = TextView(this).apply {
            text = getString(R.string.app_name)
            setTextColor(TerminalTheme.INK_PRIMARY)
            typeface = android.graphics.Typeface.MONOSPACE
            textSize = 12f
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        topBarSpacer = View(this).apply {
            visibility = View.GONE
        }
        connectButton = Button(this).apply {
            text = "+"
            contentDescription = getString(R.string.mux_connection_title)
            textSize = 18f
            minHeight = 0
            minWidth = 0
            includeFontPadding = false
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 0)
            TerminalTheme.styleTacticalButton(
                this,
                fillColor = TerminalTheme.CYAN_TINT,
                strokeColor = TerminalTheme.CYAN,
                pressedColor = TerminalTheme.CYAN_DIM,
                textColor = TerminalTheme.CYAN,
            )
            setOnClickListener {
                when {
                    NativeBridge.nativeMuxHasSession() -> showMuxDetachConfirmation()
                    NativeBridge.nativeSshHasSession() -> showDisconnectConfirmation()
                    muxReconnectScheduled || muxAutoReconnectStarting -> {
                        disableMuxAutoReconnect()
                        statusText.text = getString(R.string.mux_reconnect_cancelled)
                        updateConnectionControls()
                    }
                    else -> showConnectionDialog()
                }
            }
        }
        val settingsButton = Button(this).apply {
            text = getString(R.string.settings_button)
            contentDescription = getString(R.string.settings_button_description)
            textSize = 16f
            minHeight = 0
            minWidth = 0
            includeFontPadding = false
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 0)
            TerminalTheme.styleTacticalButton(this)
            setOnClickListener {
                startActivity(Intent(this@MainActivity, SettingsActivity::class.java))
            }
        }
        historyBottomButton = Button(this).apply {
            text = getString(R.string.history_live_button)
            contentDescription = getString(R.string.history_live_description)
            textSize = 12f
            minHeight = 0
            minWidth = 0
            includeFontPadding = false
            gravity = Gravity.CENTER
            setPadding(dp(12), 0, dp(12), 0)
            visibility = View.GONE
            TerminalTheme.styleTacticalButton(
                this,
                fillColor = 0xE6151B26.toInt(),
                strokeColor = TerminalTheme.BORDER,
                pressedColor = TerminalTheme.ACTIVE_FILL,
                textColor = TerminalTheme.INK_PRIMARY,
                radiusDp = 999f,
            )
            setOnClickListener { terminalSurface.scrollToBottom() }
        }
        terminalContainer.addView(
            historyBottomButton,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                dp(32),
                Gravity.BOTTOM or Gravity.END,
            ).apply {
                setMargins(0, 0, dp(12), dp(12))
            },
        )
        muxPreviousButton = compactToolbarButton("◀", R.string.mux_previous_tab) {
            runMuxCommand(getString(R.string.mux_switching_tab)) {
                NativeBridge.nativeMuxActivateRelative(-1)
            }
        }.apply { textSize = 13f }
        muxTabCounter = TextView(this).apply {
            text = "0/0"
            textSize = 12f
            typeface = android.graphics.Typeface.create(
                android.graphics.Typeface.MONOSPACE,
                android.graphics.Typeface.BOLD,
            )
            setTextColor(TerminalTheme.INK_PRIMARY)
            gravity = Gravity.CENTER
            setPadding(dp(6), 0, dp(6), 0)
        }
        muxNextButton = compactToolbarButton("▶", R.string.mux_next_tab) {
            runMuxCommand(getString(R.string.mux_switching_tab)) {
                NativeBridge.nativeMuxActivateRelative(1)
            }
        }.apply { textSize = 13f }
        muxNewButton = compactToolbarButton("+", R.string.mux_new_tab) {
            runMuxCommand(getString(R.string.mux_creating_tab), NativeBridge::nativeMuxSpawnTab)
        }.apply { textSize = 17f }
        muxCloseButton = compactToolbarButton("×", R.string.mux_close_tab) {
            showMuxCloseConfirmation()
        }.apply {
            textSize = 17f
            TerminalTheme.styleTacticalButton(
                this,
                fillColor = TerminalTheme.SURFACE,
                strokeColor = TerminalTheme.BORDER,
                pressedColor = TerminalTheme.CRIMSON_TINT,
                textColor = TerminalTheme.CRIMSON,
            )
        }
        muxTabControlsGroup = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            addView(muxPreviousButton, LinearLayout.LayoutParams(dp(34), dp(32)))
            addView(muxTabCounter, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(32)))
            addView(
                muxNextButton,
                LinearLayout.LayoutParams(dp(34), dp(32)).apply { marginEnd = dp(6) },
            )
            addView(
                muxNewButton,
                LinearLayout.LayoutParams(dp(34), dp(32)).apply { marginEnd = dp(4) },
            )
            addView(muxCloseButton, LinearLayout.LayoutParams(dp(34), dp(32)))
        }
        statusBar.addView(
            statusDot,
            LinearLayout.LayoutParams(dp(6), dp(6)).apply { marginEnd = dp(8) },
        )
        statusBar.addView(
            muxTabControlsGroup,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        statusBar.addView(
            statusText,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        statusBar.addView(
            topBarSpacer,
            LinearLayout.LayoutParams(0, dp(1), 1f),
        )
        statusBar.addView(
            settingsButton,
            LinearLayout.LayoutParams(dp(34), dp(32)).apply {
                marginStart = dp(6)
                marginEnd = dp(6)
            },
        )
        statusBar.addView(
            connectButton,
            LinearLayout.LayoutParams(dp(38), dp(32)),
        )
        contentColumn.addView(
            statusBar,
            0,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
        contentColumn.addView(TerminalTheme.hairlineDivider(this), 1)

        contentColumn.addView(
            terminalKeyboard,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )

        terminalSurface.onRendererStatusChanged = { ready, detail ->
            rendererReady = ready
            rendererDetail = detail
            if (!NativeBridge.nativeSshHasSession() && !NativeBridge.nativeMuxHasSession()) {
                statusText.text = if (ready) {
                    getString(R.string.app_name)
                } else {
                    getString(R.string.renderer_failed, detail)
                }
            }
            if (ready) {
                // Returning from settings (or a recreated Surface) must always
                // end with one explicit resize so the remote PTY follows the
                // new cell grid even if the Surface path already applied it.
                applyTerminalZoomFromPreferences(force = true)
                maybeAutoReconnectMux()
            }
        }

        ViewCompat.setOnApplyWindowInsetsListener(root) { view, windowInsets ->
            val safe = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or
                    WindowInsetsCompat.Type.displayCutout(),
            )
            val ime = windowInsets.getInsets(WindowInsetsCompat.Type.ime())
            view.setPadding(
                safe.left,
                safe.top,
                safe.right,
                max(safe.bottom, ime.bottom),
            )
            windowInsets
        }

        setContentView(root)
        ViewCompat.requestApplyInsets(root)
        updateTerminalInputState()
        AppUpdater.cleanupCachedApks(this)
        AppUpdater.checkForUpdate(this, manual = false)
    }

    override fun onStart() {
        super.onStart()
        activityStarted = true
        mainHandler.removeCallbacks(pollSshEvents)
        if (NativeBridge.nativeSshHasSession() && activeChallengeDialog == null) {
            val pendingEvent = NativeBridge.nativeSshPendingEvent()
            if (pendingEvent != null) {
                handleSshEvent(pendingEvent)
            } else if (NativeBridge.nativeSshPtyReady()) {
                statusText.text = sshConnectedStatusText()
            }
        }
        if (NativeBridge.nativeMuxReady()) {
            pendingMuxRestoreRemoteTabId = preferredMuxTabId().takeIf { it >= 0L }
            restorePreferredMuxTab()
            NativeBridge.nativeMuxCurrentTabs()?.let(::restoreMuxTabs)
        }
        updateTerminalInputState()
        updateConnectionControls()
        mainHandler.post(pollSshEvents)
        terminalSurface.post { maybeAutoReconnectMux() }
    }

    override fun onPause() {
        persistComposerDraftsNow(terminalKeyboard.composerDraftSnapshot())
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        applyTerminalZoomFromPreferences()
        AppUpdater.resumePendingInstall(this)
        if (NativeBridge.nativeMuxHasSession() && activeChallengeDialog == null) {
            NativeBridge.nativeMuxPendingEvent()?.let(::handleMuxEvent)
        }
    }

    private fun applyTerminalZoomFromPreferences(force: Boolean = false) {
        val percent = TerminalZoom.load(this)
        if (!force && percent == appliedTerminalZoom) return
        appliedTerminalZoom = percent
        NativeBridge.nativeSetTerminalZoom(percent)
    }

    override fun onStop() {
        persistComposerDrafts(terminalKeyboard.composerDraftSnapshot())
        activityStarted = false
        mainHandler.removeCallbacks(retryMuxConnection)
        muxReconnectScheduled = false
        finishTerminalSelection()
        mainHandler.removeCallbacks(pollSshEvents)
        super.onStop()
    }

    override fun onDestroy() {
        activeChallengeDialog?.dismiss()
        activeChallengeDialog = null
        if (isFinishing) {
            TerminalSessionService.stop(this)
        }
        super.onDestroy()
    }

    private fun showConnectionDialog() {
        val preferences = getSharedPreferences(PREFERENCES_NAME, MODE_PRIVATE)
        val debugIdentity = debugIdentityFile()
        val muxProfiles = loadMuxProfiles(preferences)
        val selectedKey = preferences.getString(
            PREFERENCE_MUX_SELECTED_PROFILE,
            DEFAULT_WINDOWS_PROFILE_NAME,
        )
        val selectedMuxProfile =
            muxProfiles.firstOrNull { it.id == selectedKey || it.name == selectedKey }
                ?: muxProfiles.firstOrNull()
        var editingProfileId: String? = selectedMuxProfile?.id
        var selectedUseMux = selectedMuxProfile?.useMux ?: true
        val savedUser = selectedMuxProfile?.user
            ?: preferences.getString(PREFERENCE_USER, "").orEmpty()
        val savedHost = selectedMuxProfile?.host
            ?: preferences.getString(PREFERENCE_HOST, "").orEmpty()
        val savedPort = selectedMuxProfile?.port
            ?: preferences.getInt(PREFERENCE_PORT, 22)
        val savedProfileName = selectedMuxProfile?.name.orEmpty()
        val defaultRemoteWezterm = "wezterm"
        val savedRemoteWezterm = selectedMuxProfile?.remoteWeztermPath?.ifBlank { null }
            ?: preferences.getString(PREFERENCE_REMOTE_WEZTERM, defaultRemoteWezterm)
                .orEmpty()
                .ifBlank { defaultRemoteWezterm }

        val nameLabelView = TextView(this).apply {
            setText(R.string.host_profile_name_label)
            textSize = 11f
            setTextColor(TerminalTheme.INK_MUTED)
            setPadding(dp(2), 0, 0, dp(4))
        }
        val nameBox = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = TerminalTheme.borderedBoxBackground(
                this@MainActivity,
                fillColor = TerminalTheme.CANVAS,
                strokeColor = TerminalTheme.BORDER,
                radiusDp = 8f,
            )
        }
        val nameEditText = EditText(this).apply {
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
                    this@MainActivity,
                    fillColor = TerminalTheme.CANVAS,
                    strokeColor = if (hasFocus) TerminalTheme.CYAN else TerminalTheme.BORDER,
                    radiusDp = 8f,
                )
            }
        }
        val dropdownArrow = TextView(this).apply {
            text = "▾"
            textSize = 13f
            setTextColor(TerminalTheme.INK_MUTED)
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(8), dp(10), dp(8))
        }
        nameBox.addView(nameEditText, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        nameBox.addView(dropdownArrow)

        val addProfileButton = Button(this).apply {
            text = "+"
            textSize = 17f
            minHeight = 0
            minWidth = 0
            setPadding(0, 0, 0, 0)
            contentDescription = getString(R.string.host_profile_add_desc)
            TerminalTheme.styleTacticalButton(this, mono = true)
        }
        val deleteProfileButton = android.widget.ImageButton(this).apply {
            setImageResource(R.drawable.ic_delete_outline)
            scaleType = android.widget.ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(9), dp(9), dp(9), dp(9))
            contentDescription = getString(R.string.host_profile_delete_desc)
            background = TerminalTheme.borderedBoxBackground(
                this@MainActivity,
                fillColor = TerminalTheme.SURFACE,
                strokeColor = TerminalTheme.BORDER,
                radiusDp = 8f,
            )
        }
        val nameActionRow = LinearLayout(this).apply {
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
        val profileHeaderContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(nameLabelView)
            addView(nameActionRow)
        }

        val hostInput = obsidianTextField(
            label = getString(R.string.ssh_host),
            value = savedHost,
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI,
            mono = true,
        )
        val portInput = obsidianTextField(
            label = getString(R.string.ssh_port),
            value = savedPort.toString(),
            inputType = InputType.TYPE_CLASS_NUMBER,
            mono = true,
        )
        val userInput = obsidianTextField(
            label = getString(R.string.ssh_user),
            value = savedUser,
            inputType = InputType.TYPE_CLASS_TEXT,
            mono = true,
        )
        lateinit var remoteWeztermInput: ObsidianTextField
        remoteWeztermInput = obsidianTextField(
            label = getString(R.string.mux_remote_wezterm_path),
            value = savedRemoteWezterm,
            placeholder = "wezterm",
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI,
            mono = true,
            helpContentDescription = getString(R.string.mux_remote_wezterm_help_desc),
            onHelpClick = {
                MaterialAlertDialogBuilder(this)
                    .setTitle(R.string.mux_remote_wezterm_help_title)
                    .setMessage(R.string.mux_remote_wezterm_help_body)
                    .setNeutralButton(R.string.mux_remote_wezterm_use_default) { _, _ ->
                        remoteWeztermInput.input.setText("wezterm")
                        remoteWeztermInput.errorText.visibility = View.GONE
                    }
                    .setPositiveButton(R.string.gesture_guide_dismiss, null)
                    .show()
            },
        )

        val noKeyLabel = getString(R.string.ssh_key_none_password)
        var selectedKeyName = selectedMuxProfile?.identityKeyName?.ifBlank { null }
            ?: preferences.getString(PREFERENCE_IDENTITY_KEY, "").orEmpty().ifBlank { null }
        fun keyDropdownItems(): List<String> = listOf(noKeyLabel) + SshKeyStore.listKeyNames(this)
        val keyField = obsidianDropdownField(
            label = getString(R.string.ssh_key_field_label),
            items = keyDropdownItems(),
            value = selectedKeyName ?: noKeyLabel,
            editable = false,
            inputType = InputType.TYPE_NULL,
            mono = true,
        )
        fun refreshKeyDropdown(selectName: String?) {
            selectedKeyName = selectName?.ifBlank { null }
            val items = keyDropdownItems()
            keyField.input.setAdapter(
                android.widget.ArrayAdapter(this, android.R.layout.simple_dropdown_item_1line, items),
            )
            keyField.input.setText(selectedKeyName ?: noKeyLabel, false)
        }

        val keyActionsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, 0)
            addView(
                Button(this@MainActivity).apply {
                    setText(R.string.ssh_key_import_file)
                    textSize = 12f
                    maxLines = 1
                    minHeight = 0
                    minWidth = 0
                    setPadding(dp(8), 0, dp(8), 0)
                    TerminalTheme.styleTacticalButton(this, mono = false)
                    setOnClickListener {
                        onKeyImportedCallback = { imported -> refreshKeyDropdown(imported) }
                        importKeyLauncher.launch(arrayOf("*/*"))
                    }
                },
                LinearLayout.LayoutParams(0, dp(36), 1f).apply { marginEnd = dp(5) },
            )
            addView(
                Button(this@MainActivity).apply {
                    setText(R.string.ssh_key_paste)
                    textSize = 12f
                    maxLines = 1
                    minHeight = 0
                    minWidth = 0
                    setPadding(dp(8), 0, dp(8), 0)
                    TerminalTheme.styleTacticalButton(this, mono = false)
                    setOnClickListener {
                        SshKeyDialogs.showEditorDialog(this@MainActivity, existingName = null) { imported ->
                            statusText.text = getString(R.string.ssh_key_imported_status, imported)
                            refreshKeyDropdown(imported)
                        }
                    }
                },
                LinearLayout.LayoutParams(0, dp(36), 1f).apply { marginStart = dp(5) },
            )
        }

        val keyPane = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = TerminalTheme.borderedBoxBackground(
                this@MainActivity,
                fillColor = TerminalTheme.CANVAS,
                strokeColor = TerminalTheme.BORDER,
                radiusDp = 10f,
            )
            setPadding(dp(12), dp(10), dp(12), dp(12))
            addView(keyField.container)
            addView(keyActionsRow)
        }

        val muxSegment = TextView(this).apply {
            text = "MUX"
            textSize = 12f
            typeface = android.graphics.Typeface.create(
                android.graphics.Typeface.MONOSPACE,
                android.graphics.Typeface.BOLD,
            )
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }
        val sshSegment = TextView(this).apply {
            text = "SSH"
            textSize = 12f
            typeface = android.graphics.Typeface.create(
                android.graphics.Typeface.MONOSPACE,
                android.graphics.Typeface.BOLD,
            )
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }
        val modeGroup = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = TerminalTheme.borderedBoxBackground(
                this@MainActivity,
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
                    this@MainActivity,
                    fillColor = TerminalTheme.ACTIVE_FILL,
                    strokeColor = TerminalTheme.CYAN,
                    radiusDp = 6f,
                )
                muxSegment.setTextColor(TerminalTheme.CYAN)
                sshSegment.background = null
                sshSegment.setTextColor(TerminalTheme.INK_MUTED)
            } else {
                sshSegment.background = TerminalTheme.borderedBoxBackground(
                    this@MainActivity,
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

        val hostPortRow = LinearLayout(this).apply {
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
        val savedFeedbackText = TextView(this).apply {
            textSize = 12f
            setTextColor(TerminalTheme.EMERALD)
            setPadding(0, dp(6), 0, 0)
            visibility = View.GONE
        }

        remoteWeztermInput.container.visibility = if (selectedUseMux) View.VISIBLE else View.GONE
        val content = LinearLayout(this).apply {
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
            addView(savedFeedbackText)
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
            val canDelete = editingProfileId != null && muxProfiles.any { it.id == editingProfileId }
            deleteProfileButton.isEnabled = canDelete
            deleteProfileButton.imageTintList = android.content.res.ColorStateList.valueOf(
                if (canDelete) TerminalTheme.CRIMSON else TerminalTheme.INK_MUTED,
            )
            deleteProfileButton.alpha = if (canDelete) 1f else 0.35f
            val hasProfiles = muxProfiles.isNotEmpty()
            dropdownArrow.isEnabled = hasProfiles
            dropdownArrow.alpha = if (hasProfiles) 1f else 0.35f
        }
        updateProfileActionStates()

        fun populateFormFromProfile(profile: MuxConnectionProfile) {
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
            savedFeedbackText.visibility = View.GONE
            preferences.edit()
                .putString(PREFERENCE_MUX_SELECTED_PROFILE, profile.id)
                .apply()
            updateProfileActionStates()
        }

        fun enterNewProfileMode(showHint: Boolean) {
            editingProfileId = null
            nameEditText.setText("")
            hostInput.input.setText("")
            portInput.input.setText("22")
            setFieldError(hostInput.errorText, null)
            setFieldError(userInput.errorText, null)
            setFieldError(portInput.errorText, null)
            setFieldError(remoteWeztermInput.errorText, null)
            if (remoteWeztermInput.input.text.toString().isBlank()) {
                remoteWeztermInput.input.setText("wezterm")
            }
            applyModeUi(true)
            nameEditText.requestFocus()
            if (showHint) {
                savedFeedbackText.setTextColor(TerminalTheme.CYAN)
                savedFeedbackText.setText(R.string.host_profile_new_mode)
                savedFeedbackText.visibility = View.VISIBLE
            } else {
                savedFeedbackText.visibility = View.GONE
            }
            updateProfileActionStates()
        }

        fun showProfilePicker() {
            if (muxProfiles.isEmpty()) return
            val imm = getSystemService(INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager
            imm?.hideSoftInputFromWindow(nameEditText.windowToken, 0)
            nameEditText.clearFocus()
            val popup = androidx.appcompat.widget.ListPopupWindow(this)
            val adapter = object : android.widget.BaseAdapter() {
                override fun getCount(): Int = muxProfiles.size
                override fun getItem(position: Int): MuxConnectionProfile = muxProfiles[position]
                override fun getItemId(position: Int): Long = position.toLong()
                override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                    val profile = getItem(position)
                    val isSelected = profile.id == editingProfileId
                    val row = LinearLayout(this@MainActivity).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(dp(12), dp(9), dp(12), dp(9))
                        setBackgroundColor(if (isSelected) TerminalTheme.ACTIVE_FILL else android.graphics.Color.TRANSPARENT)
                    }
                    val topLine = LinearLayout(this@MainActivity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                    }
                    val title = TextView(this@MainActivity).apply {
                        text = profile.name
                        textSize = 13.5f
                        typeface = android.graphics.Typeface.DEFAULT_BOLD
                        setTextColor(TerminalTheme.INK_PRIMARY)
                        isSingleLine = true
                        ellipsize = android.text.TextUtils.TruncateAt.END
                    }
                    val badge = TextView(this@MainActivity).apply {
                        text = if (profile.useMux) "MUX" else "SSH"
                        textSize = 10f
                        typeface = android.graphics.Typeface.create(
                            android.graphics.Typeface.MONOSPACE,
                            android.graphics.Typeface.BOLD,
                        )
                        setTextColor(if (profile.useMux) TerminalTheme.CYAN else TerminalTheme.INK_MUTED)
                        setPadding(dp(6), dp(1), dp(6), dp(1))
                        background = TerminalTheme.borderedBoxBackground(
                            this@MainActivity,
                            fillColor = if (profile.useMux) TerminalTheme.ACTIVE_FILL else TerminalTheme.CANVAS,
                            strokeColor = if (profile.useMux) TerminalTheme.CYAN else TerminalTheme.BORDER,
                            radiusDp = 4f,
                        )
                    }
                    topLine.addView(title, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginEnd = dp(8)
                    })
                    topLine.addView(badge)
                    val subtitle = TextView(this@MainActivity).apply {
                        text = "${profile.user}@${profile.host}:${profile.port}"
                        textSize = 11.5f
                        typeface = android.graphics.Typeface.MONOSPACE
                        setTextColor(TerminalTheme.INK_MUTED)
                        isSingleLine = true
                        ellipsize = android.text.TextUtils.TruncateAt.END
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
                    this,
                    fillColor = TerminalTheme.SURFACE,
                    strokeColor = TerminalTheme.BORDER,
                    radiusDp = 10f,
                ),
            )
            popup.setOnItemClickListener { _, _, position, _ ->
                popup.dismiss()
                val chosen = muxProfiles.getOrNull(position) ?: return@setOnItemClickListener
                populateFormFromProfile(chosen)
            }
            popup.show()
        }

        fun currentMuxProfile(): MuxConnectionProfile? {
            val host = hostInput.input.text.toString().trim()
            val user = userInput.input.text.toString().trim()
            val typedName = nameEditText.text.toString().trim()
            val port = portInput.input.text.toString().toIntOrNull()
            val resolvedRemotePath = remoteWeztermInput.input.text.toString().trim().ifBlank { "wezterm" }
            setFieldError(hostInput.errorText, getString(R.string.mux_profile_required).takeIf { host.isBlank() })
            setFieldError(userInput.errorText, getString(R.string.mux_profile_required).takeIf { user.isBlank() })
            setFieldError(portInput.errorText, getString(R.string.ssh_invalid_port).takeIf { port == null || port !in 1..65535 })
            setFieldError(remoteWeztermInput.errorText, null)
            if (host.isBlank() || user.isBlank() || port == null || port !in 1..65535) {
                return null
            }
            return MuxConnectionProfile(
                id = editingProfileId ?: java.util.UUID.randomUUID().toString(),
                name = typedName.ifBlank { host },
                host = host,
                user = user,
                port = port,
                remoteWeztermPath = if (selectedUseMux) resolvedRemotePath else "",
                identityKeyName = selectedKeyName.orEmpty(),
                useMux = selectedUseMux,
            )
        }

        fun upsertCurrentProfile(profile: MuxConnectionProfile): MuxConnectionProfile {
            val existingIndex = editingProfileId?.let { id -> muxProfiles.indexOfFirst { it.id == id } } ?: -1
            if (existingIndex >= 0) {
                muxProfiles[existingIndex] = profile
            } else {
                muxProfiles.add(profile)
            }
            editingProfileId = profile.id
            persistMuxProfiles(preferences, muxProfiles)
            preferences.edit()
                .putString(PREFERENCE_MUX_SELECTED_PROFILE, profile.id)
                .apply()
            updateProfileActionStates()
            return profile
        }

        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.mux_connection_title)
            .setView(ScrollView(this).apply { addView(content) })
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.connect_action, null)
            .setNeutralButton(R.string.mux_profile_save, null)
            .create()
        dialog.setOnShowListener {
            dropdownArrow.setOnClickListener { showProfilePicker() }
            addProfileButton.setOnClickListener { enterNewProfileMode(showHint = true) }
            deleteProfileButton.setOnClickListener deleteClick@{
                val activeId = editingProfileId ?: return@deleteClick
                val targetIndex = muxProfiles.indexOfFirst { it.id == activeId }
                if (targetIndex < 0) return@deleteClick
                val target = muxProfiles[targetIndex]
                val confirmDialog = MaterialAlertDialogBuilder(this@MainActivity)
                    .setTitle(R.string.host_profile_delete_title)
                    .setMessage(getString(R.string.host_profile_delete_message, target.name))
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(R.string.ssh_key_delete_action) { _, _ ->
                        muxProfiles.removeAt(targetIndex)
                        persistMuxProfiles(preferences, muxProfiles)
                        val next = muxProfiles.getOrNull(targetIndex.coerceAtMost(muxProfiles.lastIndex))
                        if (next != null) {
                            populateFormFromProfile(next)
                        } else {
                            preferences.edit().remove(PREFERENCE_MUX_SELECTED_PROFILE).apply()
                            enterNewProfileMode(showHint = false)
                        }
                        savedFeedbackText.setTextColor(TerminalTheme.EMERALD)
                        savedFeedbackText.text = getString(R.string.host_profile_deleted, target.name)
                        savedFeedbackText.visibility = View.VISIBLE
                    }
                    .create()
                confirmDialog.setOnShowListener {
                    confirmDialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setTextColor(TerminalTheme.CRIMSON)
                }
                confirmDialog.show()
            }
            muxSegment.setOnClickListener { applyModeUi(true) }
            sshSegment.setOnClickListener { applyModeUi(false) }
            keyField.input.setOnItemClickListener { parent, _, position, _ ->
                val chosen = parent.getItemAtPosition(position).toString()
                selectedKeyName = if (chosen == noKeyLabel) null else chosen
            }
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.setOnClickListener saveClick@{
                val profile = currentMuxProfile() ?: return@saveClick
                upsertCurrentProfile(profile)
                if (nameEditText.text.toString().isBlank()) {
                    nameEditText.setText(profile.name)
                }
                savedFeedbackText.setTextColor(TerminalTheme.EMERALD)
                savedFeedbackText.text = getString(R.string.mux_profile_saved, profile.name)
                savedFeedbackText.visibility = View.VISIBLE
            }
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener attachClick@{
                val profile = currentMuxProfile() ?: return@attachClick
                upsertCurrentProfile(profile)
                val useMux = profile.useMux
                if (useMux) disableMuxAutoReconnect()
                val identityPath = resolveSelectedIdentityPath(selectedKeyName, debugIdentity)
                val error = if (useMux) {
                    NativeBridge.nativeMuxStart(
                        profile.host,
                        profile.user,
                        profile.port,
                        filesDir.absolutePath,
                        identityPath,
                        profile.remoteWeztermPath,
                        preferredMuxTabId(),
                    )
                } else {
                    NativeBridge.nativeSshStart(
                        profile.host,
                        profile.user,
                        profile.port,
                        filesDir.absolutePath,
                        identityPath,
                    )
                }
                if (error != null) {
                    statusText.text = getString(
                        if (useMux) R.string.mux_start_failed else R.string.ssh_start_failed,
                        error,
                    )
                    return@attachClick
                }
                preferences.edit()
                    .putString(PREFERENCE_HOST, profile.host)
                    .putString(PREFERENCE_USER, profile.user)
                    .putInt(PREFERENCE_PORT, profile.port)
                    .putString(PREFERENCE_IDENTITY_KEY, selectedKeyName.orEmpty())
                    .apply {
                        if (useMux) {
                            putString(PREFERENCE_REMOTE_WEZTERM, profile.remoteWeztermPath)
                            putBoolean(PREFERENCE_MUX_AUTO_REATTACH, false)
                        }
                    }
                    .apply()
                if (!useMux) {
                    activeSshSessionLabel = profile.name
                        .takeIf { it.isNotBlank() && it != profile.host }
                        ?: "${profile.user}@${profile.host}"
                }
                statusText.text = getString(
                    if (useMux) R.string.mux_connecting else R.string.ssh_connecting,
                    profile.user,
                    profile.host,
                    profile.port,
                )
                updateConnectionControls()
                dialog.dismiss()
            }
        }
        dialog.show()
    }

    private fun obsidianTextField(
        label: String,
        value: String,
        placeholder: String = "",
        inputType: Int,
        mono: Boolean,
        helpContentDescription: String? = null,
        onHelpClick: (() -> Unit)? = null,
    ): ObsidianTextField {
        val labelView = TextView(this).apply {
            text = label
            textSize = 11f
            setTextColor(TerminalTheme.INK_MUTED)
            setPadding(dp(2), 0, 0, if (onHelpClick != null) 0 else dp(4))
        }
        val headerView: View = if (onHelpClick != null) {
            LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(2), 0, 0, dp(2))
                addView(labelView)
                val badge = TextView(this@MainActivity).apply {
                    text = "?"
                    textSize = 10f
                    typeface = android.graphics.Typeface.DEFAULT_BOLD
                    setTextColor(TerminalTheme.CYAN)
                    gravity = Gravity.CENTER
                    background = TerminalTheme.borderedBoxBackground(
                        this@MainActivity,
                        fillColor = TerminalTheme.ACTIVE_FILL,
                        strokeColor = TerminalTheme.CYAN,
                        radiusDp = 8f,
                    )
                }
                val hitTarget = android.widget.FrameLayout(this@MainActivity).apply {
                    contentDescription = helpContentDescription
                    setOnClickListener { onHelpClick() }
                    addView(
                        badge,
                        android.widget.FrameLayout.LayoutParams(
                            dp(16),
                            dp(16),
                            Gravity.CENTER,
                        ),
                    )
                }
                addView(
                    hitTarget,
                    LinearLayout.LayoutParams(dp(32), dp(24)),
                )
            }
        } else {
            labelView
        }
        val input = EditText(this).apply {
            setText(value)
            if (placeholder.isNotBlank()) hint = placeholder
            setHintTextColor(0x807D8590.toInt())
            setTextColor(TerminalTheme.INK_PRIMARY)
            textSize = 13.5f
            if (mono) typeface = android.graphics.Typeface.MONOSPACE
            this.inputType = inputType
            isSingleLine = true
            background = TerminalTheme.borderedBoxBackground(
                this@MainActivity,
                fillColor = TerminalTheme.CANVAS,
                strokeColor = TerminalTheme.BORDER,
                radiusDp = 8f,
            )
            setPadding(dp(10), dp(9), dp(10), dp(9))
            setOnFocusChangeListener { v, hasFocus ->
                v.background = TerminalTheme.borderedBoxBackground(
                    this@MainActivity,
                    fillColor = TerminalTheme.CANVAS,
                    strokeColor = if (hasFocus) TerminalTheme.CYAN else TerminalTheme.BORDER,
                    radiusDp = 8f,
                )
            }
        }
        val errorView = TextView(this).apply {
            textSize = 11f
            setTextColor(TerminalTheme.CRIMSON)
            setPadding(dp(2), dp(2), 0, 0)
            visibility = View.GONE
        }
        val container = LinearLayout(this).apply {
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

    private fun obsidianDropdownField(
        label: String,
        items: List<String>,
        value: String,
        editable: Boolean,
        inputType: Int,
        mono: Boolean,
    ): ObsidianDropdownField {
        val labelView = TextView(this).apply {
            text = label
            textSize = 11f
            setTextColor(TerminalTheme.INK_MUTED)
            setPadding(dp(2), 0, 0, dp(4))
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = TerminalTheme.borderedBoxBackground(
                this@MainActivity,
                fillColor = TerminalTheme.CANVAS,
                strokeColor = TerminalTheme.BORDER,
                radiusDp = 8f,
            )
        }
        val input = android.widget.AutoCompleteTextView(this).apply {
            setAdapter(
                android.widget.ArrayAdapter(
                    this@MainActivity,
                    android.R.layout.simple_dropdown_item_1line,
                    items,
                ),
            )
            threshold = 0
            setText(value, false)
            setTextColor(TerminalTheme.INK_PRIMARY)
            textSize = 13.5f
            if (mono) typeface = android.graphics.Typeface.MONOSPACE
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
                    this@MainActivity,
                    fillColor = TerminalTheme.CANVAS,
                    strokeColor = if (hasFocus) TerminalTheme.CYAN else TerminalTheme.BORDER,
                    radiusDp = 8f,
                )
            }
            setOnClickListener { showDropDown() }
        }
        val arrow = TextView(this).apply {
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
        val errorView = TextView(this).apply {
            textSize = 11f
            setTextColor(TerminalTheme.CRIMSON)
            setPadding(dp(2), dp(2), 0, 0)
            visibility = View.GONE
        }
        val container = LinearLayout(this).apply {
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

    private fun loadMuxProfiles(
        preferences: SharedPreferences,
    ): MutableList<MuxConnectionProfile> {
        val encoded = preferences.getString(PREFERENCE_MUX_PROFILES, null)
        if (encoded != null) {
            try {
                val profiles = mutableListOf<MuxConnectionProfile>()
                val array = JSONArray(encoded)
                var migratedIds = false
                for (index in 0 until array.length()) {
                    val item = array.optJSONObject(index) ?: continue
                    val rawId = item.optString("id").trim()
                    if (rawId.isBlank()) migratedIds = true
                    val profile = MuxConnectionProfile(
                        id = rawId.ifBlank { java.util.UUID.randomUUID().toString() },
                        name = item.optString("name").trim(),
                        host = item.optString("host").trim(),
                        user = item.optString("user").trim(),
                        port = item.optInt("port", -1),
                        remoteWeztermPath = item.optString("remote_wezterm_path").trim(),
                        identityKeyName = item.optString("identityKeyName").trim(),
                        useMux = item.optBoolean("use_mux", true),
                    )
                    if (profile.name.isNotBlank() && profile.host.isNotBlank() &&
                        profile.user.isNotBlank() && profile.port in 1..65535 &&
                        (!profile.useMux || profile.remoteWeztermPath.isNotBlank())
                    ) {
                        val duplicate = profiles.indexOfFirst { it.id == profile.id }
                        if (duplicate >= 0) profiles[duplicate] = profile else profiles.add(profile)
                    }
                }
                if (migratedIds) {
                    persistMuxProfiles(preferences, profiles)
                }
                return profiles
            } catch (failure: Throwable) {
                logProfileFailure("load", failure)
            }
        }
        val currentHost = preferences.getString(PREFERENCE_HOST, "").orEmpty().trim()
        val currentUser = preferences.getString(PREFERENCE_USER, "").orEmpty().trim()
        val currentPort = preferences.getInt(PREFERENCE_PORT, DEFAULT_MUX_PORT)
            .takeIf { it in 1..65535 }
            ?: DEFAULT_MUX_PORT
        val currentRemotePath =
            preferences.getString(PREFERENCE_REMOTE_WEZTERM, DEFAULT_WINDOWS_WEZTERM_PATH)
                .orEmpty()
                .ifBlank { DEFAULT_WINDOWS_WEZTERM_PATH }
        val profiles = mutableListOf<MuxConnectionProfile>()
        if (currentHost.isNotBlank() && currentUser.isNotBlank()) {
            val migrated = MuxConnectionProfile(
                name = currentHost,
                host = currentHost,
                user = currentUser,
                port = currentPort,
                remoteWeztermPath = currentRemotePath,
            )
            profiles.add(migrated)
            persistMuxProfiles(preferences, profiles)
            preferences.edit()
                .putString(PREFERENCE_MUX_SELECTED_PROFILE, migrated.id)
                .apply()
        }
        return profiles
    }

    private fun persistMuxProfiles(
        preferences: SharedPreferences,
        profiles: List<MuxConnectionProfile>,
    ) {
        val encoded = JSONArray()
        profiles.forEach { profile ->
            encoded.put(
                JSONObject()
                    .put("id", profile.id)
                    .put("name", profile.name)
                    .put("host", profile.host)
                    .put("user", profile.user)
                    .put("port", profile.port)
                    .put("remote_wezterm_path", profile.remoteWeztermPath)
                    .put("identityKeyName", profile.identityKeyName)
                    .put("use_mux", profile.useMux),
            )
        }
        preferences.edit()
            .putString(PREFERENCE_MUX_PROFILES, encoded.toString())
            .apply()
    }

    private fun logProfileFailure(operation: String, failure: Throwable) {
        android.util.Log.w("WezMobile", "MUX profile $operation failed", failure)
    }

    private fun showDisconnectConfirmation() {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.ssh_disconnect_title)
            .setMessage(R.string.ssh_disconnect_message)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.ssh_disconnect) { _, _ -> disconnectSession() }
            .show()
    }

    private fun sshConnectedStatusText(): String {
        val label = activeSshSessionLabel ?: run {
            val prefs = getSharedPreferences(PREFERENCES_NAME, MODE_PRIVATE)
            val host = prefs.getString(PREFERENCE_HOST, "").orEmpty().trim()
            val user = prefs.getString(PREFERENCE_USER, "").orEmpty().trim()
            when {
                user.isNotBlank() && host.isNotBlank() -> "$user@$host"
                host.isNotBlank() -> host
                else -> null
            }
        }
        return if (!label.isNullOrBlank()) {
            getString(R.string.ssh_connected_host, label)
        } else {
            getString(R.string.ssh_pty_ready)
        }
    }

    private fun disconnectSession() {
        activeChallengeDialog?.dismiss()
        activeChallengeDialog = null
        pollPausedForChallenge = false
        activeSshSessionLabel = null
        val error = NativeBridge.nativeSshDisconnect()
        terminalKeyboard.clearComposerDrafts()
        statusText.text = if (error == null) {
            getString(R.string.app_name)
        } else {
            getString(R.string.ssh_disconnect_failed, error)
        }
        updateTerminalInputState()
        updateConnectionControls()
    }

    private fun handleSshEvent(encoded: String) {
        val event = try {
            JSONObject(encoded)
        } catch (error: Exception) {
            statusText.text = getString(R.string.ssh_event_invalid, error.message ?: "JSON")
            return
        }

        when (event.optString("type")) {
            "banner" -> {
                val message = event.optNullableString("message")
                if (!message.isNullOrBlank()) {
                    statusText.text = message
                }
            }
            "verify_host" -> showHostVerificationDialog(
                message = event.getString("message"),
                pausePolling = true,
                onDecision = ::answerHostVerification,
            )
            "authenticate" -> {
                val rawPrompts = event.getJSONArray("prompts")
                val parsed = buildList {
                    for (i in 0 until rawPrompts.length()) {
                        val p = rawPrompts.getJSONObject(i)
                        add(
                            AuthPrompt(
                                label = p.optString("text", getString(R.string.ssh_authentication_answer)),
                                echo = p.optBoolean("echo", false),
                            ),
                        )
                    }
                }
                showAuthenticationDialog(
                    username = event.optString("username"),
                    instructions = event.optNullableString("instructions").orEmpty(),
                    prompts = parsed,
                    pausePolling = true,
                    onCancel = { disconnectSession() },
                    onSubmit = { answers ->
                        val error = NativeBridge.nativeSshAnswerAuthentication(answers.toString())
                        if (error == null) {
                            statusText.text = getString(R.string.ssh_authentication_sent)
                            null
                        } else {
                            getString(R.string.ssh_authentication_failed, error)
                        }
                    },
                )
            }
            "host_verification_failed" -> {
                val address = event.optString("remote_address")
                val fingerprint = event.optString("fingerprint")
                showFatalSshError(getString(R.string.ssh_host_key_changed, address, fingerprint))
            }
            "authenticated" -> {
                val error = NativeBridge.nativeSshOpenPty()
                if (error == null) {
                    statusText.text = getString(R.string.ssh_opening_pty)
                } else {
                    showFatalSshError(error)
                }
            }
            "pty_ready" -> {
                statusText.text = sshConnectedStatusText()
                terminalSurface.requestFocus()
                NativeBridge.nativeSshPumpTerminal()
                updateTerminalInputState(showWhenReady = true)
            }
            "pty_exited" -> {
                val exitCode = if (event.isNull("exit_code")) "?" else event.getInt("exit_code").toString()
                showFatalSshError(getString(R.string.ssh_pty_exited, exitCode))
            }
            "pty_error" -> showFatalSshError(event.optString("message", getString(R.string.ssh_unknown_error)))
            "error", "control_error" -> {
                showFatalSshError(event.optString("message", getString(R.string.ssh_unknown_error)))
            }
            else -> statusText.text = getString(R.string.ssh_event_invalid, encoded)
        }
    }

    private fun handleMuxEvent(encoded: String) {
        val event = try {
            JSONObject(encoded)
        } catch (error: Exception) {
            statusText.text = getString(R.string.mux_event_invalid, error.message ?: "JSON")
            return
        }

        when (event.optString("type")) {
            "connecting" -> statusText.text = getString(R.string.mux_negotiating)
            "verify_host" -> showHostVerificationDialog(
                message = event.optString("message"),
                pausePolling = false,
            ) { trust ->
                if (!trust) disableMuxAutoReconnect()
                val error = NativeBridge.nativeMuxAnswerHostVerification(trust)
                if (trust && error != null) statusText.text = error
            }
            "authenticate" -> {
                val rawPrompts = event.optJSONArray("prompts") ?: JSONArray()
                val parsed = buildList {
                    for (i in 0 until rawPrompts.length()) {
                        val p = rawPrompts.optJSONObject(i) ?: continue
                        add(
                            AuthPrompt(
                                label = p.optString("prompt", "Password:"),
                                echo = p.optBoolean("echo", false),
                            ),
                        )
                    }
                }
                showAuthenticationDialog(
                    username = event.optString("username"),
                    instructions = event.optString("instructions"),
                    prompts = parsed,
                    pausePolling = false,
                    onCancel = {
                        disableMuxAutoReconnect()
                        NativeBridge.nativeMuxAnswerAuthentication("[]")
                    },
                    onSubmit = { answers -> NativeBridge.nativeMuxAnswerAuthentication(answers.toString()) },
                )
            }
            "attached" -> {
                restorePreferredMuxTab()
                muxTabCount = event.optInt("tab_count", 0)
                getSharedPreferences(PREFERENCES_NAME, MODE_PRIVATE)
                    .edit()
                    .putBoolean(PREFERENCE_MUX_AUTO_REATTACH, true)
                    .apply()
                muxReconnectAttempt = 0
                muxReconnectScheduled = false
                muxAutoReconnectStarting = false
                mainHandler.removeCallbacks(retryMuxConnection)
                statusText.text = getString(
                    R.string.mux_attached,
                    muxTabCount,
                )
                terminalSurface.requestFocus()
                terminalSurface.scrollToBottom()
                NativeBridge.nativeMuxPumpTerminal()
                updateTerminalInputState(showWhenReady = muxTabCount > 0)
                updateConnectionControls()
            }
            "tabs_changed" -> applyMuxTabs(event.optJSONArray("tabs") ?: JSONArray())
            "detached" -> {
                resetMuxUi()
                if (muxAutoReconnectEnabled()) {
                    scheduleMuxReconnect(getString(R.string.mux_connection_lost))
                } else {
                    statusText.text = getString(R.string.mux_detached)
                }
            }
            "error" -> handleMuxFailure(
                event.optString("message", getString(R.string.ssh_unknown_error)),
            )
            else -> statusText.text = getString(R.string.mux_event_invalid, encoded)
        }
    }

    private data class AuthPrompt(val label: String, val echo: Boolean)

    private fun showHostVerificationDialog(
        message: String,
        pausePolling: Boolean,
        onDecision: (Boolean) -> Unit,
    ) {
        if (isFinishing || isDestroyed || activeChallengeDialog != null) return
        if (pausePolling) pollPausedForChallenge = true
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.ssh_host_verification_title)
            .setMessage(message)
            .setCancelable(false)
            .setNegativeButton(R.string.ssh_reject_host) { _, _ -> onDecision(false) }
            .setPositiveButton(R.string.ssh_trust_host) { _, _ -> onDecision(true) }
            .create()
        dialog.setOnDismissListener { activeChallengeDialog = null }
        activeChallengeDialog = dialog
        dialog.show()
    }

    private fun showAuthenticationDialog(
        username: String,
        instructions: String,
        prompts: List<AuthPrompt>,
        pausePolling: Boolean,
        onCancel: () -> Unit,
        onSubmit: (JSONArray) -> String?,
    ) {
        if (isFinishing || isDestroyed || activeChallengeDialog != null) return
        if (pausePolling) pollPausedForChallenge = true
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(4))
        }
        val subtitle = buildString {
            if (instructions.isNotBlank()) append(instructions)
        }
        if (subtitle.isNotBlank()) {
            content.addView(
                TextView(this).apply {
                    text = subtitle
                    textSize = 12.5f
                    setTextColor(TerminalTheme.INK_MUTED)
                    setPadding(0, 0, 0, dp(10))
                },
            )
        }
        val inputs = mutableListOf<ObsidianTextField>()
        prompts.forEach { prompt ->
            val field = obsidianTextField(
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
            getString(R.string.ssh_authentication_title)
        } else {
            getString(R.string.ssh_authentication_title_user, username)
        }
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setView(ScrollView(this).apply { addView(content) })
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
                    statusText.text = error
                    return@setOnClickListener
                }
                if (pausePolling) pollPausedForChallenge = false
                dialog.dismiss()
            }
        }
        dialog.setOnDismissListener { activeChallengeDialog = null }
        activeChallengeDialog = dialog
        dialog.show()
        inputs.firstOrNull()?.input?.requestFocus()
    }

    private fun restoreMuxTabs(encoded: String) {
        try {
            applyMuxTabs(JSONArray(encoded))
        } catch (error: Exception) {
            statusText.text = getString(R.string.mux_event_invalid, error.message ?: "JSON")
        }
    }

    private fun applyMuxTabs(tabs: JSONArray) {
        muxTabCount = tabs.length()
        var activeIndex = -1
        var activeTitle = ""
        var activeRemoteTabId: Long? = null
        var preferredIndex = -1
        var preferredTitle = ""
        val pendingRestore = pendingMuxRestoreRemoteTabId
        for (index in 0 until tabs.length()) {
            val tab = tabs.optJSONObject(index) ?: continue
            val remoteTabId = tab.optLong("remote_tab_id", -1L)
            val title = tab.optString("title").replace(Regex("[\\r\\n\\t]"), " ")
            if (remoteTabId == pendingRestore) {
                preferredIndex = index
                preferredTitle = title
            }
            if (tab.optBoolean("active", false)) {
                activeIndex = index
                activeTitle = title
                activeRemoteTabId = remoteTabId.takeIf { it >= 0L }
            }
        }

        if (pendingRestore != null) {
            if (activeRemoteTabId == pendingRestore) {
                pendingMuxRestoreRemoteTabId = null
            } else if (preferredIndex >= 0 &&
                NativeBridge.nativeMuxActivateTab(pendingRestore) == null
            ) {
                activeIndex = preferredIndex
                activeTitle = preferredTitle
                activeRemoteTabId = pendingRestore
            } else {
                pendingMuxRestoreRemoteTabId = null
            }
        }

        this.activeMuxRemoteTabId = activeRemoteTabId
        terminalKeyboard.switchComposerContext(activeRemoteTabId?.let(::muxComposerContext))
        activeRemoteTabId?.let(::persistPreferredMuxTabId)

        if (muxTabCount == 0) {
            activeMuxTabIndex = 0
            muxTabCounter.text = "0/0"
            statusText.text = getString(R.string.mux_no_tabs_status)
        } else {
            val displayIndex = if (activeIndex >= 0) activeIndex + 1 else 1
            activeMuxTabIndex = displayIndex
            muxTabCounter.text = "$displayIndex/$muxTabCount"
            val displayTitle = activeTitle.ifBlank { getString(R.string.mux_untitled_tab) }.take(80)
            statusText.text = getString(
                R.string.mux_active_tab,
                displayIndex,
                muxTabCount,
                displayTitle,
            )
        }
        updateTerminalInputState()
        updateConnectionControls()
    }

    private fun showMuxCloseConfirmation() {
        if (muxTabCount == 0 || muxCommandInFlight) return
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.mux_close_tab_title)
            .setMessage(R.string.mux_close_tab_message)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.mux_close_tab) { _, _ ->
                runMuxCommand(
                    getString(R.string.mux_closing_tab),
                    NativeBridge::nativeMuxCloseActiveTab,
                )
            }
            .show()
    }

    private fun showMuxDetachConfirmation() {
        if (!NativeBridge.nativeMuxHasSession() || muxCommandInFlight) return
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.mux_detach_title)
            .setMessage(R.string.mux_detach_message)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.mux_detach) { _, _ -> detachMuxSession() }
            .show()
    }

    private fun runMuxCommand(progress: String, command: () -> String?) {
        if (!NativeBridge.nativeMuxReady() || muxCommandInFlight) return
        muxCommandInFlight = true
        pendingMuxRestoreRemoteTabId = null
        statusText.text = progress
        updateConnectionControls()
        Thread(
            {
                val error = try {
                    command()
                } catch (failure: Throwable) {
                    failure.message ?: failure.javaClass.simpleName
                }
                mainHandler.post {
                    muxCommandInFlight = false
                    if (error == null) {
                        NativeBridge.nativeMuxPollEvent()?.let(::handleMuxEvent)
                        NativeBridge.nativeMuxPumpTerminal()
                    } else {
                        statusText.text = getString(R.string.mux_command_failed, error)
                    }
                    updateTerminalInputState()
                    updateConnectionControls()
                }
            },
            "wezterm-mux-ui-command",
        ).start()
    }

    private fun detachMuxSession(
        clearAutoReconnect: Boolean = true,
        afterDetach: (() -> Unit)? = null,
    ) {
        if (muxCommandInFlight) return
        if (clearAutoReconnect) disableMuxAutoReconnect()
        muxCommandInFlight = true
        statusText.text = if (clearAutoReconnect) {
            getString(R.string.mux_detaching)
        } else {
            getString(R.string.mux_reconnect_cleaning_up)
        }
        updateConnectionControls()
        Thread(
            {
                val error = try {
                    NativeBridge.nativeMuxDetach()
                } catch (failure: Throwable) {
                    failure.message ?: failure.javaClass.simpleName
                }
                mainHandler.post {
                    muxCommandInFlight = false
                    resetMuxUi()
                    if (afterDetach != null) {
                        afterDetach()
                    } else {
                        statusText.text = if (error == null) {
                            getString(R.string.mux_detached)
                        } else {
                            getString(R.string.mux_detach_failed, error)
                        }
                    }
                    updateTerminalInputState()
                    updateConnectionControls()
                }
            },
            "wezterm-mux-detach",
        ).start()
    }

    private fun handleMuxFailure(message: String) {
        if (!muxAutoReconnectEnabled()) {
            showFatalMuxError(message)
            return
        }
        if (muxCommandInFlight) return
        statusText.text = getString(R.string.mux_reconnect_after_error, message)
        detachMuxSession(clearAutoReconnect = false) {
            scheduleMuxReconnect(message)
        }
    }

    private fun maybeAutoReconnectMux() {
        if (!activityStarted || !rendererReady || muxCommandInFlight || muxAutoReconnectStarting) {
            return
        }
        if (!muxAutoReconnectEnabled()) return
        if (NativeBridge.nativeSshHasSession() || NativeBridge.nativeMuxHasSession()) return

        val preferences = getSharedPreferences(PREFERENCES_NAME, MODE_PRIVATE)
        val host = preferences.getString(PREFERENCE_HOST, "")?.trim().orEmpty()
        val user = preferences.getString(PREFERENCE_USER, "")?.trim().orEmpty()
        val port = preferences.getInt(PREFERENCE_PORT, 22)
        val remoteWeztermPath =
            preferences.getString(PREFERENCE_REMOTE_WEZTERM, "wezterm")
                ?.trim()
                .orEmpty()
        if (host.isBlank() || user.isBlank() || port !in 1..65535 || remoteWeztermPath.isBlank()) {
            disableMuxAutoReconnect()
            statusText.text = getString(R.string.mux_reconnect_missing_endpoint)
            return
        }

        muxAutoReconnectStarting = true
        muxReconnectScheduled = false
        statusText.text = getString(R.string.mux_reconnecting, user, host, port)
        updateConnectionControls()
        pendingMuxRestoreRemoteTabId = preferredMuxTabId().takeIf { it >= 0L }
        val savedKeyName = preferences.getString(PREFERENCE_IDENTITY_KEY, "")
            ?.trim()
            .orEmpty()
            .ifBlank { null }
        val identityPath = resolveSelectedIdentityPath(savedKeyName, debugIdentityFile())
        val error = try {
            NativeBridge.nativeMuxStart(
                host,
                user,
                port,
                filesDir.absolutePath,
                identityPath,
                remoteWeztermPath,
                preferredMuxTabId(),
            )
        } catch (failure: Throwable) {
            failure.message ?: failure.javaClass.simpleName
        }
        muxAutoReconnectStarting = false
        if (error == null) {
            statusText.text = getString(R.string.mux_connecting, user, host, port)
        } else {
            scheduleMuxReconnect(error)
        }
        updateConnectionControls()
    }

    private fun scheduleMuxReconnect(reason: String) {
        if (!activityStarted || !muxAutoReconnectEnabled() || muxReconnectScheduled) return
        if (NativeBridge.nativeSshHasSession() || NativeBridge.nativeMuxHasSession()) return
        val delaysMs = longArrayOf(1_000L, 2_000L, 4_000L, 8_000L, 15_000L, 30_000L)
        val delayMs = delaysMs[muxReconnectAttempt.coerceAtMost(delaysMs.lastIndex)]
        muxReconnectAttempt += 1
        muxReconnectScheduled = true
        statusText.text = getString(
            R.string.mux_reconnect_scheduled,
            reason.take(120),
            (delayMs / 1_000L).coerceAtLeast(1L),
        )
        mainHandler.removeCallbacks(retryMuxConnection)
        mainHandler.postDelayed(retryMuxConnection, delayMs)
        updateConnectionControls()
    }

    private fun muxAutoReconnectEnabled(): Boolean =
        getSharedPreferences(PREFERENCES_NAME, MODE_PRIVATE)
            .getBoolean(PREFERENCE_MUX_AUTO_REATTACH, false)

    private fun preferredMuxTabId(): Long =
        getSharedPreferences(PREFERENCES_NAME, MODE_PRIVATE)
            .getLong(PREFERENCE_MUX_REMOTE_TAB_ID, -1L)

    private fun restorePreferredMuxTab() {
        val remoteTabId = preferredMuxTabId()
        if (remoteTabId < 0L || !NativeBridge.nativeMuxReady()) return
        pendingMuxRestoreRemoteTabId = remoteTabId
        NativeBridge.nativeMuxActivateTab(remoteTabId)
    }

    private fun muxComposerContext(remoteTabId: Long): String =
        "$MUX_COMPOSER_CONTEXT_PREFIX$remoteTabId"

    private fun persistPreferredMuxTabId(remoteTabId: Long) {
        getSharedPreferences(PREFERENCES_NAME, MODE_PRIVATE)
            .edit()
            .putLong(PREFERENCE_MUX_REMOTE_TAB_ID, remoteTabId)
            .apply()
    }

    private fun loadComposerDrafts(): Map<String, String> {
        val encoded = getSharedPreferences(PREFERENCES_NAME, MODE_PRIVATE)
            .getString(PREFERENCE_COMPOSER_DRAFTS, null)
            ?: return emptyMap()
        return try {
            val objectValue = JSONObject(encoded)
            buildMap {
                objectValue.keys().forEach { context ->
                    put(context, objectValue.optString(context))
                }
            }
        } catch (_: Exception) {
            emptyMap()
        }
    }

    private fun persistComposerDrafts(drafts: Map<String, String>) {
        updatePersistedComposerDrafts(drafts, commitNow = false)
    }

    private fun persistComposerDraftsNow(drafts: Map<String, String>) {
        updatePersistedComposerDrafts(drafts, commitNow = true)
    }

    private fun updatePersistedComposerDrafts(
        drafts: Map<String, String>,
        commitNow: Boolean,
    ) {
        val editor = getSharedPreferences(PREFERENCES_NAME, MODE_PRIVATE).edit()
        if (drafts.isEmpty()) {
            editor.remove(PREFERENCE_COMPOSER_DRAFTS)
        } else {
            val objectValue = JSONObject()
            drafts.forEach { (context, text) -> objectValue.put(context, text) }
            editor.putString(PREFERENCE_COMPOSER_DRAFTS, objectValue.toString())
        }
        if (commitNow) editor.commit() else editor.apply()
    }

    private fun disableMuxAutoReconnect() {
        mainHandler.removeCallbacks(retryMuxConnection)
        muxReconnectScheduled = false
        muxReconnectAttempt = 0
        getSharedPreferences(PREFERENCES_NAME, MODE_PRIVATE)
            .edit()
            .putBoolean(PREFERENCE_MUX_AUTO_REATTACH, false)
            .apply()
    }

    private fun showFatalMuxError(message: String) {
        statusText.text = getString(R.string.mux_failed, message)
        if (activeChallengeDialog != null) return
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.mux_error_title)
            .setMessage(message)
            .setPositiveButton(android.R.string.ok) { _, _ -> detachMuxSession() }
            .setCancelable(false)
            .create()
        dialog.setOnDismissListener { activeChallengeDialog = null }
        activeChallengeDialog = dialog
        dialog.show()
    }

    private fun resetMuxUi() {
        activeMuxRemoteTabId = null
        terminalKeyboard.switchComposerContext(null)
        muxTabCount = 0
        statusText.text = getString(R.string.mux_no_tabs_status)
        terminalSurface.scrollToBottom()
    }

    private fun startTerminalSelection() {
        selectionActionMode?.finish()
        selectionActionMode = terminalSurface.startActionMode(
            terminalSelectionCallback,
            ActionMode.TYPE_FLOATING,
        )
        if (selectionActionMode == null) {
            terminalSurface.clearSelectionMode()
        } else {
            statusText.text = getString(R.string.selection_mode_active)
        }
    }

    private fun finishTerminalSelection() {
        val activeMode = selectionActionMode
        if (activeMode == null) {
            terminalSurface.clearSelectionMode()
        } else {
            activeMode.finish()
        }
    }

    private fun clipboardText(): String? {
        return try {
            val clipboard = getSystemService(ClipboardManager::class.java)
            val clip = clipboard.primaryClip
            if (clip == null || clip.itemCount == 0) {
                null
            } else {
                clip.getItemAt(0).coerceToText(this)?.toString()?.takeIf(String::isNotEmpty)
            }
        } catch (_: SecurityException) {
            null
        }
    }

    private fun copyTerminalSelection() {
        val selected = NativeBridge.nativeSelectionText()
        if (selected.isNullOrEmpty()) {
            statusText.text = getString(R.string.selection_empty)
            return
        }
        val clipboard = getSystemService(ClipboardManager::class.java)
        clipboard.setPrimaryClip(
            ClipData.newPlainText(getString(R.string.selection_clipboard_label), selected),
        )
        statusText.text = getString(R.string.selection_copied, selected.codePointCount(0, selected.length))
        selectionActionMode?.finish()
    }

    private fun pasteClipboardIntoTerminal() {
        val text = clipboardText()
        if (text == null) {
            statusText.text = getString(R.string.selection_clipboard_empty)
            return
        }
        val error = NativeBridge.nativeSshWriteText(text)
        statusText.text = if (error == null) {
            getString(R.string.selection_pasted, text.codePointCount(0, text.length))
        } else {
            getString(R.string.selection_paste_failed, error)
        }
        selectionActionMode?.finish()
        terminalSurface.noteInputReturnedToLiveBottom()
    }

    /**
     * Saves everything from the top of the viewport the user is looking at
     * through the live cursor row. The anchor is captured on the UI thread
     * by the native call; the RPC wait and file write run on a worker
     * thread. The selection and floating menu stay open.
     */
    private fun saveTerminalViewport() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q &&
            checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            pendingViewportSaveAfterPermission = true
            requestPermissions(
                arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE),
                REQUEST_VIEWPORT_SAVE_PERMISSION,
            )
            statusText.text = getString(R.string.selection_save_permission)
            return
        }
        val envelope = NativeBridge.nativeBeginViewportExport()
        if (envelope == null) {
            statusText.text = getString(R.string.selection_save_failed, getString(R.string.selection_save_unavailable))
            return
        }
        // The envelope carries everything needed (anchor already captured
        // on the UI thread); MediaStore/file I/O must stay off the UI
        // thread for large exports, so both paths write from the worker.
        statusText.text = getString(R.string.selection_save_pending)
        thread(name = "viewport-export") {
            val waited = if (JSONObject(envelope).optBoolean("pending")) {
                NativeBridge.nativeViewportExportWait()
                    ?: "{\"ok\":false,\"error\":\"no pending viewport export\"}"
            } else {
                envelope
            }
            deliverViewportExport(waited)
        }
    }

    private fun deliverViewportExport(envelope: String) {
        val parsed = JSONObject(envelope)
        if (!parsed.optBoolean("ok")) {
            postExportStatus(getString(R.string.selection_save_failed, parsed.optString("error")))
            return
        }
        val name = try {
            writeExportToDownloads(parsed.optString("text"))
        } catch (failure: Throwable) {
            postExportStatus(
                getString(
                    R.string.selection_save_failed,
                    failure.message ?: failure.javaClass.simpleName,
                ),
            )
            return
        }
        postExportStatus(getString(R.string.selection_saved, name))
    }

    private fun postExportStatus(message: String) {
        mainHandler.post { statusText.text = message }
    }

    private fun writeExportToDownloads(text: String): String {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val name = "wezmobile-$stamp.txt"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.MIME_TYPE, "text/plain")
            }
            val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("MediaStore rejected $name")
            contentResolver.openOutputStream(uri)?.use { stream ->
                stream.write(text.toByteArray(Charsets.UTF_8))
            } ?: throw IllegalStateException("cannot open output stream for $name")
        } else {
            val downloads = Environment.getExternalStoragePublicDirectory(
                Environment.DIRECTORY_DOWNLOADS,
            )
            if (!downloads.isDirectory && !downloads.mkdirs()) {
                throw IllegalStateException("cannot create ${downloads.path}")
            }
            File(downloads, name).writeText(text, Charsets.UTF_8)
        }
        return name
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST_VIEWPORT_SAVE_PERMISSION) return
        pendingViewportSaveAfterPermission = false
        if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            saveTerminalViewport()
        } else {
            statusText.text = getString(R.string.selection_save_failed, getString(R.string.selection_save_permission))
        }
    }

    private fun updateViewportStatus(offset: Int) {
        val clampedOffset = offset.coerceAtLeast(0)
        val wasInHistory = lastViewportOffset > 0
        lastViewportOffset = clampedOffset
        historyBottomButton.visibility = if (clampedOffset > 0) View.VISIBLE else View.GONE
        if (clampedOffset > 0) {
            statusText.text = getString(R.string.history_offset, clampedOffset)
        } else if (wasInHistory) {
            statusText.text = getString(R.string.history_live_bottom)
        }
    }

    private fun answerHostVerification(trust: Boolean) {
        val error = NativeBridge.nativeSshAnswerHostVerification(trust)
        pollPausedForChallenge = false
        if (error != null) {
            showFatalSshError(error)
        } else {
            statusText.text = if (trust) {
                getString(R.string.ssh_host_trusted)
            } else {
                getString(R.string.ssh_host_rejected)
            }
        }
    }

    private fun showFatalSshError(message: String) {
        if (activeChallengeDialog != null) return
        pollPausedForChallenge = true
        statusText.text = getString(R.string.ssh_failed, message)
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.ssh_error_title)
            .setMessage(message)
            .setPositiveButton(android.R.string.ok) { _, _ -> disconnectSession() }
            .setCancelable(false)
            .create()
        dialog.setOnDismissListener { activeChallengeDialog = null }
        activeChallengeDialog = dialog
        dialog.show()
    }

    private fun updateConnectionControls() {
        val sshActive = NativeBridge.nativeSshHasSession()
        val muxActive = NativeBridge.nativeMuxHasSession()
        val muxReady = NativeBridge.nativeMuxReady()
        val sessionActive = sshActive || muxActive
        if (sessionActive) {
            window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU &&
                !notificationPermissionRequested &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                notificationPermissionRequested = true
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
            val summary = when {
                muxReady -> getString(R.string.session_keepalive_mux, muxTabCount)
                sshActive -> sshConnectedStatusText()
                else -> getString(R.string.session_keepalive_connecting)
            }
            if (activityStarted && (!keepAliveServiceRunning || summary != lastKeepAliveSummary)) {
                TerminalSessionService.startOrUpdate(this, summary)
                keepAliveServiceRunning = true
                lastKeepAliveSummary = summary
            }
        } else {
            window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            if (keepAliveServiceRunning) {
                TerminalSessionService.stop(this)
                keepAliveServiceRunning = false
                lastKeepAliveSummary = ""
            }
        }

        connectButton.text = when {
            muxActive -> getString(R.string.mux_detach)
            sshActive -> getString(R.string.ssh_disconnect)
            muxReconnectScheduled || muxAutoReconnectStarting ->
                getString(R.string.mux_stop_reconnect)
            else -> "+"
        }
        connectButton.contentDescription = when {
            muxActive -> getString(R.string.mux_detach_description)
            sshActive -> getString(R.string.ssh_disconnect)
            muxReconnectScheduled || muxAutoReconnectStarting ->
                getString(R.string.mux_stop_reconnect)
            else -> getString(R.string.mux_connection_title)
        }
        connectButton.isEnabled = !muxCommandInFlight
        connectButton.alpha = if (connectButton.isEnabled) 1f else 0.45f
        if (muxActive || sshActive) {
            TerminalTheme.styleTacticalButton(
                connectButton,
                fillColor = TerminalTheme.SURFACE,
                strokeColor = TerminalTheme.CRIMSON,
                pressedColor = TerminalTheme.CRIMSON_TINT,
                textColor = TerminalTheme.CRIMSON,
            )
        } else if (muxReconnectScheduled || muxAutoReconnectStarting) {
            TerminalTheme.styleTacticalButton(
                connectButton,
                fillColor = TerminalTheme.SURFACE,
                strokeColor = TerminalTheme.AMBER,
                pressedColor = TerminalTheme.ACTIVE_FILL,
                textColor = TerminalTheme.AMBER,
            )
        } else {
            TerminalTheme.styleTacticalButton(
                connectButton,
                fillColor = TerminalTheme.CYAN_TINT,
                strokeColor = TerminalTheme.CYAN,
                pressedColor = TerminalTheme.CYAN_DIM,
                textColor = TerminalTheme.CYAN,
            )
        }
        val dotColor = when {
            muxReady || NativeBridge.nativeSshPtyReady() -> TerminalTheme.EMERALD
            muxActive || sshActive || muxReconnectScheduled || muxAutoReconnectStarting ->
                TerminalTheme.AMBER
            else -> TerminalTheme.INK_MUTED
        }
        statusDot?.background = TerminalTheme.dotDrawable(dotColor)

        val isConnectIconOnly = !muxActive && !sshActive &&
            !muxReconnectScheduled && !muxAutoReconnectStarting
        connectButton.textSize = if (isConnectIconOnly) 18f else 12f
        connectButton.setPadding(
            if (isConnectIconOnly) 0 else dp(10),
            0,
            if (isConnectIconOnly) 0 else dp(10),
            0,
        )
        connectButton.layoutParams = LinearLayout.LayoutParams(
            if (isConnectIconOnly) dp(38) else ViewGroup.LayoutParams.WRAP_CONTENT,
            dp(32),
        )
        connectButton.minimumWidth = if (isConnectIconOnly) 0 else dp(52)

        muxTabControlsGroup.visibility = if (muxReady) View.VISIBLE else View.GONE
        topBarSpacer.visibility = if (muxReady) View.VISIBLE else View.GONE
        statusText.visibility = if (muxReady) View.GONE else View.VISIBLE
        val canSwitch = muxReady && muxTabCount > 1 && !muxCommandInFlight
        muxPreviousButton.isEnabled = canSwitch
        muxNextButton.isEnabled = canSwitch
        muxNewButton.isEnabled = muxReady && !muxCommandInFlight
        muxCloseButton.isEnabled = muxReady && muxTabCount > 0 && !muxCommandInFlight
        listOf(
            muxPreviousButton,
            muxNextButton,
            muxNewButton,
            muxCloseButton,
        ).forEach { button -> button.alpha = if (button.isEnabled) 1f else 0.45f }
    }

    private fun updateTerminalInputState(showWhenReady: Boolean = false) {
        val ready = remoteTerminalReady()
        val composerContext = when {
            NativeBridge.nativeSshPtyReady() -> SSH_COMPOSER_CONTEXT
            NativeBridge.nativeMuxReady() -> muxInputRemoteTabId()?.let(::muxComposerContext)
            else -> null
        }
        terminalKeyboard.switchComposerContext(composerContext)
        terminalKeyboard.setTerminalReady(ready)
        if (ready && (showWhenReady || !remoteWasReady)) {
            showTerminalKeyboard()
            maybeShowFirstRunGestureHint()
        } else if (!ready && terminalKeyboard.isPanelVisible()) {
            hideTerminalKeyboard()
        }
        remoteWasReady = ready
    }

    private fun remoteTerminalReady(): Boolean =
        NativeBridge.nativeSshPtyReady() ||
            (NativeBridge.nativeMuxReady() && muxTabCount > 0 && muxInputRemoteTabId() != null)

    private fun muxInputRemoteTabId(): Long? =
        activeMuxRemoteTabId ?: pendingMuxRestoreRemoteTabId

    private fun showTerminalKeyboard() {
        terminalKeyboard.showPanel()
        terminalSurface.requestFocus()
    }

    private fun hideTerminalKeyboard() {
        terminalKeyboard.hidePanel()
    }

    private fun maybeShowFirstRunGestureHint() {
        if (gestureHintOverlay != null || !::terminalContainer.isInitialized) return
        val prefs = getSharedPreferences(PREFERENCES_NAME, MODE_PRIVATE)
        if (prefs.getBoolean(PREFERENCE_GESTURE_HINT_SHOWN, false)) return
        val overlay = GestureHintOverlay(this) {
            prefs.edit().putBoolean(PREFERENCE_GESTURE_HINT_SHOWN, true).apply()
            gestureHintOverlay?.let(terminalContainer::removeView)
            gestureHintOverlay = null
        }
        gestureHintOverlay = overlay
        terminalContainer.addView(
            overlay,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
    }

    private fun compactToolbarButton(
        label: String,
        description: Int,
        action: () -> Unit,
    ): Button = Button(this).apply {
        text = label
        contentDescription = getString(description)
        textSize = 14f
        minHeight = 0
        minWidth = 0
        includeFontPadding = false
        gravity = Gravity.CENTER
        isAllCaps = false
        setPadding(0, 0, 0, 0)
        TerminalTheme.styleTacticalButton(this)
        setOnClickListener { action() }
    }

    private fun JSONObject.optNullableString(name: String): String? =
        if (!has(name) || isNull(name)) null else getString(name)

    private fun debugIdentityFile(): File? {
        if (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE == 0) return null
        return File(filesDir, DEBUG_IDENTITY_RELATIVE_PATH).takeIf(File::isFile)
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    private fun resolveSelectedIdentityPath(keyName: String?, fallback: java.io.File?): String {
        if (!keyName.isNullOrBlank()) {
            SshKeyStore.keyFile(this, keyName)?.let { return it.absolutePath }
        }
        return fallback?.absolutePath.orEmpty()
    }

    companion object {
        private const val PREFERENCE_IDENTITY_KEY = "identity_key_name"
        private const val PREFERENCE_GESTURE_HINT_SHOWN = "gesture_hint_shown"
        private const val SSH_POLL_INTERVAL_MS = 100L
        private const val PREFERENCES_NAME = "ssh_endpoint"
        private const val PREFERENCE_HOST = "host"
        private const val PREFERENCE_USER = "user"
        private const val PREFERENCE_PORT = "port"
        private const val PREFERENCE_REMOTE_WEZTERM = "remote_wezterm_path"
        private const val PREFERENCE_MUX_PROFILES = "mux_profiles"
        private const val PREFERENCE_MUX_SELECTED_PROFILE = "mux_selected_profile"
        private const val DEFAULT_UBUNTU_PROFILE_NAME = "Default"
        private const val DEFAULT_WINDOWS_PROFILE_NAME = "Windows"
        private const val DEFAULT_MUX_HOST = ""
        private const val DEFAULT_MUX_USER = ""
        private const val DEFAULT_MUX_PORT = 22
        private const val DEFAULT_UBUNTU_WEZTERM_PATH = "wezterm"
        private const val DEFAULT_WINDOWS_WEZTERM_PATH = "wezterm"
        private const val PREFERENCE_MUX_AUTO_REATTACH = "mux_auto_reattach"
        private const val PREFERENCE_MUX_REMOTE_TAB_ID = "mux_remote_tab_id"
        private const val SSH_COMPOSER_CONTEXT = "ssh"
        private const val PREFERENCE_COMPOSER_DRAFTS = "composer_drafts"
        private const val MUX_COMPOSER_CONTEXT_PREFIX = "mux:"
        private const val ACTION_COPY = 1_001
        private const val ACTION_PASTE = 1_002
        private const val ACTION_SELECT_ALL = 1_003
        private const val ACTION_CANCEL = 1_004
        private const val ACTION_SAVE = 1_005
        private const val REQUEST_VIEWPORT_SAVE_PERMISSION = 1_101
        private const val DEBUG_IDENTITY_RELATIVE_PATH =
            "ssh/identities/wezmobile_debug_ed25519"
    }
}
