use crate::*;

pub(crate) fn current_pty_size() -> Result<PtySize> {
    TERMINAL.with(|slot| {
        let slot = slot.borrow();
        let terminal = slot
            .as_ref()
            .ok_or_else(|| anyhow!("terminal model is not initialized"))?
            .snapshot();
        Ok(PtySize {
            rows: terminal
                .rows
                .try_into()
                .context("terminal row count exceeds u16")?,
            cols: terminal
                .columns
                .try_into()
                .context("terminal column count exceeds u16")?,
            // The selected libssh backend transmits rows and columns. Keep
            // pixel dimensions zero instead of pretending these are cells.
            pixel_width: 0,
            pixel_height: 0,
        })
    })
}

pub(crate) fn current_mux_size() -> Result<MuxTerminalSize> {
    let size = current_pty_size()?;
    let (pixel_width, pixel_height, dpi) = RENDERER.with(|slot| {
        slot.borrow()
            .as_ref()
            .map(|renderer| {
                (
                    renderer.surface_config.width as usize,
                    renderer.surface_config.height as usize,
                    renderer.density_dpi,
                )
            })
            .unwrap_or((0, 0, 0))
    });
    Ok(MuxTerminalSize {
        rows: usize::from(size.rows),
        cols: usize::from(size.cols),
        pixel_width,
        pixel_height,
        dpi,
    })
}

/// Folds one content hash into a running signature value.
pub(crate) fn fold_hash_into(target: &mut [u8; 32], source: &[u8; 32]) {
    for (byte, part) in target.iter_mut().zip(source) {
        *byte ^= *part;
    }
}

/// Summarizes the current pixel content of every visible image slice: the
/// immutable image identity folded with the mutable per-frame hashes
/// upstream refreshes whenever kitty `f=`/composition edits rewrite pixels
/// in place. Reads cached hashes only; never decodes.
pub(crate) fn image_content_signature(terminal: &TerminalSnapshot) -> Vec<[u8; 32]> {
    let mut signature = Vec::new();
    for cell in &terminal.cells {
        for image_cell in &cell.images {
            let image = image_cell.image_data();
            let mut folded = image.hash();
            match &*image.data() {
                ImageDataType::Rgba8 { hash, .. } => fold_hash_into(&mut folded, hash),
                ImageDataType::AnimRgba8 { hashes, .. } => {
                    for hash in hashes {
                        fold_hash_into(&mut folded, hash);
                    }
                }
                // Encoded payloads never change under an identity.
                _ => {}
            }
            signature.push(folded);
        }
    }
    signature
}

/// Compares the image pixel content of `terminal` against the last rendered
/// snapshot, recording the new signature either way. `TerminalSnapshot`
/// equality misses in-place kitty edits, so the mux poll consults this to
/// decide whether an otherwise identical snapshot still needs a redraw.
pub(crate) fn refresh_image_content_signature(terminal: &TerminalSnapshot) -> bool {
    let has_images = terminal.cells.iter().any(|cell| !cell.images.is_empty());
    let signature = if has_images {
        image_content_signature(terminal)
    } else {
        Vec::new()
    };
    LAST_IMAGE_CONTENT.with(|last| {
        let mut last = last.borrow_mut();
        let changed = *last != signature;
        *last = signature;
        changed
    })
}

pub(crate) fn render_terminal_snapshot(terminal: &TerminalSnapshot) -> Result<()> {
    refresh_image_content_signature(terminal);
    let selection = VIEW_INTERACTION.with(|interaction| {
        let mut interaction = interaction.borrow_mut();
        interaction.observe_snapshot(terminal);
        interaction.selection
    });
    LAST_VIEW_SNAPSHOT.with(|last| {
        last.borrow_mut().replace(terminal.clone());
    });
    RENDERER.with(|slot| {
        let mut slot = slot.borrow_mut();
        if let Some(renderer) = slot.as_mut() {
            renderer.upload_terminal(terminal, selection)?;
            renderer.render()?;
        }
        Ok::<_, anyhow::Error>(())
    })
}

