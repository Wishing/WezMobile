package com.wishing.wezmobile

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.pm.PackageManager
import android.graphics.Rect
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.provider.MediaStore
import android.view.ActionMode
import android.view.Menu
import android.view.MenuItem
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

/**
 * Owns floating terminal selection ActionMode, clipboard copy/paste, and viewport export.
 */
internal class TerminalSelectionController(
    private val activity: AppCompatActivity,
    private val terminalSurface: TerminalSurfaceView,
    private val selectionOverlay: SelectionOverlayView,
    private val mainHandler: Handler,
    private val onStatusMessage: (String) -> Unit,
) {
    private enum class MenuMode { NORMAL, PASTE_ONLY, INPUT_BOX }

    private var actionMode: ActionMode? = null
    private var pendingViewportSaveAfterPermission = false
    private var menuMode = MenuMode.NORMAL

    init {
        selectionOverlay.onEdgeScroll = { deltaRows ->
            terminalSurface.scrollByRowsForSelection(deltaRows)
        }
        selectionOverlay.onSelectionGeometryChanged = {
            actionMode?.invalidateContentRect()
            actionMode?.invalidate()
        }
        selectionOverlay.onDismissRequested = {
            finishSelection()
        }
    }

    private val selectionCallback = object : ActionMode.Callback2() {
        override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
            when (menuMode) {
                MenuMode.PASTE_ONLY -> {
                    menu.add(0, ACTION_PASTE, 0, R.string.selection_paste)
                        .setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
                    return true
                }
                MenuMode.INPUT_BOX -> {
                    menu.add(0, ACTION_COPY, 0, R.string.selection_copy)
                        .setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
                    menu.add(0, ACTION_PASTE, 1, R.string.selection_paste)
                        .setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
                    return true
                }
                MenuMode.NORMAL -> {
                    menu.add(0, ACTION_COPY, 0, R.string.selection_copy)
                        .setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
                    menu.add(0, ACTION_COPY_RAW, 1, R.string.selection_copy_raw)
                        .setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
                    menu.add(0, ACTION_EXPAND_LINK, 2, R.string.selection_expand_link)
                        .setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
                    menu.add(0, ACTION_PASTE, 3, R.string.selection_paste)
                        .setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
                    menu.add(0, ACTION_SELECT_ALL, 4, R.string.selection_select_all)
                        .setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM)
                    return true
                }
            }
        }

        override fun onPrepareActionMode(mode: ActionMode, menu: Menu): Boolean {
            val hasClipboard = clipboardText() != null
            when (menuMode) {
                MenuMode.PASTE_ONLY -> {
                    menu.findItem(ACTION_PASTE)?.isEnabled = hasClipboard
                    return true
                }
                MenuMode.INPUT_BOX -> {
                    menu.findItem(ACTION_PASTE)?.isEnabled = hasClipboard
                    return true
                }
                MenuMode.NORMAL -> {
                    val hasLink = NativeBridge.nativeSelectionDetectLink() != null
                    menu.findItem(ACTION_EXPAND_LINK)?.isVisible = hasLink
                    menu.findItem(ACTION_PASTE)?.apply {
                        isVisible = hasClipboard
                        isEnabled = hasClipboard
                    }
                    // Keep at most 4 short buttons so Android never collapses items into the overflow arrow.
                    menu.findItem(ACTION_SELECT_ALL)?.isVisible = !(hasLink && hasClipboard)
                    return true
                }
            }
        }

        override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean =
            when (item.itemId) {
                ACTION_COPY -> {
                    copyTerminalSelection(raw = false)
                    true
                }
                ACTION_COPY_RAW -> {
                    copyTerminalSelection(raw = true)
                    true
                }
                ACTION_EXPAND_LINK -> {
                    if (NativeBridge.nativeSelectionExpandToLink()) {
                        selectionOverlay.refreshBounds()
                        mode.invalidateContentRect()
                        mode.invalidate()
                        onStatusMessage(activity.getString(R.string.selection_link_selected))
                    }
                    true
                }
                ACTION_PASTE -> {
                    pasteClipboardIntoTerminal()
                    true
                }
                ACTION_SELECT_ALL -> {
                    if (terminalSurface.selectAllVisible()) {
                        selectionOverlay.refreshBounds()
                        mode.invalidateContentRect()
                    }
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
            if (actionMode === mode) actionMode = null
            menuMode = MenuMode.NORMAL
            selectionOverlay.hideOverlay()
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

    fun startSelection() {
        menuMode = MenuMode.NORMAL
        actionMode?.finish()
        actionMode = terminalSurface.startActionMode(
            selectionCallback,
            ActionMode.TYPE_FLOATING,
        )
        if (actionMode == null) {
            selectionOverlay.hideOverlay()
            terminalSurface.clearSelectionMode()
        } else {
            selectionOverlay.refreshBounds()
            onStatusMessage(activity.getString(R.string.selection_mode_active))
        }
    }

    fun startInputBoxSelection() {
        menuMode = MenuMode.INPUT_BOX
        actionMode?.finish()
        actionMode = terminalSurface.startActionMode(
            selectionCallback,
            ActionMode.TYPE_FLOATING,
        )
        if (actionMode == null) {
            menuMode = MenuMode.NORMAL
            selectionOverlay.hideOverlay()
            terminalSurface.clearSelectionMode()
        } else {
            selectionOverlay.refreshBounds()
        }
    }

    fun startPasteOnlyAtCursor() {
        menuMode = MenuMode.PASTE_ONLY
        selectionOverlay.hideOverlay()
        actionMode?.finish()
        actionMode = terminalSurface.startActionMode(
            selectionCallback,
            ActionMode.TYPE_FLOATING,
        )
        if (actionMode == null) {
            menuMode = MenuMode.NORMAL
            terminalSurface.clearSelectionMode()
        }
    }

    fun refreshOverlay() {
        if (actionMode != null) {
            selectionOverlay.refreshBounds()
            actionMode?.invalidateContentRect()
        }
    }

    fun finishSelection() {
        selectionOverlay.hideOverlay()
        val activeMode = actionMode
        if (activeMode == null) {
            terminalSurface.clearSelectionMode()
        } else {
            activeMode.finish()
        }
    }

    fun pasteClipboardIntoTerminal() {
        val text = clipboardText()
        if (text == null) {
            onStatusMessage(activity.getString(R.string.selection_clipboard_empty))
            return
        }
        val error = NativeBridge.nativeSshWriteText(text)
        onStatusMessage(
            if (error == null) {
                activity.getString(R.string.selection_pasted, text.codePointCount(0, text.length))
            } else {
                activity.getString(R.string.selection_paste_failed, error)
            },
        )
        actionMode?.finish()
        terminalSurface.noteInputReturnedToLiveBottom()
    }

    fun onRequestPermissionsResult(requestCode: Int, grantResults: IntArray): Boolean {
        if (requestCode != REQUEST_VIEWPORT_SAVE_PERMISSION) return false
        pendingViewportSaveAfterPermission = false
        if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            saveTerminalViewport()
        } else {
            onStatusMessage(
                activity.getString(
                    R.string.selection_save_failed,
                    activity.getString(R.string.selection_save_permission),
                ),
            )
        }
        return true
    }

    private fun clipboardText(): String? = try {
        val clipboard = activity.getSystemService(ClipboardManager::class.java)
        val clip = clipboard.primaryClip
        if (clip == null || clip.itemCount == 0) {
            null
        } else {
            clip.getItemAt(0).coerceToText(activity)?.toString()?.takeIf(String::isNotEmpty)
        }
    } catch (_: SecurityException) {
        null
    }

    private fun copyTerminalSelection(raw: Boolean) {
        val selected = if (raw) {
            NativeBridge.nativeSelectionRawText()
        } else {
            NativeBridge.nativeSelectionText()
        }
        if (selected.isNullOrEmpty()) {
            onStatusMessage(activity.getString(R.string.selection_empty))
            return
        }
        val clipboard = activity.getSystemService(ClipboardManager::class.java)
        clipboard.setPrimaryClip(
            ClipData.newPlainText(activity.getString(R.string.selection_clipboard_label), selected),
        )
        onStatusMessage(
            activity.getString(R.string.selection_copied, selected.codePointCount(0, selected.length)),
        )
        actionMode?.finish()
    }

    private fun saveTerminalViewport() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q &&
            activity.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            pendingViewportSaveAfterPermission = true
            activity.requestPermissions(
                arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE),
                REQUEST_VIEWPORT_SAVE_PERMISSION,
            )
            onStatusMessage(activity.getString(R.string.selection_save_permission))
            return
        }
        val envelope = NativeBridge.nativeBeginViewportExport()
        if (envelope == null) {
            onStatusMessage(
                activity.getString(
                    R.string.selection_save_failed,
                    activity.getString(R.string.selection_save_unavailable),
                ),
            )
            return
        }
        onStatusMessage(activity.getString(R.string.selection_save_pending))
        thread(name = "viewport-export") {
            val waited = if (JSONObject(envelope).optBoolean("pending")) {
                NativeBridge.nativeViewportExportWait()
                    ?: "{\"ok\":false,\"error\":\"${activity.getString(R.string.selection_save_unavailable)}\"}"
            } else {
                envelope
            }
            deliverViewportExport(waited)
        }
    }

    private fun deliverViewportExport(envelope: String) {
        val parsed = JSONObject(envelope)
        if (!parsed.optBoolean("ok")) {
            postExportStatus(activity.getString(R.string.selection_save_failed, parsed.optString("error")))
            return
        }
        val name = try {
            writeExportToDownloads(parsed.optString("text"))
        } catch (failure: Throwable) {
            postExportStatus(
                activity.getString(
                    R.string.selection_save_failed,
                    failure.message ?: failure.javaClass.simpleName,
                ),
            )
            return
        }
        postExportStatus(activity.getString(R.string.selection_saved, name))
    }

    private fun postExportStatus(message: String) {
        mainHandler.post { onStatusMessage(message) }
    }

    private fun writeExportToDownloads(text: String): String {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val name = "wezmobile-$stamp.txt"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.MIME_TYPE, "text/plain")
            }
            val uri = activity.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException(activity.getString(R.string.selection_save_mediastore_rejected, name))
            activity.contentResolver.openOutputStream(uri)?.use { stream ->
                stream.write(text.toByteArray(Charsets.UTF_8))
            } ?: throw IllegalStateException(activity.getString(R.string.selection_save_stream_failed, name))
        } else {
            val downloads = Environment.getExternalStoragePublicDirectory(
                Environment.DIRECTORY_DOWNLOADS,
            )
            if (!downloads.isDirectory && !downloads.mkdirs()) {
                throw IllegalStateException(activity.getString(R.string.selection_save_dir_failed, downloads.path))
            }
            File(downloads, name).writeText(text, Charsets.UTF_8)
        }
        return name
    }

    companion object {
        private const val ACTION_COPY = 1_001
        private const val ACTION_PASTE = 1_002
        private const val ACTION_SELECT_ALL = 1_003
        private const val ACTION_CANCEL = 1_004
        private const val ACTION_SAVE = 1_005
        private const val ACTION_COPY_RAW = 1_006
        private const val ACTION_EXPAND_LINK = 1_007
        private const val REQUEST_VIEWPORT_SAVE_PERMISSION = 1_101
    }
}
