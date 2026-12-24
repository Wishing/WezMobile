use crate::*;

#[derive(Debug)]
pub struct PreparedImages {
    pub instances: Vec<ImageInstance>,
    /// How many leading instances belong to the deep z<i32::MIN/2 layer,
    /// drawn before opaque cell backgrounds.
    pub deep_count: usize,
    /// How many following instances belong to the ordinary z<0
    /// behind-text layer.
    pub behind_count: usize,
}

pub struct PreparedTerminal {
    pub cells: Vec<CellRenderData>,
    pub atlas: AlphaAtlas,
    pub shaped_cells: usize,
    pub fallback_cells: usize,
    pub multi_glyph_cells: usize,
}

pub fn terminal_zoom_scale(zoom_percent: u32) -> f32 {
    let percent = zoom_percent.clamp(TERMINAL_ZOOM_MIN_PERCENT, TERMINAL_ZOOM_MAX_PERCENT);
    percent as f32 / 100.0
}

pub fn cell_size(density_dpi: u32, zoom_percent: u32) -> [f32; 2] {
    let density_scale = density_dpi.max(120) as f32 / 160.0;
    let zoom = terminal_zoom_scale(zoom_percent);
    [11.0 * density_scale * zoom, 21.0 * density_scale * zoom]
}

pub fn font_pixel_height(density_dpi: u32, zoom_percent: u32) -> u32 {
    (cell_size(density_dpi, zoom_percent)[1] * 0.72)
        .round()
        .max(8.0) as u32
}

pub fn terminal_dimensions(
    width: u32,
    height: u32,
    density_dpi: u32,
    zoom_percent: u32,
) -> (usize, usize) {
    let [cell_width, cell_height] = cell_size(density_dpi, zoom_percent);
    let columns = ((width.max(1) as f32 / cell_width).floor() as usize)
        .max(1)
        .min(MAX_TERMINAL_CELLS);
    let rows = ((height.max(1) as f32 / cell_height).floor() as usize)
        .max(1)
        .min((MAX_TERMINAL_CELLS / columns).max(1));
    (columns, rows)
}

pub fn idle_terminal(
    columns: usize,
    rows: usize,
    pixel_width: usize,
    pixel_height: usize,
    density_dpi: u32,
) -> (TerminalModel, TerminalSnapshot) {
    let mut model = TerminalModel::new(columns, rows, pixel_width, pixel_height, density_dpi);
    model.feed(idle_cat_ansi(columns, rows));
    let mut snapshot = model.snapshot();
    // The disconnected artwork has no input cursor. One cell beyond the grid
    // uses the renderer's existing out-of-viewport cursor suppression path.
    snapshot.cursor_column = snapshot.columns;
    snapshot.cursor_row = snapshot.rows;
    (model, snapshot)
}

pub fn compute_ime_y_shift_px(
    surface_height: u32,
    cell_height: f32,
    terminal: &TerminalSnapshot,
    ime_inset_px: u32,
) -> f32 {
    if ime_inset_px == 0 || terminal.rows == 0 || cell_height <= 0.0 {
        return 0.0;
    }
    let total_h = surface_height.max(1) as f32;
    let inset = (ime_inset_px as f32).min((total_h - cell_height).max(0.0));
    let visible_h = (total_h - inset).max(cell_height);
    let content_h = terminal.rows as f32 * cell_height;
    let max_shift = (content_h - visible_h).max(0.0).min(inset);
    if max_shift <= 0.0 {
        return 0.0;
    }
    let cursor_row = terminal.cursor_row.min(terminal.rows.saturating_sub(1));
    let cursor_bottom = (cursor_row as f32 + 1.0) * cell_height;
    let raw_needed = (cursor_bottom + cell_height - visible_h).max(0.0);
    let snapped_needed = if raw_needed > 0.0 && cell_height > 0.0 {
        (raw_needed / cell_height).ceil() * cell_height
    } else {
        0.0
    };
    snapped_needed.min(max_shift)
}

