use crate::*;

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_wishing_wezmobile_NativeBridge_nativeSetTerminalZoom(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    zoom_percent: jint,
) -> jstring {
    ffi_error_string(&mut env, "nativeSetTerminalZoom", || {
        let zoom_percent =
            u32::try_from(zoom_percent).context("terminal zoom percent must be non-negative")?;
        if !(TERMINAL_ZOOM_MIN_PERCENT..=TERMINAL_ZOOM_MAX_PERCENT).contains(&zoom_percent) {
            bail!(
                "terminal zoom percent is outside {TERMINAL_ZOOM_MIN_PERCENT}..={TERMINAL_ZOOM_MAX_PERCENT}"
            );
        }
        TERMINAL_ZOOM_PERCENT.store(zoom_percent, Ordering::SeqCst);
        let geometry = RENDERER.with(|slot| {
            slot.borrow().as_ref().map(|renderer| {
                (
                    renderer.surface_config.width,
                    renderer.surface_config.height,
                    renderer.density_dpi,
                )
            })
        });
        let Some((width, height, density_dpi)) = geometry else {
            // No live Surface yet: the stored zoom applies at Surface creation.
            return Ok(());
        };
        let snapshot = terminal_snapshot_for_surface(width, height, density_dpi);
        if MUX_READY.load(Ordering::SeqCst) {
            // The local TERMINAL model is not the SSHMUX mirror, and the
            // forced resize above usually keeps the pane size unchanged, so
            // the next poll would diff-equal and keep whatever frame this
            // call presented. Invalidate the last mux snapshot and re-pump
            // the real pane instead of rendering the local frame.
            LAST_MUX_SNAPSHOT.with(|last| last.borrow_mut().take());
            pump_mux_terminal()?;
        } else {
            render_terminal_snapshot(&snapshot)?;
        }
        Ok(())
    })
}


