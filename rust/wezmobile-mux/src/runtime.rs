use crate::*;


pub(crate) enum RuntimeMessage {
    Run(Runnable),
    Connect {
        generation: u64,
        endpoint: MuxEndpoint,
        size: TerminalSize,
        preferred_remote_tab_id: Option<usize>,
        event_tx: Sender<MuxEvent>,
    },
    Disconnect {
        generation: u64,
        reply: Sender<()>,
    },
    AttachFinished(u64, Result<(), String>),
    SpawnFinished(u64, Result<PaneId, String>),
    Command(u64, RuntimeCommand),
}

pub(crate) enum RuntimeCommand {
    Snapshot(
        Option<isize>,
        Sender<Result<Option<MuxViewSnapshot>, String>>,
    ),
    Write(Vec<u8>, Sender<Result<(), String>>),
    MouseWheel {
        column: usize,
        row: usize,
        delta: isize,
        reply: Sender<Result<bool, String>>,
    },
    Resize(TerminalSize, Sender<Result<(), String>>),
    Tabs(Sender<Result<Vec<MuxTabInfo>, String>>),
    ActivateRelative(isize, Sender<Result<(), String>>),
    Activate(usize, Sender<Result<(), String>>),
    SpawnTab(Sender<Result<(), String>>),
    CloseActiveTab(Sender<Result<(), String>>),
    Detach(Sender<Result<(), String>>),
    Ping(Sender<Result<(), String>>),
    FetchViewportText(
        Option<isize>,
        Sender<Result<Option<String>, String>>,
    ),
}

pub(crate) struct RuntimeState {
    pub(crate) generation: u64,
    pub(crate) mux: Arc<Mux>,
    pub(crate) domain: Arc<ClientDomain>,
    pub(crate) active_pane_id: Option<PaneId>,
    pub(crate) preferred_remote_tab_id: Option<usize>,
    pub(crate) last_emitted_tabs: Option<Vec<MuxTabInfo>>,
    pub(crate) last_sent_resize: Option<(PaneId, TerminalSize)>,
    pub(crate) size: TerminalSize,
    pub(crate) event_tx: Sender<MuxEvent>,
    pub(crate) runtime_tx: Sender<RuntimeMessage>,
    pub(crate) pending_spawn_reply: Option<Sender<Result<(), String>>>,
}

/// JNI-facing handle. Dropping it detaches only the local client domain; the
/// remote panes survive and the persistent runtime thread stays alive so


pub(crate) fn ensure_runtime_sender() -> anyhow::Result<Sender<RuntimeMessage>> {
    if let Some(tx) = RUNTIME_SENDER.get() {
        return Ok(tx.clone());
    }
    let (runtime_tx, runtime_rx) = mpsc::channel();
    let thread_tx = runtime_tx.clone();
    std::thread::Builder::new()
        .name("wezmobile-mux".into())
        .spawn(move || run_persistent_runtime(thread_tx, runtime_rx))?;
    let _ = RUNTIME_SENDER.set(runtime_tx);
    Ok(RUNTIME_SENDER.get().expect("runtime sender initialized").clone())
}


pub(crate) fn recv_result<T>(rx: Receiver<Result<T, String>>, operation: &str) -> anyhow::Result<T> {
    match rx.recv_timeout(COMMAND_TIMEOUT) {
        Ok(Ok(value)) => Ok(value),
        Ok(Err(error)) => Err(anyhow!(error)),
        Err(RecvTimeoutError::Timeout) => bail!("SSHMUX {operation} timed out"),
        Err(RecvTimeoutError::Disconnected) => bail!("SSHMUX runtime stopped during {operation}"),
    }
}

