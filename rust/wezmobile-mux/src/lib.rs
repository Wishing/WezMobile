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
pub use wezmobile_ssh::{
    JumpHostConfig, ProxyConfig, ProxyKind, TransportConfig, MAX_JUMP_HOPS,
    TRANSPORT_CONFIG_OPTION_KEY,
};
use wezmobile_ssh::{MobileSshConfig, SshEndpoint};
use wezterm_client::domain::{ClientDomain, ClientDomainConfig};
use wezterm_client::pane::ClientPane;
use wezterm_term::color::{ColorAttribute, ColorPalette, SrgbaTuple};
use wezterm_term::{
    CellAttributes, Intensity, KeyModifiers, MouseButton, MouseEvent, MouseEventKind, TerminalSize,
};

pub const WEZTERM_REVISION: &str = "d2f3f05b38f26a872f4b0bfbb3d2eaa7bdfc1b0b";
pub(crate) const COMMAND_TIMEOUT: Duration = Duration::from_secs(4);
static NEXT_GENERATION: AtomicU64 = AtomicU64::new(1);
static RUNTIME_SENDER: OnceLock<Sender<RuntimeMessage>> = OnceLock::new();


mod endpoint;
mod prompt;
mod runtime;

pub use endpoint::{
    MobileViewport, MuxAuthPrompt, MuxEndpoint, MuxEvent, MuxTabInfo, MuxViewSnapshot,
    mobile_viewport, codec_version,
};
pub(crate) use prompt::*;
pub(crate) use runtime::*;

/// same-process reconnects never deadlock on `promise::spawn::set_schedulers`.
pub struct MobileMuxSession {
    generation: u64,
    runtime_tx: Sender<RuntimeMessage>,
    event_tx: Sender<MuxEvent>,
    events: Receiver<MuxEvent>,
    prompt_bridge: Arc<MuxPromptBridge>,
}


impl MobileMuxSession {
    pub fn start(
        endpoint: MuxEndpoint,
        size: TerminalSize,
        preferred_remote_tab_id: Option<usize>,
    ) -> anyhow::Result<Self> {
        let runtime_tx = ensure_runtime_sender()?;
        let generation = NEXT_GENERATION.fetch_add(1, Ordering::SeqCst);
        let (event_tx, event_rx) = mpsc::channel();
        let prompt_bridge = Arc::new(MuxPromptBridge::new(event_tx.clone()));
        wezterm_client::set_mobile_ssh_prompt_handler(Some(prompt_bridge.clone()));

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
    pub fn command_handle(&self) -> MobileMuxCommandHandle {
        MobileMuxCommandHandle {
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

    /// Sends a lightweight SSHMUX Ping RPC to verify the remote session is alive.
    pub fn ping(&self) -> anyhow::Result<()> {
        let (tx, rx) = mpsc::channel();
        self.runtime_tx.send(RuntimeMessage::Command(
            self.generation,
            RuntimeCommand::Ping(tx),
        ))?;
        match rx.recv_timeout(Duration::from_secs(4)) {
            Ok(Ok(())) => Ok(()),
            Ok(Err(error)) => Err(anyhow!(error)),
            Err(RecvTimeoutError::Timeout) => bail!("SSHMUX ping timed out"),
            Err(RecvTimeoutError::Disconnected) => bail!("SSHMUX runtime stopped during ping"),
        }
    }
}

impl Drop for MobileMuxSession {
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

/// Cloneable, lock-free handle onto the mux runtime command queue.
#[derive(Clone)]
pub struct MobileMuxCommandHandle {
    generation: u64,
    runtime_tx: Sender<RuntimeMessage>,
}

impl MobileMuxCommandHandle {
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

/// Waits for a queued [`MobileMuxCommandHandle::begin_viewport_export`]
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
        let app_dir = if cfg!(windows) {
            r"C:\wezmobile_test\files"
        } else {
            "/data/user/0/example/files"
        };
        let identity = PathBuf::from(app_dir)
            .join("ssh")
            .join("identities")
            .join("debug");
        let endpoint = MuxEndpoint::new(
            "host.example",
            "user",
            2222,
            app_dir,
            Some(identity),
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
    fn endpoint_with_transport_serializes_option_into_domain() {
        let app_dir = if cfg!(windows) {
            r"C:\wezmobile_test\files"
        } else {
            "/data/user/0/example/files"
        };
        let transport = TransportConfig {
            proxy: Some(ProxyConfig {
                kind: ProxyKind::Socks5,
                host: "127.0.0.1".into(),
                port: 7890,
                username: None,
                password: None,
            }),
            jump_hosts: vec![JumpHostConfig {
                label: Some("bastion".into()),
                host: "bastion.example".into(),
                user: "ops".into(),
                port: 22,
                identity_file: None,
            }],
        };
        let endpoint = MuxEndpoint::new(
            "target.internal",
            "dev",
            22,
            app_dir,
            None,
            "wezterm",
        )
        .unwrap()
        .with_transport(transport.clone())
        .unwrap();
        let domain = endpoint.to_domain().unwrap();
        let decoded =
            TransportConfig::from_json(&domain.ssh_option[TRANSPORT_CONFIG_OPTION_KEY]).unwrap();
        assert_eq!(decoded, transport);
    }

    #[test]
    fn endpoint_accepts_windows_and_spaced_wezterm_paths() {
        let app_dir = if cfg!(windows) {
            r"C:\wezmobile_test\files"
        } else {
            "/data/user/0/example/files"
        };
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
                    app_dir,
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
    fn mobile_viewport_stays_bottom_aligned_when_another_client_is_taller() {
        let dimensions = RenderableDimensions {
            cols: 101,
            viewport_rows: 33,
            scrollback_rows: 120,
            physical_top: 68,
            scrollback_top: -20,
            ..RenderableDimensions::default()
        };

        let live = mobile_viewport(&dimensions, 17, None);
        assert_eq!(live.live_top, 84);
        assert_eq!(live.top, 84);
        assert_eq!(live.rows, 17);
        assert_eq!(live.max_offset, 104);

        let history = mobile_viewport(&dimensions, 17, Some(72));
        assert_eq!(history.live_top, 84);
        assert_eq!(history.top, 72);

        let clamped_old = mobile_viewport(&dimensions, 17, Some(isize::MIN));
        assert_eq!(clamped_old.top, dimensions.scrollback_top);

        let clamped_new = mobile_viewport(&dimensions, 17, Some(isize::MAX));
        assert_eq!(clamped_new.top, live.live_top);
    }

    #[test]
    fn reported_transport_failure_is_delivered_as_one_mux_event() {
        let generation = 1;
        let (runtime_tx, runtime_rx) = mpsc::channel();
        let (event_tx, event_rx) = mpsc::channel();
        let prompt_bridge = Arc::new(MuxPromptBridge::new(event_tx.clone()));
        let session = MobileMuxSession {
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
        use wezterm_client::{MobileSshAuthPrompt, MobileSshPromptHandler};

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
                vec![MobileSshAuthPrompt {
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


