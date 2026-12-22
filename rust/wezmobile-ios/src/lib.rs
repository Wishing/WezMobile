#![deny(unsafe_op_in_unsafe_fn)]

use std::ffi::{c_char, CString};

/// Returns a heap-allocated UTF-8 string describing the linked Rust core
/// version, upstream WezTerm revision, and initial runtime zoom percentage.
/// Caller must release the returned pointer with [`wezmobile_ios_free_string`].
#[no_mangle]
pub extern "C" fn wezmobile_ios_version() -> *mut c_char {
    let summary = format!(
        "wezmobile-ios {} (wezterm {} / zoom {}%)",
        env!("CARGO_PKG_VERSION"),
        wezmobile_core::UPSTREAM_WEZTERM_REVISION,
        wezmobile_runtime::current_zoom_percent(),
    );
    // Keep wezmobile-render linked in the skeleton so CI verifies Metal feature wiring.
    let _ = wezmobile_render::TERMINAL_ZOOM_MIN_PERCENT;
    match CString::new(summary) {
        Ok(value) => value.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}

/// Frees a string previously returned by [`wezmobile_ios_version`].
/// Passing a null pointer is a safe no-op.
///
/// # Safety
/// `ptr` must either be null or a pointer previously returned by
/// [`wezmobile_ios_version`] that has not already been freed.
#[no_mangle]
pub unsafe extern "C" fn wezmobile_ios_free_string(ptr: *mut c_char) {
    if ptr.is_null() {
        return;
    }
    // SAFETY: Caller guarantees `ptr` came from `CString::into_raw` above.
    unsafe {
        drop(CString::from_raw(ptr));
    }
}