pub(crate) fn run_persistent_runtime(
    runtime_tx: Sender<RuntimeMessage>,
    runtime_rx: Receiver<RuntimeMessage>,
) {
    log::info!("SSHMUX persistent runtime: configuring upstream main thread");
    config::designate_this_as_the_main_thread();

    log::info!("SSHMUX persistent runtime: installing promise schedulers once");
    let high_tx = runtime_tx.clone();
    let low_tx = runtime_tx.clone();
    promise::spawn::set_schedulers(
        Box::new(move |runnable| {
            let _ = high_tx.send(RuntimeMessage::Run(runnable));
        }),
        Box::new(move |runnable| {
            let _ = low_tx.send(RuntimeMessage::Run(runnable));
        }),
    );

    let mut current: Option<RuntimeState> = None;

    while let Ok(message) = runtime_rx.recv() {
        let outcome = catch_unwind(AssertUnwindSafe(|| match message {
            RuntimeMessage::Run(runnable) => {
                runnable.run();
            }
            RuntimeMessage::Connect {
                generation,
                endpoint,
                size,
                preferred_remote_tab_id,
                event_tx,
            } => {
                if let Some(old) = current.take() {
                    if old.domain.state() == DomainState::Attached {
                        let _ = old.domain.detach();
                    }
                    drop(old);
                }
                let _ = event_tx.send(MuxEvent::Connecting);
                let ssh_domain = match endpoint.to_domain() {
                    Ok(domain) => domain,
                    Err(error) => {
                        let _ = event_tx.send(MuxEvent::Error {
                            message: format!("{error:#}"),
                        });
                        return;
                    }
                };
                let mux = Arc::new(Mux::new(None));
                Mux::set_mux(&mux);
                let domain = Arc::new(ClientDomain::new(ClientDomainConfig::Ssh(ssh_domain)));
                let domain_trait: Arc<dyn Domain> = domain.clone();
                mux.add_domain(&domain_trait);

                let state = RuntimeState {
                    generation,
                    mux,
                    domain,
                    active_pane_id: None,
                    preferred_remote_tab_id,
                    last_emitted_tabs: None,
                    last_sent_resize: None,
                    size,
                    event_tx,
                    runtime_tx: runtime_tx.clone(),
                    pending_spawn_reply: None,
                };
                schedule_attach(&state);
                current = Some(state);
            }
            RuntimeMessage::Disconnect { generation, reply } => {
                if let Some(state) = current.as_ref() {
                    if state.generation == generation {
                        if state.domain.state() == DomainState::Attached {
                            let _ = state.domain.detach();
                        }
                        current.take();
                    }
                }
                let _ = reply.send(());
            }
            RuntimeMessage::AttachFinished(generation, result) => {
                if let Some(state) = current.as_mut() {
                    if state.generation == generation {
                        state.finish_attach(result);
                    }
                }
            }
            RuntimeMessage::SpawnFinished(generation, result) => {
                if let Some(state) = current.as_mut() {
                    if state.generation == generation {
                        state.finish_spawn(result);
                    }
                }
            }
            RuntimeMessage::Command(generation, command) => {
                if let Some(state) = current.as_mut() {
                    if state.generation == generation {
                        state.handle_command(command);
                    }
                }
            }
        }));
        if let Err(payload) = outcome {
            let detail = payload
                .downcast_ref::<&str>()
                .map(|value| (*value).to_string())
                .or_else(|| payload.downcast_ref::<String>().cloned())
                .unwrap_or_else(|| "unknown panic payload".to_string());
            let message = format!("SSHMUX runtime panicked: {detail}");
            log::error!("{message}");
            if let Some(state) = current.as_ref() {
                let _ = state.event_tx.send(MuxEvent::Error { message });
            }
        }
    }
}

pub(crate) fn schedule_attach(state: &RuntimeState) {
    let domain: Arc<dyn Domain> = state.domain.clone();
    let runtime_tx = state.runtime_tx.clone();
    let generation = state.generation;
    promise::spawn::spawn(async move {
        let result = domain
            .attach(None)
            .await
            .map_err(|error| format!("{error:#}"));
        let _ = runtime_tx.send(RuntimeMessage::AttachFinished(generation, result));
    })
    .detach();
}

impl RuntimeState {
    pub(crate) fn finish_attach(&mut self, result: Result<(), String>) {
        match result {
            Ok(()) => {
                if let Some(remote_tab_id) = self.preferred_remote_tab_id.take() {
                    if let Some(target) = self
                        .tab_handles()
                        .into_iter()
                        .find(|tab| tab.info.remote_tab_id == remote_tab_id)
                    {
                        self.active_pane_id = Some(target.info.pane_id);
                    }
                }
                self.ensure_active_pane();
                self.last_sent_resize = None;
                if let Some(pane) = self.active_pane() {
                    let _ = pane.resize(self.size);
                    self.last_sent_resize = Some((pane.pane_id(), self.size));
                    pane.advise_focus();
                }
                let tabs: Vec<_> = self.tab_handles().into_iter().map(|tab| tab.info).collect();
                let _ = self.event_tx.send(MuxEvent::Attached {
                    tab_count: tabs.len(),
                    codec_version: codec_version(),
                });
                self.emit_tabs_changed_if_needed(&tabs);
            }
            Err(message) => {
                let _ = self.event_tx.send(MuxEvent::Error { message });
            }
        }
    }