pub(crate) fn replace_with_idle_terminal() -> Result<()> {
    let renderer_geometry = RENDERER.with(|slot| {
        slot.borrow().as_ref().map(|renderer| {
            (
                renderer.surface_config.width,
                renderer.surface_config.height,
                renderer.density_dpi,
            )
        })
    });
    let (columns, rows, pixel_width, pixel_height, density_dpi) =
        if let Some((width, height, density_dpi)) = renderer_geometry {
            let (columns, rows) = terminal_dimensions(width, height, density_dpi);
            (columns, rows, width as usize, height as usize, density_dpi)
        } else {
            let dimensions = TERMINAL.with(|slot| {
                slot.borrow()
                    .as_ref()
                    .map(TerminalModel::snapshot)
                    .map(|snapshot| (snapshot.columns, snapshot.rows))
            });
            let (columns, rows) = dimensions.unwrap_or((80, 24));
            (columns, rows, 0, 0, 160)
        };

    let (model, snapshot) = idle_terminal(columns, rows, pixel_width, pixel_height, density_dpi);
    TERMINAL.with(|slot| slot.borrow_mut().replace(model));
    LAST_MUX_FRAME.with(|frame| frame.borrow_mut().take());
    reset_view_interaction();
    render_terminal_snapshot(&snapshot)
}

pub(crate) fn feed_terminal_and_render(bytes: &[u8]) -> Result<()> {
    if bytes.is_empty() {
        return Ok(());
    }
    let pinned_top = VIEW_INTERACTION.with(|interaction| interaction.borrow().pinned_top);
    let terminal = TERMINAL.with(|slot| {
        let mut slot = slot.borrow_mut();
        let model = slot
            .as_mut()
            .ok_or_else(|| anyhow!("terminal model is not initialized"))?;
        model.feed(bytes);
        Ok::<_, anyhow::Error>(model.snapshot_with_viewport_top(pinned_top))
    })?;
    render_terminal_snapshot(&terminal)
}

/// True when currently displayed animated imagery is due for its next frame.
pub(crate) fn animation_frame_due() -> bool {
    RENDERER.with(|slot| {
        slot.borrow()
            .as_ref()
            .and_then(Renderer::animation_due)
            .is_some_and(|due| Instant::now() >= due)
    })
}

/// Re-runs the full prepare+render cycle for the snapshot already on screen
/// so wall-clock animation frames (GIF/APNG) keep advancing on the Kotlin
/// poll cadence. Returns true when a frame was presented.
pub(crate) fn render_animation_frame() -> Result<bool> {
    if !animation_frame_due() {
        return Ok(false);
    }
    let snapshot = LAST_VIEW_SNAPSHOT.with(|last| last.borrow().clone());
    match snapshot {
        Some(snapshot) => {
            render_terminal_snapshot(&snapshot)?;
            Ok(true)
        }
        None => Ok(false),
    }
}

