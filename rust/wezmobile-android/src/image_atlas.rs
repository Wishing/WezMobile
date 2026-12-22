use crate::*;


/// Safe in-memory footprint for any image variant. `ImageData::len()` panics
/// on an empty `AnimRgba8` frame list, which a malformed payload can produce.
pub(crate) fn image_data_type_len(data: &ImageDataType) -> usize {
    match data {
        ImageDataType::EncodedFile(bytes) => bytes.len(),
        ImageDataType::EncodedLease(_) => 0,
        ImageDataType::Rgba8 { data, .. } => data.len(),
        ImageDataType::AnimRgba8 { frames, .. } => frames.iter().map(Vec::len).sum(),
    }
}
/// Kitty images at or below this z (upstream: `i32::MIN / 2`) render beneath

#[repr(C)]
#[derive(Clone, Copy, Debug, bytemuck::Pod, bytemuck::Zeroable)]
pub(crate) struct ImageInstance {
    /// Quad rect in surface pixels, y down: x0, y0, x1, y1.
    pub(crate) rect: [f32; 4],
    /// Source rect inside the RGBA image atlas: u0, v0, u1, v1.
    pub(crate) uv: [f32; 4],
}

/// Cache key for one uploaded animation frame of one image.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Hash)]
pub(crate) struct ImageCacheKey {
    /// `ImageData::hash()` — the image identity shared by every cell slice
    /// of a placement. Captured at creation time, so it never changes even
    /// when kitty edits mutate the pixel bytes in place.
    pub(crate) hash: [u8; 32],
    /// Content hash of the exact uploaded pixels (`Rgba8.hash` or
    /// `AnimRgba8.hashes[frame]`, refreshed upstream on every in-place
    /// edit), so an edited frame uploads into a fresh placement instead of
    /// keep displaying the stale one.
    pub(crate) content: [u8; 32],
    pub(crate) frame: u32,
    pub(crate) width: u32,
    pub(crate) height: u32,
}

#[derive(Clone, Copy, Debug)]
pub(crate) struct ImageAtlasRect {
    pub(crate) x: u32,
    pub(crate) y: u32,
    pub(crate) width: u32,
    pub(crate) height: u32,
}

impl ImageAtlasRect {
    /// The placement block including the sampling gutter, rounded to the
    /// upload row granularity exactly as the packer reserved it.
    pub(crate) fn outer(self) -> ImageAtlasRect {
        ImageAtlasRect {
            x: self.x.saturating_sub(IMAGE_ATLAS_GUTTER),
            y: self.y.saturating_sub(IMAGE_ATLAS_GUTTER),
            width: (self.width + 2 * IMAGE_ATLAS_GUTTER)
                .next_multiple_of(IMAGE_UPLOAD_ROW_GRANULARITY),
            height: self.height + 2 * IMAGE_ATLAS_GUTTER,
        }
    }
}

pub(crate) struct ImageAtlasEntry {
    pub(crate) rect: ImageAtlasRect,
    pub(crate) last_used: u64,
}

#[derive(Clone, Copy)]
pub(crate) struct ImageShelf {
    pub(crate) y: u32,
    pub(crate) height: u32,
    pub(crate) used_x: u32,
}

/// CPU-side bookkeeping for the RGBA image atlas: a shelf packer plus an
/// LRU-evicted entry map. Entries are (image identity, animation frame);
/// pixels live only in the GPU texture, so the cache is bounded by the atlas
/// footprint no matter how many images the terminal produces.
pub(crate) struct ImageAtlasManager {
    pub(crate) entries: HashMap<ImageCacheKey, ImageAtlasEntry>,
    /// Blocks released by eviction, usable for same-or-smaller placements.
    pub(crate) free: Vec<ImageAtlasRect>,
    pub(crate) shelves: Vec<ImageShelf>,
    pub(crate) bump_y: u32,
    pub(crate) generation: u64,
    pub(crate) width: u32,
    pub(crate) height: u32,
    /// Wall-clock start per animated image, driving frame selection.
    pub(crate) anim_started: HashMap<[u8; 32], Instant>,
    /// Frame chosen once per image and prepare; all slices of a frame agree.
    pub(crate) frame_for_prepare: HashMap<[u8; 32], usize>,
    /// Earliest moment a visible animation wants its next frame drawn.
    pub(crate) next_frame_due: Option<Instant>,
    /// Encoded payloads decoded during the current prepare, memoized by
    /// image identity so every cell slice of one image shares a single
    /// decode. Cleared with the prepare.
    pub(crate) decoded: HashMap<[u8; 32], ImageDataType>,
    /// Decoded frame metadata resolved once per encoded image and prepare.
    pub(crate) encoded_frame_for_prepare: HashMap<[u8; 32], (u32, u32, u32, [u8; 32])>,
    /// Where the pixels of a still-encoded image were last uploaded, so
    /// later prepares resolve resident placements without re-reading and
    /// re-decoding the payload. Animated encoded images always decode (they
    /// must, to advance frames).
    pub(crate) encoded_placements: HashMap<[u8; 32], EncodedPlacement>,
    /// True when the previous prepare still could not place every visible
    /// slice after a rebuild attempt; suppresses further cache-wiping
    /// rebuilds until a prepare fits again.
    pub(crate) exhausted: bool,
    /// Placements dropped this prepare because the atlas was exhausted.
    pub(crate) skipped: usize,
    /// Prepares since the last "atlas exhausted" warning.
    pub(crate) warn_backoff: u32,
}