    pub(crate) fn finish_spawn(&mut self, result: Result<PaneId, String>) {
        let response = match result {
            Ok(pane_id) => {
                self.active_pane_id = Some(pane_id);
                if let Err(error) = self.focus_active_pane() {
                    Err(format!("{error:#}"))
                } else {
                    self.emit_tabs_changed();
                    Ok(())
                }
            }
            Err(error) => Err(error),
        };
        if let Some(reply) = self.pending_spawn_reply.take() {
            let _ = reply.send(response);
        }
    }

    pub(crate) fn handle_command(&mut self, command: RuntimeCommand) {
        match command {
            RuntimeCommand::Snapshot(pinned_top, reply) => {
                let result = self.snapshot(pinned_top).map_err(display_error);
                let _ = reply.send(result);
            }
            RuntimeCommand::FetchViewportText(pinned_top, reply) => {
                self.fetch_viewport_text_async(pinned_top, reply);
            }
            RuntimeCommand::Write(bytes, reply) => {
                let result = self.write(&bytes).map_err(display_error);
                let _ = reply.send(result);
            }
            RuntimeCommand::MouseWheel {
                column,
                row,
                delta,
                reply,
            } => {
                let result = self.mouse_wheel(column, row, delta).map_err(display_error);
                let _ = reply.send(result);
            }
            RuntimeCommand::Resize(size, reply) => {
                self.size = size;
                let result = self.resize_active().map_err(display_error);
                let _ = reply.send(result);
            }
            RuntimeCommand::Tabs(reply) => {
                self.ensure_active_pane();
                let tabs = self.tab_handles().into_iter().map(|tab| tab.info).collect();
                let _ = reply.send(Ok(tabs));
            }
            RuntimeCommand::ActivateRelative(delta, reply) => {
                let result = self.activate_relative(delta).map_err(display_error);
                let _ = reply.send(result);
            }
            RuntimeCommand::Activate(remote_tab_id, reply) => {
                let result = self.activate(remote_tab_id).map_err(display_error);
                let _ = reply.send(result);
            }
            RuntimeCommand::SpawnTab(reply) => self.spawn_tab(reply),
            RuntimeCommand::CloseActiveTab(reply) => {
                let result = self.close_active_tab().map_err(display_error);
                let _ = reply.send(result);
            }
            RuntimeCommand::Detach(reply) => {
                let result = self.domain.detach().map_err(display_error);
                if result.is_ok() {
                    self.active_pane_id = None;
                    self.last_sent_resize = None;
                    let _ = self.event_tx.send(MuxEvent::Detached);
                }
                let _ = reply.send(result);
            }
            RuntimeCommand::Ping(reply) => {
                if let Err(error) = self.ensure_attached() {
                    let _ = reply.send(Err(display_error(error)));
                    return;
                }
                let client =
                    match ClientDomain::get_client_inner_for_domain(self.domain.domain_id()) {
                        Ok(client) => client,
                        Err(error) => {
                            let _ = reply.send(Err(display_error(error)));
                            return;
                        }
                    };
                promise::spawn::spawn(async move {
                    let outcome = client
                        .client
                        .ping()
                        .await
                        .map(|_| ())
                        .map_err(|error| format!("{error:#}"));
                    let _ = reply.send(outcome);
                })
                .detach();
            }
        }
    }

    pub(crate) fn ensure_attached(&self) -> anyhow::Result<()> {
        if self.domain.state() != DomainState::Attached {
            bail!("SSHMUX domain is not attached");
        }
        Ok(())
    }

    pub(crate) fn ensure_active_pane(&mut self) {
        let valid = self
            .active_pane_id
            .and_then(|id| self.mux.get_pane(id))
            .is_some_and(|pane| pane.domain_id() == self.domain.domain_id());
        if !valid {
            self.active_pane_id = self.tab_handles().first().map(|tab| tab.info.pane_id);
        }
    }