#[cfg(target_os = "ios")]
fn resolve_ios_cjk_font_paths() -> Vec<(String, i64)> {
    use std::ffi::{CStr, CString};
    use std::os::raw::{c_char, c_void};
    use std::ptr;

    #[repr(C)]
    #[derive(Clone, Copy)]
    struct CFRange {
        location: isize,
        length: isize,
    }

    #[link(name = "CoreFoundation", kind = "framework")]
    extern "C" {
        fn CFStringCreateWithCString(
            alloc: *const c_void,
            c_str: *const c_char,
            encoding: u32,
        ) -> *const c_void;
        fn CFStringGetLength(the_string: *const c_void) -> isize;
        fn CFURLGetFileSystemRepresentation(
            url: *const c_void,
            resolve_against_base: u8,
            buffer: *mut u8,
            max_buf_len: isize,
        ) -> u8;
        fn CFRelease(cf: *const c_void);
    }

    #[link(name = "CoreText", kind = "framework")]
    extern "C" {
        static kCTFontURLAttribute: *const c_void;
        fn CTFontCreateUIFontForLanguage(
            ui_type: u32,
            size: f64,
            language: *const c_void,
        ) -> *const c_void;
        fn CTFontCreateForString(
            current_font: *const c_void,
            string: *const c_void,
            range: CFRange,
        ) -> *const c_void;
        fn CTFontCreateWithName(
            name: *const c_void,
            size: f64,
            matrix: *const c_void,
        ) -> *const c_void;
        fn CTFontCopyAttribute(font: *const c_void, attribute: *const c_void) -> *const c_void;
    }

    const K_CF_STRING_ENCODING_UTF8: u32 = 0x0800_0100;
    let mut out = Vec::new();

    let push_font_url = |ct_font: *const c_void, out: &mut Vec<(String, i64)>| unsafe {
        if ct_font.is_null() {
            return;
        }
        let cf_url = CTFontCopyAttribute(ct_font, kCTFontURLAttribute);
        if cf_url.is_null() {
            return;
        }
        let mut buf = vec![0u8; 4096];
        let ok = CFURLGetFileSystemRepresentation(cf_url, 1, buf.as_mut_ptr(), buf.len() as isize);
        CFRelease(cf_url);
        if ok != 0 {
            if let Ok(c_path) = CStr::from_bytes_until_nul(&buf) {
                if let Ok(path) = c_path.to_str() {
                    if !path.is_empty() && !out.iter().any(|(p, _)| p == path) {
                        out.push((path.to_string(), 0));
                    }
                }
            }
        }
    };

    // Ask CoreText's own system cascade which font actually renders Simplified Chinese.
    if let Ok(c_sample) = CString::new("欢迎中文测试") {
        unsafe {
            let base = CTFontCreateUIFontForLanguage(0, 12.0, ptr::null());
            let cf_sample =
                CFStringCreateWithCString(ptr::null(), c_sample.as_ptr(), K_CF_STRING_ENCODING_UTF8);
            if !base.is_null() && !cf_sample.is_null() {
                let len = CFStringGetLength(cf_sample);
                let range = CFRange {
                    location: 0,
                    length: len,
                };
                let matched = CTFontCreateForString(base, cf_sample, range);
                push_font_url(matched, &mut out);
                if !matched.is_null() {
                    CFRelease(matched);
                }
            }
            if !cf_sample.is_null() {
                CFRelease(cf_sample);
            }
            if !base.is_null() {
                CFRelease(base);
            }
        }
    }

    for font_name in [
        "PingFangSC-Regular",
        ".PingFangSC-Regular",
        "STHeitiSC-Light",
        "HiraginoSansGB-W3",
        "HiraginoSans-W3",
    ] {
        let Ok(c_name) = CString::new(font_name) else {
            continue;
        };
        unsafe {
            let cf_name =
                CFStringCreateWithCString(ptr::null(), c_name.as_ptr(), K_CF_STRING_ENCODING_UTF8);
            if cf_name.is_null() {
                continue;
            }
            let ct_font = CTFontCreateWithName(cf_name, 12.0, ptr::null());
            CFRelease(cf_name);
            if ct_font.is_null() {
                continue;
            }
            push_font_url(ct_font, &mut out);
            CFRelease(ct_font);
        }
    }

    for static_path in [
        "/System/Library/Fonts/LanguageSupport/PingFang.ttc",
        "/System/Library/Fonts/Core/HiraginoKakuGothic.ttc",
        "/System/Library/Fonts/Core/CJKSymbolsFallback.ttc",
    ] {
        if !out.iter().any(|(p, _)| p == static_path) {
            out.push((static_path.to_string(), 0));
        }
    }
    out
}

