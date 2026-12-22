use crate::*;

#[repr(C)]
#[derive(Clone, Copy, bytemuck::Pod, bytemuck::Zeroable)]
pub(crate) struct ViewUniform {
    pub(crate) resolution: [f32; 2],
    pub(crate) cell_size: [f32; 2],
    pub(crate) cursor_cell: [f32; 2],
    pub(crate) padding: [f32; 2],
    pub(crate) terminal_size: [u32; 2],
    /// 0 renders the background layer, 1 the text layer; see shader.wgsl.
    pub(crate) mode: u32,
    pub(crate) _pad: u32,
    /// Android's default terminal cell background (black), used only while
    /// deep negative-z imagery is visible to leave default cells unpainted.
    pub(crate) default_background: [f32; 3],
    /// 1 lets the background pass leave cells matching `default_background`
    /// unpainted; 0 paints every cell opaquely (no deep imagery present).
    pub(crate) skip_default_background: u32,
}

#[repr(C)]
#[derive(Clone, Copy, Debug, bytemuck::Pod, bytemuck::Zeroable)]
pub(crate) struct CellRenderData {
    pub(crate) atlas_min: [f32; 2],
    pub(crate) atlas_max: [f32; 2],
    pub(crate) glyph_origin: [f32; 2],
    pub(crate) glyph_size: [f32; 2],
    pub(crate) foreground: [f32; 4],
    pub(crate) background: [f32; 4],
    pub(crate) flags: [u32; 4],
}

impl Default for CellRenderData {
    fn default() -> Self {
        Self {
            atlas_min: [0.0; 2],
            atlas_max: [0.0; 2],
            glyph_origin: [0.0; 2],
            glyph_size: [0.0; 2],
            foreground: [0.84, 0.88, 0.94, 1.0],
            background: [0.0, 0.0, 0.0, 1.0],
            flags: [0; 4],
        }
    }
}

/// One instanced image-slice quad; matches `ImageInstance` in shader.wgsl.
#[repr(C)]

pub(crate) struct NativeWindowOwner {
    pub(crate) ptr: NonNull<c_void>,
}

impl Drop for NativeWindowOwner {
    fn drop(&mut self) {
        // SAFETY: ANativeWindow_fromSurface acquired one reference and this
        // owner releases exactly that reference after the wgpu Surface drops.
        unsafe { ANativeWindow_release(self.ptr.as_ptr()) };
        log::debug!("released ANativeWindow");
    }
}

#[derive(Clone, Copy)]
pub(crate) struct AndroidWindowHandle {
    pub(crate) ptr: NonNull<c_void>,
}

impl HasWindowHandle for AndroidWindowHandle {
    fn window_handle(&self) -> std::result::Result<WindowHandle<'_>, HandleError> {
        let handle = AndroidNdkWindowHandle::new(self.ptr);
        // SAFETY: NativeWindowOwner keeps this pointer alive for the complete
        // lifetime of the wgpu Surface created from this handle.
        unsafe {
            Ok(WindowHandle::borrow_raw(RawWindowHandle::AndroidNdk(
                handle,
            )))
        }
    }
}

impl HasDisplayHandle for AndroidWindowHandle {
    fn display_handle(&self) -> std::result::Result<DisplayHandle<'_>, HandleError> {
        // Android's raw display handle carries no borrowed data.
        unsafe {
            Ok(DisplayHandle::borrow_raw(RawDisplayHandle::Android(
                AndroidDisplayHandle::new(),
            )))
        }
    }
}

