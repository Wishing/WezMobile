use crate::*;

#[no_mangle]
pub extern "C" fn wezmobile_ios_set_terminal_zoom(zoom_percent: i32) -> *mut c_char {
    ffi_error_string("wezmobile_ios_set_terminal_zoom", || {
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
            return Ok(());
        };
        let snapshot = terminal_snapshot_for_surface(width, height, density_dpi);
        if MUX_READY.load(Ordering::SeqCst) {
            LAST_MUX_SNAPSHOT.with(|last| last.borrow_mut().take());
            pump_mux_terminal()?;
        } else {
            render_terminal_snapshot(&snapshot)?;
        }
        Ok(())
    })
}

/// Attaches a Metal-backed wgpu renderer to `ui_view`.
///
/// # Safety
/// `ui_view` must be a valid pointer to a live UIKit `UIView`.
#[no_mangle]
pub unsafe extern "C" fn wezmobile_ios_surface_created(
    ui_view: *mut c_void,
    width: i32,
    height: i32,
    density_dpi: i32,
) -> bool {
    ffi_guard("wezmobile_ios_surface_created", || {
        let old_renderer = RENDERER.with(|slot| slot.borrow_mut().take());
        if old_renderer.is_some() {
            log::warn!("replacing a still-attached renderer during Surface hand-off");
        }
        drop(old_renderer);

        let width = width.max(1) as u32;
        let height = height.max(1) as u32;
        let density_dpi = density_dpi.max(1) as u32;
        let terminal = terminal_snapshot_for_surface(width, height, density_dpi);
        let ptr = NonNull::new(ui_view).ok_or_else(|| anyhow!("UIView pointer was null"))?;
        let window = unsafe { IosWindow::new(ptr) };
        let mux_ready = MUX_READY.load(Ordering::SeqCst);
        let cached_mux_frame = if mux_ready {
            LAST_MUX_FRAME.with(|frame| frame.borrow().clone())
        } else {
            None
        };
        let initial_terminal = cached_mux_frame.as_ref().unwrap_or(&terminal);
        let mut renderer = Renderer::new(
            window,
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
            VIEW_INTERACTION
                .with(|interaction| interaction.borrow_mut().observe_snapshot(&terminal));
        }
        LAST_VIEW_SNAPSHOT.with(|last| {
            last.borrow_mut().replace(initial_terminal.clone());
        });
        LAST_MUX_SNAPSHOT.with(|last| last.borrow_mut().take());
        if mux_ready {
            if let Err(error) = pump_mux_terminal() {
                let message = format!("{error:#}");
                log::warn!("unable to restore SSHMUX terminal after Surface creation: {message}");
            }
        }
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

#[no_mangle]
pub extern "C" fn wezmobile_ios_surface_changed(width: i32, height: i32) -> bool {
    let result = ffi_guard("wezmobile_ios_surface_changed", || {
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

    if !result {
        let failed_renderer = RENDERER.with(|slot| slot.borrow_mut().take());
        drop(failed_renderer);
        return false;
    }

    if MUX_READY.load(Ordering::SeqCst) {
        LAST_MUX_SNAPSHOT.with(|last| last.borrow_mut().take());
        if let Err(error) = pump_mux_terminal() {
            log::warn!("unable to restore SSHMUX terminal after Surface change: {error:#}");
        }
    }
    true
}

#[no_mangle]
pub extern "C" fn wezmobile_ios_surface_redraw_needed() {
    with_renderer("wezmobile_ios_surface_redraw_needed", Renderer::render);
}

#[no_mangle]
pub extern "C" fn wezmobile_ios_surface_destroyed() {
    let _ = ffi_guard("wezmobile_ios_surface_destroyed", || {
        let renderer = RENDERER.with(|slot| slot.borrow_mut().take());
        drop(renderer);
        LAST_MUX_SNAPSHOT.with(|last| last.borrow_mut().take());
        VIEW_INTERACTION.with(|interaction| interaction.borrow_mut().selection = None);
        log::info!("destroyed wgpu Surface while retaining the WezTerm terminal model");
        Ok(())
    });
}

#[no_mangle]
pub extern "C" fn wezmobile_ios_sync_remote_pty_size() -> *mut c_char {
    ffi_error_string("wezmobile_ios_sync_remote_pty_size", || {
        resize_remote_pty_if_ready()
    })
}

#[no_mangle]
pub extern "C" fn wezmobile_ios_set_ime_overlay_inset(inset_px: i32) {
    let clamped = inset_px.max(0) as u32;
    let previous = IME_OVERLAY_INSET_PX.swap(clamped, Ordering::SeqCst);
    if previous != clamped {
        let _ = ffi_guard("wezmobile_ios_set_ime_overlay_inset", redraw_last_view);
    }
}

#[no_mangle]
pub extern "C" fn wezmobile_ios_scroll_by_rows(delta_rows: i32) -> i32 {
    init_logging();
    match catch_unwind(AssertUnwindSafe(|| scroll_viewport(delta_rows as isize))) {
        Ok(Ok(offset)) => i32::try_from(offset).unwrap_or(i32::MAX),
        Ok(Err(error)) => {
            log::warn!("wezmobile_ios_scroll_by_rows failed: {error:#}");
            -1
        }
        Err(_) => {
            log::error!("wezmobile_ios_scroll_by_rows panicked");
            -1
        }
    }
}

#[no_mangle]
pub extern "C" fn wezmobile_ios_scroll_for_selection(delta_rows: i32) -> i32 {
    init_logging();
    match catch_unwind(AssertUnwindSafe(|| {
        scroll_viewport_preserving_selection(delta_rows as isize)
    })) {
        Ok(Ok(offset)) => i32::try_from(offset).unwrap_or(i32::MAX),
        Ok(Err(error)) => {
            log::warn!("wezmobile_ios_scroll_for_selection failed: {error:#}");
            -1
        }
        Err(_) => {
            log::error!("wezmobile_ios_scroll_for_selection panicked");
            -1
        }
    }
}

#[no_mangle]
pub extern "C" fn wezmobile_ios_scroll_to_bottom() -> i32 {
    init_logging();
    match catch_unwind(AssertUnwindSafe(scroll_viewport_to_bottom)) {
        Ok(Ok(offset)) => i32::try_from(offset).unwrap_or(i32::MAX),
        Ok(Err(error)) => {
            log::warn!("wezmobile_ios_scroll_to_bottom failed: {error:#}");
            -1
        }
        Err(_) => {
            log::error!("wezmobile_ios_scroll_to_bottom panicked");
            -1
        }
    }
}

#[no_mangle]
pub extern "C" fn wezmobile_ios_selection_input_context(x: f32, y: f32) -> i32 {
    init_logging();
    catch_unwind(AssertUnwindSafe(|| {
        let Some(point) = point_from_surface_pixels(x, y) else {
            return 0;
        };
        classify_input_area_at(point)
    }))
    .unwrap_or(0)
}

#[no_mangle]
pub extern "C" fn wezmobile_ios_selection_start_input_box(x: f32, y: f32) -> bool {
    init_logging();
    catch_unwind(AssertUnwindSafe(|| -> Result<bool> {
        let Some(point) = point_from_surface_pixels(x, y) else {
            return Ok(false);
        };
        begin_input_box_selection(point)
    }))
    .ok()
    .and_then(Result::ok)
    .unwrap_or(false)
}

#[no_mangle]
pub extern "C" fn wezmobile_ios_selection_start(x: f32, y: f32) -> bool {
    init_logging();
    let outcome = catch_unwind(AssertUnwindSafe(|| -> Result<bool> {
        let Some(point) = point_from_surface_pixels(x, y) else {
            return Ok(false);
        };
        begin_cell_selection(point)?;
        Ok(true)
    }));
    match outcome {
        Ok(Ok(true)) => true,
        Ok(Ok(false)) => false,
        Ok(Err(error)) => {
            log::warn!("wezmobile_ios_selection_start failed: {error:#}");
            false
        }
        Err(_) => {
            log::error!("wezmobile_ios_selection_start panicked");
            false
        }
    }
}

#[no_mangle]
pub extern "C" fn wezmobile_ios_selection_update(x: f32, y: f32) -> bool {
    init_logging();
    let outcome = catch_unwind(AssertUnwindSafe(|| -> Result<bool> {
        let Some(point) = point_from_surface_pixels(x, y) else {
            return Ok(false);
        };
        update_cell_selection(point)?;
        Ok(true)
    }));
    matches!(outcome, Ok(Ok(true)))
}

#[no_mangle]
pub extern "C" fn wezmobile_ios_selection_select_all() -> bool {
    ffi_guard("wezmobile_ios_selection_select_all", select_all_visible_cells)
}

#[no_mangle]
pub extern "C" fn wezmobile_ios_selection_clear() {
    let _ = ffi_guard("wezmobile_ios_selection_clear", clear_cell_selection);
}

#[no_mangle]
pub extern "C" fn wezmobile_ios_selection_text() -> *mut c_char {
    init_logging();
    let value = catch_unwind(AssertUnwindSafe(selected_terminal_text))
        .ok()
        .flatten();
    return_c_string(value)
}

#[no_mangle]
pub extern "C" fn wezmobile_ios_selection_raw_text() -> *mut c_char {
    init_logging();
    let value = catch_unwind(AssertUnwindSafe(selected_terminal_raw_text))
        .ok()
        .flatten();
    return_c_string(value)
}

#[no_mangle]
pub extern "C" fn wezmobile_ios_selection_update_handle(is_start: bool, x: f32, y: f32) -> i32 {
    init_logging();
    let outcome = catch_unwind(AssertUnwindSafe(|| -> Result<i32> {
        let Some(point) = clamped_point_from_surface_pixels(x, y) else {
            return Ok(0);
        };
        update_selection_handle(is_start, point)
    }));
    match outcome {
        Ok(Ok(code)) => code,
        _ => 0,
    }
}

/// Writes the 6 selection bound floats into `out_bounds` and returns `true`
/// if an active selection exists.
///
/// # Safety
/// `out_bounds` must be non-null and point to at least 6 writable `f32` elements.
#[no_mangle]
pub unsafe extern "C" fn wezmobile_ios_selection_bounds(out_bounds: *mut f32) -> bool {
    init_logging();
    if out_bounds.is_null() {
        return false;
    }
    let Some(bounds) = catch_unwind(AssertUnwindSafe(selection_bounds_px))
        .ok()
        .flatten()
    else {
        return false;
    };
    unsafe {
        std::ptr::copy_nonoverlapping(bounds.as_ptr(), out_bounds, 6);
    }
    true
}

#[no_mangle]
pub extern "C" fn wezmobile_ios_selection_detect_link() -> *mut c_char {
    init_logging();
    let value = catch_unwind(AssertUnwindSafe(|| {
        detect_link_at_selection().map(|(_, _, _, _, link)| link)
    }))
    .ok()
    .flatten();
    return_c_string(value)
}

#[no_mangle]
pub extern "C" fn wezmobile_ios_selection_expand_to_link() -> bool {
    init_logging();
    catch_unwind(AssertUnwindSafe(|| {
        expand_selection_to_link().unwrap_or(false)
    }))
    .unwrap_or(false)
}

#[no_mangle]
pub extern "C" fn wezmobile_ios_begin_viewport_export() -> *mut c_char {
    init_logging();
    let envelope =
        catch_unwind(AssertUnwindSafe(begin_viewport_export_envelope)).unwrap_or_else(|_| {
            serde_json::json!({"ok": false, "error": "viewport export panicked"}).to_string()
        });
    return_c_string(Some(envelope))
}

#[no_mangle]
pub extern "C" fn wezmobile_ios_viewport_export_wait() -> *mut c_char {
    init_logging();
    let envelope = catch_unwind(AssertUnwindSafe(wait_viewport_export_envelope)).unwrap_or_else(
        |_| serde_json::json!({"ok": false, "error": "viewport export panicked"}).to_string(),
    );
    return_c_string(Some(envelope))
}

pub(crate) fn begin_viewport_export_envelope() -> String {
    let pinned_top = VIEW_INTERACTION.with(|interaction| interaction.borrow().pinned_top);
    let mux_handle = match mux_session_slot().lock() {
        Ok(slot) => slot.as_ref().map(MobileMuxSession::command_handle),
        Err(_) => {
            log::error!("wezmobile_ios_begin_viewport_export: SSHMUX session lock is poisoned");
            None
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
        Err(error) => serde_json::json!({"ok": false, "error": format!("{error:#}")}).to_string(),
    }
}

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
        Err(error) => serde_json::json!({"ok": false, "error": format!("{error:#}")}).to_string(),
    }
}

#[no_mangle]
pub extern "C" fn wezmobile_ios_key_event(
    key_code: i32,
    unicode_code_point: i32,
    meta_state: i32,
    is_down: bool,
) {
    init_logging();
    log::debug!(
        "key code={} unicode_present={} meta={:#x} down={}",
        key_code,
        unicode_code_point != 0,
        meta_state,
        is_down,
    );
    if is_down {
        let bytes = android_key_bytes(key_code, unicode_code_point, meta_state);
        if !bytes.is_empty() {
            reset_view_interaction();
        }
        if let Err(error) = write_remote_pty(&bytes) {
            log::warn!("unable to send key to remote PTY: {:#}", error);
        }
    }
}

#[no_mangle]
pub extern "C" fn wezmobile_ios_remote_mouse_wheel(x: f32, y: f32, delta: i32) -> bool {
    init_logging();
    let mux_was_ready = MUX_READY.load(Ordering::SeqCst);
    let outcome = catch_unwind(AssertUnwindSafe(|| {
        send_remote_mouse_wheel(x, y, delta as isize)
    }));
    match outcome {
        Ok(Ok(true)) => true,
        Ok(Ok(false)) => false,
        Ok(Err(error)) => {
            let message = format!("{error:#}");
            log::warn!("wezmobile_ios_remote_mouse_wheel failed: {message}");
            if mux_was_ready {
                report_mux_transport_failure(message);
            }
            false
        }
        Err(_) => {
            log::error!("wezmobile_ios_remote_mouse_wheel panicked");
            if mux_was_ready {
                report_mux_transport_failure(
                    "wezmobile_ios_remote_mouse_wheel panicked".to_string(),
                );
            }
            false
        }
    }
}
