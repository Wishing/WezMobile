use crate::*;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct MobileViewport {
    pub top: isize,
    pub live_top: isize,
    pub rows: usize,
    pub max_offset: usize,
}

pub fn mobile_viewport(
    dimensions: &RenderableDimensions,
    android_rows: usize,
    pinned_top: Option<isize>,
) -> MobileViewport {
    let rows = android_rows.max(1);
    // Another client can resize the same remote mux window after Android has
    // sent its preferred size.  In that case render the bottom-most rows that
    // physically fit on Android, rather than clipping the remote viewport's
    // bottom (and therefore its prompt) below the Surface.
    let hidden_remote_rows = dimensions.viewport_rows.saturating_sub(rows);
    let live_top = dimensions
        .physical_top
        .saturating_add(isize::try_from(hidden_remote_rows).unwrap_or(isize::MAX));
    let max_offset =
        usize::try_from(live_top.saturating_sub(dimensions.scrollback_top)).unwrap_or(0);
    let oldest_top = live_top.saturating_sub(isize::try_from(max_offset).unwrap_or(isize::MAX));
    // While the user browses history the viewport is pinned to an absolute
    // physical row: newly arriving output appends below without shifting the
    // visible content. `None` keeps the live bottom alignment.
    let top = match pinned_top {
        Some(top) => top.clamp(oldest_top, live_top),
        None => live_top,
    };
    MobileViewport {
        top,
        live_top,
        rows,
        max_offset,
    }
}

/// Pinned wire version, checked before attaching any pane.
pub const fn codec_version() -> usize {
    codec::CODEC_VERSION
}

#[derive(Debug, Clone)]
pub struct MuxEndpoint {
    pub(crate) ssh: MobileSshConfig,
    pub(crate) remote_wezterm_path: String,
}

impl MuxEndpoint {
    pub fn new(
        host: impl Into<String>,
        user: impl Into<String>,
        port: u16,
        app_files_dir: impl Into<PathBuf>,
        identity_file: Option<PathBuf>,
        remote_wezterm_path: impl Into<String>,
    ) -> anyhow::Result<Self> {
        let endpoint = SshEndpoint::new(host, user, port)?;
        let mut ssh = MobileSshConfig::new(endpoint, app_files_dir)?;
        if let Some(identity) = identity_file {
            ssh = ssh.with_identity_file(identity)?;
        }
        let remote_wezterm_path = remote_wezterm_path.into();
        if remote_wezterm_path.trim().is_empty()
            || !remote_wezterm_path.chars().all(|ch| {
                ch.is_ascii_alphanumeric()
                    || matches!(ch, '/' | '\\' | ':' | '.' | '_' | '-' | '+' | ' ')
            })
        {
            bail!("remote WezTerm path contains unsupported shell characters");
        }
        Ok(Self {
            ssh,
            remote_wezterm_path,
        })
    }

    /// Attaches an optional proxy and multi-hop SSH jump configuration.
    pub fn with_transport(mut self, transport: TransportConfig) -> anyhow::Result<Self> {
        self.ssh = self.ssh.with_transport(transport)?;
        Ok(self)
    }

    pub(crate) fn to_domain(&self) -> anyhow::Result<SshDomain> {
        let ssh_option = self.ssh.to_config_map()?.into_iter().collect();
        Ok(SshDomain {
            name: "wezmobile-sshmux".to_string(),
            // Keep port in ssh_option. This avoids upstream's host:port
            // splitter misinterpreting a raw IPv6 address.
            remote_address: self.ssh.endpoint().host().to_string(),
            username: Some(self.ssh.endpoint().user().to_string()),
            no_agent_auth: true,
            remote_wezterm_path: Some(self.remote_wezterm_path.clone()),
            ssh_backend: Some(SshBackend::LibSsh),
            multiplexing: SshMultiplexing::WezTerm,
            ssh_option,
            ..SshDomain::default()
        })
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
pub struct MuxTabInfo {
    pub tab_id: usize,
    pub remote_tab_id: usize,
    pub pane_id: usize,
    pub title: String,
    pub active: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
pub struct MuxAuthPrompt {
    pub prompt: String,
    pub echo: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(tag = "type", rename_all = "snake_case")]
pub enum MuxEvent {
    Connecting,
    VerifyHost {
        message: String,
    },
    Authenticate {
        username: String,
        instructions: String,
        prompts: Vec<MuxAuthPrompt>,
    },
    Attached {
        tab_count: usize,
        codec_version: usize,
    },
    TabsChanged {
        tabs: Vec<MuxTabInfo>,
    },
    Detached,
    Error {
        message: String,
    },
}

#[derive(Debug, Clone)]
pub struct MuxViewSnapshot {
    pub terminal: TerminalSnapshot,
    pub tabs: Vec<MuxTabInfo>,
}