pub(crate) struct Renderer {
    // Field order matters: wgpu resources and Surface drop before the native
    // window owner releases the ANativeWindow reference.
    pub(crate) surface: wgpu::Surface<'static>,
    pub(crate) device: wgpu::Device,
    pub(crate) queue: wgpu::Queue,
    /// Fullscreen background-layer pass (opaque cell backgrounds).
    pub(crate) background_pipeline: wgpu::RenderPipeline,
    /// Fullscreen text-layer pass (alpha-blended glyphs, rules, cursor).
    pub(crate) text_pipeline: wgpu::RenderPipeline,
    /// Instanced image-slice pass (alpha-blended quads).
    pub(crate) image_pipeline: wgpu::RenderPipeline,
    /// View uniforms for the background pass (`mode = 0`).
    pub(crate) uniform_buffer: wgpu::Buffer,
    /// View uniforms for the text pass (`mode = 1`).
    pub(crate) text_uniform_buffer: wgpu::Buffer,
    pub(crate) cell_buffer: wgpu::Buffer,
    pub(crate) atlas_texture: wgpu::Texture,
    pub(crate) _atlas_view: wgpu::TextureView,
    pub(crate) _atlas_sampler: wgpu::Sampler,
    pub(crate) view_bind_group: wgpu::BindGroup,
    pub(crate) text_view_bind_group: wgpu::BindGroup,
    pub(crate) image_atlas_texture: wgpu::Texture,
    pub(crate) _image_atlas_view: wgpu::TextureView,
    pub(crate) image_bind_group: wgpu::BindGroup,
    pub(crate) image_instance_buffer: wgpu::Buffer,
    pub(crate) image_atlas: ImageAtlasManager,
    pub(crate) image_instances: Vec<ImageInstance>,
    /// Leading `image_instances` entries with z below `i32::MIN / 2`, drawn
    /// beneath the opaque cell backgrounds.
    pub(crate) image_deep_count: usize,
    /// Following `image_instances` entries with z<0, drawn behind the text.
    pub(crate) image_behind_count: usize,
    pub(crate) surface_config: wgpu::SurfaceConfiguration,
    pub(crate) density_dpi: u32,
    pub(crate) zoom_percent: u32,
    pub(crate) font_set: FontSet,
    pub(crate) _instance: wgpu::Instance,
    pub(crate) _native_window: NativeWindowOwner,
}

impl Renderer {
    pub(crate) fn new(
        native_window: NonNull<c_void>,
        width: u32,
        height: u32,
        density_dpi: u32,
        terminal: &TerminalSnapshot,
    ) -> Result<Self> {
        let native_window_owner = NativeWindowOwner { ptr: native_window };
        let font_set = build_font_set(density_dpi)?;
        let raw_handle = AndroidWindowHandle { ptr: native_window };
        let instance = wgpu::Instance::new(&wgpu::InstanceDescriptor {
            backends: wgpu::Backends::VULKAN,
            ..Default::default()
        });
        let surface: wgpu::Surface<'static> = unsafe {
            instance.create_surface_unsafe(wgpu::SurfaceTargetUnsafe::from_window(&raw_handle)?)
        }
        .context("create wgpu Surface from ANativeWindow")?;

        let adapter = pollster::block_on(instance.request_adapter(&wgpu::RequestAdapterOptions {
            power_preference: wgpu::PowerPreference::HighPerformance,
            compatible_surface: Some(&surface),
            force_fallback_adapter: false,
        }))
        .context("request Vulkan adapter compatible with Android Surface")?;

        let adapter_info = adapter.get_info();
        log::info!(
            "adapter name={} backend={:?} type={:?} driver={} info={}",
            adapter_info.name,
            adapter_info.backend,
            adapter_info.device_type,
            adapter_info.driver,
            adapter_info.driver_info,
        );

        let (device, queue) = pollster::block_on(adapter.request_device(&wgpu::DeviceDescriptor {
            label: Some("wezmobile-device"),
            required_features: wgpu::Features::empty(),
            required_limits: wgpu::Limits::downlevel_defaults().using_resolution(adapter.limits()),
            memory_hints: wgpu::MemoryHints::MemoryUsage,
            trace: wgpu::Trace::Off,
        }))
        .context("request wgpu device")?;

        let capabilities = surface.get_capabilities(&adapter);
        let format = capabilities
            .formats
            .iter()
            .copied()
            .find(wgpu::TextureFormat::is_srgb)
            .or_else(|| capabilities.formats.first().copied())
            .ok_or_else(|| anyhow!("Android Surface reported no texture formats"))?;
        let alpha_mode = capabilities
            .alpha_modes
            .iter()
            .copied()
            .find(|mode| *mode == wgpu::CompositeAlphaMode::Opaque)
            .unwrap_or(wgpu::CompositeAlphaMode::Auto);
        let present_mode = if capabilities
            .present_modes
            .contains(&wgpu::PresentMode::Fifo)
        {
            wgpu::PresentMode::Fifo
        } else {
            *capabilities
                .present_modes
                .first()
                .ok_or_else(|| anyhow!("Android Surface reported no present modes"))?
        };