pub fn build_font_set(density_dpi: u32, zoom_percent: u32) -> Result<FontSet> {
    if UPSTREAM_WEZTERM_REVISION != FONT_UPSTREAM_WEZTERM_REVISION {
        bail!(
            "terminal/font WezTerm revisions differ: {} != {}",
            UPSTREAM_WEZTERM_REVISION,
            FONT_UPSTREAM_WEZTERM_REVISION,
        );
    }

    let pixel_height = font_pixel_height(density_dpi, zoom_percent);
    let mut fonts = FontSet::bundled(pixel_height)?;
    let mut candidates: Vec<(String, i64)> = vec![
        ("/system/fonts/NotoSansCJK-Regular.ttc".to_string(), 2),
        ("/usr/share/fonts/opentype/noto/NotoSansCJK-Regular.ttc".to_string(), 2),
    ];
    #[cfg(target_os = "ios")]
    candidates.extend(resolve_ios_cjk_font_paths());

    let mut loaded_cjk = false;
    let mut fallback_candidate: Option<(String, i64)> = None;

    for (path, face_index) in candidates {
        if !Path::new(&path).exists() {
            continue;
        }
        let label = if cfg!(target_os = "ios") {
            "PingFang SC"
        } else {
            "Noto Sans CJK SC"
        };
        #[cfg(target_os = "ios")]
        {
            let mut matched_idx = None;
            if face_index == 0 {
                for idx in 0..8i64 {
                    match wezmobile_font::FontFace::from_path(label, &path, idx, pixel_height) {
                        Ok(face) if face.supports_text("欢迎") => {
                            matched_idx = Some(idx);
                            break;
                        }
                        Ok(_) => {
                            if fallback_candidate.is_none() {
                                fallback_candidate = Some((path.clone(), idx));
                            }
                        }
                        Err(_) => break,
                    }
                }
            } else {
                matched_idx = Some(face_index);
            }
            if let Some(idx) = matched_idx {
                match fonts.add_path(label, &path, idx) {
                    Ok(index) => {
                        log::info!(
                            "loaded verified iOS SC CJK fallback index={} path={} face={}",
                            index,
                            path,
                            idx,
                        );
                        loaded_cjk = true;
                        break;
                    }
                    Err(error) => log::warn!("failed to load CJK fallback {}: {:#}", path, error),
                }
            }
            continue;
        }
        #[cfg(not(target_os = "ios"))]
        match fonts.add_path(label, &path, face_index) {
            Ok(index) => {
                log::info!(
                    "loaded CJK fallback index={} label={} path={} face={}",
                    index,
                    label,
                    path,
                    face_index,
                );
                loaded_cjk = true;
                break;
            }
            Err(error) => log::warn!("failed to load CJK fallback {}: {:#}", path, error),
        }
    }
    if !loaded_cjk {
        if let Some((path, idx)) = fallback_candidate {
            if let Ok(index) = fonts.add_path("CJK Fallback", &path, idx) {
                log::warn!(
                    "loaded best-effort CJK fallback index={} path={} face={}",
                    index,
                    path,
                    idx,
                );
            }
        }
    }
    for (index, face) in fonts.faces().iter().enumerate() {
        log::info!(
            "font face index={} family={} source={} pixel_height={}",
            index,
            face.family_name(),
            face.label(),
            face.pixel_height(),
        );
    }
    Ok(fonts)
}

pub fn rgba_to_float(color: [u8; 4]) -> [f32; 4] {
    color.map(|channel| f32::from(channel) / 255.0)
}

