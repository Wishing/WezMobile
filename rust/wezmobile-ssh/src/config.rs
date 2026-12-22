use crate::transport::{TransportConfig, TRANSPORT_CONFIG_OPTION_KEY};
use crate::{MobileSshSession, SessionControlError};
use std::net::IpAddr;
use std::path::{Component, Path, PathBuf};
use wezterm_ssh::{ConfigMap, Session};

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct SshEndpoint {
    host: String,
    user: String,
    port: u16,
}

impl SshEndpoint {
    pub fn new(
        host: impl Into<String>,
        user: impl Into<String>,
        port: u16,
    ) -> Result<Self, ConfigError> {
        let host = host.into();
        let user = user.into();
        validate_host(&host)?;
        validate_user(&user)?;
        if port == 0 {
            return Err(ConfigError::InvalidPort);
        }
        Ok(Self { host, user, port })
    }

    pub fn host(&self) -> &str {
        &self.host
    }

    pub fn user(&self) -> &str {
        &self.user
    }

    pub fn port(&self) -> u16 {
        self.port
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct MobileSshConfig {
    endpoint: SshEndpoint,
    ssh_dir: PathBuf,
    identity_file: Option<PathBuf>,
    transport: TransportConfig,
}

impl MobileSshConfig {
    /// Builds a connection description rooted below the app-private
    /// `filesDir`. No default desktop SSH config or credential path is used.
    pub fn new(
        endpoint: SshEndpoint,
        app_files_dir: impl Into<PathBuf>,
    ) -> Result<Self, ConfigError> {
        let app_files_dir = app_files_dir.into();
        validate_absolute_normal_path(&app_files_dir)
            .map_err(|_| ConfigError::InvalidAppFilesDirectory(app_files_dir.clone()))?;
        if app_files_dir.parent().is_none() {
            return Err(ConfigError::InvalidAppFilesDirectory(app_files_dir));
        }

        Ok(Self {
            endpoint,
            ssh_dir: app_files_dir.join("ssh"),
            identity_file: None,
            transport: TransportConfig::direct(),
        })
    }

    /// Selects a key that has already been imported into this app's private
    /// `filesDir/ssh/` tree.
    pub fn with_identity_file(mut self, path: impl Into<PathBuf>) -> Result<Self, ConfigError> {
        let path = path.into();
        validate_identity_path(&path, &self.ssh_dir)?;
        self.identity_file = Some(path);
        Ok(self)
    }

    /// Attaches an optional proxy and multi-hop SSH jump configuration.
    pub fn with_transport(mut self, transport: TransportConfig) -> Result<Self, ConfigError> {
        transport.validate(&self.ssh_dir)?;
        self.transport = transport;
        Ok(self)
    }

    pub fn endpoint(&self) -> &SshEndpoint {
        &self.endpoint
    }

    pub fn ssh_dir(&self) -> &Path {
        &self.ssh_dir
    }

    pub fn known_hosts_file(&self) -> PathBuf {
        self.ssh_dir.join("known_hosts")
    }

    pub fn transport(&self) -> &TransportConfig {
        &self.transport
    }

    pub fn to_config_map(&self) -> Result<ConfigMap, ConfigError> {
        let ssh_dir = path_text(&self.ssh_dir)?;
        let known_hosts = path_text(&self.known_hosts_file())?;
        let disabled_global_hosts = path_text(&self.ssh_dir.join("global_known_hosts.disabled"))?;
        let disabled_agent = path_text(&self.ssh_dir.join("agent.disabled"))?;

        let mut map = ConfigMap::new();
        map.insert("hostname".into(), self.endpoint.host.clone());
        map.insert("user".into(), self.endpoint.user.clone());
        map.insert("port".into(), self.endpoint.port.to_string());
        map.insert("wezterm_ssh_backend".into(), "libssh".into());
        map.insert("wezterm_ssh_dir".into(), ssh_dir);
        map.insert("wezterm_ssh_process_config".into(), "false".into());
        map.insert("proxycommand".into(), "none".into());
        map.insert("serveraliveinterval".into(), "10".into());
        map.insert("forwardagent".into(), "no".into());
        map.insert("identitiesonly".into(), "yes".into());
        map.insert("identityagent".into(), disabled_agent);
        map.insert("userknownhostsfile".into(), known_hosts);
        map.insert("globalknownhostsfile".into(), disabled_global_hosts);

        if let Some(identity) = &self.identity_file {
            map.insert("identityfile".into(), path_text(identity)?);
        }
        if !self.transport.is_direct() {
            map.insert(
                TRANSPORT_CONFIG_OPTION_KEY.into(),
                self.transport.to_json()?,
            );
        }
        Ok(map)
    }

    pub fn connect(&self) -> Result<MobileSshSession, SessionControlError> {
        let config = self.to_config_map()?;
        let (session, events) = Session::connect(config)
            .map_err(|error| SessionControlError::Start(error.to_string()))?;
        Ok(MobileSshSession::new(session, events))
    }
}

#[derive(Debug, thiserror::Error, PartialEq, Eq)]
pub enum ConfigError {
    #[error("SSH host must be an IP address or an ASCII DNS name")]
    InvalidHost,
    #[error("SSH username must be non-empty and contain no whitespace or control characters")]
    InvalidUser,
    #[error("SSH port must be in 1..=65535")]
    InvalidPort,
    #[error("proxy host must be an IP address or an ASCII DNS name")]
    InvalidProxyHost,
    #[error("proxy port must be in 1..=65535")]
    InvalidProxyPort,
    #[error("invalid proxy credentials: {0}")]
    InvalidProxyCredentials(String),
    #[error("too many SSH jump hops: {actual} (maximum is {max})")]
    TooManyJumpHops { max: usize, actual: usize },
    #[error("invalid transport configuration JSON: {0}")]
    InvalidTransportJson(String),
    #[error("App files directory must be an absolute normalized non-root path: {0:?}")]
    InvalidAppFilesDirectory(PathBuf),
    #[error(
        "identity must be an absolute normalized path below the app-private SSH directory: {0:?}"
    )]
    IdentityOutsidePrivateStorage(PathBuf),
    #[error("SSH path is not valid UTF-8: {0:?}")]
    NonUtf8Path(PathBuf),
}