/// Learned placement state for a still-encoded image payload.
#[derive(Clone, Copy)]
pub(crate) enum EncodedPlacement {
    /// The uploaded key of a single-frame image; resident keys skip decode.
    Still(ImageCacheKey),
    /// The payload decodes to an animation and must decode every prepare.
    Animated,
}

impl ImageAtlasManager {
    pub(crate) fn new(width: u32, height: u32) -> Self {
        Self {
            entries: HashMap::new(),
            free: Vec::new(),
            shelves: Vec::new(),
            bump_y: 0,
            generation: 0,
            width,
            height,
            anim_started: HashMap::new(),
            frame_for_prepare: HashMap::new(),
            next_frame_due: None,
            decoded: HashMap::new(),
            encoded_frame_for_prepare: HashMap::new(),
            encoded_placements: HashMap::new(),
            exhausted: false,
            skipped: 0,
            warn_backoff: 0,
        }
    }

    pub(crate) fn begin_generation(&mut self) {
        self.generation += 1;
        self.skipped = 0;
        self.frame_for_prepare.clear();
        self.encoded_frame_for_prepare.clear();
        self.next_frame_due = None;
    }

    /// Allocates an inner (gutter-excluded) rect for `width` x `height`.
    /// The reserved block is rounded up to the upload row granularity; the
    /// returned rect describes only the image area so UVs stay exact.
    pub(crate) fn allocate(&mut self, width: u32, height: u32) -> Option<ImageAtlasRect> {
        let padded_width = (width.checked_add(2 * IMAGE_ATLAS_GUTTER)?)
            .next_multiple_of(IMAGE_UPLOAD_ROW_GRANULARITY);
        let padded_height = height.checked_add(2 * IMAGE_ATLAS_GUTTER)?;
        if padded_width > self.width || padded_height > self.height {
            return None;
        }
        if let Some(index) = self
            .free
            .iter()
            .position(|block| block.width >= padded_width && block.height >= padded_height)
        {
            let block = self.free.swap_remove(index);
            if block.width > padded_width {
                // Keep the unused tail of the block available; it is a whole
                // row-granularity multiple, so later placements can use it.
                self.free.push(ImageAtlasRect {
                    x: block.x + padded_width,
                    y: block.y,
                    width: block.width - padded_width,
                    height: block.height,
                });
            }
            return Some(ImageAtlasRect {
                x: block.x + IMAGE_ATLAS_GUTTER,
                y: block.y + IMAGE_ATLAS_GUTTER,
                width,
                height,
            });
        }
        if let Some(shelf) = self.shelves.last_mut() {
            if shelf.height >= padded_height && shelf.used_x + padded_width <= self.width {
                let x = shelf.used_x;
                shelf.used_x += padded_width;
                return Some(ImageAtlasRect {
                    x: x + IMAGE_ATLAS_GUTTER,
                    y: shelf.y + IMAGE_ATLAS_GUTTER,
                    width,
                    height,
                });
            }
        }
        if self.bump_y + padded_height <= self.height {
            let y = self.bump_y;
            self.bump_y += padded_height;
            self.shelves.push(ImageShelf {
                y,
                height: padded_height,
                used_x: padded_width,
            });
            return Some(ImageAtlasRect {
                x: IMAGE_ATLAS_GUTTER,
                y: y + IMAGE_ATLAS_GUTTER,
                width,
                height,
            });
        }
        None
    }