/// The Android palette fixes the default cell background to black. Deep
/// negative-z imagery sits under any cell with a non-default background, so
/// the background pass leaves black cells transparent only when such imagery
/// is present. No per-frame color histogram or allocation is required.
pub fn deep_background_state(terminal: &TerminalSnapshot) -> (u32, [f32; 3]) {
    let has_deep_images = terminal.cells.iter().any(|cell| {
        cell.images
            .iter()
            .any(|image| image.z_index() < DEEP_IMAGE_Z_THRESHOLD)
    });
    (u32::from(has_deep_images), [0.0; 3])
}

pub fn prepare_terminal(
    fonts: &mut FontSet,
    terminal: &TerminalSnapshot,
    density_dpi: u32,
    zoom_percent: u32,
    selection: Option<CellSelection>,
) -> Result<PreparedTerminal> {
    let cell_count = terminal
        .columns
        .checked_mul(terminal.rows)
        .context("terminal cell count overflow")?;
    if cell_count > MAX_TERMINAL_CELLS {
        bail!(
            "terminal snapshot contains {} cells; capacity is {}",
            cell_count,
            MAX_TERMINAL_CELLS,
        );
    }

    let mut cells = vec![CellRenderData::default(); cell_count];
    let mut atlas = AlphaAtlas::new(GLYPH_ATLAS_WIDTH, GLYPH_ATLAS_HEIGHT)?;
    let [cell_width, cell_height] = cell_size(density_dpi, zoom_percent);
    let mut shaped_cells = 0;
    let mut fallback_cells = 0;
    let mut multi_glyph_cells = 0;

    for cell in &terminal.cells {
        if cell.row >= terminal.rows || cell.column >= terminal.columns {
            continue;
        }
        let width_in_cells = cell
            .width
            .max(1)
            .min(terminal.columns.saturating_sub(cell.column));
        let run = fonts
            .shape(&cell.text)
            .with_context(|| format!("shape cell {:?}", cell.text))?;
        shaped_cells += 1;
        fallback_cells += usize::from(run.font_index != 0);
        multi_glyph_cells += usize::from(run.glyphs.len() > 1);

        let base = CellRenderData {
            foreground: rgba_to_float(cell.style.foreground_rgba),
            background: rgba_to_float(cell.style.background_rgba),
            flags: [
                0,
                u32::from(cell.style.underline != 0),
                u32::from(cell.style.strikethrough),
                u32::from(cell.style.intensity),
            ],
            ..CellRenderData::default()
        };
        for covered_column in 0..width_in_cells {
            cells[cell.row * terminal.columns + cell.column + covered_column] = base;
        }

        if cell.style.invisible {
            continue;
        }
        let Some(shaped) = run.glyphs.first() else {
            continue;
        };
        let placement = atlas.get_or_insert(fonts, run.font_index, shaped.glyph_id)?;
        if placement.width == 0 || placement.height == 0 {
            continue;
        }
        let metrics = fonts.line_metrics(run.font_index)?;
        let run_advance = run.glyphs.iter().map(|glyph| glyph.x_advance).sum::<f32>();
        let span_width = width_in_cells as f32 * cell_width;
        let pen_x = (span_width - run_advance) * 0.5;
        let baseline = (cell_height - metrics.height) * 0.5 + metrics.ascender;
        let glyph_origin = [
            pen_x + shaped.x_offset + placement.bearing_x as f32,
            baseline - shaped.y_offset - placement.bearing_y as f32,
        ];
        let atlas_min = [
            placement.x as f32 / GLYPH_ATLAS_WIDTH as f32,
            placement.y as f32 / GLYPH_ATLAS_HEIGHT as f32,
        ];
        let atlas_max = [
            (placement.x + placement.width) as f32 / GLYPH_ATLAS_WIDTH as f32,
            (placement.y + placement.height) as f32 / GLYPH_ATLAS_HEIGHT as f32,
        ];

        for covered_column in 0..width_in_cells {
            let index = cell.row * terminal.columns + cell.column + covered_column;
            cells[index] = CellRenderData {
                atlas_min,
                atlas_max,
                glyph_origin: [
                    glyph_origin[0] - covered_column as f32 * cell_width,
                    glyph_origin[1],
                ],
                glyph_size: [placement.width as f32, placement.height as f32],
                flags: [1, base.flags[1], base.flags[2], base.flags[3]],
                ..base
            };
        }
    }

    if let Some(selection) = selection {
        for row in 0..terminal.rows {
            for column in 0..terminal.columns {
                if !selection.contains(CellPoint { row, column }) {
                    continue;
                }
                let render_cell = &mut cells[row * terminal.columns + column];
                render_cell.background = [0.18, 0.42, 0.72, 1.0];
                render_cell.foreground = [0.98, 0.99, 1.0, 1.0];
            }
        }
    }

    Ok(PreparedTerminal {
        cells,
        atlas,
        shaped_cells,
        fallback_cells,
        multi_glyph_cells,
    })
}

