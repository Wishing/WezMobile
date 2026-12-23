import Foundation
import WezMobileCore

enum RustBridge {
    private static func takeOwnedString(_ raw: UnsafeMutablePointer<CChar>?) -> String? {
        guard let raw else { return nil }
        defer { wezmobile_ios_free_string(raw) }
        return String(cString: raw)
    }

    static func coreVersion() -> String {
        takeOwnedString(wezmobile_ios_version()) ?? "unknown"
    }

    // MARK: - Surface / Render / Viewport / Input (26)

    static func surfaceCreated(uiView: UnsafeMutableRawPointer, width: Int32, height: Int32, densityDpi: Int32) -> Bool {
        wezmobile_ios_surface_created(uiView, width, height, densityDpi)
    }

    static func surfaceChanged(width: Int32, height: Int32) -> Bool {
        wezmobile_ios_surface_changed(width, height)
    }

    static func surfaceRedrawNeeded() {
        wezmobile_ios_surface_redraw_needed()
    }

    static func surfaceDestroyed() {
        wezmobile_ios_surface_destroyed()
    }

    static func syncRemotePtySize() -> String? {
        takeOwnedString(wezmobile_ios_sync_remote_pty_size())
    }

    static func setImeOverlayInset(_ insetPx: Int32) {
        wezmobile_ios_set_ime_overlay_inset(insetPx)
    }

    static func setTerminalZoom(_ zoomPercent: Int32) -> String? {
        takeOwnedString(wezmobile_ios_set_terminal_zoom(zoomPercent))
    }

    static func scrollByRows(_ deltaRows: Int32) -> Int32 {
        wezmobile_ios_scroll_by_rows(deltaRows)
    }

    static func scrollForSelection(_ deltaRows: Int32) -> Int32 {
        wezmobile_ios_scroll_for_selection(deltaRows)
    }

    static func scrollToBottom() -> Int32 {
        wezmobile_ios_scroll_to_bottom()
    }

    static func selectionInputContext(x: Float, y: Float) -> Int32 {
        wezmobile_ios_selection_input_context(x, y)
    }

    static func selectionStartInputBox(x: Float, y: Float) -> Bool {
        wezmobile_ios_selection_start_input_box(x, y)
    }

    static func selectionStart(x: Float, y: Float) -> Bool {
        wezmobile_ios_selection_start(x, y)
    }

    static func selectionUpdate(x: Float, y: Float) -> Bool {
        wezmobile_ios_selection_update(x, y)
    }

    static func selectionSelectAll() -> Bool {
        wezmobile_ios_selection_select_all()
    }

    static func selectionClear() {
        wezmobile_ios_selection_clear()
    }

    static func selectionText() -> String? {
        takeOwnedString(wezmobile_ios_selection_text())
    }

    static func selectionRawText() -> String? {
        takeOwnedString(wezmobile_ios_selection_raw_text())
    }

    static func selectionUpdateHandle(isStart: Bool, x: Float, y: Float) -> Int32 {
        wezmobile_ios_selection_update_handle(isStart, x, y)
    }

    static func selectionBounds() -> [Float]? {
        var bounds = [Float](repeating: 0, count: 6)
        guard wezmobile_ios_selection_bounds(&bounds) else {
            return nil
        }
        return bounds
    }

    static func selectionDetectLink() -> String? {
        takeOwnedString(wezmobile_ios_selection_detect_link())
    }

    static func selectionExpandToLink() -> Bool {
        wezmobile_ios_selection_expand_to_link()
    }

    static func beginViewportExport() -> String {
        takeOwnedString(wezmobile_ios_begin_viewport_export())
            ?? "{\"ok\":false,\"error\":\"viewport export returned null\"}"
    }

    static func viewportExportWait() -> String {
        takeOwnedString(wezmobile_ios_viewport_export_wait())
            ?? "{\"ok\":false,\"error\":\"viewport export wait returned null\"}"
    }

    static func keyEvent(keyCode: Int32, unicodeCodePoint: Int32, metaState: Int32, isDown: Bool) {
        wezmobile_ios_key_event(keyCode, unicodeCodePoint, metaState, isDown)
    }

    static func remoteMouseWheel(x: Float, y: Float, delta: Int32) -> Bool {
        wezmobile_ios_remote_mouse_wheel(x, y, delta)
    }

    // MARK: - SSH (11)

