#![deny(unsafe_op_in_unsafe_fn)]

use anyhow::{anyhow, bail, Context, Result};
use jni::objects::{JClass, JObject, JString};
use jni::sys::{
    jboolean, jfloat, jint, jlong, jobject, jstring, JNIEnv as RawJniEnv, JNI_FALSE, JNI_TRUE,
};
use jni::JNIEnv;
use raw_window_handle::{
    AndroidDisplayHandle, AndroidNdkWindowHandle, DisplayHandle, HandleError, HasDisplayHandle,
    HasWindowHandle, RawDisplayHandle, RawWindowHandle, WindowHandle,
};
use std::cell::{Cell, RefCell};
use std::collections::HashMap;
use std::ffi::c_void;
use std::panic::{catch_unwind, AssertUnwindSafe};
use std::path::{Path, PathBuf};
use std::ptr::NonNull;
use std::sync::atomic::{AtomicBool, AtomicU32, Ordering};
use std::sync::mpsc::Receiver;
use std::sync::{Arc, LazyLock, Mutex, Once, OnceLock};
use std::time::{Duration, Instant};
use wezmobile_core::{
    android_key_bytes, idle_cat_ansi, CopyMode, InputAreaHit, TerminalModel, TerminalSnapshot,
    UPSTREAM_WEZTERM_REVISION,
};
use wezmobile_font::{
    AlphaAtlas, FontSet, UPSTREAM_WEZTERM_REVISION as FONT_UPSTREAM_WEZTERM_REVISION,
};
use wezmobile_mux::{
    AndroidMuxSession, MuxEndpoint, MuxEvent, WEZTERM_REVISION as MUX_UPSTREAM_WEZTERM_REVISION,
    wait_viewport_export,
};
use wezmobile_ssh::{
    AndroidSshConfig, AndroidSshSession, ClientEvent, PtySize, SshEndpoint,
    WEZTERM_REVISION as SSH_UPSTREAM_WEZTERM_REVISION,
};
use wezterm_term::TerminalSize as MuxTerminalSize;
use wezterm_term::image::{ImageCell, ImageData, ImageDataType};
use wgpu::util::DeviceExt;

#[link(name = "android")]
unsafe extern "C" {
    fn ANativeWindow_fromSurface(env: *mut RawJniEnv, surface: jobject) -> *mut c_void;
    fn ANativeWindow_release(window: *mut c_void);
}

thread_local! {
    // SurfaceHolder callbacks are delivered on Android's UI thread. A render
    // thread will replace this in a later gate; thread-local ownership keeps
    // keeps the non-Send ANativeWindow handle confined to its thread.
    pub(crate) static RENDERER: RefCell<Option<Renderer>> = const { RefCell::new(None) };
    // The terminal state deliberately outlives each Android Surface. A later
    // networking gate will move this behind the client/session thread.
    pub(crate) static TERMINAL: RefCell<Option<TerminalModel>> = const { RefCell::new(None) };
    pub(crate) static LAST_MUX_SNAPSHOT: RefCell<Option<TerminalSnapshot>> = const { RefCell::new(None) };
    pub(crate) static LAST_MUX_FRAME: RefCell<Option<TerminalSnapshot>> = const { RefCell::new(None) };
    pub(crate) static LAST_VIEW_SNAPSHOT: RefCell<Option<TerminalSnapshot>> = const { RefCell::new(None) };
    pub(crate) static LAST_IME_Y_SHIFT_PX: std::cell::Cell<f32> = const { std::cell::Cell::new(0.0) };
    pub(crate) static LAST_INTERACTION_RESIZE: Cell<Option<Instant>> = const { Cell::new(None) };
    /// Content signature of the image pixels in the last rendered snapshot.
    /// `TerminalSnapshot` equality cannot see kitty in-place pixel edits
    /// (`ImageData::hash()` is captured at creation time), so this extra
    /// signature — identity plus the mutable per-frame hashes upstream
    /// refreshes on every edit — decides whether an otherwise unchanged mux
    /// snapshot still needs a redraw.
    pub(crate) static LAST_IMAGE_CONTENT: RefCell<Vec<[u8; 32]>> = const { RefCell::new(Vec::new()) };
    pub(crate) static VIEW_INTERACTION: RefCell<ViewInteraction> = const { RefCell::new(ViewInteraction::new()) };
    // SSHMUX scrollback viewport anchors are remembered per remote tab so a
    // switch (toolbar, restore, or another client) returns to the position
    // the user left in that tab instead of sharing one global offset.
    pub(crate) static MUX_TAB_VIEWPORTS: RefCell<HashMap<usize, Option<isize>>> =
        RefCell::new(HashMap::new());
    pub(crate) static MUX_ACTIVE_TAB: Cell<Option<usize>> = const { Cell::new(None) };
}

