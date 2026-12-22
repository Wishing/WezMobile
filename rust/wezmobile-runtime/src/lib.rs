#![deny(unsafe_op_in_unsafe_fn)]

pub(crate) use anyhow::{anyhow, bail, Context, Result};
pub(crate) use std::cell::{Cell, RefCell};
pub(crate) use std::collections::HashMap;
pub(crate) use std::sync::atomic::{AtomicBool, AtomicU32, Ordering};
pub(crate) use std::sync::mpsc::Receiver;
pub(crate) use std::sync::{LazyLock, Mutex, OnceLock};
pub(crate) use std::time::{Duration, Instant};
pub(crate) use wezmobile_core::{CopyMode, InputAreaHit, TerminalModel, TerminalSnapshot};
pub(crate) use wezmobile_mux::{MobileMuxSession, MuxEvent};
pub(crate) use wezmobile_ssh::{ClientEvent, MobileSshSession, PtySize};
pub(crate) use wezterm_term::image::ImageDataType;
pub(crate) use wezterm_term::TerminalSize as MuxTerminalSize;

pub use wezmobile_render::*;

thread_local! {
    pub static RENDERER: RefCell<Option<Renderer>> = const { RefCell::new(None) };
    pub static TERMINAL: RefCell<Option<TerminalModel>> = const { RefCell::new(None) };
    pub static LAST_MUX_SNAPSHOT: RefCell<Option<TerminalSnapshot>> = const { RefCell::new(None) };
    pub static LAST_MUX_FRAME: RefCell<Option<TerminalSnapshot>> = const { RefCell::new(None) };
    pub static LAST_VIEW_SNAPSHOT: RefCell<Option<TerminalSnapshot>> = const { RefCell::new(None) };
    pub static LAST_IME_Y_SHIFT_PX: Cell<f32> = const { Cell::new(0.0) };
    pub static LAST_INTERACTION_RESIZE: Cell<Option<Instant>> = const { Cell::new(None) };
    /// Content signature of the image pixels in the last rendered snapshot.
    /// `TerminalSnapshot` equality cannot see kitty in-place pixel edits
    /// (`ImageData::hash()` is captured at creation time), so this extra
    /// signature decides whether an otherwise unchanged mux snapshot still
    /// needs a redraw.
    pub static LAST_IMAGE_CONTENT: RefCell<Vec<[u8; 32]>> = const { RefCell::new(Vec::new()) };
    pub static VIEW_INTERACTION: RefCell<ViewInteraction> = const { RefCell::new(ViewInteraction::new()) };
    // SSHMUX scrollback viewport anchors are remembered per remote tab so a
    // switch (toolbar, restore, or another client) returns to the position
    // the user left in that tab instead of sharing one global offset.
    pub static MUX_TAB_VIEWPORTS: RefCell<HashMap<usize, Option<isize>>> =
        RefCell::new(HashMap::new());
    pub static MUX_ACTIVE_TAB: Cell<Option<usize>> = const { Cell::new(None) };
}

pub static SSH_SESSION: OnceLock<Mutex<Option<MobileSshSession>>> = OnceLock::new();
pub static MUX_SESSION: OnceLock<Mutex<Option<MobileMuxSession>>> = OnceLock::new();
pub static IMAGE_BLOB_STORAGE: OnceLock<std::result::Result<(), String>> = OnceLock::new();
pub static MUX_READY: AtomicBool = AtomicBool::new(false);
pub static TERMINAL_ZOOM_PERCENT: AtomicU32 = AtomicU32::new(100);
pub static IME_OVERLAY_INSET_PX: AtomicU32 = AtomicU32::new(0);
/// Reply channel for one in-flight SSHMUX viewport export.
pub static PENDING_VIEWPORT_EXPORT: LazyLock<Mutex<Option<Receiver<Result<Option<String>, String>>>>> =
    LazyLock::new(|| Mutex::new(None));
/// A long scrollback export is a deliberate user action; give the remote
/// `GetLines` round trip more room than interactive commands.
pub const VIEWPORT_EXPORT_TIMEOUT: Duration = Duration::from_secs(20);

pub fn ssh_session_slot() -> &'static Mutex<Option<MobileSshSession>> {
    SSH_SESSION.get_or_init(|| Mutex::new(None))
}

pub fn mux_session_slot() -> &'static Mutex<Option<MobileMuxSession>> {
    MUX_SESSION.get_or_init(|| Mutex::new(None))
}

pub fn current_zoom_percent() -> u32 {
    TERMINAL_ZOOM_PERCENT
        .load(Ordering::SeqCst)
        .clamp(TERMINAL_ZOOM_MIN_PERCENT, TERMINAL_ZOOM_MAX_PERCENT)
}

pub fn current_ime_inset_px() -> u32 {
    IME_OVERLAY_INSET_PX.load(Ordering::SeqCst)
}

pub fn serialize_client_event(event: &ClientEvent) -> Result<String> {
    serde_json::to_string(event).context("serialize SSH event for mobile UI")
}

pub fn serialize_mux_event(event: &MuxEvent) -> Result<String> {
    serde_json::to_string(event).context("serialize SSHMUX event for mobile UI")
}

pub fn remote_session_active() -> bool {
    let ssh_active = ssh_session_slot()
        .lock()
        .map(|slot| slot.is_some())
        .unwrap_or_else(|_| {
            log::error!("unable to inspect poisoned SSH session lock");
            false
        });
    if ssh_active {
        return true;
    }
    mux_session_slot()
        .lock()
        .map(|slot| slot.is_some())
        .unwrap_or_else(|_| {
            log::error!("unable to inspect poisoned SSHMUX session lock");
            false
        })
}

pub fn terminal_snapshot_for_surface(width: u32, height: u32, density_dpi: u32) -> TerminalSnapshot {
    let (columns, rows) = terminal_dimensions(width, height, density_dpi, current_zoom_percent());
    if !remote_session_active() {
        let (model, snapshot) =
            idle_terminal(columns, rows, width as usize, height as usize, density_dpi);
        TERMINAL.with(|slot| slot.borrow_mut().replace(model));
        return snapshot;
    }
    let pinned_top = VIEW_INTERACTION.with(|interaction| interaction.borrow().pinned_top);
    TERMINAL.with(|slot| {
        let mut slot = slot.borrow_mut();
        let model = slot.get_or_insert_with(|| {
            TerminalModel::new(columns, rows, width as usize, height as usize, density_dpi)
        });
        model.resize(columns, rows, width as usize, height as usize, density_dpi);
        model.snapshot_with_viewport_top(pinned_top)
    })
}

mod session_view;
pub use session_view::*;