pub fn log_prepared_terminal(prepared: &PreparedTerminal) {
    log::info!(
        "prepared glyph atlas glyphs={} shaped_cells={} fallback_cells={} multi_glyph_cells={}",
        prepared.atlas.glyph_count(),
        prepared.shaped_cells,
        prepared.fallback_cells,
        prepared.multi_glyph_cells,
    );
}

/// Copies one RGBA image into a gutter-padded buffer with replicated border
/// texels so linear sampling at placement edges cannot bleed into neighbors,
/// premultiplying RGB by alpha on the way in: the image pipeline samples with
/// a linear filter and composites with premultiplied blending, so filtering
/// straight-alpha RGB would produce dark fringes against transparent black.
/// Rows are padded out to `stride_px` pixels so the resulting byte stride
/// satisfies wgpu's 256-byte `bytes_per_row` alignment (64 px * 4 bytes).
pub fn padded_rgba(bytes: &[u8], width: u32, height: u32, stride_px: u32) -> Vec<u8> {
    debug_assert!(stride_px >= width + 2 * IMAGE_ATLAS_GUTTER);
    let stride = stride_px as usize * 4;
    let mut out = vec![0u8; stride * (height as usize + 2)];
    let source_stride = (width * 4) as usize;
    let inner = width as usize * 4;
    let premultiply = |pixel: [u8; 4]| -> [u8; 4] {
        let alpha = pixel[3] as u16;
        [
            ((pixel[0] as u16 * alpha + 127) / 255) as u8,
            ((pixel[1] as u16 * alpha + 127) / 255) as u8,
            ((pixel[2] as u16 * alpha + 127) / 255) as u8,
            pixel[3],
        ]
    };
    for row in 0..height as usize {
        let source = &bytes[row * source_stride..(row + 1) * source_stride];
        let destination = (row + 1) * stride;
        let first_pixel = premultiply(source[..4].try_into().expect("4-byte pixel"));
        out[destination..destination + 4].copy_from_slice(&first_pixel);
        for (target, pixel) in out[destination + 4..destination + 4 + inner]
            .chunks_exact_mut(4)
            .zip(source.chunks_exact(4))
        {
            target.copy_from_slice(&premultiply(pixel.try_into().expect("4-byte pixel")));
        }
        let last_pixel = premultiply(
            source[source_stride - 4..]
                .try_into()
                .expect("4-byte pixel"),
        );
        out[destination + 4 + inner..destination + 8 + inner].copy_from_slice(&last_pixel);
    }
    let first = row_of(1, stride);
    let last = row_of(height as usize, stride);
    out.copy_within(first..first + stride, 0);
    let after_last = row_of(height as usize + 1, stride);
    out.copy_within(last..last + stride, after_last);
    out
}

pub fn row_of(row: usize, stride: usize) -> usize {
    row * stride
}