    pub(crate) fn active_pane(&self) -> Option<Arc<dyn Pane>> {
        self.active_pane_id
            .and_then(|pane_id| self.mux.get_pane(pane_id))
            .filter(|pane| pane.domain_id() == self.domain.domain_id())
    }

    pub(crate) fn focus_active_pane(&mut self) -> anyhow::Result<()> {
        let pane = self
            .active_pane()
            .ok_or_else(|| anyhow!("no active remote pane"))?;
        self.mux.focus_pane_and_containing_tab(pane.pane_id())?;
        // A newly spawned ClientPane caches the requested size locally, while
        // the server may have inherited the old active tab's size. Its local
        // resize can therefore be a no-op; send the authoritative RPC too.
        self.resize_active()?;
        pane.advise_focus();
        Ok(())
    }

    pub(crate) fn resize_active(&mut self) -> anyhow::Result<()> {
        self.ensure_attached()?;
        self.ensure_active_pane();
        let Some(pane_id) = self.active_pane_id else {
            return Ok(());
        };
        let remote_matches = self.active_pane().is_some_and(|pane| {
            let dims = pane.get_dimensions();
            dims.cols == self.size.cols && dims.viewport_rows == self.size.rows
        });
        if self.last_sent_resize == Some((pane_id, self.size)) && remote_matches {
            return Ok(());
        }
        self.last_sent_resize = Some((pane_id, self.size));
        let (_, _, tab_id) = self
            .mux
            .resolve_pane_id(pane_id)
            .ok_or_else(|| anyhow!("active pane no longer belongs to a tab"))?;
        self.mux
            .get_tab(tab_id)
            .ok_or_else(|| anyhow!("active tab disappeared"))?
            .resize(self.size);

        // ClientPane::resize deliberately sends its RPC from a detached
        // promise.  During Android attachment the initial full-height resize
        // and the keyboard-induced resize can therefore overlap.  If the
        // earlier RPC completes last, the server is left taller than the
        // visible Surface even though the local Tab already caches the right
        // size, so repeating Tab::resize becomes a no-op.  Queue an explicit
        // RPC after the normal local-tree update to make the latest Android
        // Surface size authoritative.
        let pane = self
            .active_pane()
            .ok_or_else(|| anyhow!("active pane disappeared during resize"))?;
        let client_pane = pane
            .downcast_ref::<ClientPane>()
            .ok_or_else(|| anyhow!("active SSHMUX pane is not a ClientPane"))?;
        let request = MuxResize {
            containing_tab_id: client_pane.remote_tab_id,
            pane_id: client_pane.remote_pane_id,
            size: self.size,
        };
        let client = ClientDomain::get_client_inner_for_domain(self.domain.domain_id())?;
        promise::spawn::spawn(async move {
            if let Err(error) = client.client.resize(request).await {
                log::warn!("explicit Android SSHMUX resize failed: {error:#}");
            }
        })
        .detach();
        Ok(())
    }

    pub(crate) fn write(&mut self, bytes: &[u8]) -> anyhow::Result<()> {
        self.ensure_attached()?;
        self.ensure_active_pane();
        let pane = self
            .active_pane()
            .ok_or_else(|| anyhow!("no active remote pane"))?;
        let mut writer = pane.writer();
        writer.write_all(bytes)?;
        writer.flush()?;
        Ok(())
    }

    pub(crate) fn mouse_wheel(&mut self, column: usize, row: usize, delta: isize) -> anyhow::Result<bool> {
        self.ensure_attached()?;
        if delta == 0 {
            return Ok(false);
        }
        self.ensure_active_pane();
        let pane = self
            .active_pane()
            .ok_or_else(|| anyhow!("no active remote pane"))?;
        if !pane.is_mouse_grabbed() && !pane.is_alt_screen_active() {
            return Ok(false);
        }
        pane.mouse_event(mouse_wheel_event(column, row, delta))?;
        Ok(true)
    }

