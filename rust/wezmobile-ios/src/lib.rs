#![deny(unsafe_op_in_unsafe_fn)]

pub(crate) use anyhow::{anyhow, bail, Context, Result};
pub(crate) use std::ffi::{c_char, c_void, CStr, CString};
pub(crate) use std::panic::{catch_unwind, AssertUnwindSafe};
pub(crate) use std::path::PathBuf;
pub(crate) use std::ptr::NonNull;
pub(crate) use std::sync::atomic::Ordering;
pub(crate) use std::sync::{Arc, Once};
pub(crate) use wezmobile_core::{android_key_bytes, UPSTREAM_WEZTERM_REVISION};
pub(crate) use wezmobile_mux::{
    wait_viewport_export, MobileMuxSession, MuxEndpoint, MuxEvent,
    WEZTERM_REVISION as MUX_UPSTREAM_WEZTERM_REVISION,
};
pub(crate) use wezmobile_ssh::{
    MobileSshConfig, MobileSshSession, SshEndpoint,
    WEZTERM_REVISION as SSH_UPSTREAM_WEZTERM_REVISION,
};

pub(crate) use wezmobile_runtime::*;

mod ffi_session;
mod ffi_surface;
mod ios_window;

pub(crate) use ios_window::IosWindow;

static LOGGING: Once = Once::new();

pub(crate) fn init_logging() {
    LOGGING.call_once(|| {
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
            eprintln!("WezMobile Rust panic at {location}: {payload}");
        }));
    });
}

/// Reads a nullable UTF-8 C string pointer into an owned `String`.
/// A null pointer is treated as an empty string.
///
/// # Safety
/// If `ptr` is non-null, it must point to a valid NUL-terminated C string
/// readable for the duration of this call.
pub(crate) unsafe fn read_c_string(ptr: *const c_char) -> Result<String> {
    if ptr.is_null() {
        return Ok(String::new());
    }
    let s = unsafe { CStr::from_ptr(ptr) }
        .to_str()
        .context("C string is not valid UTF-8")?;
    Ok(s.to_owned())
}

pub(crate) fn return_c_string(value: Option<String>) -> *mut c_char {
    let Some(value) = value else {
        return std::ptr::null_mut();
    };
    match CString::new(value) {
        Ok(c_str) => c_str.into_raw(),
        Err(error) => {
            log::error!("unable to allocate C result string: {}", error);
            std::ptr::null_mut()
        }
    }
}

pub(crate) fn ffi_error_string(
    operation: &str,
    callback: impl FnOnce() -> Result<()>,
) -> *mut c_char {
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
    return_c_string(error)
}

pub(crate) fn ffi_guard(operation: &str, callback: impl FnOnce() -> Result<()>) -> bool {
    init_logging();
    match catch_unwind(AssertUnwindSafe(callback)) {
        Ok(Ok(())) => true,
        Ok(Err(error)) => {
            log::error!("{} failed: {:#}", operation, error);
            false
        }
        Err(payload) => {
            let detail = payload
                .downcast_ref::<String>()
                .map(String::as_str)
                .or_else(|| payload.downcast_ref::<&str>().copied())
                .unwrap_or("non-string panic payload");
            log::error!("{} panicked: {}", operation, detail);
            false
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

/// Returns a heap-allocated UTF-8 string describing the linked Rust core
/// version, upstream WezTerm revision, and initial runtime zoom percentage.
/// Caller must release the returned pointer with [`wezmobile_ios_free_string`].
#[no_mangle]
pub extern "C" fn wezmobile_ios_version() -> *mut c_char {
    init_logging();
    let summary = format!(
        "wezmobile-ios {} (wezterm {} / zoom {}%)",
        env!("CARGO_PKG_VERSION"),
        UPSTREAM_WEZTERM_REVISION,
        current_zoom_percent(),
    );
    let _ = wezmobile_render::TERMINAL_ZOOM_MIN_PERCENT;
    return_c_string(Some(summary))
}

/// Frees a string previously returned by any `wezmobile_ios_*` function.
/// Passing a null pointer is a safe no-op.
///
/// # Safety
/// `ptr` must either be null or a pointer previously returned by a
/// `wezmobile_ios_*` function that has not already been freed.
#[no_mangle]
pub unsafe extern "C" fn wezmobile_ios_free_string(ptr: *mut c_char) {
    if ptr.is_null() {
        return;
    }
    // SAFETY: Caller guarantees `ptr` came from `CString::into_raw`.
    unsafe {
        drop(CString::from_raw(ptr));
    }
}