/// Resolves one `ImageCell` slice into an uploaded atlas placement and the
/// instance quad that draws it. Returns `None` when the slice has no usable
/// pixels or when atlas pressure left no room for it.
///
/// Placement resolution runs strictly before any payload read or decode: a
/// resident placement is a map lookup, and an encoded payload is read and
/// decoded at most once per prepare (memoized by image identity) no matter
/// how many cell slices reference it.
pub fn process_image_slice(
    atlas: &mut ImageAtlasManager,
    queue: &wgpu::Queue,
    image_texture: &wgpu::Texture,
    image_cell: &ImageCell,
    quad: [f32; 4],
) -> Option<ImageInstance> {
    let image_data: &Arc<ImageData> = image_cell.image_data();
    let identity = image_data.hash();

    // Resident placement fast path for still-encoded images: the payload
    // never changes under an identity (in-place kitty edits only touch
    // decoded RGBA storage), so a known-resident key skips the lease read
    // and full decode entirely.
    if let Some(EncodedPlacement::Still(key)) =
        atlas.encoded_placements.get(&identity).copied()
    {
        if let Some(entry) = atlas.entries.get_mut(&key) {
            entry.last_used = atlas.generation;
            let rect = entry.rect;
            return Some(image_instance_for(image_cell, atlas, rect, quad));
        }
    }

    let guard = image_data.data();
    let from_encoded = matches!(
        &*guard,
        ImageDataType::EncodedFile(_) | ImageDataType::EncodedLease(_)
    );
    let (width, height, frame, content): (u32, u32, u32, [u8; 32]) = match &*guard {
        ImageDataType::Rgba8 {
            width, height, hash, ..
        } => (*width, *height, 0, *hash),
        ImageDataType::AnimRgba8 {
            width,
            height,
            frames,
            durations,
            hashes,
        } => {
            if frames.is_empty() {
                return None;
            }
            let frame = if frames.len() > 1 {
                atlas.frame_index_for(identity, durations).min(frames.len() - 1)
            } else {
                0
            };
            (
                *width,
                *height,
                frame as u32,
                hashes.get(frame).copied().unwrap_or([0; 32]),
            )
        }
        ImageDataType::EncodedFile(bytes) => {
            // The closure defers the byte clone until a memo miss, so cell
            // slices after the first never copy the payload.
            atlas.decode_memoized(identity, || Ok(bytes.clone()))?;
            atlas.encoded_frame_meta(identity)?
        }
        ImageDataType::EncodedLease(lease) => {
            atlas.decode_memoized(identity, || {
                lease
                    .get_data()
                    .map_err(|error| format!("image lease data unavailable: {error:#}"))
            })?;
            atlas.encoded_frame_meta(identity)?
        }
    };
    if width == 0 || height == 0 {
        return None;
    }
    let key = ImageCacheKey {
        hash: identity,
        content,
        frame,
        width,
        height,
    };
    if let Some(entry) = atlas.entries.get_mut(&key) {
        entry.last_used = atlas.generation;
        let rect = entry.rect;
        return Some(image_instance_for(image_cell, atlas, rect, quad));
    }

    // Cache miss: fetch this frame's byte payload. RGBA payloads borrow
    // straight out of the shared ImageData, decoded ones out of the memo.
    let frame_index = frame as usize;
    let raw: &[u8] = match &*guard {
        ImageDataType::Rgba8 { data, .. } => data.as_slice(),
        ImageDataType::AnimRgba8 { frames, .. } => frames
            .get(frame_index)
            .map(|frame| &frame[..])
            .unwrap_or(&[]),
        _ => {
            let decoded = atlas.decoded.get(&identity)?;
            match decoded {
                ImageDataType::Rgba8 { data, .. } => data.as_slice(),
                ImageDataType::AnimRgba8 { frames, .. } => frames
                    .get(frame_index)
                    .map(|frame| &frame[..])
                    .unwrap_or(&[]),
                _ => return None,
            }
        }
    };
    let expected = width as usize * height as usize * 4;
    if raw.len() < expected {
        log::warn!(
            "image payload is {} bytes but {}x{} needs {expected}; skipping slice",
            raw.len(),
            width,
            height,
        );
        return None;
    }

    // Decimate by powers of two until the image fits the atlas even alone;
    // the image-relative UV mapping is unaffected by whole-image scaling.
    let mut factor = 1u32;
    while (width.div_ceil(factor) + 2 * IMAGE_ATLAS_GUTTER)
        .next_multiple_of(IMAGE_UPLOAD_ROW_GRANULARITY)
        > atlas.width
        || height.div_ceil(factor) + 2 * IMAGE_ATLAS_GUTTER > atlas.height
    {
        factor = factor.checked_mul(2)?;
    }
    let (alloc_width, alloc_height) = if factor == 1 {
        (width, height)
    } else {
        (width.div_ceil(factor), height.div_ceil(factor))
    };
    // Pad the upload row stride so `bytes_per_row` stays 256-byte aligned
    // (wgpu validation); the packer reserves exactly this block width.
    let upload_stride_px = (alloc_width + 2 * IMAGE_ATLAS_GUTTER)
        .next_multiple_of(IMAGE_UPLOAD_ROW_GRANULARITY);
    let upload: FramePixels = if factor == 1 {
        padded_rgba(raw, alloc_width, alloc_height, upload_stride_px)
    } else {
        let scaled = decimate_rgba(raw, width, height, factor);
        padded_rgba(&scaled, alloc_width, alloc_height, upload_stride_px)
    };

    let Some(rect) = atlas.allocate_with_eviction(alloc_width, alloc_height) else {
        atlas.skipped += 1;
        return None;
    };
    let outer = rect.outer();
    debug_assert_eq!(outer.width, upload_stride_px);
    queue.write_texture(
        wgpu::TexelCopyTextureInfo {
            texture: image_texture,
            mip_level: 0,
            origin: wgpu::Origin3d {
                x: outer.x,
                y: outer.y,
                z: 0,
            },
            aspect: wgpu::TextureAspect::All,
        },
        upload.as_slice(),
        wgpu::TexelCopyBufferLayout {
            offset: 0,
            bytes_per_row: Some(upload_stride_px * 4),
            rows_per_image: Some(outer.height),
        },
        wgpu::Extent3d {
            width: upload_stride_px,
            height: outer.height,
            depth_or_array_layers: 1,
        },
    );
    atlas.entries.insert(
        key,
        ImageAtlasEntry {
            rect,
            last_used: atlas.generation,
        },
    );
    if from_encoded {
        // Remember where a still-encoded payload landed so later prepares
        // skip its decode; multi-frame animated payloads always decode to
        // advance, single-frame animation containers act as stills.
        let animated = match atlas.decoded.get(&identity) {
            Some(ImageDataType::AnimRgba8 { frames, .. }) => frames.len() > 1,
            _ => false,
        };
        atlas.encoded_placements.insert(
            identity,
            if animated {
                EncodedPlacement::Animated
            } else {
                EncodedPlacement::Still(key)
            },
        );
    }
    Some(image_instance_for(image_cell, atlas, rect, quad))
}