    pub(crate) fn activate_relative(&mut self, delta: isize) -> anyhow::Result<()> {
        self.ensure_attached()?;
        self.ensure_active_pane();
        let tabs = self.tab_handles();
        if tabs.is_empty() {
            bail!("remote mux has no tabs");
        }
        let current = tabs
            .iter()
            .position(|tab| Some(tab.info.pane_id) == self.active_pane_id)
            .unwrap_or(0);
        let next = (current as isize + delta).rem_euclid(tabs.len() as isize) as usize;
        self.active_pane_id = Some(tabs[next].info.pane_id);
        self.focus_active_pane()?;
        self.emit_tabs_changed();
        Ok(())
    }

    pub(crate) fn activate(&mut self, remote_tab_id: usize) -> anyhow::Result<()> {
        self.ensure_attached()?;
        let target = self
            .tab_handles()
            .into_iter()
            .find(|tab| tab.info.remote_tab_id == remote_tab_id)
            .ok_or_else(|| anyhow!("saved remote tab {remote_tab_id} is no longer available"))?;
        if self.active_pane_id == Some(target.info.pane_id) {
            return Ok(());
        }
        self.active_pane_id = Some(target.info.pane_id);
        self.focus_active_pane()?;
        self.emit_tabs_changed();
        Ok(())
    }

    pub(crate) fn spawn_tab(&mut self, reply: Sender<Result<(), String>>) {
        if let Err(error) = self.ensure_attached() {
            let _ = reply.send(Err(display_error(error)));
            return;
        }
        if self.pending_spawn_reply.is_some() {
            let _ = reply.send(Err("a remote tab spawn is already in progress".into()));
            return;
        }

        let window_id = self
            .active_pane_id
            .and_then(|pane_id| self.mux.resolve_pane_id(pane_id))
            .map(|(_, window_id, _)| window_id)
            .unwrap_or_else(|| {
                let window = self.mux.new_empty_window(Some("default".into()), None);
                *window
            });
        let domain: Arc<dyn Domain> = self.domain.clone();
        let size = self.size;
        let runtime_tx = self.runtime_tx.clone();
        let generation = self.generation;
        self.pending_spawn_reply = Some(reply);
        promise::spawn::spawn(async move {
            let result = domain
                .spawn(size, None, None, window_id)
                .await
                .and_then(|tab| {
                    tab.get_active_pane()
                        .map(|pane| pane.pane_id())
                        .ok_or_else(|| anyhow!("new remote tab has no pane"))
                })
                .map_err(|error| format!("{error:#}"));
            let _ = runtime_tx.send(RuntimeMessage::SpawnFinished(generation, result));
        })
        .detach();
    }

    pub(crate) fn close_active_tab(&mut self) -> anyhow::Result<()> {
        self.ensure_attached()?;
        self.ensure_active_pane();
        let pane_id = self
            .active_pane_id
            .ok_or_else(|| anyhow!("no active remote pane"))?;
        let (_, _, tab_id) = self
            .mux
            .resolve_pane_id(pane_id)
            .ok_or_else(|| anyhow!("active pane no longer belongs to a tab"))?;
        self.mux
            .remove_tab(tab_id)
            .ok_or_else(|| anyhow!("active tab already disappeared"))?;
        self.active_pane_id = None;
        self.ensure_active_pane();
        if self.active_pane_id.is_some() {
            self.focus_active_pane()?;
        }
        self.emit_tabs_changed();
        Ok(())
    }

