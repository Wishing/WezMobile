use crate::config::{validate_host, validate_identity_path, validate_user, ConfigError};
use serde::{Deserialize, Serialize};
use std::fmt;
use std::path::{Path, PathBuf};

/// Maximum number of SSH jump hops permitted in a single transport chain.
pub const MAX_JUMP_HOPS: usize = 5;

/// ConfigMap key used to pass the serialized [`TransportConfig`] into `wezterm-ssh`.
pub const TRANSPORT_CONFIG_OPTION_KEY: &str = "wezmobile_transport_json";

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum ProxyKind {
    Socks5,
    HttpConnect,
}

#[derive(Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct ProxyConfig {
    pub kind: ProxyKind,
    pub host: String,
    pub port: u16,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub username: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub password: Option<String>,
}

impl fmt::Debug for ProxyConfig {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("ProxyConfig")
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

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct JumpHostConfig {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub label: Option<String>,
    pub host: String,
    pub user: String,
    pub port: u16,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub identity_file: Option<PathBuf>,
}

#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
pub struct TransportConfig {
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub proxy: Option<ProxyConfig>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub jump_hosts: Vec<JumpHostConfig>,
}

impl TransportConfig {
    pub fn direct() -> Self {
        Self::default()
    }

    pub fn is_direct(&self) -> bool {
        self.proxy.is_none() && self.jump_hosts.is_empty()
    }

    pub fn from_json(raw: &str) -> Result<Self, ConfigError> {
        let trimmed = raw.trim();
        if trimmed.is_empty() {
            return Ok(Self::direct());
        }
        serde_json::from_str(trimmed)
            .map_err(|err| ConfigError::InvalidTransportJson(err.to_string()))
    }

    pub fn to_json(&self) -> Result<String, ConfigError> {
        serde_json::to_string(self)
            .map_err(|err| ConfigError::InvalidTransportJson(err.to_string()))
    }

