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
import androidx.core.view.WindowInsetsControllerCompat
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
    private lateinit var rootView: FrameLayout
    private lateinit var terminalSurface: TerminalSurfaceView
    private lateinit var terminalKeyboard: TerminalKeyboardView
    private lateinit var zoomHudPill: TextView
    private var gestureHintOverlay: GestureHintOverlay? = null

    private val hideZoomHudRunnable = Runnable {
        if (::zoomHudPill.isInitialized) {
            zoomHudPill.visibility = View.GONE
        }
    }

    private var windowHasFocus = false
    private var lastSafeLeft = 0
    private var lastSafeTop = 0
    private var lastSafeRight = 0
    private var lastSafeBottom = 0
    private var imeCurrentlyVisible = false
    private var imeWasVisibleBeforeBackground = false

    private val syncRemotePtySizeRunnable = Runnable {
        if (activityStarted && windowHasFocus && rendererReady) {
            NativeBridge.nativeSyncRemotePtySize()
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var authChallenges: AuthChallengeController
    private lateinit var selectionController: TerminalSelectionController
    private lateinit var networkMonitor: NetworkChangeMonitor
    private var pendingNetworkReconnect = false
    private var muxNetworkProbeInFlight = false
    private val muxReconnect = MuxReconnectController(
        scheduleDelayed = { delayMs, action -> mainHandler.postDelayed(action, delayMs) },
        cancelScheduled = { action -> mainHandler.removeCallbacks(action) },
    )
    private var rendererDetail = ""
    private var activeSshSessionLabel: String? = null
    private var pollPausedForChallenge = false
    private var remoteWasReady = false
    private var muxTabCount = 0
    private var activeMuxTabIndex = 1
    private var muxCommandInFlight = false
    private var activeMuxRemoteTabId: Long? = null
    private var pendingMuxRestoreRemoteTabId: Long? = null
    private var appliedTerminalZoom = Int.MIN_VALUE
    private var rendererReady = false
    private var activityStarted = false
    private var lastViewportOffset = 0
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
        rootView = root
        val contentColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
        }
        root.addView(
            contentColumn,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )

        initTerminalSurfaceAndControllers(contentColumn)
        initTerminalKeyboardAndCallbacks()
        val statusBar = buildTopStatusBar()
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
        initOverlayWidgets()

        ViewCompat.setOnApplyWindowInsetsListener(root) { _, windowInsets ->
            val safe = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or
                    WindowInsetsCompat.Type.displayCutout(),
            )
            lastSafeLeft = safe.left
            lastSafeTop = safe.top
            lastSafeRight = safe.right
            lastSafeBottom = safe.bottom
            applyRootWindowPadding()
            val imeBottom = windowInsets.getInsets(WindowInsetsCompat.Type.ime()).bottom
            imeCurrentlyVisible = imeBottom > 0
            applyImeOverlayInset(imeBottom)
            windowInsets
        }

        setContentView(root)
        ViewCompat.requestApplyInsets(root)
        updateTerminalInputState()
        AppUpdater.cleanupCachedApks(this)
        AppUpdater.checkForUpdate(this, manual = false)
    }

    private fun initTerminalSurfaceAndControllers(contentColumn: LinearLayout) {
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
        val selectionOverlay = SelectionOverlayView(this)
        authChallenges = AuthChallengeController(this) { message -> statusText.text = message }
        selectionController = TerminalSelectionController(
            activity = this,
            terminalSurface = terminalSurface,
            selectionOverlay = selectionOverlay,
            mainHandler = mainHandler,
            onStatusMessage = { message -> statusText.text = message },
        )
        networkMonitor = NetworkChangeMonitor(this, mainHandler) {
            handleNetworkChanged()
        }
        networkMonitor.start()
        terminalContainer.addView(
            terminalSurface,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        terminalContainer.addView(
            selectionOverlay,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )

    }

    private fun initTerminalKeyboardAndCallbacks() {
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
            onShowImeRequested = {
                terminalSurface.requestFocus()
                terminalSurface.showSoftInput()
            }
            onHideImeRequested = { terminalSurface.hideSoftInput() }
        }
        terminalKeyboard.restoreComposerDrafts(loadComposerDrafts())
        terminalKeyboard.onComposerDraftsChanged = { drafts -> persistComposerDrafts(drafts) }
        applyTerminalZoomFromPreferences()
        terminalSurface.onTerminalTapped = {
            if (remoteTerminalReady()) {
                scheduleRemotePtyResizeSync()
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
        terminalSurface.onEmptyInputPasteRequested = { selectionController.startPasteOnlyAtCursor() }
        terminalSurface.onInputBoxSelectionStarted = { selectionController.startInputBoxSelection() }
        terminalSurface.onSelectionChanged = { selectionController.refreshOverlay() }
        terminalSurface.onSelectionExitRequested = { finishTerminalSelection() }
        terminalSurface.onViewportOffsetChanged = { offset -> updateViewportStatus(offset) }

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
                applyTerminalZoomFromPreferences(force = false)
                scheduleRemotePtyResizeSync()
                maybeAutoReconnectMux()
            }
        }
        terminalSurface.onSurfaceGeometryChanged = {
            scheduleRemotePtyResizeSync()
        }
        terminalSurface.onZoomChanged = { percent ->
            applyLivePinchZoom(percent)
        }
        terminalSurface.onZoomCommitted = { percent ->
            commitPinchZoom(percent)
        }

    }

    private fun buildTopStatusBar(): LinearLayout {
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
                    muxReconnect.isActive -> {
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
        return statusBar
    }

    private fun initOverlayWidgets() {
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
        zoomHudPill = TextView(this).apply {
            textSize = 12.5f
            typeface = android.graphics.Typeface.create(
                android.graphics.Typeface.MONOSPACE,
                android.graphics.Typeface.BOLD,
            )
            setTextColor(TerminalTheme.CYAN)
            setPadding(dp(12), dp(5), dp(12), dp(5))
            background = TerminalTheme.borderedBoxBackground(
                this@MainActivity,
                fillColor = TerminalTheme.SURFACE,
                strokeColor = TerminalTheme.BORDER,
                radiusDp = 999f,
            )
            visibility = View.GONE
        }
        terminalContainer.addView(
            zoomHudPill,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL,
            ).apply {
                topMargin = dp(12)
            },
        )

    }


    override fun onStart() {
        super.onStart()
        activityStarted = true
        mainHandler.removeCallbacks(pollSshEvents)
        if (NativeBridge.nativeSshHasSession() && !authChallenges.isShowing) {
            val pendingEvent = NativeBridge.nativeSshPendingEvent()
            if (pendingEvent != null) {
                handleSshEvent(pendingEvent)
            } else if (NativeBridge.nativeSshPtyReady()) {
                statusText.text = sshConnectedStatusText()
            }
        }
        if (NativeBridge.nativeMuxReady()) {
            val preferred = preferredMuxTabId().takeIf { it >= 0L }
            if (preferred != null && activeMuxRemoteTabId != preferred) {
                pendingMuxRestoreRemoteTabId = preferred
                restorePreferredMuxTab()
            }
            NativeBridge.nativeMuxCurrentTabs()?.let(::restoreMuxTabs)
        }
        updateTerminalInputState()
        updateConnectionControls()
        mainHandler.post(pollSshEvents)
        terminalSurface.post {
            if (pendingNetworkReconnect) {
                pendingNetworkReconnect = false
                handleNetworkChanged()
            } else {
                maybeAutoReconnectMux()
            }
        }
    }

    override fun onPause() {
        persistComposerDraftsNow(terminalKeyboard.composerDraftSnapshot())
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        applyTerminalZoomFromPreferences()
        AppUpdater.resumePendingInstall(this)
        if (NativeBridge.nativeMuxHasSession() && !authChallenges.isShowing) {
            NativeBridge.nativeMuxPendingEvent()?.let(::handleMuxEvent)
        }
    }

    private fun applyTerminalZoomFromPreferences(force: Boolean = false) {
        val percent = TerminalZoom.load(this)
        if (!force && percent == appliedTerminalZoom) return
        appliedTerminalZoom = percent
        NativeBridge.nativeSetTerminalZoom(percent)
        scheduleRemotePtyResizeSync()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        windowHasFocus = hasFocus
        if (!hasFocus) {
            if (imeCurrentlyVisible) imeWasVisibleBeforeBackground = true
            mainHandler.removeCallbacks(syncRemotePtySizeRunnable)
        } else {
            if (imeWasVisibleBeforeBackground) {
                imeWasVisibleBeforeBackground = false
                terminalSurface.post {
                    if (activityStarted && windowHasFocus) {
                        terminalSurface.showSoftInput()
                    }
                }
            } else if (::rootView.isInitialized) {
                WindowInsetsControllerCompat(window, rootView).hide(WindowInsetsCompat.Type.ime())
            }
            scheduleRemotePtyResizeSync()
        }
    }

    private fun applyRootWindowPadding() {
        if (::rootView.isInitialized) {
            rootView.setPadding(
                lastSafeLeft,
                lastSafeTop,
                lastSafeRight,
                lastSafeBottom,
            )
        }
    }

    private fun applyImeOverlayInset(imeBottomPx: Int) {
        val overlayPx = (imeBottomPx - lastSafeBottom).coerceAtLeast(0)
        val translation = -overlayPx.toFloat()
        if (::terminalKeyboard.isInitialized) {
            terminalKeyboard.translationY = translation
        }
        if (::historyBottomButton.isInitialized) {
            historyBottomButton.translationY = translation
        }
        NativeBridge.nativeSetImeOverlayInset(overlayPx)
    }

    private fun scheduleRemotePtyResizeSync() {
        mainHandler.removeCallbacks(syncRemotePtySizeRunnable)
        if (activityStarted && windowHasFocus && rendererReady) {
            mainHandler.postDelayed(syncRemotePtySizeRunnable, REMOTE_RESIZE_DEBOUNCE_MS)
        }
    }

    private fun applyLivePinchZoom(percent: Int) {
        appliedTerminalZoom = percent
        mainHandler.removeCallbacks(syncRemotePtySizeRunnable)
        NativeBridge.nativeSetTerminalZoom(percent)
        zoomHudPill.text = "$percent%"
        zoomHudPill.visibility = View.VISIBLE
        mainHandler.removeCallbacks(hideZoomHudRunnable)
        mainHandler.postDelayed(hideZoomHudRunnable, 900L)
    }

    private fun commitPinchZoom(percent: Int) {
        TerminalZoom.save(this, percent)
        scheduleRemotePtyResizeSync()
    }

    override fun onStop() {
        persistComposerDrafts(terminalKeyboard.composerDraftSnapshot())
        if (imeCurrentlyVisible) imeWasVisibleBeforeBackground = true
        activityStarted = false
        mainHandler.removeCallbacks(hideZoomHudRunnable)
        mainHandler.removeCallbacks(syncRemotePtySizeRunnable)
        muxReconnect.cancelPending()
        selectionController.finishSelection()
        mainHandler.removeCallbacks(pollSshEvents)
        super.onStop()
    }

    override fun onDestroy() {
        networkMonitor.stop()
        authChallenges.dismissActive()
        if (isFinishing) {
            TerminalSessionService.stop(this)
        }
        super.onDestroy()
    }

    private fun showConnectionDialog() {
        ConnectionDialog.show(
            activity = this,
            onImportKeyFromFile = { onImported ->
                onKeyImportedCallback = onImported
                importKeyLauncher.launch(arrayOf("*/*"))
            },
            onKeyImported = { imported ->
                statusText.text = getString(R.string.ssh_key_imported_status, imported)
            },
            onConnect = { profile -> startConnectionFromProfile(profile) },
        )
    }

    private fun formatTransportError(error: TransportResolver.ResolveError): String =
        when (error) {
            is TransportResolver.ResolveError.MissingProxy ->
                getString(R.string.transport_error_missing_proxy, error.proxyId)
            is TransportResolver.ResolveError.MissingJumpProfile ->
                getString(R.string.transport_error_missing_jump, error.profileId)
            is TransportResolver.ResolveError.CycleDetected ->
                getString(R.string.transport_error_cycle, error.profileName)
            is TransportResolver.ResolveError.TooManyHops ->
                getString(R.string.transport_error_too_many_hops, error.max, error.actual)
        }

    private fun resolveTransportForProfile(
        profile: ConnectionProfile,
    ): TransportResolver.ResolveResult {
        val preferences = ProfileStore.preferences(this)
        return TransportResolver.resolve(
            target = profile,
            profiles = ProfileStore.load(preferences),
            proxies = ProxyStore.load(preferences),
            resolveIdentityPath = { keyName ->
                resolveSelectedIdentityPath(keyName.ifBlank { null }, debugIdentityFile())
            },
        )
    }

    private fun startConnectionFromProfile(profile: ConnectionProfile): Boolean {
        val useMux = profile.useMux
        if (useMux) disableMuxAutoReconnect()
        val resolvedTransport = when (val result = resolveTransportForProfile(profile)) {
            is TransportResolver.ResolveResult.Ok -> result
            is TransportResolver.ResolveResult.Error -> {
                statusText.text = getString(
                    if (useMux) R.string.mux_start_failed else R.string.ssh_start_failed,
                    formatTransportError(result.error),
                )
                return false
            }
        }
        val identityPath = resolveSelectedIdentityPath(
            profile.identityKeyName.ifBlank { null },
            debugIdentityFile(),
        )
        val error = if (useMux) {
            NativeBridge.nativeMuxStart(
                profile.host,
                profile.user,
                profile.port,
                filesDir.absolutePath,
                identityPath,
                profile.remoteWeztermPath,
                preferredMuxTabId(),
                resolvedTransport.transportJson,
            )
        } else {
            NativeBridge.nativeSshStart(
                profile.host,
                profile.user,
                profile.port,
                filesDir.absolutePath,
                identityPath,
                resolvedTransport.transportJson,
            )
        }
        if (error != null) {
            statusText.text = getString(
                if (useMux) R.string.mux_start_failed else R.string.ssh_start_failed,
                error,
            )
            return false
        }
        val preferences = ProfileStore.preferences(this)
        ProfileStore.saveLastConnectedEndpoint(
            preferences = preferences,
            profile = profile,
            transportJson = resolvedTransport.transportJson,
            clearAutoReattach = true,
        )
        if (!useMux) {
            activeSshSessionLabel = ProfileStore.sshSessionLabel(profile)
        }
        statusText.text = getString(
            if (useMux) R.string.mux_connecting else R.string.ssh_connecting,
            profile.user,
            profile.host,
            profile.port,
        )
        updateConnectionControls()
        return true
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
        authChallenges.dismissActive()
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
                                label = p.optString("prompt", getString(R.string.ssh_authentication_answer)),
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
                muxReconnect.reset()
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

    private fun showHostVerificationDialog(
        message: String,
        pausePolling: Boolean,
        onDecision: (Boolean) -> Unit,
    ) {
        authChallenges.showHostVerification(
            message = message,
            onBeforeShow = { if (pausePolling) pollPausedForChallenge = true },
            onDecision = onDecision,
        )
    }

    private fun showAuthenticationDialog(
        username: String,
        instructions: String,
        prompts: List<AuthPrompt>,
        pausePolling: Boolean,
        onCancel: () -> Unit,
        onSubmit: (JSONArray) -> String?,
    ) {
        authChallenges.showAuthentication(
            username = username,
            instructions = instructions,
            prompts = prompts,
            onBeforeShow = { if (pausePolling) pollPausedForChallenge = true },
            onCancel = onCancel,
            onSubmit = onSubmit,
            onAccepted = { if (pausePolling) pollPausedForChallenge = false },
        )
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

    private fun handleNetworkChanged() {
        if (!muxAutoReconnectEnabled()) {
            pendingNetworkReconnect = false
            return
        }
        if (!activityStarted) {
            pendingNetworkReconnect = true
            return
        }
        if (muxCommandInFlight || muxReconnect.isStarting) return
        pendingNetworkReconnect = false
        if (NativeBridge.nativeMuxHasSession()) {
            if (NativeBridge.nativeMuxReady()) {
                if (muxNetworkProbeInFlight) return
                muxNetworkProbeInFlight = true
                Thread(
                    {
                        val alive = runCatching { NativeBridge.nativeMuxPing() }.getOrDefault(false)
                        mainHandler.post {
                            muxNetworkProbeInFlight = false
                            if (!alive && activityStarted && muxAutoReconnectEnabled() &&
                                NativeBridge.nativeMuxHasSession() && !muxCommandInFlight
                            ) {
                                muxReconnect.reset()
                                statusText.text = getString(R.string.mux_reconnect_network_changed)
                                detachMuxSession(clearAutoReconnect = false) {
                                    maybeAutoReconnectMux()
                                }
                            }
                        }
                    },
                    "wezterm-mux-net-probe",
                ).start()
            } else {
                muxReconnect.reset()
                statusText.text = getString(R.string.mux_reconnect_network_changed)
                detachMuxSession(clearAutoReconnect = false) {
                    maybeAutoReconnectMux()
                }
            }
        } else if (!NativeBridge.nativeSshHasSession()) {
            muxReconnect.reset()
            statusText.text = getString(R.string.mux_reconnect_network_changed)
            maybeAutoReconnectMux()
        }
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
        if (!activityStarted || !rendererReady || muxCommandInFlight || muxReconnect.isStarting) {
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

        muxReconnect.markStarting()
        statusText.text = getString(R.string.mux_reconnecting, user, host, port)
        updateConnectionControls()
        pendingMuxRestoreRemoteTabId = preferredMuxTabId().takeIf { it >= 0L }
        val savedKeyName = preferences.getString(PREFERENCE_IDENTITY_KEY, "")
            ?.trim()
            .orEmpty()
            .ifBlank { null }
        val identityPath = resolveSelectedIdentityPath(savedKeyName, debugIdentityFile())
        val lastProfileId = preferences.getString(ProfileStore.PREFERENCE_LAST_PROFILE_ID, "").orEmpty()
        val lastProfile = if (lastProfileId.isNotBlank()) {
            ProfileStore.load(preferences).firstOrNull { it.id == lastProfileId }
        } else {
            null
        }
        val transportJson = when {
            lastProfile != null -> when (val result = resolveTransportForProfile(lastProfile)) {
                is TransportResolver.ResolveResult.Ok -> result.transportJson
                is TransportResolver.ResolveResult.Error -> {
                    muxReconnect.markStartFinished()
                    disableMuxAutoReconnect()
                    statusText.text = getString(
                        R.string.mux_start_failed,
                        formatTransportError(result.error),
                    )
                    updateConnectionControls()
                    return
                }
            }
            else -> preferences.getString(ProfileStore.PREFERENCE_LAST_TRANSPORT_JSON, "").orEmpty()
        }
        val error = try {
            NativeBridge.nativeMuxStart(
                host,
                user,
                port,
                filesDir.absolutePath,
                identityPath,
                remoteWeztermPath,
                preferredMuxTabId(),
                transportJson,
            )
        } catch (failure: Throwable) {
            failure.message ?: failure.javaClass.simpleName
        }
        muxReconnect.markStartFinished()
        if (error == null) {
            statusText.text = getString(R.string.mux_connecting, user, host, port)
        } else {
            scheduleMuxReconnect(error)
        }
        updateConnectionControls()
    }

    private fun scheduleMuxReconnect(reason: String) {
        if (!activityStarted || !muxAutoReconnectEnabled() || muxReconnect.isScheduled) return
        if (NativeBridge.nativeSshHasSession() || NativeBridge.nativeMuxHasSession()) return
        val delayMs = muxReconnect.schedule { maybeAutoReconnectMux() } ?: return
        statusText.text = getString(
            R.string.mux_reconnect_scheduled,
            reason.take(120),
            (delayMs / 1_000L).coerceAtLeast(1L),
        )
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
        muxReconnect.reset()
        getSharedPreferences(PREFERENCES_NAME, MODE_PRIVATE)
            .edit()
            .putBoolean(PREFERENCE_MUX_AUTO_REATTACH, false)
            .apply()
    }

    private fun showFatalMuxError(message: String) {
        statusText.text = getString(R.string.mux_failed, message)
        authChallenges.showFatalError(R.string.mux_error_title, message) { detachMuxSession() }
    }

    private fun resetMuxUi() {
        activeMuxRemoteTabId = null
        terminalKeyboard.switchComposerContext(null)
        muxTabCount = 0
        statusText.text = getString(R.string.mux_no_tabs_status)
        terminalSurface.scrollToBottom()
    }

    private fun startTerminalSelection() {
        selectionController.startSelection()
    }

    private fun finishTerminalSelection() {
        selectionController.finishSelection()
    }

    private fun pasteClipboardIntoTerminal() {
        selectionController.pasteClipboardIntoTerminal()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        selectionController.onRequestPermissionsResult(requestCode, grantResults)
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
        if (authChallenges.isShowing) return
        pollPausedForChallenge = true
        statusText.text = getString(R.string.ssh_failed, message)
        authChallenges.showFatalError(R.string.ssh_error_title, message) { disconnectSession() }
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
            if (activityStarted && BatteryOptimizationHelper.shouldPromptOnce(this)) {
                BatteryOptimizationHelper.markPromptShown(this)
                MaterialAlertDialogBuilder(this)
                    .setTitle(R.string.keepalive_prompt_title)
                    .setMessage(R.string.keepalive_prompt_message)
                    .setNegativeButton(R.string.keepalive_prompt_later, null)
                    .setPositiveButton(R.string.keepalive_prompt_enable) { _, _ ->
                        BatteryOptimizationHelper.requestIgnoreBatteryOptimizations(this)
                    }
                    .show()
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
            muxReconnect.isActive ->
                getString(R.string.mux_stop_reconnect)
            else -> "+"
        }
        connectButton.contentDescription = when {
            muxActive -> getString(R.string.mux_detach_description)
            sshActive -> getString(R.string.ssh_disconnect)
            muxReconnect.isActive ->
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
        } else if (muxReconnect.isActive) {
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
            muxActive || sshActive || muxReconnect.isActive ->
                TerminalTheme.AMBER
            else -> TerminalTheme.INK_MUTED
        }
        statusDot?.background = TerminalTheme.dotDrawable(dotColor)

        val isConnectIconOnly = !muxActive && !sshActive && !muxReconnect.isActive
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
        private const val PREFERENCE_IDENTITY_KEY = ProfileStore.PREFERENCE_IDENTITY_KEY
        private const val PREFERENCE_GESTURE_HINT_SHOWN = "gesture_hint_shown"
        private const val SSH_POLL_INTERVAL_MS = 100L
        private const val REMOTE_RESIZE_DEBOUNCE_MS = 200L
        private const val PREFERENCES_NAME = ProfileStore.PREFERENCES_NAME
        private const val PREFERENCE_HOST = ProfileStore.PREFERENCE_HOST
        private const val PREFERENCE_USER = ProfileStore.PREFERENCE_USER
        private const val PREFERENCE_PORT = ProfileStore.PREFERENCE_PORT
        private const val PREFERENCE_REMOTE_WEZTERM = ProfileStore.PREFERENCE_REMOTE_WEZTERM
        private const val PREFERENCE_MUX_AUTO_REATTACH = ProfileStore.PREFERENCE_MUX_AUTO_REATTACH
        private const val PREFERENCE_MUX_REMOTE_TAB_ID = "mux_remote_tab_id"
        private const val SSH_COMPOSER_CONTEXT = "ssh"
        private const val PREFERENCE_COMPOSER_DRAFTS = "composer_drafts"
        private const val MUX_COMPOSER_CONTEXT_PREFIX = "mux:"
        private const val DEBUG_IDENTITY_RELATIVE_PATH =
            "ssh/identities/wezmobile_debug_ed25519"
    }
}