/// Builds the draw quad UVs for a slice: the cell's image-relative texture
/// coordinates mapped through the image's atlas placement.
pub fn image_instance_for(
    image_cell: &ImageCell,
    atlas: &ImageAtlasManager,
    rect: ImageAtlasRect,
    quad: [f32; 4],
) -> ImageInstance {
    let top_left = image_cell.top_left();
    let bottom_right = image_cell.bottom_right();
    let (mut u0, mut v0) = (top_left.x.into_inner(), top_left.y.into_inner());
    let (mut u1, mut v1) = (
        bottom_right.x.into_inner(),
        bottom_right.y.into_inner(),
    );
    if !(u0.is_finite() && u1.is_finite() && v0.is_finite() && v1.is_finite()) {
        u0 = 0.0;
        v0 = 0.0;
        u1 = 1.0;
        v1 = 1.0;
    }
    let (u_min, u_max) = (u0.min(u1), u0.max(u1));
    let (v_min, v_max) = (v0.min(v1), v0.max(v1));
    let uv = [
        (rect.x as f32 + u_min * rect.width as f32) / atlas.width as f32,
        (rect.y as f32 + v_min * rect.height as f32) / atlas.height as f32,
        (rect.x as f32 + u_max * rect.width as f32) / atlas.width as f32,
        (rect.y as f32 + v_max * rect.height as f32) / atlas.height as f32,
    ];
    ImageInstance { rect: quad, uv }
}