pub(crate) fn pump_mux_terminal() -> Result<bool> {
    // SurfaceView can disappear before Activity.onStop removes the Kotlin poll
    // callback. Do not let a background poll mark a snapshot as presented when
    // there is no renderer; otherwise the replacement Surface will suppress
    // the identical snapshot and remain on the disconnected placeholder.
    if !RENDERER.with(|slot| slot.borrow().is_some()) {
        return Ok(false);
    }
    let pinned_top = VIEW_INTERACTION.with(|interaction| interaction.borrow().pinned_top);
    let fetched = {
        let slot = mux_session_slot()
            .lock()
            .map_err(|_| anyhow!("SSHMUX session lock is poisoned"))?;
        let Some(session) = slot.as_ref() else {
            return Ok(false);
        };
        session.snapshot_with_viewport_top(pinned_top)?
    };
    let Some(mut snapshot) = fetched else {
        return Ok(false);
    };

    let active_tab = snapshot
        .tabs
        .iter()
        .find(|tab| tab.active)
        .map(|tab| tab.remote_tab_id);
    let previous_tab = MUX_ACTIVE_TAB.with(|cell| cell.replace(active_tab));
    if let (Some(previous), Some(active_id)) = (previous_tab, active_tab) {
        if previous != active_id {
            // The anchor just used belongs to the tab we left; save it and
            // restore the incoming tab's own anchor. This covers every switch
            // path: toolbar buttons, auto-reattach restore, and another
            // WezTerm client changing the active tab remotely.
            let outgoing_anchor =
                VIEW_INTERACTION.with(|interaction| interaction.borrow().pinned_top);
            MUX_TAB_VIEWPORTS.with(|slots| {
                slots.borrow_mut().insert(previous, outgoing_anchor);
            });
            let incoming_anchor = MUX_TAB_VIEWPORTS
                .with(|slots| slots.borrow_mut().get(&active_id).copied().flatten());
            VIEW_INTERACTION.with(|interaction| {
                let mut interaction = interaction.borrow_mut();
                interaction.pinned_top = incoming_anchor;
                interaction.selection = None;
            });
            LAST_MUX_SNAPSHOT.with(|last| last.borrow_mut().take());
            let refetched = {
                let slot = mux_session_slot()
                    .lock()
                    .map_err(|_| anyhow!("SSHMUX session lock is poisoned"))?;
                match slot.as_ref() {
                    Some(session) => session.snapshot_with_viewport_top(incoming_anchor)?,
                    None => None,
                }
            };
            let Some(refetched) = refetched else {
                return Ok(false);
            };
            snapshot = refetched;
        }
    }
    if let Some(active_id) = active_tab {
        // Normalize the stored anchor against the effective (clamped) top.
        let anchor = if snapshot.terminal.viewport_offset > 0 {
            Some(snapshot.terminal.viewport_top)
        } else {
            None
        };
        MUX_TAB_VIEWPORTS.with(|slots| {
            slots.borrow_mut().insert(active_id, anchor);
        });
    }
    MUX_TAB_VIEWPORTS.with(|slots| {
        slots
            .borrow_mut()
            .retain(|tab_id, _| snapshot.tabs.iter().any(|tab| tab.remote_tab_id == *tab_id));
    });
    let changed = LAST_MUX_SNAPSHOT.with(|last| {
        let mut last = last.borrow_mut();
        if last.as_ref() == Some(&snapshot.terminal) {
            false
        } else {
            last.replace(snapshot.terminal.clone());
            true
        }
    });
    LAST_MUX_FRAME.with(|frame| frame.borrow_mut().replace(snapshot.terminal.clone()));
    if changed {
        render_terminal_snapshot(&snapshot.terminal)?;
        Ok(true)
    } else if refresh_image_content_signature(&snapshot.terminal) {
        // The cell grid is identical, but kitty edited image pixels in
        // place; the new content keys make the image prepare re-upload the
        // changed frames during this redraw.
        render_terminal_snapshot(&snapshot.terminal)?;
        Ok(true)
    } else {
        render_animation_frame()
    }
}

pub(crate) fn report_mux_transport_failure(message: String) {
    // Only the first failed operation for an attached session should enqueue a
    // reconnect event. Clearing readiness immediately also stops the 100 ms UI
    // poll from producing an unbounded stream of identical errors.
    if !MUX_READY.swap(false, Ordering::SeqCst) {
        return;
    }
    let reported = mux_session_slot()
        .lock()
        .map_err(|_| anyhow!("SSHMUX session lock is poisoned"))
        .and_then(|slot| {
            let session = slot
                .as_ref()
                .ok_or_else(|| anyhow!("SSHMUX session disappeared after transport failure"))?;
            session.report_transport_failure(message);
            Ok(())
        });
    if let Err(error) = reported {
        log::error!("unable to report SSHMUX transport failure: {error:#}");
    }
}