        let surface_config = wgpu::SurfaceConfiguration {
            usage: wgpu::TextureUsages::RENDER_ATTACHMENT,
            format,
            width: width.max(1),
            height: height.max(1),
            present_mode,
            alpha_mode,
            view_formats: vec![],
            desired_maximum_frame_latency: 2,
        };
        surface.configure(&device, &surface_config);

        let (skip_default_background, default_background) = deep_background_state(terminal);
        let uniform = Self::uniform(
            surface_config.width,
            surface_config.height,
            density_dpi,
            terminal,
            0,
            skip_default_background,
            default_background,
        );
        let uniform_buffer = device.create_buffer_init(&wgpu::util::BufferInitDescriptor {
            label: Some("wezmobile-view-uniform"),
            contents: bytemuck::bytes_of(&uniform),
            usage: wgpu::BufferUsages::UNIFORM | wgpu::BufferUsages::COPY_DST,
        });
        let text_uniform = Self::uniform(
            surface_config.width,
            surface_config.height,
            density_dpi,
            terminal,
            1,
            skip_default_background,
            default_background,
        );
        let text_uniform_buffer = device.create_buffer_init(&wgpu::util::BufferInitDescriptor {
            label: Some("wezmobile-text-view-uniform"),
            contents: bytemuck::bytes_of(&text_uniform),
            usage: wgpu::BufferUsages::UNIFORM | wgpu::BufferUsages::COPY_DST,
        });
        let cell_buffer = device.create_buffer(&wgpu::BufferDescriptor {
            label: Some("wezmobile-cell-render-data"),
            size: (MAX_TERMINAL_CELLS * std::mem::size_of::<CellRenderData>()) as u64,
            usage: wgpu::BufferUsages::STORAGE | wgpu::BufferUsages::COPY_DST,
            mapped_at_creation: false,
        });
        let atlas_texture = device.create_texture(&wgpu::TextureDescriptor {
            label: Some("wezmobile-glyph-atlas"),
            size: wgpu::Extent3d {
                width: GLYPH_ATLAS_WIDTH,
                height: GLYPH_ATLAS_HEIGHT,
                depth_or_array_layers: 1,
            },
            mip_level_count: 1,
            sample_count: 1,
            dimension: wgpu::TextureDimension::D2,
            format: wgpu::TextureFormat::R8Unorm,
            usage: wgpu::TextureUsages::TEXTURE_BINDING | wgpu::TextureUsages::COPY_DST,
            view_formats: &[],
        });
        let atlas_view = atlas_texture.create_view(&wgpu::TextureViewDescriptor::default());
        let atlas_sampler = device.create_sampler(&wgpu::SamplerDescriptor {
            label: Some("wezmobile-glyph-atlas-sampler"),
            address_mode_u: wgpu::AddressMode::ClampToEdge,
            address_mode_v: wgpu::AddressMode::ClampToEdge,
            address_mode_w: wgpu::AddressMode::ClampToEdge,
            mag_filter: wgpu::FilterMode::Linear,
            min_filter: wgpu::FilterMode::Linear,
            mipmap_filter: wgpu::FilterMode::Nearest,
            ..Default::default()
        });
        let view_layout = device.create_bind_group_layout(&wgpu::BindGroupLayoutDescriptor {
            label: Some("wezmobile-view-layout"),
            entries: &[
                wgpu::BindGroupLayoutEntry {
                    binding: 0,
                    visibility: wgpu::ShaderStages::FRAGMENT,
                    ty: wgpu::BindingType::Buffer {
                        ty: wgpu::BufferBindingType::Uniform,
                        has_dynamic_offset: false,
                        min_binding_size: None,
                    },
                    count: None,
                },
                wgpu::BindGroupLayoutEntry {
                    binding: 1,
                    visibility: wgpu::ShaderStages::FRAGMENT,
                    ty: wgpu::BindingType::Buffer {
                        ty: wgpu::BufferBindingType::Storage { read_only: true },
                        has_dynamic_offset: false,
                        min_binding_size: None,
                    },
                    count: None,
                },
                wgpu::BindGroupLayoutEntry {
                    binding: 2,
                    visibility: wgpu::ShaderStages::FRAGMENT,
                    ty: wgpu::BindingType::Texture {
                        sample_type: wgpu::TextureSampleType::Float { filterable: true },
                        view_dimension: wgpu::TextureViewDimension::D2,
                        multisampled: false,
                    },
                    count: None,
                },
                wgpu::BindGroupLayoutEntry {
                    binding: 3,
                    visibility: wgpu::ShaderStages::FRAGMENT,
                    ty: wgpu::BindingType::Sampler(wgpu::SamplerBindingType::Filtering),
                    count: None,
                },
            ],
        });
        let view_bind_group = device.create_bind_group(&wgpu::BindGroupDescriptor {
            label: Some("wezmobile-view-bind-group"),
            layout: &view_layout,
            entries: &[
                wgpu::BindGroupEntry {
                    binding: 0,
                    resource: uniform_buffer.as_entire_binding(),
                },
                wgpu::BindGroupEntry {
                    binding: 1,
                    resource: cell_buffer.as_entire_binding(),
                },
                wgpu::BindGroupEntry {
                    binding: 2,
                    resource: wgpu::BindingResource::TextureView(&atlas_view),
                },
                wgpu::BindGroupEntry {
                    binding: 3,
                    resource: wgpu::BindingResource::Sampler(&atlas_sampler),
                },
            ],
        });
        let text_view_bind_group = device.create_bind_group(&wgpu::BindGroupDescriptor {
            label: Some("wezmobile-text-view-bind-group"),
            layout: &view_layout,
            entries: &[
                wgpu::BindGroupEntry {
                    binding: 0,
                    resource: text_uniform_buffer.as_entire_binding(),
                },
                wgpu::BindGroupEntry {
                    binding: 1,
                    resource: cell_buffer.as_entire_binding(),
                },
                wgpu::BindGroupEntry {
                    binding: 2,
                    resource: wgpu::BindingResource::TextureView(&atlas_view),
                },
                wgpu::BindGroupEntry {
                    binding: 3,
                    resource: wgpu::BindingResource::Sampler(&atlas_sampler),
                },
            ],
        });
        let image_atlas_format = if format.is_srgb() {
            wgpu::TextureFormat::Rgba8UnormSrgb
        } else {
            wgpu::TextureFormat::Rgba8Unorm
        };
        let image_atlas_texture = device.create_texture(&wgpu::TextureDescriptor {
            label: Some("wezmobile-image-atlas"),
            size: wgpu::Extent3d {
                width: IMAGE_ATLAS_WIDTH,
                height: IMAGE_ATLAS_HEIGHT,
                depth_or_array_layers: 1,
            },
            mip_level_count: 1,
            sample_count: 1,
            dimension: wgpu::TextureDimension::D2,
            format: image_atlas_format,
            usage: wgpu::TextureUsages::TEXTURE_BINDING | wgpu::TextureUsages::COPY_DST,
            view_formats: &[],
        });
        let image_atlas_view = image_atlas_texture.create_view(&wgpu::TextureViewDescriptor::default());
        let image_layout = device.create_bind_group_layout(&wgpu::BindGroupLayoutDescriptor {
            label: Some("wezmobile-image-layout"),
            entries: &[
                wgpu::BindGroupLayoutEntry {
                    binding: 0,
                    visibility: wgpu::ShaderStages::VERTEX_FRAGMENT,
                    ty: wgpu::BindingType::Buffer {
                        ty: wgpu::BufferBindingType::Uniform,
                        has_dynamic_offset: false,
                        min_binding_size: None,
                    },
                    count: None,
                },
                wgpu::BindGroupLayoutEntry {
                    binding: 4,
                    visibility: wgpu::ShaderStages::FRAGMENT,
                    ty: wgpu::BindingType::Texture {
                        sample_type: wgpu::TextureSampleType::Float { filterable: true },
                        view_dimension: wgpu::TextureViewDimension::D2,
                        multisampled: false,
                    },
                    count: None,
                },
                wgpu::BindGroupLayoutEntry {
                    binding: 5,
                    visibility: wgpu::ShaderStages::FRAGMENT,
                    ty: wgpu::BindingType::Sampler(wgpu::SamplerBindingType::Filtering),
                    count: None,
                },
            ],
        });
        let image_bind_group = device.create_bind_group(&wgpu::BindGroupDescriptor {
            label: Some("wezmobile-image-bind-group"),
            layout: &image_layout,
            entries: &[
                wgpu::BindGroupEntry {
                    binding: 0,
                    resource: uniform_buffer.as_entire_binding(),
                },
                wgpu::BindGroupEntry {
                    binding: 4,
                    resource: wgpu::BindingResource::TextureView(&image_atlas_view),
                },
                wgpu::BindGroupEntry {
                    binding: 5,
                    resource: wgpu::BindingResource::Sampler(&atlas_sampler),
                },
            ],
        });
        let image_instance_buffer = device.create_buffer(&wgpu::BufferDescriptor {
            label: Some("wezmobile-image-instances"),
            size: (MAX_IMAGE_INSTANCES * std::mem::size_of::<ImageInstance>()) as u64,
            usage: wgpu::BufferUsages::VERTEX | wgpu::BufferUsages::COPY_DST,
            mapped_at_creation: false,
        });
        let shader = device.create_shader_module(wgpu::ShaderModuleDescriptor {
            label: Some("wezmobile-terminal-shader"),
            source: wgpu::ShaderSource::Wgsl(include_str!("shader.wgsl").into()),
        });
        let pipeline_layout = device.create_pipeline_layout(&wgpu::PipelineLayoutDescriptor {
            label: Some("wezmobile-pipeline-layout"),
            bind_group_layouts: &[&view_layout],
            push_constant_ranges: &[],
        });
        let image_pipeline_layout =
            device.create_pipeline_layout(&wgpu::PipelineLayoutDescriptor {
                label: Some("wezmobile-image-pipeline-layout"),
                bind_group_layouts: &[&image_layout],
                push_constant_ranges: &[],
            });
        let image_vertex_layout = wgpu::VertexBufferLayout {
            array_stride: std::mem::size_of::<ImageInstance>() as u64,
            step_mode: wgpu::VertexStepMode::Instance,
            attributes: &[
                wgpu::VertexAttribute {
                    format: wgpu::VertexFormat::Float32x4,
                    offset: 0,
                    shader_location: 0,
                },
                wgpu::VertexAttribute {
                    format: wgpu::VertexFormat::Float32x4,
                    offset: 16,
                    shader_location: 1,
                },
            ],
        };
        let background_pipeline = device.create_render_pipeline(&wgpu::RenderPipelineDescriptor {
            label: Some("wezmobile-background-pipeline"),
            layout: Some(&pipeline_layout),
            vertex: wgpu::VertexState {
                module: &shader,
                entry_point: Some("vs_main"),
                buffers: &[],
                compilation_options: wgpu::PipelineCompilationOptions::default(),
            },
            fragment: Some(wgpu::FragmentState {
                module: &shader,
                entry_point: Some("fs_main"),
                targets: &[Some(wgpu::ColorTargetState {
                    // Cells with default (modal) backgrounds report alpha 0
                    // while deep imagery is visible so it can show through;
                    // every other cell is opaque, which blends to the same
                    // result as the previous unblended pass.
                    format,
                    blend: Some(wgpu::BlendState::ALPHA_BLENDING),
                    write_mask: wgpu::ColorWrites::ALL,
                })],
                compilation_options: wgpu::PipelineCompilationOptions::default(),
            }),
            primitive: wgpu::PrimitiveState::default(),
            depth_stencil: None,
            multisample: wgpu::MultisampleState::default(),
            multiview: None,
            cache: None,
        });
        let text_pipeline = device.create_render_pipeline(&wgpu::RenderPipelineDescriptor {
            label: Some("wezmobile-text-pipeline"),
            layout: Some(&pipeline_layout),
            vertex: wgpu::VertexState {
                module: &shader,
                entry_point: Some("vs_main"),
                buffers: &[],
                compilation_options: wgpu::PipelineCompilationOptions::default(),
            },
            fragment: Some(wgpu::FragmentState {
                module: &shader,
                entry_point: Some("fs_main"),
                targets: &[Some(wgpu::ColorTargetState {
                    format,
                    blend: Some(wgpu::BlendState::ALPHA_BLENDING),
                    write_mask: wgpu::ColorWrites::ALL,
                })],
                compilation_options: wgpu::PipelineCompilationOptions::default(),
            }),
            primitive: wgpu::PrimitiveState::default(),
            depth_stencil: None,
            multisample: wgpu::MultisampleState::default(),
            multiview: None,
            cache: None,
        });
        let image_pipeline = device.create_render_pipeline(&wgpu::RenderPipelineDescriptor {
            label: Some("wezmobile-image-pipeline"),
            layout: Some(&image_pipeline_layout),
            vertex: wgpu::VertexState {
                module: &shader,
                entry_point: Some("vs_image_main"),
                buffers: &[image_vertex_layout],
                compilation_options: wgpu::PipelineCompilationOptions::default(),
            },
            fragment: Some(wgpu::FragmentState {
                module: &shader,
                entry_point: Some("fs_image_main"),
                targets: &[Some(wgpu::ColorTargetState {
                    // Atlas pixels are premultiplied on upload, so linear
                    // filtering and this blend keep transparent edges free
                    // of dark fringes.
                    format,
                    blend: Some(wgpu::BlendState::PREMULTIPLIED_ALPHA_BLENDING),
                    write_mask: wgpu::ColorWrites::ALL,
                })],
                compilation_options: wgpu::PipelineCompilationOptions::default(),
            }),
            primitive: wgpu::PrimitiveState::default(),
            depth_stencil: None,
            multisample: wgpu::MultisampleState::default(),
            multiview: None,
            cache: None,
        });