#[unsafe(no_mangle)]
pub extern "system" fn Java_com_wishing_wezmobile_NativeBridge_nativeSurfaceCreated(
    env: JNIEnv<'_>,
    _class: JClass<'_>,
    surface: JObject<'_>,
    width: jint,
    height: jint,
    density_dpi: jint,
) -> jboolean {
    ffi_guard("nativeSurfaceCreated", || {
        // Android vendors may deliver a new surfaceCreated callback after a
        // failed resize without a matching callback that Kotlin considered
        // attached. Disconnect any native producer before Vulkan connects to
        // the replacement ANativeWindow; keeping the old renderer until after
        // Renderer::new causes native_window_api_connect(-22).
        let old_renderer = RENDERER.with(|slot| slot.borrow_mut().take());
        if old_renderer.is_some() {
            log::warn!("replacing a still-attached renderer during Surface hand-off");
        }
        drop(old_renderer);

        let width = width.max(1) as u32;
        let height = height.max(1) as u32;
        let density_dpi = density_dpi.max(1) as u32;
        let terminal = terminal_snapshot_for_surface(width, height, density_dpi);
        let ptr = unsafe { ANativeWindow_fromSurface(env.get_raw(), surface.as_raw()) };
        let ptr =
            NonNull::new(ptr).ok_or_else(|| anyhow!("ANativeWindow_fromSurface returned null"))?;
        let mux_ready = MUX_READY.load(Ordering::SeqCst);
        let cached_mux_frame = if mux_ready {
            LAST_MUX_FRAME.with(|frame| frame.borrow().clone())
        } else {
            None
        };
        let initial_terminal = cached_mux_frame.as_ref().unwrap_or(&terminal);
        let mut renderer = Renderer::new(
            AndroidWindow::new(ptr),
            width,
            height,
            density_dpi,
            current_zoom_percent(),
            current_ime_inset_px(),
            initial_terminal,
        )?;
        LAST_IME_Y_SHIFT_PX.with(|slot| slot.set(renderer.last_ime_y_shift_px()));
        if !mux_ready || cached_mux_frame.is_some() {
            renderer.render()?;
        }
        RENDERER.with(|slot| {
            slot.borrow_mut().replace(renderer);
        });
        if !mux_ready {
            // The local model is the SSH mirror or idle artwork. During
            // SSHMUX the real pane snapshot drives interaction state;
            // observing this placeholder would report offset zero and clear
            // the history anchor right before the pump below restores it.
            VIEW_INTERACTION
                .with(|interaction| interaction.borrow_mut().observe_snapshot(&terminal));
        }
        LAST_VIEW_SNAPSHOT.with(|last| {
            last.borrow_mut().replace(initial_terminal.clone());
        });
        // LAST_MUX_SNAPSHOT describes what was presented to the old Surface,
        // not to this new Vulkan swapchain. Force one fresh remote snapshot so
        // a still-live SSHMUX session immediately replaces the idle model.
        LAST_MUX_SNAPSHOT.with(|last| last.borrow_mut().take());
        if mux_ready {
            if let Err(error) = pump_mux_terminal() {
                let message = format!("{error:#}");
                log::warn!("unable to restore SSHMUX terminal after Surface creation: {message}");
            }
        }
        // Surface ownership is already valid at this point. Kotlin triggers
        // nativeSyncRemotePtySize() after IME/layout settles to avoid rapid
        // ConPTY reflow storms during app switches.
        log::info!(
            "WezTerm/HarfBuzz/FreeType atlas is ready revision={} grid={}x{} occupied={} cursor={},{}",
            UPSTREAM_WEZTERM_REVISION,
            terminal.columns,
            terminal.rows,
            terminal.cells.len(),
            terminal.cursor_column,
            terminal.cursor_row,
        );
        Ok(())
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_wishing_wezmobile_NativeBridge_nativeSurfaceChanged(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
    width: jint,
    height: jint,
) -> jboolean {
    let result = ffi_guard("nativeSurfaceChanged", || {
        RENDERER.with(|slot| {
            let mut slot = slot.borrow_mut();
            let renderer = slot
                .as_mut()
                .ok_or_else(|| anyhow!("renderer has no attached Surface"))?;
            let width = width.max(1) as u32;
            let height = height.max(1) as u32;
            let mux_ready = MUX_READY.load(Ordering::SeqCst);
            let local_snapshot = terminal_snapshot_for_surface(width, height, renderer.density_dpi);
            let cached_mux_frame = if mux_ready {
                LAST_MUX_FRAME.with(|frame| frame.borrow().clone())
            } else {
                None
            };
            let terminal = cached_mux_frame
                .clone()
                .unwrap_or_else(|| local_snapshot.clone());
            let selection = VIEW_INTERACTION.with(|interaction| interaction.borrow().selection);
            renderer.resize(
                width,
                height,
                current_zoom_percent(),
                current_ime_inset_px(),
                &terminal,
                selection,
            )?;
            LAST_IME_Y_SHIFT_PX.with(|slot| slot.set(renderer.last_ime_y_shift_px()));
            if !mux_ready {
                // See nativeSurfaceCreated: never let the local placeholder
                // snapshot clear the SSHMUX history anchor.
                VIEW_INTERACTION
                    .with(|interaction| interaction.borrow_mut().observe_snapshot(&terminal));
            }
            LAST_VIEW_SNAPSHOT.with(|last| {
                last.borrow_mut().replace(terminal);
            });
            if !mux_ready || cached_mux_frame.is_some() {
                renderer.render()
            } else {
                Ok(())
            }
        })
    });

    if result == JNI_FALSE {
        // A configure/acquire panic or error leaves the Vulkan producer
        // unusable. Drop it before Kotlin retries nativeSurfaceCreated.
        let failed_renderer = RENDERER.with(|slot| slot.borrow_mut().take());
        drop(failed_renderer);
        return JNI_FALSE;
    }

    if MUX_READY.load(Ordering::SeqCst) {
        // The block above uploaded the local TERMINAL model, which during
        // SSHMUX is a stale placeholder; the forced/normal remote resize
        // usually keeps the pane size unchanged, so the next poll would
        // diff-equal and keep that placeholder on screen. Drop the last mux
        // snapshot and re-pump the real pane. The RENDERER borrow is already
        // released here, so pump may take it again to render.
        LAST_MUX_SNAPSHOT.with(|last| last.borrow_mut().take());
        if let Err(error) = pump_mux_terminal() {
            log::warn!("unable to restore SSHMUX terminal after Surface change: {error:#}");
        }
    }
    JNI_TRUE
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_wishing_wezmobile_NativeBridge_nativeSurfaceRedrawNeeded(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
) {
    with_renderer("nativeSurfaceRedrawNeeded", Renderer::render);
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_wishing_wezmobile_NativeBridge_nativeSurfaceDestroyed(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
) {
    let _ = ffi_guard("nativeSurfaceDestroyed", || {
        let renderer = RENDERER.with(|slot| slot.borrow_mut().take());
        drop(renderer);
        // Snapshot equality is meaningful only for the Surface on which the
        // snapshot was rendered. The next Surface must receive a full frame.
        LAST_MUX_SNAPSHOT.with(|last| last.borrow_mut().take());
        VIEW_INTERACTION.with(|interaction| interaction.borrow_mut().selection = None);
        log::info!("destroyed wgpu Surface while retaining the WezTerm terminal model");
        Ok(())
    });
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_wishing_wezmobile_NativeBridge_nativeSyncRemotePtySize(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
) -> jstring {
    ffi_error_string(&mut env, "nativeSyncRemotePtySize", || {
        resize_remote_pty_if_ready()
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_wishing_wezmobile_NativeBridge_nativeSetImeOverlayInset(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
    inset_px: jint,
) {
    let clamped = inset_px.max(0) as u32;
    let previous = IME_OVERLAY_INSET_PX.swap(clamped, Ordering::SeqCst);
    if previous != clamped {
        let _ = ffi_guard("nativeSetImeOverlayInset", redraw_last_view);
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_wishing_wezmobile_NativeBridge_nativeScrollByRows(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
    delta_rows: jint,
) -> jint {
    init_logging();
    match catch_unwind(AssertUnwindSafe(|| scroll_viewport(delta_rows as isize))) {
        Ok(Ok(offset)) => jint::try_from(offset).unwrap_or(jint::MAX),
        Ok(Err(error)) => {
            log::warn!("nativeScrollByRows failed: {error:#}");
            -1
        }
        Err(_) => {
            log::error!("nativeScrollByRows panicked");
            -1
        }
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_wishing_wezmobile_NativeBridge_nativeScrollForSelection(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
    delta_rows: jint,
) -> jint {
    init_logging();
    match catch_unwind(AssertUnwindSafe(|| {
        scroll_viewport_preserving_selection(delta_rows as isize)
    })) {
        Ok(Ok(offset)) => jint::try_from(offset).unwrap_or(jint::MAX),
        Ok(Err(error)) => {
            log::warn!("nativeScrollForSelection failed: {error:#}");
            -1
        }
        Err(_) => {
            log::error!("nativeScrollForSelection panicked");
            -1
        }
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_wishing_wezmobile_NativeBridge_nativeSelectionStartInputBox(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
    x: jfloat,
    y: jfloat,
) -> jboolean {
    init_logging();
    let ok = catch_unwind(AssertUnwindSafe(|| -> Result<bool> {
        let Some(point) = point_from_surface_pixels(x, y) else {
            return Ok(false);
        };
        begin_input_box_selection(point)
    }))
    .ok()
    .and_then(Result::ok)
    .unwrap_or(false);
    if ok { JNI_TRUE } else { JNI_FALSE }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_wishing_wezmobile_NativeBridge_nativeSelectionInputContext(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
    x: jfloat,
    y: jfloat,
) -> jint {
    init_logging();
    catch_unwind(AssertUnwindSafe(|| {
        let Some(point) = point_from_surface_pixels(x, y) else {
            return 0;
        };
        classify_input_area_at(point)
    }))
    .unwrap_or(0)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_wishing_wezmobile_NativeBridge_nativeScrollToBottom(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
) -> jint {
    init_logging();
    match catch_unwind(AssertUnwindSafe(scroll_viewport_to_bottom)) {
        Ok(Ok(offset)) => jint::try_from(offset).unwrap_or(jint::MAX),
        Ok(Err(error)) => {
            log::warn!("nativeScrollToBottom failed: {error:#}");
            -1
        }
        Err(_) => {
            log::error!("nativeScrollToBottom panicked");
            -1
        }
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_wishing_wezmobile_NativeBridge_nativeSelectionStart(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
    x: jfloat,
    y: jfloat,
) -> jboolean {
    init_logging();
    let outcome = catch_unwind(AssertUnwindSafe(|| -> Result<bool> {
        let Some(point) = point_from_surface_pixels(x, y) else {
            return Ok(false);
        };
        begin_cell_selection(point)?;
        Ok(true)
    }));
    match outcome {
        Ok(Ok(true)) => JNI_TRUE,
        Ok(Ok(false)) => JNI_FALSE,
        Ok(Err(error)) => {
            log::warn!("nativeSelectionStart failed: {error:#}");
            JNI_FALSE
        }
        Err(_) => {
            log::error!("nativeSelectionStart panicked");
            JNI_FALSE
        }
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_wishing_wezmobile_NativeBridge_nativeSelectionUpdate(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
    x: jfloat,
    y: jfloat,
) -> jboolean {
    init_logging();
    let outcome = catch_unwind(AssertUnwindSafe(|| -> Result<bool> {
        let Some(point) = point_from_surface_pixels(x, y) else {
            return Ok(false);
        };
        update_cell_selection(point)?;
        Ok(true)
    }));
    if matches!(outcome, Ok(Ok(true))) {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_wishing_wezmobile_NativeBridge_nativeSelectionSelectAll(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
) -> jboolean {
    ffi_guard("nativeSelectionSelectAll", select_all_visible_cells)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_wishing_wezmobile_NativeBridge_nativeSelectionClear(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
) {
    let _ = ffi_guard("nativeSelectionClear", clear_cell_selection);
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_wishing_wezmobile_NativeBridge_nativeSelectionText(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
) -> jstring {
    init_logging();
    let value = catch_unwind(AssertUnwindSafe(selected_terminal_text))
        .ok()
        .flatten();
    return_java_string(&mut env, value)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_wishing_wezmobile_NativeBridge_nativeSelectionRawText(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
) -> jstring {
    init_logging();
    let value = catch_unwind(AssertUnwindSafe(selected_terminal_raw_text))
        .ok()
        .flatten();
    return_java_string(&mut env, value)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_wishing_wezmobile_NativeBridge_nativeSelectionUpdateHandle(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
    is_start: jboolean,
    x: jfloat,
    y: jfloat,
) -> jint {
    init_logging();
    let outcome = catch_unwind(AssertUnwindSafe(|| -> Result<i32> {
        let Some(point) = clamped_point_from_surface_pixels(x, y) else {
            return Ok(0);
        };
        update_selection_handle(is_start != JNI_FALSE, point)
    }));
    match outcome {
        Ok(Ok(code)) => code,
        _ => 0,
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_wishing_wezmobile_NativeBridge_nativeSelectionBounds(
    env: JNIEnv<'_>,
    _class: JClass<'_>,
) -> jni::sys::jfloatArray {
    init_logging();
    let Some(bounds) = catch_unwind(AssertUnwindSafe(selection_bounds_px))
        .ok()
        .flatten()
    else {
        return std::ptr::null_mut();
    };
    let Ok(array) = env.new_float_array(6) else {
        return std::ptr::null_mut();
    };
    if env.set_float_array_region(&array, 0, &bounds).is_err() {
        return std::ptr::null_mut();
    }
    array.into_raw()
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_wishing_wezmobile_NativeBridge_nativeSelectionDetectLink(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
) -> jstring {
    init_logging();
    let value = catch_unwind(AssertUnwindSafe(|| {
        detect_link_at_selection().map(|(_, _, _, _, link)| link)
    }))
    .ok()
    .flatten();
    return_java_string(&mut env, value)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_wishing_wezmobile_NativeBridge_nativeSelectionExpandToLink(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
) -> jboolean {
    init_logging();
    let ok = catch_unwind(AssertUnwindSafe(|| {
        expand_selection_to_link().unwrap_or(false)
    }))
    .unwrap_or(false);
    if ok { JNI_TRUE } else { JNI_FALSE }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_wishing_wezmobile_NativeBridge_nativeBeginViewportExport(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
) -> jstring {
    init_logging();
    let envelope =
        catch_unwind(AssertUnwindSafe(begin_viewport_export_envelope)).unwrap_or_else(|_| {
            serde_json::json!({"ok": false, "error": "viewport export panicked"}).to_string()
        });
    return_java_string(&mut env, Some(envelope))
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_wishing_wezmobile_NativeBridge_nativeViewportExportWait(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
) -> jstring {
    init_logging();
    let envelope = catch_unwind(AssertUnwindSafe(wait_viewport_export_envelope)).unwrap_or_else(
        |_| serde_json::json!({"ok": false, "error": "viewport export panicked"}).to_string(),
    );
    return_java_string(&mut env, Some(envelope))
}

/// Runs on the JNI/UI thread that owns the terminal thread-locals: captures
/// the current viewport anchor and either queues the SSHMUX export (returns
/// a `pending` envelope for the worker thread) or exports the local SSH
/// terminal text inline (fast, in-memory).
pub(crate) fn begin_viewport_export_envelope() -> String {
    let pinned_top = VIEW_INTERACTION.with(|interaction| interaction.borrow().pinned_top);
    let mux_handle = {
        match mux_session_slot().lock() {
            Ok(slot) => slot.as_ref().map(MobileMuxSession::command_handle),
            Err(_) => {
                log::error!("nativeBeginViewportExport: SSHMUX session lock is poisoned");
                None
            }
        }
    };
    if let Some(handle) = mux_handle {
        return match handle.begin_viewport_export(pinned_top) {
            Ok(rx) => match PENDING_VIEWPORT_EXPORT.lock() {
                Ok(mut pending) => {
                    *pending = Some(rx);
                    serde_json::json!({"pending": true}).to_string()
                }
                Err(_) => serde_json::json!({
                    "ok": false,
                    "error": "viewport export state is unavailable"
                })
                .to_string(),
            },
            Err(error) => serde_json::json!({"ok": false, "error": format!("{error:#}")})
                .to_string(),
        };
    }
    let local = TERMINAL.with(|slot| {
        let slot = slot.borrow();
        let model = slot
            .as_ref()
            .ok_or_else(|| anyhow!("there is no active SSHMUX session or SSH terminal"))?;
        Ok::<_, anyhow::Error>(model.text_from_viewport_top(pinned_top))
    });
    match local {
        Ok(text) => serde_json::json!({"ok": true, "text": text}).to_string(),
        Err(error) => {
            serde_json::json!({"ok": false, "error": format!("{error:#}")}).to_string()
        }
    }
}

/// Runs on a Kotlin worker thread: touches only global state, never the UI
/// thread's thread-locals. Blocks until the SSHMUX executor replies.
pub(crate) fn wait_viewport_export_envelope() -> String {
    let rx = match PENDING_VIEWPORT_EXPORT.lock() {
        Ok(mut slot) => slot.take(),
        Err(_) => {
            return serde_json::json!({
                "ok": false,
                "error": "viewport export state is unavailable"
            })
            .to_string();
        }
    };
    let Some(rx) = rx else {
        return serde_json::json!({"ok": false, "error": "no pending viewport export"})
            .to_string();
    };
    match wait_viewport_export(rx, VIEWPORT_EXPORT_TIMEOUT) {
        Ok(Some(text)) => serde_json::json!({"ok": true, "text": text}).to_string(),
        Ok(None) => serde_json::json!({
            "ok": false,
            "error": "SSHMUX pane produced no text"
        })
        .to_string(),
        Err(error) => {
            serde_json::json!({"ok": false, "error": format!("{error:#}")}).to_string()
        }
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_wishing_wezmobile_NativeBridge_nativeSshWriteText(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    text: JString<'_>,
) -> jstring {
    init_logging();
    let outcome = catch_unwind(AssertUnwindSafe(|| -> Result<()> {
        let text = read_java_string(&mut env, &text)?;
        if text.is_empty() {
            return Ok(());
        }
        reset_view_interaction();
        if !write_remote_pty(text.as_bytes())? {
            bail!("remote PTY is not ready");
        }
        // Do not log the input itself. Lengths are sufficient for transport
        // diagnostics and avoid exposing commands or secrets in logcat.
        log::debug!(
            "committed input bytes={} chars={}",
            text.len(),
            text.chars().count()
        );
        Ok(())
    }));
    let error = match outcome {
        Ok(Ok(())) => None,
        Ok(Err(error)) => {
            log::error!("nativeSshWriteText failed: {:#}", error);
            Some(format!("{:#}", error))
        }
        Err(_) => Some("nativeSshWriteText panicked".to_string()),
    };
    return_java_string(&mut env, error)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_wishing_wezmobile_NativeBridge_nativeKeyEvent(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
    key_code: jint,
    unicode_code_point: jint,
    meta_state: jint,
    is_down: jboolean,
) {
    init_logging();
    log::debug!(
        "key code={} unicode_present={} meta={:#x} down={}",
        key_code,
        unicode_code_point != 0,
        meta_state,
        is_down != JNI_FALSE,
    );
    if is_down != JNI_FALSE {
        let bytes = android_key_bytes(key_code, unicode_code_point, meta_state);
        if !bytes.is_empty() {
            reset_view_interaction();
        }
        if let Err(error) = write_remote_pty(&bytes) {
            log::warn!("unable to send key to remote PTY: {:#}", error);
        }
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_wishing_wezmobile_NativeBridge_nativeRemoteMouseWheel(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
    x: jfloat,
    y: jfloat,
    delta: jint,
) -> jboolean {
    init_logging();
    let mux_was_ready = MUX_READY.load(Ordering::SeqCst);
    let outcome = catch_unwind(AssertUnwindSafe(|| {
        send_remote_mouse_wheel(x, y, delta as isize)
    }));
    match outcome {
        Ok(Ok(true)) => JNI_TRUE,
        Ok(Ok(false)) => JNI_FALSE,
        Ok(Err(error)) => {
            let message = format!("{error:#}");
            log::warn!("nativeRemoteMouseWheel failed: {message}");
            if mux_was_ready {
                report_mux_transport_failure(message);
            }
            JNI_FALSE
        }
        Err(_) => {
            log::error!("nativeRemoteMouseWheel panicked");
            if mux_was_ready {
                report_mux_transport_failure("nativeRemoteMouseWheel panicked".to_string());
            }
            JNI_FALSE
        }
    }
}