    static func sshStart(
        host: String,
        user: String,
        port: Int32,
        appFilesDir: String,
        identityFile: String,
        transportJson: String
    ) -> String? {
        host.withCString { hostPtr in
            user.withCString { userPtr in
                appFilesDir.withCString { dirPtr in
                    identityFile.withCString { idPtr in
                        transportJson.withCString { transportPtr in
                            takeOwnedString(
                                wezmobile_ios_ssh_start(
                                    hostPtr,
                                    userPtr,
                                    port,
                                    dirPtr,
                                    idPtr,
                                    transportPtr
                                )
                            )
                        }
                    }
                }
            }
        }
    }

    static func sshHasSession() -> Bool {
        wezmobile_ios_ssh_has_session()
    }

    static func sshOpenPty() -> String? {
        takeOwnedString(wezmobile_ios_ssh_open_pty())
    }

    static func sshPtyReady() -> Bool {
        wezmobile_ios_ssh_pty_ready()
    }

    static func sshWriteText(_ text: String) -> String? {
        text.withCString { ptr in
            takeOwnedString(wezmobile_ios_ssh_write_text(ptr))
        }
    }

    static func sshPumpTerminal() -> Bool {
        wezmobile_ios_ssh_pump_terminal()
    }

    static func sshDisconnect() -> String? {
        takeOwnedString(wezmobile_ios_ssh_disconnect())
    }

    static func sshPollEvent() -> String? {
        takeOwnedString(wezmobile_ios_ssh_poll_event())
    }

    static func sshPendingEvent() -> String? {
        takeOwnedString(wezmobile_ios_ssh_pending_event())
    }

    static func sshAnswerHostVerification(trust: Bool) -> String? {
        takeOwnedString(wezmobile_ios_ssh_answer_host_verification(trust))
    }

    static func sshAnswerAuthentication(answersJson: String) -> String? {
        answersJson.withCString { ptr in
            takeOwnedString(wezmobile_ios_ssh_answer_authentication(ptr))
        }
    }

    // MARK: - SSHMUX (15)

    static func muxStart(
        host: String,
        user: String,
        port: Int32,
        appFilesDir: String,
        identityFile: String,
        remoteWeztermPath: String,
        preferredRemoteTabId: Int64,
        transportJson: String
    ) -> String? {
        host.withCString { hostPtr in
            user.withCString { userPtr in
                appFilesDir.withCString { dirPtr in
                    identityFile.withCString { idPtr in
                        remoteWeztermPath.withCString { wezPtr in
                            transportJson.withCString { transportPtr in
                                takeOwnedString(
                                    wezmobile_ios_mux_start(
                                        hostPtr,
                                        userPtr,
                                        port,
                                        dirPtr,
                                        idPtr,
                                        wezPtr,
                                        preferredRemoteTabId,
                                        transportPtr
                                    )
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    static func muxHasSession() -> Bool {
        wezmobile_ios_mux_has_session()
    }

    static func muxReady() -> Bool {
        wezmobile_ios_mux_ready()
    }

    static func muxPumpTerminal() -> Bool {
        wezmobile_ios_mux_pump_terminal()
    }

    static func muxPollEvent() -> String? {
        takeOwnedString(wezmobile_ios_mux_poll_event())
    }

    static func muxPendingEvent() -> String? {
        takeOwnedString(wezmobile_ios_mux_pending_event())
    }

    static func muxAnswerHostVerification(trust: Bool) -> String? {
        takeOwnedString(wezmobile_ios_mux_answer_host_verification(trust))
    }

    static func muxAnswerAuthentication(answersJson: String) -> String? {
        answersJson.withCString { ptr in
            takeOwnedString(wezmobile_ios_mux_answer_authentication(ptr))
        }
    }

    static func muxCurrentTabs() -> String? {
        takeOwnedString(wezmobile_ios_mux_current_tabs())
    }

    static func muxActivateRelative(delta: Int32) -> String? {
        takeOwnedString(wezmobile_ios_mux_activate_relative(delta))
    }

    static func muxActivateTab(remoteTabId: Int64) -> String? {
        takeOwnedString(wezmobile_ios_mux_activate_tab(remoteTabId))
    }

    static func muxSpawnTab() -> String? {
        takeOwnedString(wezmobile_ios_mux_spawn_tab())
    }

    static func muxCloseActiveTab() -> String? {
        takeOwnedString(wezmobile_ios_mux_close_active_tab())
    }

    static func muxDetach() -> String? {
        takeOwnedString(wezmobile_ios_mux_detach())
    }

    static func muxPing() -> Bool {
        wezmobile_ios_mux_ping()
    }
}