    pub(crate) fn snapshot(&mut self, pinned_top: Option<isize>) -> anyhow::Result<Option<MuxViewSnapshot>> {
        self.ensure_attached()?;
        self.ensure_active_pane();
        let Some(pane) = self.active_pane() else {
            return Ok(None);
        };
        let dimensions = pane.get_dimensions();
        let viewport = android_viewport(&dimensions, self.size.rows, pinned_top);
        let range = viewport.top..viewport.top + viewport.rows as isize;
        // This call drives ClientRenderable's adaptive remote poll.
        let _ = pane.get_changed_since(range.clone(), SEQ_ZERO);
        let (first_row, mut lines) = pane.get_lines(range);
        let viewport_offset = usize::try_from(viewport.live_top.saturating_sub(viewport.top))
            .unwrap_or(0)
            .min(viewport.max_offset);
        let cursor = pane.get_cursor_position();
        let palette = pane.palette();
        let default_style = snapshot_attributes(&CellAttributes::blank(), &palette);
        let columns = self.size.cols.max(1);
        let mut cells = Vec::new();
        let mut wrapped_rows: Vec<bool> = lines
            .iter()
            .map(|line| line.last_cell_was_wrapped())
            .collect();
        wrapped_rows.resize(viewport.rows, false);
        for (row, line) in lines.iter_mut().enumerate() {
            snapshot_row_cells(line, row, columns, &palette, default_style, &mut cells);
        }
        let cursor_row = if cursor.y >= first_row && cursor.y < first_row + viewport.rows as isize {
            usize::try_from(cursor.y - first_row).unwrap_or(viewport.rows)
        } else {
            viewport.rows
        };
        // ClientRenderable updates its pane title as part of the adaptive
        // remote poll driven above. Compare the accompanying tab metadata on
        // every rendered snapshot so OSC title changes reach Android without
        // flooding the UI with unchanged 100 ms poll results.
        let tabs: Vec<_> = self.tab_handles().into_iter().map(|tab| tab.info).collect();
        self.emit_tabs_changed_if_needed(&tabs);
        Ok(Some(MuxViewSnapshot {
            terminal: TerminalSnapshot {
                columns,
                rows: viewport.rows,
                cursor_column: cursor.x.min(columns.saturating_sub(1)),
                cursor_row,
                cells,
                viewport_offset,
                max_viewport_offset: viewport.max_offset,
                viewport_top: viewport.top,
                wrapped_rows,
            },
            tabs,
        }))
    }

    /// Validates the export request on the runtime thread, then performs the
    /// direct client `GetLines` RPC on the executor so the runtime loop can
    /// keep draining commands while rows hydrate. The original command reply
    /// is delivered from the async closure.
    pub(crate) fn fetch_viewport_text_async(
        &mut self,
        pinned_top: Option<isize>,
        reply: Sender<Result<Option<String>, String>>,
    ) {
        let failure = |message: String| {
            let _ = reply.send(Err(message));
        };
        if let Err(error) = self.ensure_attached() {
            failure(format!("{error:#}"));
            return;
        }
        self.ensure_active_pane();
        let Some(pane) = self.active_pane() else {
            failure("no active remote pane".into());
            return;
        };
        let Some(client_pane) = pane.downcast_ref::<ClientPane>() else {
            failure("active SSHMUX pane is not a ClientPane".into());
            return;
        };
        let dimensions = pane.get_dimensions();
        let rows = self.size.rows.max(1);
        let viewport = android_viewport(&dimensions, rows, pinned_top);
        let live_cursor = pane.get_cursor_position();
        let cursor_phys_row = live_cursor
            .y
            .max(dimensions.scrollback_top)
            .min(viewport.live_top.saturating_add(rows as isize));
        let end = cursor_phys_row.max(viewport.top);
        if end < viewport.top {
            failure("viewport export range is empty".into());
            return;
        }
        let Ok(inner) = ClientDomain::get_client_inner_for_domain(self.domain.domain_id()) else {
            failure("SSHMUX domain has no assigned client".into());
            return;
        };
        let remote_pane_id = client_pane.remote_pane_id;
        let columns = self.size.cols.max(1);
        let cursor_column = live_cursor.x.min(columns);
        let range = viewport.top..end.saturating_add(1);
        promise::spawn::spawn(async move {
            let outcome = async {
                let response = inner
                    .client
                    .get_lines(codec::GetLines {
                        pane_id: remote_pane_id,
                        lines: vec![range],
                    })
                    .await?;
                let (lines, _images) = response.lines.extract_data();
                let mut result = String::new();
                for (index, (_, line)) in lines.iter().enumerate() {
                    if index + 1 == lines.len() {
                        let mut row_text = String::new();
                        let mut last_start: Option<usize> = None;
                        for cell in line.visible_cells() {
                            let start_column = cell.cell_index();
                            if start_column >= cursor_column {
                                break;
                            }
                            if last_start == Some(start_column) {
                                continue;
                            }
                            row_text.push_str(cell.str());
                            last_start = Some(start_column);
                        }
                        result.push_str(row_text.trim_end_matches(' '));
                    } else {
                        result.push_str(line.as_str().trim_end_matches(' '));
                        if !line.last_cell_was_wrapped() {
                            result.push('\n');
                        }
                    }
                }
                Ok(Some(result))
            };
            let _ = reply.send(outcome.await.map_err(|error: anyhow::Error| format!("{error:#}")));
        })
        .detach();
    }