pub(crate) static LOGGING: Once = Once::new();
pub(crate) static SSH_SESSION: OnceLock<Mutex<Option<AndroidSshSession>>> = OnceLock::new();
pub(crate) static MUX_SESSION: OnceLock<Mutex<Option<AndroidMuxSession>>> = OnceLock::new();
pub(crate) static IMAGE_BLOB_STORAGE: OnceLock<std::result::Result<(), String>> = OnceLock::new();
pub(crate) static MUX_READY: AtomicBool = AtomicBool::new(false);
pub(crate) static TERMINAL_ZOOM_PERCENT: AtomicU32 = AtomicU32::new(100);
pub(crate) static IME_OVERLAY_INSET_PX: AtomicU32 = AtomicU32::new(0);
/// Reply channel for one in-flight SSHMUX viewport export. Stored by the
/// UI-thread `nativeBeginViewportExport` and drained by a worker thread in
/// `nativeViewportExportWait`, so the blocking RPC wait never runs on the
/// UI thread and never holds the session mutex.
pub(crate) static PENDING_VIEWPORT_EXPORT: LazyLock<Mutex<Option<Receiver<Result<Option<String>, String>>>>> =
    LazyLock::new(|| Mutex::new(None));
/// A long scrollback export is a deliberate user action; give the remote
/// `GetLines` round trip more room than interactive commands.
pub(crate) const VIEWPORT_EXPORT_TIMEOUT: std::time::Duration = std::time::Duration::from_secs(20);
pub(crate) const TERMINAL_ZOOM_MIN_PERCENT: u32 = 50;
pub(crate) const TERMINAL_ZOOM_MAX_PERCENT: u32 = 200;
pub(crate) const MAX_TERMINAL_CELLS: usize = 65_536;
pub(crate) const GLYPH_ATLAS_WIDTH: u32 = 1024;
pub(crate) const GLYPH_ATLAS_HEIGHT: u32 = 1024;
/// RGBA atlas holding decoded terminal imagery (iTerm2/sixel/kitty slices).
/// 2048x2048x4 = 16 MiB of GPU memory; every placement costs at most this
/// bound, so image caching can never grow without limit.
pub(crate) const IMAGE_ATLAS_WIDTH: u32 = 2048;
pub(crate) const IMAGE_ATLAS_HEIGHT: u32 = 2048;
/// One blank texel ring around each atlas placement prevents linear
/// sampling from bleeding neighboring images into each other.
pub(crate) const IMAGE_ATLAS_GUTTER: u32 = 1;
/// Atlas blocks are rounded up to this many pixels per row so every
/// `queue.write_texture` `bytes_per_row` is 256-byte aligned (wgpu requires
/// it): 64 px * 4 bytes/pixel.
pub(crate) const IMAGE_UPLOAD_ROW_GRANULARITY: u32 = 64;
/// Upper bound on image slice quads uploaded per prepare; well above any
/// realistic viewport (each visible cell slice costs one instance).
pub(crate) const MAX_IMAGE_INSTANCES: usize = 16_384;
/// Animated imagery never advances faster than this, matching the effective
/// floor upstream applies through its max_fps frame budget.
pub(crate) const MIN_IMAGE_FRAME_DURATION: Duration = Duration::from_millis(20);
/// Reject one encoded image larger than this before decoding. Android turns a
/// failed Rust allocation into an abort, so a single oversized payload must
/// never reach the decoder.
pub(crate) const MAX_ENCODED_IMAGE_BYTES: usize = 32 * 1024 * 1024;
/// Reject one decoded image (or animation) larger than this. Static images
/// are checked from their header before decoding; animations are re-checked
/// after decode because frame count is not in the header.
pub(crate) const MAX_DECODED_IMAGE_BYTES: usize = 64 * 1024 * 1024;

mod image_atlas;
mod interaction;
mod jni_session;
mod jni_surface;
mod prepare;
mod renderer;
mod session_view;

pub(crate) use image_atlas::*;
pub(crate) use interaction::*;
pub(crate) use prepare::*;
pub(crate) use renderer::*;
pub(crate) use session_view::*;