pub(crate) fn refresh_terminal_view() -> Result<usize> {
    if MUX_READY.load(Ordering::SeqCst) {
        // A scrolled viewport may need to fetch rows that are not in the
        // ClientPane cache yet. Subsequent poll ticks will render them as the
        // upstream adaptive fetch completes.
        let _ = pump_mux_terminal()?;
    } else {
        let pinned_top = VIEW_INTERACTION.with(|interaction| interaction.borrow().pinned_top);
        let terminal = TERMINAL.with(|slot| {
            let slot = slot.borrow();
            let model = slot
                .as_ref()
                .ok_or_else(|| anyhow!("terminal model is not initialized"))?;
            Ok::<_, anyhow::Error>(model.snapshot_with_viewport_top(pinned_top))
        })?;
        render_terminal_snapshot(&terminal)?;
    }
    Ok(VIEW_INTERACTION.with(|interaction| interaction.borrow().viewport_offset))
}

pub(crate) fn reset_view_interaction() {
    VIEW_INTERACTION.with(|interaction| interaction.borrow_mut().reset());
    LAST_MUX_SNAPSHOT.with(|last| last.borrow_mut().take());
    // The next pump observes the active tab afresh; per-tab anchors persist.
    MUX_ACTIVE_TAB.with(|cell| cell.take());
}

pub(crate) fn compute_ime_y_shift_px(
    surface_height: u32,
    cell_height: f32,
    terminal: &TerminalSnapshot,
    ime_inset_px: u32,
) -> f32 {
    if ime_inset_px == 0 || terminal.rows == 0 || cell_height <= 0.0 {
        return 0.0;
    }
    let total_h = surface_height.max(1) as f32;
    let inset = (ime_inset_px as f32).min((total_h - cell_height).max(0.0));
    let visible_h = (total_h - inset).max(cell_height);
    let content_h = terminal.rows as f32 * cell_height;
    let max_shift = (content_h - visible_h).max(0.0).min(inset);
    if max_shift <= 0.0 {
        return 0.0;
    }
    let cursor_row = terminal.cursor_row.min(terminal.rows.saturating_sub(1));
    let cursor_bottom = (cursor_row as f32 + 1.0) * cell_height;
    let needed = (cursor_bottom + cell_height - visible_h).max(0.0);
    needed.min(max_shift)
}

pub(crate) fn point_from_surface_pixels(x: f32, y: f32) -> Option<CellPoint> {
    if !x.is_finite() || !y.is_finite() || x < 0.0 || y < 0.0 {
        return None;
    }
    let y = y + LAST_IME_Y_SHIFT_PX.with(|slot| slot.get());
    let density_dpi =
        RENDERER.with(|slot| slot.borrow().as_ref().map(|renderer| renderer.density_dpi))?;
    let [cell_width, cell_height] = cell_size(density_dpi);
    let (columns, rows) = LAST_VIEW_SNAPSHOT.with(|last| {
        last.borrow()
            .as_ref()
            .map(|snapshot| (snapshot.columns, snapshot.rows))
    })?;
    if columns == 0
        || rows == 0
        || x >= columns as f32 * cell_width
        || y >= rows as f32 * cell_height
    {
        return None;
    }
    Some(CellPoint {
        row: (y / cell_height).floor() as usize,
        column: (x / cell_width).floor() as usize,
    })
}