pub(crate) fn validate_host(host: &str) -> Result<(), ConfigError> {
    if host.parse::<IpAddr>().is_ok() {
        return Ok(());
    }
    if host.is_empty() || host.len() > 253 || !host.is_ascii() {
        return Err(ConfigError::InvalidHost);
    }
    let valid = host.split('.').all(|label| {
        !label.is_empty()
            && label.len() <= 63
            && !label.starts_with('-')
            && !label.ends_with('-')
            && label
                .bytes()
                .all(|byte| byte.is_ascii_alphanumeric() || byte == b'-')
    });
    valid.then_some(()).ok_or(ConfigError::InvalidHost)
}

pub(crate) fn validate_user(user: &str) -> Result<(), ConfigError> {
    if user.is_empty() || user.chars().any(|ch| ch.is_whitespace() || ch.is_control()) {
        Err(ConfigError::InvalidUser)
    } else {
        Ok(())
    }
}

pub(crate) fn validate_identity_path(path: &Path, ssh_dir: &Path) -> Result<(), ConfigError> {
    validate_absolute_normal_path(path)
        .map_err(|_| ConfigError::IdentityOutsidePrivateStorage(path.to_path_buf()))?;
    if !path.starts_with(ssh_dir) || path == ssh_dir {
        return Err(ConfigError::IdentityOutsidePrivateStorage(
            path.to_path_buf(),
        ));
    }
    let _ = path_text(path)?;
    Ok(())
}

pub(crate) fn validate_absolute_normal_path(path: &Path) -> Result<(), ()> {
    if !path.is_absolute()
        || path
            .components()
            .any(|component| matches!(component, Component::ParentDir | Component::CurDir))
    {
        Err(())
    } else {
        Ok(())
    }
}

pub(crate) fn path_text(path: &Path) -> Result<String, ConfigError> {
    path.to_str()
        .map(ToOwned::to_owned)
        .ok_or_else(|| ConfigError::NonUtf8Path(path.to_path_buf()))
}

