#![deny(unsafe_op_in_unsafe_fn)]

pub(crate) use anyhow::{anyhow, bail, Context, Result};
pub(crate) use raw_window_handle::{HasDisplayHandle, HasWindowHandle};
pub(crate) use std::any::Any;
pub(crate) use std::collections::HashMap;
pub(crate) use std::path::Path;
pub(crate) use std::sync::Arc;
pub(crate) use std::time::{Duration, Instant};
pub(crate) use wezmobile_core::{
    idle_cat_ansi, TerminalModel, TerminalSnapshot, UPSTREAM_WEZTERM_REVISION,
};
pub(crate) use wezmobile_font::{
    AlphaAtlas, FontSet, UPSTREAM_WEZTERM_REVISION as FONT_UPSTREAM_WEZTERM_REVISION,
};
pub(crate) use wezterm_term::image::{ImageCell, ImageData, ImageDataType};
pub(crate) use wgpu::util::DeviceExt;

pub const TERMINAL_ZOOM_MIN_PERCENT: u32 = 50;
pub const TERMINAL_ZOOM_MAX_PERCENT: u32 = 200;
pub const MAX_TERMINAL_CELLS: usize = 65_536;
pub const GLYPH_ATLAS_WIDTH: u32 = 1024;
pub const GLYPH_ATLAS_HEIGHT: u32 = 1024;
/// RGBA atlas holding decoded terminal imagery (iTerm2/sixel/kitty slices).
/// 2048x2048x4 = 16 MiB of GPU memory; every placement costs at most this
/// bound, so image caching can never grow without limit.
pub const IMAGE_ATLAS_WIDTH: u32 = 2048;
pub const IMAGE_ATLAS_HEIGHT: u32 = 2048;
/// One blank texel ring around each atlas placement prevents linear
/// sampling from bleeding neighboring images into each other.
pub const IMAGE_ATLAS_GUTTER: u32 = 1;
/// Atlas blocks are rounded up to this many pixels per row so every
/// `queue.write_texture` `bytes_per_row` is 256-byte aligned (wgpu requires
/// it): 64 px * 4 bytes/pixel.
pub const IMAGE_UPLOAD_ROW_GRANULARITY: u32 = 64;
/// Upper bound on image slice quads uploaded per prepare; well above any
/// realistic viewport (each visible cell slice costs one instance).
pub const MAX_IMAGE_INSTANCES: usize = 16_384;
/// Animated imagery never advances faster than this, matching the effective
/// floor upstream applies through its max_fps frame budget.
pub const MIN_IMAGE_FRAME_DURATION: Duration = Duration::from_millis(20);
/// Reject one encoded image larger than this before decoding. Mobile devices
/// can turn a failed Rust allocation into an abort, so a single oversized
/// payload must never reach the decoder.
pub const MAX_ENCODED_IMAGE_BYTES: usize = 32 * 1024 * 1024;
/// Reject one decoded image (or animation) larger than this. Static images
/// are checked from their header before decoding; animations are re-checked
/// after decode because frame count is not in the header.
pub const MAX_DECODED_IMAGE_BYTES: usize = 64 * 1024 * 1024;
/// Deep negative-z imagery sits beneath every cell background, not just
/// beneath the text layer.
pub const DEEP_IMAGE_Z_THRESHOLD: i32 = i32::MIN / 2;

mod image_atlas;
mod interaction;
mod prepare;
mod renderer;

pub use image_atlas::*;
pub use interaction::*;
pub use prepare::*;
pub use renderer::*;