    pub fn validate(&self, ssh_dir: &Path) -> Result<(), ConfigError> {
        if let Some(proxy) = &self.proxy {
            validate_proxy(proxy)?;
        }

        if self.jump_hosts.len() > MAX_JUMP_HOPS {
            return Err(ConfigError::TooManyJumpHops {
                max: MAX_JUMP_HOPS,
                actual: self.jump_hosts.len(),
            });
        }

        for hop in &self.jump_hosts {
            validate_host(&hop.host)?;
            validate_user(&hop.user)?;
            if hop.port == 0 {
                return Err(ConfigError::InvalidPort);
            }
            if let Some(identity) = &hop.identity_file {
                validate_identity_path(identity, ssh_dir)?;
            }
        }

        Ok(())
    }
}

fn validate_proxy(proxy: &ProxyConfig) -> Result<(), ConfigError> {
    validate_host(&proxy.host).map_err(|_| ConfigError::InvalidProxyHost)?;
    if proxy.port == 0 {
        return Err(ConfigError::InvalidProxyPort);
    }

    if let Some(username) = &proxy.username {
        if username.is_empty() {
            return Err(ConfigError::InvalidProxyCredentials(
                "proxy username cannot be empty when specified".into(),
            ));
        }
    }
    if let Some(password) = &proxy.password {
        if password.is_empty() {
            return Err(ConfigError::InvalidProxyCredentials(
                "proxy password cannot be empty when specified".into(),
            ));
        }
    }

    match proxy.kind {
        ProxyKind::Socks5 => {
            if let Some(username) = &proxy.username {
                if username.len() > 255 {
                    return Err(ConfigError::InvalidProxyCredentials(
                        "SOCKS5 username exceeds 255 bytes".into(),
                    ));
                }
            }
            if let Some(password) = &proxy.password {
                if password.len() > 255 {
                    return Err(ConfigError::InvalidProxyCredentials(
                        "SOCKS5 password exceeds 255 bytes".into(),
                    ));
                }
            }
        }
        ProxyKind::HttpConnect => {
            for (field, value) in [
                ("username", proxy.username.as_deref()),
                ("password", proxy.password.as_deref()),
            ] {
                if let Some(v) = value {
                    if v.chars().any(|ch| ch.is_control()) {
                        return Err(ConfigError::InvalidProxyCredentials(format!(
                            "HTTP proxy {field} must not contain control characters"
                        )));
                    }
                }
            }
        }
    }

    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::config::test_app_files_dir;

    fn test_ssh_dir() -> PathBuf {
        test_app_files_dir().join("ssh")
    }

    #[test]
    fn debug_redacts_proxy_password() {
        let proxy = ProxyConfig {
            kind: ProxyKind::Socks5,
            host: "127.0.0.1".into(),
            port: 1080,
            username: Some("alice".into()),
            password: Some("super-secret-value".into()),
        };
        let rendered = format!("{proxy:?}");
        assert!(rendered.contains("127.0.0.1"));
        assert!(rendered.contains("alice"));
        assert!(rendered.contains("<REDACTED>"));
        assert!(!rendered.contains("super-secret-value"));
    }

    #[test]
    fn json_roundtrip_and_empty_string_is_direct() {
        assert_eq!(TransportConfig::from_json("").unwrap(), TransportConfig::direct());
        assert_eq!(
            TransportConfig::from_json("   ").unwrap(),
            TransportConfig::direct()
        );
        assert!(TransportConfig::direct().is_direct());

        let config = TransportConfig {
            proxy: Some(ProxyConfig {
                kind: ProxyKind::HttpConnect,
                host: "proxy.example".into(),
                port: 8080,
                username: Some("bob".into()),
                password: Some("pw".into()),
            }),
            jump_hosts: vec![JumpHostConfig {
                label: Some("bastion".into()),
                host: "bastion.example".into(),
                user: "ops".into(),
                port: 2222,
                identity_file: Some(test_ssh_dir().join("identities").join("id_ed25519")),
            }],
        };
        let json = config.to_json().unwrap();
        let decoded = TransportConfig::from_json(&json).unwrap();
        assert_eq!(decoded, config);
        assert!(!decoded.is_direct());
        decoded.validate(&test_ssh_dir()).unwrap();
    }

    #[test]
    fn validates_proxy_limits_and_control_chars() {
        let ssh_dir = test_ssh_dir();
        let bad_port = TransportConfig {
            proxy: Some(ProxyConfig {
                kind: ProxyKind::Socks5,
                host: "127.0.0.1".into(),
                port: 0,
                username: None,
                password: None,
            }),
            jump_hosts: vec![],
        };
        assert!(matches!(
            bad_port.validate(&ssh_dir),
            Err(ConfigError::InvalidProxyPort)
        ));

        let long_socks_user = TransportConfig {
            proxy: Some(ProxyConfig {
                kind: ProxyKind::Socks5,
                host: "127.0.0.1".into(),
                port: 1080,
                username: Some("a".repeat(256)),
                password: None,
            }),
            jump_hosts: vec![],
        };
        assert!(matches!(
            long_socks_user.validate(&ssh_dir),
            Err(ConfigError::InvalidProxyCredentials(_))
        ));

        let crlf_http = TransportConfig {
            proxy: Some(ProxyConfig {
                kind: ProxyKind::HttpConnect,
                host: "127.0.0.1".into(),
                port: 8080,
                username: Some("alice\r\nEvil: 1".into()),
                password: None,
            }),
            jump_hosts: vec![],
        };
        assert!(matches!(
            crlf_http.validate(&ssh_dir),
            Err(ConfigError::InvalidProxyCredentials(_))
        ));
    }

    #[test]
    fn validates_jump_hop_limit_and_identity_path() {
        let ssh_dir = test_ssh_dir();
        let hops: Vec<JumpHostConfig> = (0..=MAX_JUMP_HOPS)
            .map(|i| JumpHostConfig {
                label: Some(format!("hop-{i}")),
                host: format!("hop-{i}.example"),
                user: "ops".into(),
                port: 22,
                identity_file: None,
            })
            .collect();
        let too_many = TransportConfig {
            proxy: None,
            jump_hosts: hops,
        };
        assert!(matches!(
            too_many.validate(&ssh_dir),
            Err(ConfigError::TooManyJumpHops {
                max: MAX_JUMP_HOPS,
                actual: 6,
            })
        ));

        let bad_identity = TransportConfig {
            proxy: None,
            jump_hosts: vec![JumpHostConfig {
                label: None,
                host: "bastion.example".into(),
                user: "ops".into(),
                port: 22,
                identity_file: Some(PathBuf::from("relative/id_ed25519")),
            }],
        };
        assert!(matches!(
            bad_identity.validate(&ssh_dir),
            Err(ConfigError::IdentityOutsidePrivateStorage(_))
        ));
    }
}