pub(crate) fn clamped_point_from_surface_pixels(x: f32, y: f32) -> Option<CellPoint> {
    if !x.is_finite() || !y.is_finite() {
        return None;
    }
    let y = y + LAST_IME_Y_SHIFT_PX.with(|slot| slot.get());
    let density_dpi =
        RENDERER.with(|slot| slot.borrow().as_ref().map(|renderer| renderer.density_dpi))?;
    let [cell_width, cell_height] = cell_size(density_dpi);
    let (columns, rows) = LAST_VIEW_SNAPSHOT.with(|last| {
        last.borrow()
            .as_ref()
            .map(|snapshot| (snapshot.columns, snapshot.rows))
    })?;
    if columns == 0 || rows == 0 {
        return None;
    }
    Some(CellPoint {
        row: ((y.max(0.0) / cell_height).floor() as usize).min(rows - 1),
        column: ((x.max(0.0) / cell_width).floor() as usize).min(columns - 1),
    })
}

pub(crate) fn redraw_last_view() -> Result<()> {
    let snapshot = LAST_VIEW_SNAPSHOT.with(|last| last.borrow().clone());
    if let Some(snapshot) = snapshot {
        render_terminal_snapshot(&snapshot)?;
    }
    Ok(())
}

pub(crate) fn scroll_viewport(delta_rows: isize) -> Result<usize> {
    ensure_mobile_size_synced();
    let changed = VIEW_INTERACTION.with(|interaction| {
        let mut interaction = interaction.borrow_mut();
        if delta_rows == 0 {
            return false;
        }
        let Some(last) = LAST_VIEW_SNAPSHOT.with(|last| last.borrow().clone()) else {
            return false;
        };
        let live_top = last
            .viewport_top
            .saturating_add(isize::try_from(last.viewport_offset).unwrap_or(isize::MAX));
        let oldest_top = live_top
            .saturating_sub(isize::try_from(last.max_viewport_offset).unwrap_or(isize::MAX));
        // Positive deltas scroll up into history (smaller absolute rows).
        let anchor_top = interaction.pinned_top.unwrap_or(last.viewport_top);
        let next_top = anchor_top
            .saturating_sub(delta_rows)
            .clamp(oldest_top, live_top);
        let next_offset = usize::try_from(live_top - next_top).unwrap_or(0);
        let next_pinned = if next_offset > 0 {
            Some(next_top)
        } else {
            None
        };
        let changed =
            next_offset != interaction.viewport_offset || next_pinned != interaction.pinned_top;
        interaction.viewport_offset = next_offset;
        interaction.pinned_top = next_pinned;
        interaction.selection = None;
        changed
    });
    if changed {
        LAST_MUX_SNAPSHOT.with(|last| last.borrow_mut().take());
        refresh_terminal_view()?;
    }
    Ok(VIEW_INTERACTION.with(|interaction| interaction.borrow().viewport_offset))
}

pub(crate) fn scroll_viewport_to_bottom() -> Result<usize> {
    let offset = VIEW_INTERACTION.with(|interaction| interaction.borrow().viewport_offset);
    scroll_viewport(-(isize::try_from(offset).unwrap_or(isize::MAX)))
}

/// Scrolls the viewport while preserving the active selection by shifting its
/// row indices with the viewport delta (used by selection edge auto-scrolling).
pub(crate) fn scroll_viewport_preserving_selection(delta_rows: isize) -> Result<usize> {
    let changed = VIEW_INTERACTION.with(|interaction| {
        let mut interaction = interaction.borrow_mut();
        if delta_rows == 0 {
            return false;
        }
        let Some(last) = LAST_VIEW_SNAPSHOT.with(|last| last.borrow().clone()) else {
            return false;
        };
        let live_top = last
            .viewport_top
            .saturating_add(isize::try_from(last.viewport_offset).unwrap_or(isize::MAX));
        let oldest_top = live_top
            .saturating_sub(isize::try_from(last.max_viewport_offset).unwrap_or(isize::MAX));
        let anchor_top = interaction.pinned_top.unwrap_or(last.viewport_top);
        let next_top = anchor_top
            .saturating_sub(delta_rows)
            .clamp(oldest_top, live_top);
        let next_offset = usize::try_from(live_top - next_top).unwrap_or(0);
        let next_pinned = if next_offset > 0 {
            Some(next_top)
        } else {
            None
        };
        let row_shift = anchor_top.saturating_sub(next_top);
        let changed =
            next_offset != interaction.viewport_offset || next_pinned != interaction.pinned_top;
        interaction.viewport_offset = next_offset;
        interaction.pinned_top = next_pinned;
        if row_shift != 0 {
            let max_row = last.rows.saturating_sub(1);
            if let Some(selection) = interaction.selection.as_mut() {
                selection.shift_rows(row_shift, max_row);
            }
        }
        changed
    });
    if changed {
        LAST_MUX_SNAPSHOT.with(|last| last.borrow_mut().take());
        refresh_terminal_view()?;
    }
    Ok(VIEW_INTERACTION.with(|interaction| interaction.borrow().viewport_offset))
}

