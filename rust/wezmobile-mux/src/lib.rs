//! Android-owned runtime around WezTerm's remote mux client.
//!
//! The runtime mirrors a remote `wezterm-mux-server`; it never starts a local
//! PTY or local mux daemon. All access to upstream's process-global `Mux` and
//! main-thread scheduler is serialized on one dedicated thread.

use anyhow::{anyhow, bail};
use codec::Resize as MuxResize;
use config::{SshBackend, SshDomain, SshMultiplexing};
use mux::domain::{Domain, DomainState};
use mux::pane::{Pane, PaneId};
use mux::renderable::RenderableDimensions;
use mux::Mux;
use promise::spawn::Runnable;
use serde::Serialize;
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::path::PathBuf;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::mpsc::{self, Receiver, RecvTimeoutError, Sender};
use std::sync::{Arc, Mutex, OnceLock};
use std::time::Duration;
use termwiz::surface::SEQ_ZERO;
use wezmobile_core::{snapshot_row_cells, CellStyleSnapshot, TerminalSnapshot};
use wezmobile_ssh::{AndroidSshConfig, SshEndpoint};
use wezterm_client::domain::{ClientDomain, ClientDomainConfig};
use wezterm_client::pane::ClientPane;
use wezterm_term::color::{ColorAttribute, ColorPalette, SrgbaTuple};
use wezterm_term::{
    CellAttributes, Intensity, KeyModifiers, MouseButton, MouseEvent, MouseEventKind, TerminalSize,
};

pub const WEZTERM_REVISION: &str = "d2f3f05b38f26a872f4b0bfbb3d2eaa7bdfc1b0b";
const COMMAND_TIMEOUT: Duration = Duration::from_secs(4);
static NEXT_GENERATION: AtomicU64 = AtomicU64::new(1);
static RUNTIME_SENDER: OnceLock<Sender<RuntimeMessage>> = OnceLock::new();

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
struct AndroidViewport {
    top: isize,
    live_top: isize,
    rows: usize,
    max_offset: usize,
}

fn android_viewport(
    dimensions: &RenderableDimensions,
    android_rows: usize,
    pinned_top: Option<isize>,
) -> AndroidViewport {
    let rows = android_rows.max(1);
    // Another client can resize the same remote mux window after Android has
    // sent its preferred size.  In that case render the bottom-most rows that
    // physically fit on Android, rather than clipping the remote viewport's
    // bottom (and therefore its prompt) below the Surface.
    let hidden_remote_rows = dimensions.viewport_rows.saturating_sub(rows);
    let live_top = dimensions
        .physical_top
        .saturating_add(isize::try_from(hidden_remote_rows).unwrap_or(isize::MAX));
    let max_offset =
        usize::try_from(live_top.saturating_sub(dimensions.scrollback_top)).unwrap_or(0);
    let oldest_top = live_top.saturating_sub(isize::try_from(max_offset).unwrap_or(isize::MAX));
    // While the user browses history the viewport is pinned to an absolute
    // physical row: newly arriving output appends below without shifting the
    // visible content. `None` keeps the live bottom alignment.
    let top = match pinned_top {
        Some(top) => top.clamp(oldest_top, live_top),
        None => live_top,
    };
    AndroidViewport {
        top,
        live_top,
        rows,
        max_offset,
    }
}

/// Pinned wire version, checked before attaching any pane.
pub const fn codec_version() -> usize {
    codec::CODEC_VERSION
}

#[derive(Debug, Clone)]
pub struct MuxEndpoint {
    ssh: AndroidSshConfig,
    remote_wezterm_path: String,
}