#[cfg(test)]
pub(crate) fn test_app_files_dir() -> PathBuf {
    #[cfg(windows)]
    {
        PathBuf::from(r"C:\wezmobile_test\files")
    }
    #[cfg(not(windows))]
    {
        PathBuf::from("/data/user/0/app/files")
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::transport::{ProxyConfig, ProxyKind};

    fn endpoint() -> SshEndpoint {
        SshEndpoint::new("test.example", "robot", 2222).unwrap()
    }

    #[test]
    fn validates_endpoint_without_reinterpreting_ipv6() {
        assert_eq!(
            SshEndpoint::new("2001:db8::5", "user", 22).unwrap().host(),
            "2001:db8::5"
        );
        assert!(matches!(
            SshEndpoint::new("bad host", "user", 22),
            Err(ConfigError::InvalidHost)
        ));
        assert!(matches!(
            SshEndpoint::new("host", "bad user", 22),
            Err(ConfigError::InvalidUser)
        ));
        assert!(matches!(
            SshEndpoint::new("host", "user", 0),
            Err(ConfigError::InvalidPort)
        ));
    }

    #[test]
    fn produces_isolated_password_capable_config_without_default_identity() {
        let app_dir = test_app_files_dir();
        let ssh_dir = app_dir.join("ssh");
        let config = MobileSshConfig::new(endpoint(), &app_dir).unwrap();
        let map = config.to_config_map().unwrap();

        assert_eq!(map.len(), 13);
        assert_eq!(map["serveraliveinterval"], "10");
        assert_eq!(map["hostname"], "test.example");
        assert_eq!(map["user"], "robot");
        assert_eq!(map["port"], "2222");
        assert_eq!(map["wezterm_ssh_backend"], "libssh");
        assert_eq!(map["wezterm_ssh_process_config"], "false");
        assert_eq!(map["wezterm_ssh_dir"], ssh_dir.to_str().unwrap());
        assert_eq!(map["proxycommand"], "none");
        assert_eq!(map["forwardagent"], "no");
        assert_eq!(map["identitiesonly"], "yes");
        assert_eq!(
            map["identityagent"],
            ssh_dir.join("agent.disabled").to_str().unwrap()
        );
        assert_eq!(
            map["userknownhostsfile"],
            ssh_dir.join("known_hosts").to_str().unwrap()
        );
        assert_eq!(
            map["globalknownhostsfile"],
            ssh_dir
                .join("global_known_hosts.disabled")
                .to_str()
                .unwrap()
        );
        assert!(!map.contains_key("identityfile"));
        assert!(!map.contains_key("password"));
        assert!(!map.contains_key(TRANSPORT_CONFIG_OPTION_KEY));
    }

    #[test]
    fn accepts_only_an_imported_private_identity_path() {
        let app_dir = test_app_files_dir();
        let identity = app_dir.join("ssh").join("identities").join("id_ed25519");
        let config = MobileSshConfig::new(endpoint(), &app_dir)
            .unwrap()
            .with_identity_file(&identity)
            .unwrap();
        assert_eq!(
            config.to_config_map().unwrap()["identityfile"],
            identity.to_str().unwrap()
        );

        let outside = MobileSshConfig::new(endpoint(), &app_dir)
            .unwrap()
            .with_identity_file(if cfg!(windows) {
                r"D:\Downloads\id_ed25519"
            } else {
                "/sdcard/Download/id_ed25519"
            });
        assert!(matches!(
            outside,
            Err(ConfigError::IdentityOutsidePrivateStorage(_))
        ));

        let traversal = MobileSshConfig::new(endpoint(), &app_dir)
            .unwrap()
            .with_identity_file(app_dir.join("ssh").join("..").join("leak"));
        assert!(matches!(
            traversal,
            Err(ConfigError::IdentityOutsidePrivateStorage(_))
        ));
    }

    #[test]
    fn serializes_transport_option_when_non_direct() {
        let app_dir = test_app_files_dir();
        let transport = TransportConfig {
            proxy: Some(ProxyConfig {
                kind: ProxyKind::Socks5,
                host: "127.0.0.1".into(),
                port: 7890,
                username: None,
                password: None,
            }),
            jump_hosts: vec![],
        };
        let config = MobileSshConfig::new(endpoint(), &app_dir)
            .unwrap()
            .with_transport(transport.clone())
            .unwrap();
        let map = config.to_config_map().unwrap();
        let decoded = TransportConfig::from_json(&map[TRANSPORT_CONFIG_OPTION_KEY]).unwrap();
        assert_eq!(decoded, transport);
    }

    #[test]
    fn refuses_relative_or_root_storage() {
        assert!(matches!(
            MobileSshConfig::new(endpoint(), "relative/files"),
            Err(ConfigError::InvalidAppFilesDirectory(_))
        ));
        let root = if cfg!(windows) { r"C:\" } else { "/" };
        assert!(matches!(
            MobileSshConfig::new(endpoint(), root),
            Err(ConfigError::InvalidAppFilesDirectory(_))
        ));
    }
}