    /// Allocates after evicting least-recently-used entries that no visible
    /// cell referenced this generation. Returning `None` means even every
    /// dead entry freed could not satisfy the request.
    pub(crate) fn allocate_with_eviction(&mut self, width: u32, height: u32) -> Option<ImageAtlasRect> {
        if let Some(rect) = self.allocate(width, height) {
            return Some(rect);
        }
        let mut dead: Vec<(ImageCacheKey, u64)> = self
            .entries
            .iter()
            .filter(|(_, entry)| entry.last_used < self.generation)
            .map(|(key, entry)| (*key, entry.last_used))
            .collect();
        dead.sort_by_key(|(_, last_used)| *last_used);
        for (key, _) in dead {
            let Some(entry) = self.entries.remove(&key) else {
                continue;
            };
            let placement_matches = matches!(
                self.encoded_placements.get(&key.hash),
                Some(EncodedPlacement::Still(stored)) if *stored == key
            );
            if placement_matches {
                // The resident fast path pointed at the evicted placement;
                // drop it so the next prepare re-decodes and re-uploads.
                self.encoded_placements.remove(&key.hash);
            }
            self.free.push(entry.rect.outer());
            if let Some(rect) = self.allocate(width, height) {
                return Some(rect);
            }
        }
        None
    }

    /// Drops all placements. Used under extreme atlas pressure so the whole
    /// visible set can be re-uploaded contiguously next pass instead of
    /// thrashing one eviction at a time.
    pub(crate) fn reset(&mut self) {
        self.entries.clear();
        self.free.clear();
        self.shelves.clear();
        self.bump_y = 0;
        self.frame_for_prepare.clear();
        self.encoded_frame_for_prepare.clear();
        self.encoded_placements.clear();
        self.decoded.clear();
        self.exhausted = false;
    }

    /// Prune only after visiting every visible slice. Replacing a frame can
    /// evict the previous placement before its replacement is inserted.
    pub(crate) fn finish_generation(&mut self) {
        let selected = &self.frame_for_prepare;
        self.anim_started.retain(|hash, _| selected.contains_key(hash));
    }

    /// Returns the animation frame a wall-clock reader should display right
    /// now, recording when the following frame becomes due. Non-animated
    /// images report frame 0 and set no deadline.
    pub(crate) fn frame_index_for(&mut self, hash: [u8; 32], durations: &[Duration]) -> usize {
        Self::select_frame(
            &mut self.anim_started,
            &mut self.frame_for_prepare,
            &mut self.next_frame_due,
            hash,
            durations,
        )
    }

    pub(crate) fn select_frame(
        anim_started: &mut HashMap<[u8; 32], Instant>,
        frame_for_prepare: &mut HashMap<[u8; 32], usize>,
        next_frame_due: &mut Option<Instant>,
        hash: [u8; 32],
        durations: &[Duration],
    ) -> usize {
        if durations.is_empty() {
            return 0;
        }
        if let Some(&frame) = frame_for_prepare.get(&hash) {
            return frame;
        }
        let total: Duration = durations
            .iter()
            .map(|duration| (*duration).max(MIN_IMAGE_FRAME_DURATION))
            .sum();
        if total.is_zero() {
            return 0;
        }
        let now = Instant::now();
        let started = *anim_started.entry(hash).or_insert(now);
        let mut elapsed = now.saturating_duration_since(started);
        if elapsed >= total {
            elapsed = Duration::from_nanos(elapsed.as_nanos().rem_euclid(total.as_nanos()) as u64);
        }
        let mut frame = 0;
        let mut remaining = elapsed;
        let mut time_to_next_frame = total - elapsed;
        for (index, duration) in durations.iter().enumerate() {
            let duration = (*duration).max(MIN_IMAGE_FRAME_DURATION);
            if remaining < duration {
                frame = index;
                time_to_next_frame = duration - remaining;
                break;
            }
            remaining -= duration;
        }
        let due = now + time_to_next_frame;
        *next_frame_due = Some(match *next_frame_due {
            Some(existing) => existing.min(due),
            None => due,
        });
        frame_for_prepare.insert(hash, frame);
        frame
    }

