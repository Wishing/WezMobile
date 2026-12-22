#![deny(unsafe_op_in_unsafe_fn)]

pub(crate) use anyhow::{anyhow, bail, Context, Result};
pub(crate) use jni::objects::{JClass, JObject, JString};
pub(crate) use jni::sys::{
    jboolean, jfloat, jint, jlong, jobject, jstring, JNIEnv as RawJniEnv, JNI_FALSE, JNI_TRUE,
};
pub(crate) use jni::JNIEnv;
use raw_window_handle::{
    AndroidDisplayHandle, AndroidNdkWindowHandle, DisplayHandle, HandleError, HasDisplayHandle,
    HasWindowHandle, RawDisplayHandle, RawWindowHandle, WindowHandle,
};
use std::ffi::c_void;
use std::panic::{catch_unwind, AssertUnwindSafe};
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

#[link(name = "android")]
unsafe extern "C" {
    fn ANativeWindow_fromSurface(env: *mut RawJniEnv, surface: jobject) -> *mut c_void;
    fn ANativeWindow_release(window: *mut c_void);
}

/// Owns one `ANativeWindow` reference acquired via `ANativeWindow_fromSurface`.
/// Passed into `wezmobile_render::Renderer::new`, which keeps it as the last
/// struct field so the wgpu `Surface` always drops before `ANativeWindow_release`.
pub(crate) struct AndroidWindow {
    ptr: NonNull<c_void>,
}

impl AndroidWindow {
    pub(crate) fn new(ptr: NonNull<c_void>) -> Self {
        Self { ptr }
    }
}

impl Drop for AndroidWindow {
    fn drop(&mut self) {
        // SAFETY: ANativeWindow_fromSurface acquired one reference and this
        // owner releases exactly that reference after the wgpu Surface drops.
        unsafe { ANativeWindow_release(self.ptr.as_ptr()) };
        log::debug!("released ANativeWindow");
    }
}

impl HasWindowHandle for AndroidWindow {
    fn window_handle(&self) -> std::result::Result<WindowHandle<'_>, HandleError> {
        let handle = AndroidNdkWindowHandle::new(self.ptr);
        // SAFETY: AndroidWindow keeps this pointer alive for the complete
        // lifetime of the wgpu Surface created from this handle.
        unsafe {
            Ok(WindowHandle::borrow_raw(RawWindowHandle::AndroidNdk(
                handle,
            )))
        }
    }
}

impl HasDisplayHandle for AndroidWindow {
    fn display_handle(&self) -> std::result::Result<DisplayHandle<'_>, HandleError> {
        // Android's raw display handle carries no borrowed data.
        unsafe {
            Ok(DisplayHandle::borrow_raw(RawDisplayHandle::Android(
                AndroidDisplayHandle::new(),
            )))
        }
    }
}

static LOGGING: Once = Once::new();

mod jni_session;
mod jni_surface;

pub(crate) fn init_logging() {
    LOGGING.call_once(|| {
        android_logger::init_once(
            android_logger::Config::default()
                .with_tag("WezMobile")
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
