use raw_window_handle::{
    DisplayHandle, HandleError, HasDisplayHandle, HasWindowHandle, RawDisplayHandle,
    RawWindowHandle, UiKitDisplayHandle, UiKitWindowHandle, WindowHandle,
};
use std::ffi::c_void;
use std::ptr::NonNull;

#[cfg(any(target_os = "ios", target_os = "macos"))]
#[link(name = "CoreFoundation", kind = "framework")]
extern "C" {
    fn CFRetain(cf: *const c_void) -> *const c_void;
    fn CFRelease(cf: *const c_void);
}

/// Owns one retained reference to a UIKit `UIView` passed from Swift.
/// Passed into `wezmobile_render::Renderer::new`, which keeps it as the last
/// struct field so the wgpu `Surface` always drops before `CFRelease`.
pub(crate) struct IosWindow {
    ui_view: NonNull<c_void>,
}

impl IosWindow {
    /// Retains `ui_view` and wraps it for `raw-window-handle`.
    ///
    /// # Safety
    /// `ui_view` must be a valid pointer to a live `UIView` instance.
    pub(crate) unsafe fn new(ui_view: NonNull<c_void>) -> Self {
        #[cfg(any(target_os = "ios", target_os = "macos"))]
        unsafe {
            CFRetain(ui_view.as_ptr());
        }
        Self { ui_view }
    }
}

impl Drop for IosWindow {
    fn drop(&mut self) {
        #[cfg(any(target_os = "ios", target_os = "macos"))]
        unsafe {
            CFRelease(self.ui_view.as_ptr());
        }
        log::debug!("released UIView");
    }
}

impl HasWindowHandle for IosWindow {
    fn window_handle(&self) -> Result<WindowHandle<'_>, HandleError> {
        let handle = UiKitWindowHandle::new(self.ui_view);
        // SAFETY: IosWindow keeps the retained UIView alive for the complete
        // lifetime of the wgpu Surface created from this handle.
        unsafe { Ok(WindowHandle::borrow_raw(RawWindowHandle::UiKit(handle))) }
    }
}

impl HasDisplayHandle for IosWindow {
    fn display_handle(&self) -> Result<DisplayHandle<'_>, HandleError> {
        // UIKit's raw display handle carries no borrowed data.
        unsafe {
            Ok(DisplayHandle::borrow_raw(RawDisplayHandle::UiKit(
                UiKitDisplayHandle::new(),
            )))
        }
    }
}