        log::info!(
            "configured native surface {}x{} density={} format={:?} present={:?}",
            surface_config.width,
            surface_config.height,
            density_dpi,
            surface_config.format,
            surface_config.present_mode,
        );

        let mut renderer = Self {
            surface,
            device,
            queue,
            background_pipeline,
            text_pipeline,
            image_pipeline,
            uniform_buffer,
            text_uniform_buffer,
            cell_buffer,
            atlas_texture,
            _atlas_view: atlas_view,
            _atlas_sampler: atlas_sampler,
            view_bind_group,
            text_view_bind_group,
            image_atlas_texture,
            _image_atlas_view: image_atlas_view,
            image_bind_group,
            image_instance_buffer,
            image_atlas: ImageAtlasManager::new(IMAGE_ATLAS_WIDTH, IMAGE_ATLAS_HEIGHT),
            image_instances: Vec::new(),
            image_deep_count: 0,
            image_behind_count: 0,
            surface_config,
            density_dpi,
            zoom_percent: TERMINAL_ZOOM_PERCENT.load(Ordering::SeqCst),
            font_set,
            _instance: instance,
            _native_window: native_window_owner,
        };
        renderer.upload_terminal(terminal, None)?;
        Ok(renderer)
    }

    pub(crate) fn uniform(
        width: u32,
        height: u32,
        density_dpi: u32,
        terminal: &TerminalSnapshot,
        mode: u32,
        skip_default_background: u32,
        default_background: [f32; 3],
    ) -> ViewUniform {
        let cell = cell_size(density_dpi);
        let y_shift = compute_ime_y_shift_px(
            height,
            cell[1],
            terminal,
            IME_OVERLAY_INSET_PX.load(Ordering::SeqCst),
        );
        LAST_IME_Y_SHIFT_PX.with(|slot| slot.set(y_shift));
        ViewUniform {
            resolution: [width.max(1) as f32, height.max(1) as f32],
            cell_size: cell,
            cursor_cell: [terminal.cursor_column as f32, terminal.cursor_row as f32],
            padding: [0.0, -y_shift],
            terminal_size: [terminal.columns as u32, terminal.rows as u32],
            mode,
            _pad: 0,
            default_background,
            skip_default_background,
        }
    }

    pub(crate) fn resize(
        &mut self,
        width: u32,
        height: u32,
        terminal: &TerminalSnapshot,
        selection: Option<CellSelection>,
    ) -> Result<()> {
        if width == 0 || height == 0 {
            return Ok(());
        }
        self.surface_config.width = width;
        self.surface_config.height = height;
        self.surface.configure(&self.device, &self.surface_config);
        self.upload_terminal(terminal, selection)?;
        log::debug!(
            "resized native surface to {}x{} terminal={}x{}",
            width,
            height,
            terminal.columns,
            terminal.rows,
        );
        Ok(())
    }

    pub(crate) fn upload_terminal(
        &mut self,
        terminal: &TerminalSnapshot,
        selection: Option<CellSelection>,
    ) -> Result<()> {
        let zoom_percent = TERMINAL_ZOOM_PERCENT.load(Ordering::SeqCst);
        if zoom_percent != self.zoom_percent {
            self.zoom_percent = zoom_percent;
            self.font_set = build_font_set(self.density_dpi)?;
            log::info!("rebuilt glyph fonts for terminal zoom {zoom_percent}%");
        }
        let (skip_default_background, default_background) = deep_background_state(terminal);
        let mut uniform = Self::uniform(
            self.surface_config.width,
            self.surface_config.height,
            self.density_dpi,
            terminal,
            0,
            skip_default_background,
            default_background,
        );
        self.queue
            .write_buffer(&self.uniform_buffer, 0, bytemuck::bytes_of(&uniform));
        uniform.mode = 1;
        self.queue
            .write_buffer(&self.text_uniform_buffer, 0, bytemuck::bytes_of(&uniform));
        let prepared = prepare_terminal(&mut self.font_set, terminal, self.density_dpi, selection)?;
        self.queue
            .write_buffer(&self.cell_buffer, 0, bytemuck::cast_slice(&prepared.cells));
        self.queue.write_texture(
            wgpu::TexelCopyTextureInfo {
                texture: &self.atlas_texture,
                mip_level: 0,
                origin: wgpu::Origin3d::ZERO,
                aspect: wgpu::TextureAspect::All,
            },
            prepared.atlas.pixels(),
            wgpu::TexelCopyBufferLayout {
                offset: 0,
                bytes_per_row: Some(GLYPH_ATLAS_WIDTH),
                rows_per_image: Some(GLYPH_ATLAS_HEIGHT),
            },
            wgpu::Extent3d {
                width: GLYPH_ATLAS_WIDTH,
                height: GLYPH_ATLAS_HEIGHT,
                depth_or_array_layers: 1,
            },
        );
        log_prepared_terminal(&prepared);

        // Terminal imagery: resolve every visible cell slice against the
        // image atlas, uploading placements that are not resident yet.
        let prepared_images = prepare_image_instances(
            &mut self.image_atlas,
            &self.queue,
            &self.image_atlas_texture,
            terminal,
            cell_size(self.density_dpi),
        );
        if !prepared_images.instances.is_empty() {
            self.queue.write_buffer(
                &self.image_instance_buffer,
                0,
                bytemuck::cast_slice(&prepared_images.instances),
            );
        }
        self.image_instances = prepared_images.instances;
        self.image_deep_count = prepared_images.deep_count;
        self.image_behind_count = prepared_images.behind_count;
        log::debug!(
            "prepared image instances total={} deep={} behind_text={} atlas_entries={}",
            self.image_instances.len(),
            self.image_deep_count,
            self.image_behind_count,
            self.image_atlas.entries.len(),
        );
        Ok(())
    }

    pub(crate) fn render(&mut self) -> Result<()> {
        let frame = match self.surface.get_current_texture() {
            Ok(frame) => frame,
            Err(wgpu::SurfaceError::Lost | wgpu::SurfaceError::Outdated) => {
                self.surface.configure(&self.device, &self.surface_config);
                self.surface
                    .get_current_texture()
                    .context("acquire frame after Surface reconfigure")?
            }
            Err(wgpu::SurfaceError::Timeout) => {
                log::warn!("timed out while acquiring Android Surface frame");
                return Ok(());
            }
            Err(wgpu::SurfaceError::OutOfMemory) => bail!("wgpu Surface is out of memory"),
            Err(error) => return Err(error).context("acquire Android Surface frame"),
        };
        let view = frame
            .texture
            .create_view(&wgpu::TextureViewDescriptor::default());
        let mut encoder = self
            .device
            .create_command_encoder(&wgpu::CommandEncoderDescriptor {
                label: Some("wezmobile-command-encoder"),
            });
        {
            let mut render_pass = encoder.begin_render_pass(&wgpu::RenderPassDescriptor {
                label: Some("wezmobile-terminal-pass"),
                color_attachments: &[Some(wgpu::RenderPassColorAttachment {
                    view: &view,
                    resolve_target: None,
                    ops: wgpu::Operations {
                        load: wgpu::LoadOp::Clear(wgpu::Color {
                            r: 0.0,
                            g: 0.0,
                            b: 0.0,
                            a: 1.0,
                        }),
                        store: wgpu::StoreOp::Store,
                    },
                })],
                depth_stencil_attachment: None,
                timestamp_writes: None,
                occlusion_query_set: None,
            });
            // 1. Deep imagery: z <= i32::MIN/2 belongs beneath cells with
            //    non-default background colors, so it composites over the
            //    cleared framebuffer before the background pass paints.
            let deep = self.image_deep_count;
            let behind = self.image_behind_count;
            let total = self.image_instances.len();
            let overlay = total - deep - behind;
            if deep > 0 {
                render_pass.set_pipeline(&self.image_pipeline);
                render_pass.set_bind_group(0, &self.image_bind_group, &[]);
                render_pass.set_vertex_buffer(
                    0,
                    self.image_instance_buffer
                        .slice(..(deep as u64) * std::mem::size_of::<ImageInstance>() as u64),
                );
                render_pass.draw(0..6, 0..deep as u32);
            }
            // 2. Background layer: opaque cell backgrounds. Cells painted in
            //    the modal default background stay transparent here so the
            //    deep layer beneath remains visible.
            render_pass.set_pipeline(&self.background_pipeline);
            render_pass.set_bind_group(0, &self.view_bind_group, &[]);
            render_pass.draw(0..3, 0..1);
            // 3. Terminal imagery with z<0 composites over backgrounds and
            //    underneath the text layer.
            if behind > 0 {
                render_pass.set_pipeline(&self.image_pipeline);
                render_pass.set_bind_group(0, &self.image_bind_group, &[]);
                let deep_bytes = (deep as u64) * std::mem::size_of::<ImageInstance>() as u64;
                render_pass.set_vertex_buffer(
                    0,
                    self.image_instance_buffer.slice(
                        deep_bytes..deep_bytes + (behind as u64) * std::mem::size_of::<ImageInstance>() as u64,
                    ),
                );
                render_pass.draw(0..6, 0..behind as u32);
            }
            // 4. Text layer: glyphs, rules, cursor, alpha-blended over
            //    whatever the earlier stages left beneath.
            render_pass.set_pipeline(&self.text_pipeline);
            render_pass.set_bind_group(0, &self.text_view_bind_group, &[]);
            render_pass.draw(0..3, 0..1);
            // 5. Terminal imagery with z>=0 sits on top of everything.
            if overlay > 0 {
                render_pass.set_pipeline(&self.image_pipeline);
                render_pass.set_bind_group(0, &self.image_bind_group, &[]);
                let behind_bytes =
                    ((deep + behind) as u64) * std::mem::size_of::<ImageInstance>() as u64;
                render_pass.set_vertex_buffer(
                    0,
                    self.image_instance_buffer
                        .slice(behind_bytes..behind_bytes + (overlay as u64) * std::mem::size_of::<ImageInstance>() as u64),
                );
                render_pass.draw(0..6, 0..overlay as u32);
            }
        }
        self.queue.submit(Some(encoder.finish()));
        frame.present();
        Ok(())
    }

    /// When the currently displayed animated imagery wants its next frame,
    /// if any. `None` means everything on screen is static.
    pub(crate) fn animation_due(&self) -> Option<Instant> {
        self.image_atlas.next_frame_due
    }
}