/// Returns 0 = Outside, 1 = EmptyInput, 2 = NonEmptyInput.
pub(crate) fn classify_input_area_at(point: CellPoint) -> i32 {
    LAST_VIEW_SNAPSHOT.with(|last| {
        let Some(snapshot) = last.borrow().as_ref().cloned() else {
            return 0;
        };
        match snapshot.detect_input_box(point.row, point.column) {
            InputAreaHit::Outside => 0,
            InputAreaHit::EmptyInput => 1,
            InputAreaHit::NonEmptyInput { .. } => 2,
        }
    })
}

/// Selects the full content of an AI Agent / shell input box at `point`.
pub(crate) fn begin_input_box_selection(point: CellPoint) -> Result<bool> {
    let hit = LAST_VIEW_SNAPSHOT.with(|last| {
        last.borrow()
            .as_ref()
            .map(|snapshot| snapshot.detect_input_box(point.row, point.column))
    });
    let Some(InputAreaHit::NonEmptyInput {
        start_row,
        start_col,
        end_row,
        end_col,
    }) = hit
    else {
        return Ok(false);
    };
    let start = CellPoint {
        row: start_row,
        column: start_col,
    };
    let end = CellPoint {
        row: end_row,
        column: end_col,
    };
    VIEW_INTERACTION.with(|interaction| {
        interaction.borrow_mut().selection = Some(CellSelection {
            anchor_start: start,
            anchor_end: end,
            focus: end,
        });
    });
    redraw_last_view()?;
    Ok(true)
}

/// Ensures the shared SSHMUX pane matches mobile width on user interaction
/// (throttled to 200 ms). Because `wezmobile-mux::resize_active` checks actual
/// remote `pane.get_dimensions()`, this is a 0-RPC no-op when already synced.
pub(crate) fn ensure_mobile_size_synced() {
    if !MUX_READY.load(Ordering::SeqCst) {
        return;
    }
    let now = Instant::now();
    let should_run = LAST_INTERACTION_RESIZE.with(|cell| {
        match cell.get() {
            Some(prev) if now.duration_since(prev) < Duration::from_millis(200) => false,
            _ => {
                cell.set(Some(now));
                true
            }
        }
    });
    if should_run {
        let _ = resize_remote_pty_if_ready();
    }
}

/// Applies a terminal zoom percentage (cell scale). Returns null on success.

pub(crate) fn begin_cell_selection(point: CellPoint) -> Result<()> {
    let (word_start, word_end) = LAST_VIEW_SNAPSHOT.with(|last| {
        last.borrow()
            .as_ref()
            .map(|snapshot| snapshot.word_bounds(point.row, point.column))
            .ok_or_else(|| anyhow!("there is no rendered terminal snapshot"))
    })?;
    VIEW_INTERACTION.with(|interaction| {
        interaction.borrow_mut().selection = Some(CellSelection {
            anchor_start: CellPoint {
                row: point.row,
                column: word_start,
            },
            anchor_end: CellPoint {
                row: point.row,
                column: word_end,
            },
            focus: CellPoint {
                row: point.row,
                column: word_end,
            },
        });
    });
    redraw_last_view()
}