    /// Decodes an encoded payload at most once per prepare; every cell slice
    /// of an image shares the decoded pixels. Failed decodes are memoized too.
    pub(crate) fn decode_memoized(
        &mut self,
        identity: [u8; 32],
        load: impl FnOnce() -> std::result::Result<Vec<u8>, String>,
    ) -> Option<()> {
        if !self.decoded.contains_key(&identity) {
            let bytes = load().unwrap_or_else(|error| {
                log::warn!("{error}");
                Vec::new()
            });
            let decoded = if bytes.len() > MAX_ENCODED_IMAGE_BYTES {
                log::warn!(
                    "skipping inline image: {} encoded bytes exceeds {} byte limit",
                    bytes.len(),
                    MAX_ENCODED_IMAGE_BYTES
                );
                ImageDataType::placeholder()
            } else {
                let encoded = ImageDataType::EncodedFile(bytes);
                let too_many_pixels = encoded
                    .dimensions()
                    .map(|(width, height)| {
                        u64::from(width) * u64::from(height) * 4
                            > MAX_DECODED_IMAGE_BYTES as u64
                    })
                    .unwrap_or(false);
                if too_many_pixels {
                    log::warn!(
                        "skipping inline image: dimensions exceed {} byte decoded limit",
                        MAX_DECODED_IMAGE_BYTES
                    );
                    ImageDataType::placeholder()
                } else {
                    let decoded = encoded.decode();
                    let decoded_len = image_data_type_len(&decoded);
                    if decoded_len > MAX_DECODED_IMAGE_BYTES {
                        log::warn!(
                            "skipping inline image: {} decoded bytes exceeds {} byte limit",
                            decoded_len,
                            MAX_DECODED_IMAGE_BYTES
                        );
                        ImageDataType::placeholder()
                    } else {
                        decoded
                    }
                }
            };
            self.decoded.insert(identity, decoded);
        }
        match self.decoded.get(&identity)? {
            ImageDataType::Rgba8 { .. } | ImageDataType::AnimRgba8 { .. } => Some(()),
            // decode() kept the bytes encoded because it did not recognize
            // the payload; there is nothing renderable.
            _ => None,
        }
    }

    /// Resolves one decoded image's current placement key once per prepare.
    pub(crate) fn encoded_frame_meta(&mut self, identity: [u8; 32]) -> Option<(u32, u32, u32, [u8; 32])> {
        if let Some(&metadata) = self.encoded_frame_for_prepare.get(&identity) {
            return Some(metadata);
        }
        let metadata = match self.decoded.get(&identity)? {
            ImageDataType::Rgba8 {
                width, height, hash, ..
            } => (*width, *height, 0, *hash),
            ImageDataType::AnimRgba8 {
                width,
                height,
                hashes,
                durations,
                ..
            } => {
                if hashes.is_empty() {
                    return None;
                }
                let frame = if hashes.len() > 1 {
                    Self::select_frame(
                        &mut self.anim_started,
                        &mut self.frame_for_prepare,
                        &mut self.next_frame_due,
                        identity,
                        durations,
                    )
                    .min(hashes.len() - 1)
                } else {
                    0
                };
                (*width, *height, frame as u32, hashes[frame])
            }
            _ => return None,
        };
        self.encoded_frame_for_prepare.insert(identity, metadata);
        Some(metadata)
    }
}

/// Pixel bytes for one animation frame, ready for atlas upload.
pub(crate) type FramePixels = Vec<u8>;

pub(crate) fn decimate_rgba(data: &[u8], width: u32, height: u32, factor: u32) -> Vec<u8> {
    let out_width = width.div_ceil(factor);
    let out_height = height.div_ceil(factor);
    let mut out = Vec::with_capacity((out_width * out_height * 4) as usize);
    for out_y in 0..out_height {
        let source_y = out_y * factor;
        let rows = factor.min(height.saturating_sub(source_y)).max(1);
        for out_x in 0..out_width {
            let source_x = out_x * factor;
            let columns = factor.min(width.saturating_sub(source_x)).max(1);
            // Average in premultiplied alpha so transparent borders do not
            // bleed dark fringes into visible pixels; the result is emitted
            // as straight alpha below.
            let mut sum = [0u64; 4];
            for y in 0..rows {
                for x in 0..columns {
                    let offset =
                        (((source_y + y) * width + (source_x + x)) * 4) as usize;
                    let pixel = &data[offset..offset + 4];
                    let alpha = u64::from(pixel[3]);
                    sum[0] += u64::from(pixel[0]) * alpha;
                    sum[1] += u64::from(pixel[1]) * alpha;
                    sum[2] += u64::from(pixel[2]) * alpha;
                    sum[3] += alpha;
                }
            }
            let count = (rows * columns) as u64;
            // Back to straight alpha: padded_rgba premultiplies exactly once
            // on upload, and division by summed alpha recovers the averaged
            // color losslessly (sum[c] <= 255 * sum[a]).
            if sum[3] == 0 {
                out.extend_from_slice(&[0, 0, 0, 0]);
            } else {
                out.push((sum[0] / sum[3]) as u8);
                out.push((sum[1] / sum[3]) as u8);
                out.push((sum[2] / sum[3]) as u8);
                out.push((sum[3] / count) as u8);
            }
        }
    }
    out
}