impl MuxEndpoint {
    pub fn new(
        host: impl Into<String>,
        user: impl Into<String>,
        port: u16,
        app_files_dir: impl Into<PathBuf>,
        identity_file: Option<PathBuf>,
        remote_wezterm_path: impl Into<String>,
    ) -> anyhow::Result<Self> {
        let endpoint = SshEndpoint::new(host, user, port)?;
        let mut ssh = AndroidSshConfig::new(endpoint, app_files_dir)?;
        if let Some(identity) = identity_file {
            ssh = ssh.with_identity_file(identity)?;
        }
        let remote_wezterm_path = remote_wezterm_path.into();
        if remote_wezterm_path.trim().is_empty()
            || !remote_wezterm_path.chars().all(|ch| {
                ch.is_ascii_alphanumeric()
                    || matches!(ch, '/' | '\\' | ':' | '.' | '_' | '-' | '+' | ' ')
            })
        {
            bail!("remote WezTerm path contains unsupported shell characters");
        }
        Ok(Self {
            ssh,
            remote_wezterm_path,
        })
    }

    fn to_domain(&self) -> anyhow::Result<SshDomain> {
        let ssh_option = self.ssh.to_config_map()?.into_iter().collect();
        Ok(SshDomain {
            name: "android-sshmux".to_string(),
            // Keep port in ssh_option. This avoids upstream's host:port
            // splitter misinterpreting a raw IPv6 address.
            remote_address: self.ssh.endpoint().host().to_string(),
            username: Some(self.ssh.endpoint().user().to_string()),
            no_agent_auth: true,
            remote_wezterm_path: Some(self.remote_wezterm_path.clone()),
            ssh_backend: Some(SshBackend::LibSsh),
            multiplexing: SshMultiplexing::WezTerm,
            ssh_option,
            ..SshDomain::default()
        })
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
pub struct MuxTabInfo {
    pub tab_id: usize,
    pub remote_tab_id: usize,
    pub pane_id: usize,
    pub title: String,
    pub active: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
pub struct MuxAuthPrompt {
    pub prompt: String,
    pub echo: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(tag = "type", rename_all = "snake_case")]
pub enum MuxEvent {
    Connecting,
    VerifyHost {
        message: String,
    },
    Authenticate {
        username: String,
        instructions: String,
        prompts: Vec<MuxAuthPrompt>,
    },
    Attached {
        tab_count: usize,
        codec_version: usize,
    },
    TabsChanged {
        tabs: Vec<MuxTabInfo>,
    },
    Detached,
    Error {
        message: String,
    },
}

struct MuxPromptBridge {
    event_tx: Sender<MuxEvent>,
    pending_event: Mutex<Option<MuxEvent>>,
    pending_host_verify: Mutex<Option<Sender<bool>>>,
    pending_auth: Mutex<Option<Sender<Vec<String>>>>,
}

impl MuxPromptBridge {
    fn new(event_tx: Sender<MuxEvent>) -> Self {
        Self {
            event_tx,
            pending_event: Mutex::new(None),
            pending_host_verify: Mutex::new(None),
            pending_auth: Mutex::new(None),
        }
    }

    fn pending_event(&self) -> Option<MuxEvent> {
        self.pending_event
            .lock()
            .ok()
            .and_then(|slot| slot.clone())
    }

    fn answer_host_verification(&self, trust: bool) -> anyhow::Result<()> {
        let sender = self
            .pending_host_verify
            .lock()
            .map_err(|_| anyhow!("host verify lock poisoned"))?
            .take()
            .ok_or_else(|| anyhow!("no pending SSH host verification challenge"))?;
        if let Ok(mut pending) = self.pending_event.lock() {
            if matches!(pending.as_ref(), Some(MuxEvent::VerifyHost { .. })) {
                *pending = None;
            }
        }
        sender
            .send(trust)
            .map_err(|_| anyhow!("host verification waiter already disconnected"))
    }

    fn answer_authentication(&self, answers: Vec<String>) -> anyhow::Result<()> {
        let sender = self
            .pending_auth
            .lock()
            .map_err(|_| anyhow!("auth lock poisoned"))?
            .take()
            .ok_or_else(|| anyhow!("no pending SSH authentication challenge"))?;
        if let Ok(mut pending) = self.pending_event.lock() {
            if matches!(pending.as_ref(), Some(MuxEvent::Authenticate { .. })) {
                *pending = None;
            }
        }
        sender
            .send(answers)
            .map_err(|_| anyhow!("authentication waiter already disconnected"))
    }

    fn cancel_pending(&self) {
        if let Ok(mut slot) = self.pending_host_verify.lock() {
            slot.take();
        }
        if let Ok(mut slot) = self.pending_auth.lock() {
            slot.take();
        }
        if let Ok(mut slot) = self.pending_event.lock() {
            slot.take();
        }
    }
}

impl wezterm_client::AndroidSshPromptHandler for MuxPromptBridge {
    fn verify_host(&self, message: String) -> anyhow::Result<bool> {
        let (tx, rx) = mpsc::channel();
        {
            let mut slot = self
                .pending_host_verify
                .lock()
                .map_err(|_| anyhow!("host verify lock poisoned"))?;
            *slot = Some(tx);
        }
        let event = MuxEvent::VerifyHost { message };
        if let Ok(mut pending) = self.pending_event.lock() {
            *pending = Some(event.clone());
        }
        let _ = self.event_tx.send(event);
        rx.recv()
            .map_err(|_| anyhow!("host verification cancelled"))
    }

    fn authenticate(
        &self,
        username: String,
        instructions: String,
        prompts: Vec<wezterm_client::AndroidSshAuthPrompt>,
    ) -> anyhow::Result<Vec<String>> {
        let (tx, rx) = mpsc::channel();
        {
            let mut slot = self
                .pending_auth
                .lock()
                .map_err(|_| anyhow!("auth lock poisoned"))?;
            *slot = Some(tx);
        }
        let mux_prompts = prompts
            .into_iter()
            .map(|p| MuxAuthPrompt {
                prompt: p.prompt,
                echo: p.echo,
            })
            .collect();
        let event = MuxEvent::Authenticate {
            username,
            instructions,
            prompts: mux_prompts,
        };
        if let Ok(mut pending) = self.pending_event.lock() {
            *pending = Some(event.clone());
        }
        let _ = self.event_tx.send(event);
        rx.recv().map_err(|_| anyhow!("authentication cancelled"))
    }
}

#[derive(Debug, Clone)]
pub struct MuxViewSnapshot {
    pub terminal: TerminalSnapshot,
    pub tabs: Vec<MuxTabInfo>,
}

enum RuntimeMessage {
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

enum RuntimeCommand {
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
    FetchViewportText(
        Option<isize>,
        Sender<Result<Option<String>, String>>,
    ),
}

struct RuntimeState {
    generation: u64,
    mux: Arc<Mux>,
    domain: Arc<ClientDomain>,
    active_pane_id: Option<PaneId>,
    preferred_remote_tab_id: Option<usize>,
    last_emitted_tabs: Option<Vec<MuxTabInfo>>,
    last_sent_resize: Option<(PaneId, TerminalSize)>,
    size: TerminalSize,
    event_tx: Sender<MuxEvent>,
    runtime_tx: Sender<RuntimeMessage>,
    pending_spawn_reply: Option<Sender<Result<(), String>>>,
}

/// JNI-facing handle. Dropping it detaches only the local client domain; the
/// remote panes survive and the persistent runtime thread stays alive so
/// same-process reconnects never deadlock on `promise::spawn::set_schedulers`.
pub struct AndroidMuxSession {
    generation: u64,
    runtime_tx: Sender<RuntimeMessage>,
    event_tx: Sender<MuxEvent>,
    events: Receiver<MuxEvent>,
    prompt_bridge: Arc<MuxPromptBridge>,
}

fn ensure_runtime_sender() -> anyhow::Result<Sender<RuntimeMessage>> {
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

impl AndroidMuxSession {
    pub fn start(
        endpoint: MuxEndpoint,
        size: TerminalSize,
        preferred_remote_tab_id: Option<usize>,
    ) -> anyhow::Result<Self> {
        let runtime_tx = ensure_runtime_sender()?;
        let generation = NEXT_GENERATION.fetch_add(1, Ordering::SeqCst);
        let (event_tx, event_rx) = mpsc::channel();
        let prompt_bridge = Arc::new(MuxPromptBridge::new(event_tx.clone()));
        wezterm_client::set_android_ssh_prompt_handler(Some(prompt_bridge.clone()));

        runtime_tx
            .send(RuntimeMessage::Connect {
                generation,
                endpoint,
                size,
                preferred_remote_tab_id,
                event_tx: event_tx.clone(),
            })
            .map_err(|_| anyhow!("SSHMUX persistent runtime thread stopped"))?;

        Ok(Self {
            generation,
            runtime_tx,
            event_tx,
            events: event_rx,
            prompt_bridge,
        })
    }

    pub fn try_next_event(&self) -> Option<MuxEvent> {
        self.events.try_recv().ok()
    }

    pub fn pending_event(&self) -> Option<MuxEvent> {
        self.prompt_bridge.pending_event()
    }

    pub fn answer_host_verification(&self, trust: bool) -> anyhow::Result<()> {
        self.prompt_bridge.answer_host_verification(trust)
    }

    pub fn answer_authentication(&self, answers: Vec<String>) -> anyhow::Result<()> {
        self.prompt_bridge.answer_authentication(answers)
    }

    /// Reports a transport failure discovered by the JNI-facing snapshot
    /// path. Upstream can move a ClientDomain out of Attached without emitting
    /// an Android wrapper event, so the UI must not infer health solely from
    /// the continued existence of this session handle.
    pub fn report_transport_failure(&self, message: String) {
        let _ = self.event_tx.send(MuxEvent::Error { message });
    }

    pub fn snapshot(&self) -> anyhow::Result<Option<MuxViewSnapshot>> {
        self.snapshot_with_viewport_top(None)
    }

    pub fn snapshot_with_viewport_top(
        &self,
        pinned_top: Option<isize>,
    ) -> anyhow::Result<Option<MuxViewSnapshot>> {
        let (tx, rx) = mpsc::channel();
        self.runtime_tx.send(RuntimeMessage::Command(
            self.generation,
            RuntimeCommand::Snapshot(pinned_top, tx),
        ))?;
        recv_result(rx, "snapshot")
    }

    /// Cloneable `Send + Sync` subset of the session: only the runtime
    /// command sender. Callers clone this under the session mutex and then
    /// wait for replies without holding that mutex, so the UI pump keeps
    /// making progress while an export RPC hydrates.
    pub fn command_handle(&self) -> AndroidMuxCommandHandle {
        AndroidMuxCommandHandle {
            generation: self.generation,
            runtime_tx: self.runtime_tx.clone(),
        }
    }

    pub fn write(&self, bytes: &[u8]) -> anyhow::Result<()> {
        let (tx, rx) = mpsc::channel();
        self.runtime_tx.send(RuntimeMessage::Command(
            self.generation,
            RuntimeCommand::Write(bytes.to_vec(), tx),
        ))?;
        recv_result(rx, "write")
    }

    /// Sends a terminal mouse-wheel event at the touched cell only when the
    /// remote pane wants mouse input or is in the alternate screen. Returns
    /// `Ok(true)` if the event was forwarded, or `Ok(false)` when the caller
    /// should scroll local scrollback history instead.
    pub fn mouse_wheel(&self, column: usize, row: usize, delta: isize) -> anyhow::Result<bool> {
        let (tx, rx) = mpsc::channel();
        self.runtime_tx.send(RuntimeMessage::Command(
            self.generation,
            RuntimeCommand::MouseWheel {
                column,
                row,
                delta,
                reply: tx,
            },
        ))?;
        recv_result(rx, "mouse wheel")
    }

    pub fn resize(&self, size: TerminalSize) -> anyhow::Result<()> {
        let (tx, rx) = mpsc::channel();
        self.runtime_tx.send(RuntimeMessage::Command(
            self.generation,
            RuntimeCommand::Resize(size, tx),
        ))?;
        recv_result(rx, "resize")
    }

    pub fn tabs(&self) -> anyhow::Result<Vec<MuxTabInfo>> {
        let (tx, rx) = mpsc::channel();
        self.runtime_tx.send(RuntimeMessage::Command(
            self.generation,
            RuntimeCommand::Tabs(tx),
        ))?;
        recv_result(rx, "list tabs")
    }

    pub fn activate_relative(&self, delta: isize) -> anyhow::Result<()> {
        let (tx, rx) = mpsc::channel();
        self.runtime_tx.send(RuntimeMessage::Command(
            self.generation,
            RuntimeCommand::ActivateRelative(delta, tx),
        ))?;
        recv_result(rx, "activate tab")
    }

    pub fn activate(&self, remote_tab_id: usize) -> anyhow::Result<()> {
        let (tx, rx) = mpsc::channel();
        self.runtime_tx.send(RuntimeMessage::Command(
            self.generation,
            RuntimeCommand::Activate(remote_tab_id, tx),
        ))?;
        recv_result(rx, "activate saved tab")
    }

    pub fn spawn_tab(&self) -> anyhow::Result<()> {
        let (tx, rx) = mpsc::channel();
        self.runtime_tx.send(RuntimeMessage::Command(
            self.generation,
            RuntimeCommand::SpawnTab(tx),
        ))?;
        recv_result(rx, "spawn tab")
    }

    /// Explicitly kills every pane in the selected remote tab. The Android UI
    /// must obtain user confirmation before calling this destructive action.
    pub fn close_active_tab(&self) -> anyhow::Result<()> {
        let (tx, rx) = mpsc::channel();
        self.runtime_tx.send(RuntimeMessage::Command(
            self.generation,
            RuntimeCommand::CloseActiveTab(tx),
        ))?;
        recv_result(rx, "close tab")
    }

    /// Safely detaches without sending KillPane RPCs for mirrored panes.
    pub fn detach(&self) -> anyhow::Result<()> {
        self.prompt_bridge.cancel_pending();
        let (tx, rx) = mpsc::channel();
        self.runtime_tx.send(RuntimeMessage::Command(
            self.generation,
            RuntimeCommand::Detach(tx),
        ))?;
        recv_result(rx, "detach")
    }
}

impl Drop for AndroidMuxSession {
    fn drop(&mut self) {
        self.prompt_bridge.cancel_pending();
        let (tx, rx) = mpsc::channel();
        let _ = self.runtime_tx.send(RuntimeMessage::Disconnect {
            generation: self.generation,
            reply: tx,
        });
        let _ = rx.recv_timeout(COMMAND_TIMEOUT);
    }
}

fn recv_result<T>(rx: Receiver<Result<T, String>>, operation: &str) -> anyhow::Result<T> {
    match rx.recv_timeout(COMMAND_TIMEOUT) {
        Ok(Ok(value)) => Ok(value),
        Ok(Err(error)) => Err(anyhow!(error)),
        Err(RecvTimeoutError::Timeout) => bail!("SSHMUX {operation} timed out"),
        Err(RecvTimeoutError::Disconnected) => bail!("SSHMUX runtime stopped during {operation}"),
    }
}

fn run_persistent_runtime(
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

fn schedule_attach(state: &RuntimeState) {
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
    fn finish_attach(&mut self, result: Result<(), String>) {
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

    fn finish_spawn(&mut self, result: Result<PaneId, String>) {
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

    fn handle_command(&mut self, command: RuntimeCommand) {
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
        }
    }

    fn ensure_attached(&self) -> anyhow::Result<()> {
        if self.domain.state() != DomainState::Attached {
            bail!("SSHMUX domain is not attached");
        }
        Ok(())
    }

    fn ensure_active_pane(&mut self) {
        let valid = self
            .active_pane_id
            .and_then(|id| self.mux.get_pane(id))
            .is_some_and(|pane| pane.domain_id() == self.domain.domain_id());
        if !valid {
            self.active_pane_id = self.tab_handles().first().map(|tab| tab.info.pane_id);
        }
    }

    fn active_pane(&self) -> Option<Arc<dyn Pane>> {
        self.active_pane_id
            .and_then(|pane_id| self.mux.get_pane(pane_id))
            .filter(|pane| pane.domain_id() == self.domain.domain_id())
    }

    fn focus_active_pane(&mut self) -> anyhow::Result<()> {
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

    fn resize_active(&mut self) -> anyhow::Result<()> {
        self.ensure_attached()?;
        self.ensure_active_pane();
        let Some(pane_id) = self.active_pane_id else {
            return Ok(());
        };
        if self.last_sent_resize == Some((pane_id, self.size)) {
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

    fn write(&mut self, bytes: &[u8]) -> anyhow::Result<()> {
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

    fn mouse_wheel(&mut self, column: usize, row: usize, delta: isize) -> anyhow::Result<bool> {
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

    fn activate_relative(&mut self, delta: isize) -> anyhow::Result<()> {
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

    fn activate(&mut self, remote_tab_id: usize) -> anyhow::Result<()> {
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

    fn spawn_tab(&mut self, reply: Sender<Result<(), String>>) {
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

    fn close_active_tab(&mut self) -> anyhow::Result<()> {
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

    fn snapshot(&mut self, pinned_top: Option<isize>) -> anyhow::Result<Option<MuxViewSnapshot>> {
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
    fn fetch_viewport_text_async(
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

    fn emit_tabs_changed(&mut self) {
        self.ensure_active_pane();
        let tabs: Vec<_> = self.tab_handles().into_iter().map(|tab| tab.info).collect();
        self.emit_tabs_changed_if_needed(&tabs);
    }

    fn emit_tabs_changed_if_needed(&mut self, tabs: &[MuxTabInfo]) {
        if !tabs_differ(self.last_emitted_tabs.as_deref(), tabs) {
            return;
        }
        self.last_emitted_tabs = Some(tabs.to_vec());
        let _ = self.event_tx.send(MuxEvent::TabsChanged {
            tabs: tabs.to_vec(),
        });
    }

    fn tab_handles(&self) -> Vec<TabHandle> {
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

struct TabHandle {
    info: MuxTabInfo,
}

fn tabs_differ(previous: Option<&[MuxTabInfo]>, current: &[MuxTabInfo]) -> bool {
    previous != Some(current)
}

fn snapshot_attributes(attrs: &CellAttributes, palette: &ColorPalette) -> CellStyleSnapshot {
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

fn color_to_rgba(color: SrgbaTuple) -> [u8; 4] {
    let (red, green, blue, alpha) = color.to_srgb_u8();
    [red, green, blue, alpha]
}

fn display_error(error: anyhow::Error) -> String {
    format!("{error:#}")
}

fn mouse_wheel_event(column: usize, row: usize, delta: isize) -> MouseEvent {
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

/// Cloneable, lock-free handle onto the mux runtime command queue.
#[derive(Clone)]
pub struct AndroidMuxCommandHandle {
    generation: u64,
    runtime_tx: Sender<RuntimeMessage>,
}

impl AndroidMuxCommandHandle {
    /// Queues one cross-scrollback text export and returns the reply
    /// channel. The runtime thread answers from the executor, so waiting on
    /// the receiver never blocks the runtime loop.
    pub fn begin_viewport_export(
        &self,
        pinned_top: Option<isize>,
    ) -> anyhow::Result<Receiver<Result<Option<String>, String>>> {
        let (tx, rx) = mpsc::channel();
        self.runtime_tx.send(RuntimeMessage::Command(
            self.generation,
            RuntimeCommand::FetchViewportText(pinned_top, tx),
        ))?;
        Ok(rx)
    }
}

/// Waits for a queued [`AndroidMuxCommandHandle::begin_viewport_export`]
/// reply. `timeout` is caller-chosen because a long scrollback export is a
/// deliberate user action and may legitimately exceed [`COMMAND_TIMEOUT`].
pub fn wait_viewport_export(
    rx: Receiver<Result<Option<String>, String>>,
    timeout: Duration,
) -> anyhow::Result<Option<String>> {
    match rx.recv_timeout(timeout) {
        Ok(Ok(value)) => Ok(value),
        Ok(Err(error)) => Err(anyhow!(error)),
        Err(RecvTimeoutError::Timeout) => bail!("viewport export timed out"),
        Err(RecvTimeoutError::Disconnected) => {
            bail!("SSHMUX runtime stopped during viewport export")
        }
    }
}
#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn pins_a_nonzero_mux_codec() {
        assert!(codec_version() > 0);
        assert_eq!(WEZTERM_REVISION.len(), 40);
    }

    #[test]
    fn endpoint_keeps_android_ssh_isolation_options() {
        let endpoint = MuxEndpoint::new(
            "host.example",
            "user",
            2222,
            "/data/user/0/example/files",
            Some(PathBuf::from(
                "/data/user/0/example/files/ssh/identities/debug",
            )),
            "/opt/wezterm/bin/wezterm",
        )
        .unwrap();
        let domain = endpoint.to_domain().unwrap();
        assert_eq!(domain.remote_address, "host.example");
        assert_eq!(domain.ssh_option["port"], "2222");
        assert_eq!(domain.ssh_option["wezterm_ssh_process_config"], "false");
        assert_eq!(domain.ssh_option["identitiesonly"], "yes");
        assert_eq!(
            domain.remote_wezterm_path.as_deref(),
            Some("/opt/wezterm/bin/wezterm")
        );
    }

    #[test]
    fn endpoint_accepts_windows_and_spaced_wezterm_paths() {
        for path in [
            r"C:\Users\Administrator\scoop\apps\wezterm\current\wezterm.exe",
            r"C:\Program Files\WezTerm\wezterm.exe",
            "wezterm",
        ] {
            assert!(
                MuxEndpoint::new(
                    "host.example",
                    "user",
                    22,
                    "/data/user/0/example/files",
                    None,
                    path,
                )
                .is_ok(),
                "valid Windows path rejected: {path:?}",
            );
        }
    }

    #[test]
    fn endpoint_rejects_shell_metacharacters_in_remote_program_path() {
        for path in [
            "/opt/wezterm;touch/tmp/injected",
            "/opt/wezterm $(id)",
            "'/opt/wezterm'",
            "",
        ] {
            assert!(
                MuxEndpoint::new(
                    "host.example",
                    "user",
                    22,
                    "/data/user/0/example/files",
                    None,
                    path,
                )
                .is_err(),
                "unsafe remote path unexpectedly accepted: {path:?}",
            );
        }
    }

    #[test]
    fn android_viewport_stays_bottom_aligned_when_another_client_is_taller() {
        let dimensions = RenderableDimensions {
            cols: 101,
            viewport_rows: 33,
            scrollback_rows: 120,
            physical_top: 68,
            scrollback_top: -20,
            ..RenderableDimensions::default()
        };

        let live = android_viewport(&dimensions, 17, None);
        assert_eq!(live.live_top, 84);
        assert_eq!(live.top, 84);
        assert_eq!(live.rows, 17);
        assert_eq!(live.max_offset, 104);

        let history = android_viewport(&dimensions, 17, Some(72));
        assert_eq!(history.live_top, 84);
        assert_eq!(history.top, 72);

        let clamped_old = android_viewport(&dimensions, 17, Some(isize::MIN));
        assert_eq!(clamped_old.top, dimensions.scrollback_top);

        let clamped_new = android_viewport(&dimensions, 17, Some(isize::MAX));
        assert_eq!(clamped_new.top, live.live_top);
    }

    #[test]
    fn reported_transport_failure_is_delivered_as_one_mux_event() {
        let generation = 1;
        let (runtime_tx, runtime_rx) = mpsc::channel();
        let (event_tx, event_rx) = mpsc::channel();
        let prompt_bridge = Arc::new(MuxPromptBridge::new(event_tx.clone()));
        let session = AndroidMuxSession {
            generation,
            runtime_tx,
            event_tx,
            events: event_rx,
            prompt_bridge,
        };

        session.report_transport_failure("domain is not attached".to_string());
        assert_eq!(
            session.try_next_event(),
            Some(MuxEvent::Error {
                message: "domain is not attached".to_string(),
            }),
        );
        assert_eq!(session.try_next_event(), None);

        drop(session);
        assert!(matches!(
            runtime_rx.try_recv(),
            Ok(RuntimeMessage::Disconnect { generation: 1, .. })
        ));
    }

    #[test]
    fn prompt_bridge_roundtrips_host_verify_and_auth() {
        use wezterm_client::{AndroidSshAuthPrompt, AndroidSshPromptHandler};

        let (event_tx, event_rx) = mpsc::channel();
        let bridge = Arc::new(MuxPromptBridge::new(event_tx));

        let b1 = bridge.clone();
        let t1 = std::thread::spawn(move || b1.verify_host("trust host?".to_string()).unwrap());
        assert_eq!(
            event_rx.recv().unwrap(),
            MuxEvent::VerifyHost {
                message: "trust host?".to_string()
            }
        );
        assert!(bridge.pending_event().is_some());
        bridge.answer_host_verification(true).unwrap();
        assert!(t1.join().unwrap());
        assert!(bridge.pending_event().is_none());

        let b2 = bridge.clone();
        let t2 = std::thread::spawn(move || {
            b2.authenticate(
                "alice".to_string(),
                "enter pw".to_string(),
                vec![AndroidSshAuthPrompt {
                    prompt: "Password: ".to_string(),
                    echo: false,
                }],
            )
            .unwrap()
        });
        assert_eq!(
            event_rx.recv().unwrap(),
            MuxEvent::Authenticate {
                username: "alice".to_string(),
                instructions: "enter pw".to_string(),
                prompts: vec![MuxAuthPrompt {
                    prompt: "Password: ".to_string(),
                    echo: false,
                }],
            }
        );
        bridge
            .answer_authentication(vec!["secret".to_string()])
            .unwrap();
        assert_eq!(t2.join().unwrap(), vec!["secret".to_string()]);
    }

    #[test]
    fn touch_scroll_delta_maps_to_terminal_wheel_direction() {
        assert_eq!(mouse_wheel_event(4, 7, 3).button, MouseButton::WheelDown(3),);
        assert_eq!(mouse_wheel_event(4, 7, -2).button, MouseButton::WheelUp(2),);
        let event = mouse_wheel_event(4, 7, 1);
        assert_eq!((event.x, event.y), (4, 7));
        assert_eq!(event.kind, MouseEventKind::Press);
    }

    #[test]
    fn tab_snapshot_detects_dynamic_title_changes_without_repeating_unchanged_state() {
        let original = vec![MuxTabInfo {
            tab_id: 1,
            remote_tab_id: 3,
            pane_id: 2,
            title: "shell".to_string(),
            active: true,
        }];
        assert!(tabs_differ(None, &original));
        assert!(!tabs_differ(Some(&original), &original));

        let renamed = vec![MuxTabInfo {
            title: "nvim · main.rs".to_string(),
            ..original[0].clone()
        }];
        assert!(tabs_differ(Some(&original), &renamed));
    }
}