pub fn collect_image_instances(
    atlas: &mut ImageAtlasManager,
    queue: &wgpu::Queue,
    image_texture: &wgpu::Texture,
    terminal: &TerminalSnapshot,
    cell_dims: [f32; 2],
) -> Vec<(i32, u64, ImageInstance)> {
    let [cell_width, cell_height] = cell_dims;
    let mut collected = Vec::new();
    let mut sequence = 0u64;
    for cell in &terminal.cells {
        if cell.images.is_empty() || cell.row >= terminal.rows || cell.column >= terminal.columns {
            continue;
        }
        let x0 = cell.column as f32 * cell_width;
        let y0 = cell.row as f32 * cell_height;
        for image_cell in &cell.images {
            let (padding_left, padding_top, padding_right, padding_bottom) =
                image_cell.padding();
            let left = x0 + (padding_left as f32).min(cell_width);
            let top = y0 + (padding_top as f32).min(cell_height);
            let right = x0 + cell_width - (padding_right as f32).min(cell_width);
            let bottom = y0 + cell_height - (padding_bottom as f32).min(cell_height);
            if right <= left || bottom <= top {
                continue;
            }
            if let Some(instance) = process_image_slice(
                atlas,
                queue,
                image_texture,
                image_cell,
                [left, top, right, bottom],
            ) {
                collected.push((image_cell.z_index(), sequence, instance));
                sequence += 1;
            }
        }
    }
    collected
}

/// Prepares every visible image slice for one frame: uploads new atlas
/// placements, returns draw-ready instances ordered deep (beneath cell
/// backgrounds), behind-text, then overlay.
pub fn prepare_image_instances(
    atlas: &mut ImageAtlasManager,
    queue: &wgpu::Queue,
    image_texture: &wgpu::Texture,
    terminal: &TerminalSnapshot,
    cell_dims: [f32; 2],
) -> PreparedImages {
    // Per-prepare decode memo for encoded payloads; slices share one decode
    // within a pass, and the memo never outlives this prepare.
    atlas.decoded.clear();
    atlas.begin_generation();
    let mut collected =
        collect_image_instances(atlas, queue, image_texture, terminal, cell_dims);
    if atlas.skipped > 0 {
        // The atlas ran dry while visible imagery was streaming in. One
        // rebuild from an empty packer can fix interleaved LRU fights. If a
        // rebuild already failed to place the full visible set last prepare,
        // the set genuinely exceeds the atlas: keep resident entries instead
        // of resetting again, which would re-upload every fitting image on
        // every redraw while the overflow lasts. This never aborts the
        // session; worst case a slice is skipped until space frees up.
        if !atlas.exhausted {
            atlas.reset();
            atlas.begin_generation();
            collected = collect_image_instances(atlas, queue, image_texture, terminal, cell_dims);
        }
        if atlas.skipped > 0 && atlas.warn_backoff == 0 {
            log::warn!(
                "image atlas exhausted: {} visible image slices left unplaced in {}x{}",
                atlas.skipped,
                atlas.width,
                atlas.height,
            );
        }
        atlas.warn_backoff = (atlas.warn_backoff + 1) % 100;
        atlas.exhausted = atlas.skipped > 0;
    } else {
        atlas.exhausted = false;
    }
    atlas.finish_generation();
    // The decode memo is per-prepare bookkeeping; drop it before the GPU
    // work so large decoded frames never linger between redraws.
    atlas.decoded.clear();

    collected.sort_by_key(|(z_index, sequence, _)| (*z_index, *sequence));
    if collected.len() > MAX_IMAGE_INSTANCES {
        log::warn!("truncating image instances at {MAX_IMAGE_INSTANCES}");
        collected.truncate(MAX_IMAGE_INSTANCES);
    }
    let deep_count = collected
        .iter()
        .take_while(|(z_index, _, _)| *z_index < DEEP_IMAGE_Z_THRESHOLD)
        .count();
    let behind_count = collected[deep_count..]
        .iter()
        .take_while(|(z_index, _, _)| *z_index < 0)
        .count();
    PreparedImages {
        instances: collected
            .into_iter()
            .map(|(_, _, instance)| instance)
            .collect(),
        deep_count,
        behind_count,
    }
}