pub(crate) fn update_cell_selection(point: CellPoint) -> Result<()> {
    let updated = VIEW_INTERACTION.with(|interaction| {
        let mut interaction = interaction.borrow_mut();
        let Some(selection) = interaction.selection.as_mut() else {
            return false;
        };
        selection.focus = point;
        true
    });
    if updated {
        redraw_last_view()?;
    }
    Ok(())
}

pub(crate) fn select_all_visible_cells() -> Result<()> {
    let (columns, rows) = LAST_VIEW_SNAPSHOT.with(|last| {
        last.borrow()
            .as_ref()
            .map(|snapshot| (snapshot.columns, snapshot.rows))
            .ok_or_else(|| anyhow!("there is no rendered terminal snapshot"))
    })?;
    if columns == 0 || rows == 0 {
        bail!("terminal viewport is empty");
    }
    let start = CellPoint { row: 0, column: 0 };
    let end = CellPoint {
        row: rows - 1,
        column: columns - 1,
    };
    VIEW_INTERACTION.with(|interaction| {
        interaction.borrow_mut().selection = Some(CellSelection {
            anchor_start: start,
            anchor_end: end,
            focus: end,
        });
    });
    redraw_last_view()
}

pub(crate) fn selected_terminal_text() -> Option<String> {
    let selection = VIEW_INTERACTION.with(|interaction| interaction.borrow().selection)?;
    let (start, end) = selection.range();
    LAST_VIEW_SNAPSHOT.with(|last| {
        last.borrow().as_ref().map(|snapshot| {
            snapshot.selected_text_with_mode(
                start.row,
                start.column,
                end.row,
                end.column,
                CopyMode::Smart,
            )
        })
    })
}

pub(crate) fn selected_terminal_raw_text() -> Option<String> {
    let selection = VIEW_INTERACTION.with(|interaction| interaction.borrow().selection)?;
    let (start, end) = selection.range();
    LAST_VIEW_SNAPSHOT.with(|last| {
        last.borrow().as_ref().map(|snapshot| {
            snapshot.selected_text_with_mode(
                start.row,
                start.column,
                end.row,
                end.column,
                CopyMode::Raw,
            )
        })
    })
}

pub(crate) fn update_selection_handle(is_start: bool, point: CellPoint) -> Result<i32> {
    let result = VIEW_INTERACTION.with(|interaction| {
        let mut interaction = interaction.borrow_mut();
        let Some(selection) = interaction.selection.as_mut() else {
            return 0;
        };
        if selection.update_handle(is_start, point) {
            2
        } else {
            1
        }
    });
    if result > 0 {
        redraw_last_view()?;
    }
    Ok(result)
}

pub(crate) fn selection_bounds_px() -> Option<[f32; 6]> {
    let selection = VIEW_INTERACTION.with(|interaction| interaction.borrow().selection)?;
    let (start, end) = selection.range();
    let (cell_w, cell_h) = RENDERER.with(|slot| {
        slot.borrow().as_ref().map(|r| {
            let cs = cell_size(r.density_dpi);
            (cs[0].max(1.0), cs[1].max(1.0))
        })
    })?;
    let y_shift = LAST_IME_Y_SHIFT_PX.get();
    let start_x = start.column as f32 * cell_w;
    let start_top = start.row as f32 * cell_h - y_shift;
    let start_bottom = start_top + cell_h;
    let end_x = (end.column + 1) as f32 * cell_w;
    let end_top = end.row as f32 * cell_h - y_shift;
    let end_bottom = end_top + cell_h;
    Some([start_x, start_top, start_bottom, end_x, end_top, end_bottom])
}

pub(crate) fn detect_link_at_selection() -> Option<(usize, usize, usize, usize, String)> {
    let selection = VIEW_INTERACTION.with(|interaction| interaction.borrow().selection)?;
    let (start, _) = selection.range();
    LAST_VIEW_SNAPSHOT.with(|last| {
        last.borrow()
            .as_ref()
            .and_then(|snapshot| snapshot.detect_link_at(start.row, start.column))
    })
}