/// every cell background, not just beneath the text layer.
pub(crate) const DEEP_IMAGE_Z_THRESHOLD: i32 = i32::MIN / 2;


pub(crate) fn init_logging() {
    LOGGING.call_once(|| {
        android_logger::init_once(
            android_logger::Config::default()
                .with_tag("WezTermAndroid")
                .with_max_level(log::LevelFilter::Debug)
                .with_filter(
                    android_logger::FilterBuilder::new()
                        .parse("warn,wezmobile=debug")
                        .build(),
                ),
        );
        // Rust's default hook writes to stderr, which Android discards for
        // apps. Log the panic location and payload so a native abort is not
        // left with only an unsymbolized tombstone.
        std::panic::set_hook(Box::new(|info| {
            let location = info
                .location()
                .map(|location| {
                    format!(
                        "{}:{}:{}",
                        location.file(),
                        location.line(),
                        location.column()
                    )
                })
                .unwrap_or_else(|| "unknown location".to_string());
            let payload = info
                .payload()
                .downcast_ref::<&str>()
                .map(|value| (*value).to_string())
                .or_else(|| info.payload().downcast_ref::<String>().cloned())
                .unwrap_or_else(|| "non-string panic payload".to_string());
            log::error!("Rust panic at {location}: {payload}");
        }));
    });
}

pub(crate) fn ssh_session_slot() -> &'static Mutex<Option<AndroidSshSession>> {
    SSH_SESSION.get_or_init(|| Mutex::new(None))
}

pub(crate) fn mux_session_slot() -> &'static Mutex<Option<AndroidMuxSession>> {
    MUX_SESSION.get_or_init(|| Mutex::new(None))
}

pub(crate) fn read_java_string(env: &mut JNIEnv<'_>, value: &JString<'_>) -> Result<String> {
    Ok(env.get_string(value).context("read Java string")?.into())
}

pub(crate) fn return_java_string(env: &mut JNIEnv<'_>, value: Option<String>) -> jstring {
    let Some(value) = value else {
        return std::ptr::null_mut();
    };
    match env.new_string(value) {
        Ok(value) => value.into_raw(),
        Err(error) => {
            log::error!("unable to allocate JNI result string: {}", error);
            std::ptr::null_mut()
        }
    }
}

pub(crate) fn ffi_error_string(
    env: &mut JNIEnv<'_>,
    operation: &str,
    callback: impl FnOnce() -> Result<()>,
) -> jstring {
    init_logging();
    let error = match catch_unwind(AssertUnwindSafe(callback)) {
        Ok(Ok(())) => None,
        Ok(Err(error)) => {
            log::error!("{} failed: {:#}", operation, error);
            Some(format!("{:#}", error))
        }
        Err(_) => {
            log::error!("{} panicked", operation);
            Some(format!("{} panicked", operation))
        }
    };
    return_java_string(env, error)
}

pub(crate) fn serialize_client_event(event: &ClientEvent) -> Result<String> {
    serde_json::to_string(event).context("serialize SSH event for Android UI")
}

pub(crate) fn serialize_mux_event(event: &MuxEvent) -> Result<String> {
    serde_json::to_string(event).context("serialize SSHMUX event for Android UI")
}



pub(crate) fn ffi_guard(operation: &str, callback: impl FnOnce() -> Result<()>) -> jboolean {
    init_logging();
    match catch_unwind(AssertUnwindSafe(callback)) {
        Ok(Ok(())) => JNI_TRUE,
        Ok(Err(error)) => {
            log::error!("{} failed: {:#}", operation, error);
            JNI_FALSE
        }
        Err(payload) => {
            let detail = payload
                .downcast_ref::<String>()
                .map(String::as_str)
                .or_else(|| payload.downcast_ref::<&str>().copied())
                .unwrap_or("non-string panic payload");
            log::error!("{} panicked: {}", operation, detail);
            JNI_FALSE
        }
    }
}

pub(crate) fn with_renderer(operation: &str, callback: impl FnOnce(&mut Renderer) -> Result<()>) {
    let _ = ffi_guard(operation, || {
        RENDERER.with(|slot| {
            let mut slot = slot.borrow_mut();
            let renderer = slot
                .as_mut()
                .ok_or_else(|| anyhow!("renderer has no attached Surface"))?;
            callback(renderer)
        })
    });
}

