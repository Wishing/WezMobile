#[cfg(feature = "libssh-rs")]
pub(crate) mod jump;
pub(crate) mod proxy;

use crate::session::SessionEvent;
use crate::sessioninner::SessionInner;
use anyhow::Context;
use serde::Deserialize;
use socket2::Socket;
use std::fmt;
use std::path::PathBuf;

pub(crate) const TRANSPORT_CONFIG_OPTION_KEY: &str = "wezmobile_transport_json";

#[derive(Debug, Clone, Copy, PartialEq, Eq, Deserialize)]
#[serde(rename_all = "snake_case")]
pub(crate) enum ProxyKind {
    Socks5,
    HttpConnect,
}

#[derive(Clone, PartialEq, Eq, Deserialize)]
pub(crate) struct ProxySpec {
    pub kind: ProxyKind,
    pub host: String,
    pub port: u16,
    #[serde(default)]
    pub username: Option<String>,
    #[serde(default)]
    pub password: Option<String>,
}

impl fmt::Debug for ProxySpec {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("ProxySpec")
            .field("kind", &self.kind)
            .field("host", &self.host)
            .field("port", &self.port)
            .field("username", &self.username)
            .field(
                "password",
                &self.password.as_ref().map(|_| "<REDACTED>"),
            )
            .finish()
    }
}

#[derive(Debug, Clone, PartialEq, Eq, Deserialize)]
pub(crate) struct JumpHopSpec {
    #[serde(default)]
    pub label: Option<String>,
    pub host: String,
    pub user: String,
    pub port: u16,
    #[serde(default)]
    pub identity_file: Option<PathBuf>,
}

#[derive(Debug, Clone, Default, PartialEq, Eq, Deserialize)]
pub(crate) struct TransportSpec {
    #[serde(default)]
    pub proxy: Option<ProxySpec>,
    #[serde(default)]
    pub jump_hosts: Vec<JumpHopSpec>,
}

impl TransportSpec {
    pub fn is_direct(&self) -> bool {
        self.proxy.is_none() && self.jump_hosts.is_empty()
    }

    pub fn from_config(config: &crate::config::ConfigMap) -> anyhow::Result<Option<Self>> {
        let Some(raw) = config.get(TRANSPORT_CONFIG_OPTION_KEY) else {
            return Ok(None);
        };
        let trimmed = raw.trim();
        if trimmed.is_empty() {
            return Ok(None);
        }
        let spec: Self = serde_json::from_str(trimmed)
            .context("parsing wezmobile_transport_json configuration")?;
        if spec.is_direct() {
            Ok(None)
        } else {
            Ok(Some(spec))
        }
    }
}

#[cfg(feature = "libssh-rs")]
pub(crate) struct TransportGuard {
    handles: Vec<jump::JumpTunnelHandle>,
}

#[cfg(feature = "libssh-rs")]
impl Drop for TransportGuard {
    fn drop(&mut self) {
        // Tear down innermost hop first so sockets close cleanly in reverse order.
        while let Some(handle) = self.handles.pop() {
            drop(handle);
        }
    }
}

#[cfg(feature = "libssh-rs")]
pub(crate) fn establish_transport(
    inner: &mut SessionInner,
    spec: &TransportSpec,
    target_host: &str,
    target_port: u16,
) -> anyhow::Result<(Socket, TransportGuard)> {
    let timeout = proxy::DEFAULT_CONNECT_TIMEOUT;
    let first_host = spec
        .jump_hosts
        .first()
        .map(|hop| hop.host.as_str())
        .unwrap_or(target_host);
    let first_port = spec
        .jump_hosts
        .first()
        .map(|hop| hop.port)
        .unwrap_or(target_port);

    let address_family = inner
        .config
        .get("addressfamily")
        .map(|s| s.as_str())
        .map(ToOwned::to_owned);
    let filter = move |addr: &std::net::SocketAddr| match address_family.as_deref() {
        Some("inet") => addr.is_ipv4(),
        Some("inet6") => addr.is_ipv6(),
        _ => true,
    };

    let mut current_sock = if let Some(proxy_spec) = &spec.proxy {
        let kind_label = match proxy_spec.kind {
            ProxyKind::Socks5 => "SOCKS5",
            ProxyKind::HttpConnect => "HTTP",
        };
        let _ = inner.tx_event.try_send(SessionEvent::Banner(Some(format!(
            "Connecting via {kind_label} proxy {}:{} -> {first_host}:{first_port}",
            proxy_spec.host, proxy_spec.port
        ))));
        match proxy_spec.kind {
            ProxyKind::Socks5 => {
                proxy::connect_via_socks5(proxy_spec, first_host, first_port, timeout, filter)?
            }
            ProxyKind::HttpConnect => proxy::connect_via_http_connect(
                proxy_spec,
                first_host,
                first_port,
                timeout,
                filter,
            )?,
        }
    } else {
        proxy::connect_tcp_timeout(first_host, first_port, timeout, filter)?
    };

    let total_hops = spec.jump_hosts.len();
    let mut handles = Vec::with_capacity(total_hops);
    for (idx, hop) in spec.jump_hosts.iter().enumerate() {
        let (next_host, next_port) = if idx + 1 < total_hops {
            let next = &spec.jump_hosts[idx + 1];
            (next.host.as_str(), next.port)
        } else {
            (target_host, target_port)
        };
        let hop_label = match &hop.label {
            Some(label) if !label.trim().is_empty() => format!(
                "Jump {}/{total_hops} · {label} ({}@{}:{})",
                idx + 1,
                hop.user,
                hop.host,
                hop.port
            ),
            _ => format!(
                "Jump {}/{total_hops} · {}@{}:{}",
                idx + 1,
                hop.user,
                hop.host,
                hop.port
            ),
        };
        let _ = inner.tx_event.try_send(SessionEvent::Banner(Some(format!(
            "Connecting through {hop_label} -> {next_host}:{next_port}"
        ))));
        let (next_sock, handle) = jump::establish_jump_hop(
            inner,
            current_sock,
            hop,
            &hop_label,
            next_host,
            next_port,
            timeout,
        )?;
        current_sock = next_sock;
        handles.push(handle);
    }

    Ok((current_sock, TransportGuard { handles }))
}