pub(crate) fn expand_selection_to_link() -> Result<bool> {
    let Some((sr, sc, er, ec, _)) = detect_link_at_selection() else {
        return Ok(false);
    };
    let start = CellPoint { row: sr, column: sc };
    let end = CellPoint { row: er, column: ec };
    VIEW_INTERACTION.with(|interaction| {
        interaction.borrow_mut().selection = Some(CellSelection {
            anchor_start: start,
            anchor_end: end,
            focus: end,
        });
    });
    redraw_last_view()?;
    Ok(true)
}

pub(crate) fn clear_cell_selection() -> Result<()> {
    let changed =
        VIEW_INTERACTION.with(|interaction| interaction.borrow_mut().selection.take().is_some());
    if changed {
        redraw_last_view()?;
    }
    Ok(())
}

pub(crate) fn resize_remote_pty_if_ready() -> Result<()> {
    let size = current_pty_size()?;
    {
        let mut slot = ssh_session_slot()
            .lock()
            .map_err(|_| anyhow!("SSH session lock is poisoned"))?;
        if let Some(session) = slot.as_mut().filter(|session| session.pty_is_ready()) {
            session.resize_pty(size)?;
            log::debug!("resized remote PTY to {}x{}", size.cols, size.rows);
        }
    }
    if MUX_READY.load(Ordering::SeqCst) {
        let mux_size = current_mux_size()?;
        let slot = mux_session_slot()
            .lock()
            .map_err(|_| anyhow!("SSHMUX session lock is poisoned"))?;
        if let Some(session) = slot.as_ref() {
            session.resize(mux_size)?;
            log::debug!(
                "resized remote mux pane to {}x{}",
                mux_size.cols,
                mux_size.rows
            );
        }
    }
    Ok(())
}

pub(crate) fn write_remote_pty(bytes: &[u8]) -> Result<bool> {
    if bytes.is_empty() {
        return Ok(false);
    }
    ensure_mobile_size_synced();
    {
        let mut slot = ssh_session_slot()
            .lock()
            .map_err(|_| anyhow!("SSH session lock is poisoned"))?;
        if let Some(session) = slot.as_mut().filter(|session| session.pty_is_ready()) {
            session.write_pty(bytes)?;
            return Ok(true);
        }
    }
    if MUX_READY.load(Ordering::SeqCst) {
        let slot = mux_session_slot()
            .lock()
            .map_err(|_| anyhow!("SSHMUX session lock is poisoned"))?;
        if let Some(session) = slot.as_ref() {
            session.write(bytes)?;
            return Ok(true);
        }
    }
    Ok(false)
}

pub(crate) fn send_remote_mouse_wheel(x: f32, y: f32, delta: isize) -> Result<bool> {
    if delta == 0 {
        return Ok(false);
    }
    ensure_mobile_size_synced();
    let point = clamped_point_from_surface_pixels(x, y)
        .ok_or_else(|| anyhow!("terminal surface has no addressable cells"))?;

    if MUX_READY.load(Ordering::SeqCst) {
        let slot = mux_session_slot()
            .lock()
            .map_err(|_| anyhow!("SSHMUX session lock is poisoned"))?;
        let session = slot
            .as_ref()
            .ok_or_else(|| anyhow!("there is no active SSHMUX session"))?;
        let sent = session.mouse_wheel(point.column, point.row, delta)?;
        drop(slot);
        if sent {
            reset_view_interaction();
            log::debug!(
                "sent SSHMUX mouse wheel delta={} cell={},{}",
                delta,
                point.column,
                point.row,
            );
        }
        return Ok(sent);
    }

    // Plain SSH scrolls local scrollback history cleanly when returning false.
    Ok(false)
}