    pub(crate) fn emit_tabs_changed(&mut self) {
        self.ensure_active_pane();
        let tabs: Vec<_> = self.tab_handles().into_iter().map(|tab| tab.info).collect();
        self.emit_tabs_changed_if_needed(&tabs);
    }

    pub(crate) fn emit_tabs_changed_if_needed(&mut self, tabs: &[MuxTabInfo]) {
        if !tabs_differ(self.last_emitted_tabs.as_deref(), tabs) {
            return;
        }
        self.last_emitted_tabs = Some(tabs.to_vec());
        let _ = self.event_tx.send(MuxEvent::TabsChanged {
            tabs: tabs.to_vec(),
        });
    }

    pub(crate) fn tab_handles(&self) -> Vec<TabHandle> {
        let mut window_ids = self.mux.iter_windows();
        window_ids.sort_unstable();
        let mut result = Vec::new();
        for window_id in window_ids {
            let Some(window) = self.mux.get_window(window_id) else {
                continue;
            };
            for tab in window.iter_tabs() {
                let pane = tab
                    .get_active_pane()
                    .filter(|pane| pane.domain_id() == self.domain.domain_id())
                    .or_else(|| {
                        tab.iter_panes_ignoring_zoom()
                            .into_iter()
                            .map(|positioned| positioned.pane)
                            .find(|pane| pane.domain_id() == self.domain.domain_id())
                    });
                let Some(pane) = pane else {
                    continue;
                };
                let Some(client_pane) = pane.downcast_ref::<ClientPane>() else {
                    continue;
                };
                let title = match tab.get_title() {
                    title if !title.is_empty() => title,
                    _ => pane.get_title(),
                };
                result.push(TabHandle {
                    info: MuxTabInfo {
                        tab_id: tab.tab_id(),
                        remote_tab_id: client_pane.remote_tab_id,
                        pane_id: pane.pane_id(),
                        title,
                        active: self.active_pane_id == Some(pane.pane_id()),
                    },
                });
            }
        }
        result
    }
}

pub(crate) struct TabHandle {
    pub(crate) info: MuxTabInfo,
}

pub(crate) fn tabs_differ(previous: Option<&[MuxTabInfo]>, current: &[MuxTabInfo]) -> bool {
    previous != Some(current)
}

pub(crate) fn snapshot_attributes(attrs: &CellAttributes, palette: &ColorPalette) -> CellStyleSnapshot {
    let mut foreground = attrs.foreground();
    let mut background = attrs.background();
    if attrs.intensity() == Intensity::Bold {
        if let ColorAttribute::PaletteIndex(index) = foreground {
            if index < 8 {
                foreground = ColorAttribute::PaletteIndex(index + 8);
            }
        }
    }
    if attrs.reverse() {
        std::mem::swap(&mut foreground, &mut background);
    }
    CellStyleSnapshot {
        foreground_rgba: color_to_rgba(palette.resolve_fg(foreground)),
        background_rgba: color_to_rgba(palette.resolve_bg(background)),
        intensity: attrs.intensity() as u8,
        underline: attrs.underline() as u8,
        italic: attrs.italic(),
        strikethrough: attrs.strikethrough(),
        invisible: attrs.invisible(),
    }
}

pub(crate) fn color_to_rgba(color: SrgbaTuple) -> [u8; 4] {
    let (red, green, blue, alpha) = color.to_srgb_u8();
    [red, green, blue, alpha]
}

pub(crate) fn display_error(error: anyhow::Error) -> String {
    format!("{error:#}")
}

pub(crate) fn mouse_wheel_event(column: usize, row: usize, delta: isize) -> MouseEvent {
    MouseEvent {
        kind: MouseEventKind::Press,
        x: column,
        y: i64::try_from(row).unwrap_or(i64::MAX),
        x_pixel_offset: 0,
        y_pixel_offset: 0,
        button: if delta > 0 {
            MouseButton::WheelDown(delta.unsigned_abs())
        } else {
            MouseButton::WheelUp(delta.unsigned_abs())
        },
        modifiers: KeyModifiers::default(),
    }
}

