use super::ProxySpec;
use anyhow::{anyhow, bail, Context};
use base64::engine::general_purpose::STANDARD as BASE64_STANDARD;
use base64::Engine;
use socket2::{Domain, Socket, Type};
use std::io::{Read, Write};
use std::net::{IpAddr, SocketAddr, ToSocketAddrs};
use std::time::Duration;

pub(crate) const DEFAULT_CONNECT_TIMEOUT: Duration = Duration::from_secs(15);
const MAX_HTTP_HEADER_BYTES: usize = 16 * 1024;

pub(crate) fn connect_tcp_timeout<F>(
    host: &str,
    port: u16,
    timeout: Duration,
    filter: F,
) -> anyhow::Result<Socket>
where
    F: Fn(&SocketAddr) -> bool,
{
    let addrs: Vec<SocketAddr> = (host, port)
        .to_socket_addrs()
        .with_context(|| format!("resolving address for {host}:{port}"))?
        .filter(|addr| filter(addr))
        .collect();

    if addrs.is_empty() {
        bail!("no matching addresses resolved for {host}:{port}");
    }

    let mut last_err = None;
    for addr in addrs {
        let sock = match Socket::new(Domain::for_address(addr), Type::STREAM, None) {
            Ok(sock) => sock,
            Err(err) => {
                last_err = Some(anyhow!("creating socket for {addr}: {err}"));
                continue;
            }
        };
        match sock.connect_timeout(&addr.into(), timeout) {
            Ok(()) => return Ok(sock),
            Err(err) => {
                last_err = Some(anyhow!("connecting to {host}:{port} ({addr}): {err}"));
            }
        }
    }

    Err(last_err.unwrap_or_else(|| anyhow!("connecting to {host}:{port} failed")))
}

pub(crate) fn connect_via_socks5<F>(
    proxy: &ProxySpec,
    target_host: &str,
    target_port: u16,
    timeout: Duration,
    filter: F,
) -> anyhow::Result<Socket>
where
    F: Fn(&SocketAddr) -> bool,
{
    let mut sock = connect_tcp_timeout(&proxy.host, proxy.port, timeout, filter)
        .with_context(|| format!("SOCKS5 proxy {}:{}", proxy.host, proxy.port))?;
    sock.set_read_timeout(Some(timeout))?;
    sock.set_write_timeout(Some(timeout))?;

    let has_auth = proxy.username.is_some() || proxy.password.is_some();
    if has_auth {
        sock.write_all(&[0x05, 0x02, 0x00, 0x02])
            .context("SOCKS5 proxy: sending greeting")?;
    } else {
        sock.write_all(&[0x05, 0x01, 0x00])
            .context("SOCKS5 proxy: sending greeting")?;
    }

    let mut method_reply = [0u8; 2];
    sock.read_exact(&mut method_reply)
        .context("SOCKS5 proxy: reading method selection")?;
    if method_reply[0] != 0x05 {
        bail!(
            "SOCKS5 proxy {}:{}: unexpected protocol version {}",
            proxy.host,
            proxy.port,
            method_reply[0]
        );
    }

    match method_reply[1] {
        0x00 => {}
        0x02 => {
            let username = proxy.username.as_deref().unwrap_or("");
            let password = proxy.password.as_deref().unwrap_or("");
            if username.len() > 255 || password.len() > 255 {
                bail!("SOCKS5 proxy credentials exceed 255 bytes");
            }
            let mut auth_req = Vec::with_capacity(3 + username.len() + password.len());
            auth_req.push(0x01);
            auth_req.push(username.len() as u8);
            auth_req.extend_from_slice(username.as_bytes());
            auth_req.push(password.len() as u8);
            auth_req.extend_from_slice(password.as_bytes());
            sock.write_all(&auth_req)
                .context("SOCKS5 proxy: sending credentials")?;

            let mut auth_reply = [0u8; 2];
            sock.read_exact(&mut auth_reply)
                .context("SOCKS5 proxy: reading auth reply")?;
            if auth_reply[0] != 0x01 || auth_reply[1] != 0x00 {
                bail!(
                    "SOCKS5 proxy {}:{}: authentication failed (status {})",
                    proxy.host,
                    proxy.port,
                    auth_reply[1]
                );
            }
        }
        0xFF => bail!(
            "SOCKS5 proxy {}:{}: no acceptable authentication method",
            proxy.host,
            proxy.port
        ),
        other => bail!(
            "SOCKS5 proxy {}:{}: unsupported auth method {other:#x}",
            proxy.host,
            proxy.port
        ),
    }

    // Build CONNECT request. Domain names always use ATYP=0x03 so DNS resolves
    // remotely on the proxy server (SOCKS5h).
    let mut req = Vec::with_capacity(target_host.len() + 7);
    req.extend_from_slice(&[0x05, 0x01, 0x00]);
    if let Ok(ip) = target_host.parse::<IpAddr>() {
        match ip {
            IpAddr::V4(v4) => {
                req.push(0x01);
                req.extend_from_slice(&v4.octets());
            }
            IpAddr::V6(v6) => {
                req.push(0x04);
                req.extend_from_slice(&v6.octets());
            }
        }
    } else {
        if target_host.is_empty() || target_host.len() > 255 {
            bail!("SOCKS5 target hostname length out of range: {target_host}");
        }
        req.push(0x03);
        req.push(target_host.len() as u8);
        req.extend_from_slice(target_host.as_bytes());
    }
    req.extend_from_slice(&target_port.to_be_bytes());
    sock.write_all(&req)
        .context("SOCKS5 proxy: sending CONNECT request")?;

    let mut reply_head = [0u8; 4];
    sock.read_exact(&mut reply_head)
        .context("SOCKS5 proxy: reading CONNECT reply")?;
    if reply_head[0] != 0x05 {
        bail!(
            "SOCKS5 proxy {}:{}: unexpected reply version {}",
            proxy.host,
            proxy.port,
            reply_head[0]
        );
    }
    if reply_head[1] != 0x00 {
        bail!(
            "SOCKS5 proxy {}:{}: CONNECT to {target_host}:{target_port} failed: {}",
            proxy.host,
            proxy.port,
            socks5_reply_reason(reply_head[1])
        );
    }

    // Drain exact bound address + 2-byte port so zero bytes are lost or over-read.
    match reply_head[3] {
        0x01 => {
            let mut skip = [0u8; 6];
            sock.read_exact(&mut skip)
                .context("SOCKS5 proxy: reading IPv4 bound address")?;
        }
        0x04 => {
            let mut skip = [0u8; 18];
            sock.read_exact(&mut skip)
                .context("SOCKS5 proxy: reading IPv6 bound address")?;
        }
        0x03 => {
            let mut len_buf = [0u8; 1];
            sock.read_exact(&mut len_buf)
                .context("SOCKS5 proxy: reading domain bound length")?;
            let mut skip = vec![0u8; len_buf[0] as usize + 2];
            sock.read_exact(&mut skip)
                .context("SOCKS5 proxy: reading domain bound address")?;
        }
        atyp => bail!(
            "SOCKS5 proxy {}:{}: unsupported reply address type {atyp:#x}",
            proxy.host,
            proxy.port
        ),
    }

    sock.set_read_timeout(None)?;
    sock.set_write_timeout(None)?;
    Ok(sock)
}

fn socks5_reply_reason(code: u8) -> &'static str {
    match code {
        0x01 => "general SOCKS server failure",
        0x02 => "connection not allowed by ruleset",
        0x03 => "network unreachable",
        0x04 => "host unreachable",
        0x05 => "connection refused",
        0x06 => "TTL expired",
        0x07 => "command not supported",
        0x08 => "address type not supported",
        _ => "unknown error",
    }
}

pub(crate) fn connect_via_http_connect<F>(
    proxy: &ProxySpec,
    target_host: &str,
    target_port: u16,
    timeout: Duration,
    filter: F,
) -> anyhow::Result<Socket>
where
    F: Fn(&SocketAddr) -> bool,
{
    let mut sock = connect_tcp_timeout(&proxy.host, proxy.port, timeout, filter)
        .with_context(|| format!("HTTP proxy {}:{}", proxy.host, proxy.port))?;
    sock.set_read_timeout(Some(timeout))?;
    sock.set_write_timeout(Some(timeout))?;

    let authority = if target_host.contains(':') {
        format!("[{target_host}]:{target_port}")
    } else {
        format!("{target_host}:{target_port}")
    };

    let mut req = format!(
        "CONNECT {authority} HTTP/1.1\r\n\
         Host: {authority}\r\n\
         Proxy-Connection: Keep-Alive\r\n"
    );
    if proxy.username.is_some() || proxy.password.is_some() {
        let user = proxy.username.as_deref().unwrap_or("");
        let pass = proxy.password.as_deref().unwrap_or("");
        let encoded = BASE64_STANDARD.encode(format!("{user}:{pass}"));
        req.push_str(&format!("Proxy-Authorization: Basic {encoded}\r\n"));
    }
    req.push_str("\r\n");

    sock.write_all(req.as_bytes())
        .context("HTTP proxy: sending CONNECT request")?;

    // Read strictly byte-by-byte until `\r\n\r\n` so we never over-read a
    // coalesced SSH server banner.
    let mut header_bytes = Vec::with_capacity(256);
    let mut byte = [0u8; 1];
    loop {
        let read = sock
            .read(&mut byte)
            .context("HTTP proxy: reading CONNECT response")?;
        if read == 0 {
            bail!(
                "HTTP proxy {}:{}: closed connection before completing CONNECT response",
                proxy.host,
                proxy.port
            );
        }
        header_bytes.push(byte[0]);
        if header_bytes.len() > MAX_HTTP_HEADER_BYTES {
            bail!(
                "HTTP proxy {}:{}: response header exceeded {MAX_HTTP_HEADER_BYTES} bytes",
                proxy.host,
                proxy.port
            );
        }
        if header_bytes.ends_with(b"\r\n\r\n") {
            break;
        }
    }

    let headers = String::from_utf8_lossy(&header_bytes);
    let status_line = headers.lines().next().unwrap_or("").trim();
    let status_code = status_line
        .split_whitespace()
        .nth(1)
        .and_then(|s| s.parse::<u16>().ok());

    match status_code {
        Some(200..=299) => {}
        Some(407) => bail!(
            "HTTP proxy {}:{}: authentication required (407)",
            proxy.host,
            proxy.port
        ),
        _ => bail!(
            "HTTP proxy {}:{}: CONNECT to {authority} failed: {status_line}",
            proxy.host,
            proxy.port
        ),
    }

    sock.set_read_timeout(None)?;
    sock.set_write_timeout(None)?;
    Ok(sock)
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::transport::ProxyKind;
    use std::net::TcpListener;
    use std::thread;

    fn mock_proxy(kind: ProxyKind, port: u16, user: Option<&str>, pass: Option<&str>) -> ProxySpec {
        ProxySpec {
            kind,
            host: "127.0.0.1".into(),
            port,
            username: user.map(ToOwned::to_owned),
            password: pass.map(ToOwned::to_owned),
        }
    }

    #[test]
    fn socks5_no_auth_remote_domain_and_payload_passthrough() {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();
        let handle = thread::spawn(move || {
            let (mut stream, _) = listener.accept().unwrap();
            let mut greeting = [0u8; 3];
            stream.read_exact(&mut greeting).unwrap();
            assert_eq!(greeting, [0x05, 0x01, 0x00]);
            stream.write_all(&[0x05, 0x00]).unwrap();

            let mut head = [0u8; 4];
            stream.read_exact(&mut head).unwrap();
            assert_eq!(head, [0x05, 0x01, 0x00, 0x03]);
            let mut len = [0u8; 1];
            stream.read_exact(&mut len).unwrap();
            let mut domain = vec![0u8; len[0] as usize];
            stream.read_exact(&mut domain).unwrap();
            assert_eq!(domain, b"internal.corp");
            let mut target_port = [0u8; 2];
            stream.read_exact(&mut target_port).unwrap();
            assert_eq!(u16::from_be_bytes(target_port), 2222);

            stream
                .write_all(&[0x05, 0x00, 0x00, 0x01, 127, 0, 0, 1, 0, 0])
                .unwrap();
            stream.write_all(b"SSH-2.0-Mock\r\n").unwrap();
        });

        let proxy = mock_proxy(ProxyKind::Socks5, port, None, None);
        let mut sock =
            connect_via_socks5(&proxy, "internal.corp", 2222, Duration::from_secs(5), |_| true)
                .unwrap();
        let mut banner = [0u8; 14];
        sock.read_exact(&mut banner).unwrap();
        assert_eq!(&banner, b"SSH-2.0-Mock\r\n");
        handle.join().unwrap();
    }

    #[test]
    fn socks5_username_password_auth_success_and_failure() {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();
        let handle = thread::spawn(move || {
            for expect_ok in [true, false] {
                let (mut stream, _) = listener.accept().unwrap();
                let mut greeting = [0u8; 4];
                stream.read_exact(&mut greeting).unwrap();
                assert_eq!(greeting, [0x05, 0x02, 0x00, 0x02]);
                stream.write_all(&[0x05, 0x02]).unwrap();

                let mut ver_ulen = [0u8; 2];
                stream.read_exact(&mut ver_ulen).unwrap();
                assert_eq!(ver_ulen[0], 0x01);
                let mut user = vec![0u8; ver_ulen[1] as usize];
                stream.read_exact(&mut user).unwrap();
                let mut plen = [0u8; 1];
                stream.read_exact(&mut plen).unwrap();
                let mut pass = vec![0u8; plen[0] as usize];
                stream.read_exact(&mut pass).unwrap();

                if expect_ok {
                    assert_eq!(user, b"alice");
                    assert_eq!(pass, b"secret");
                    stream.write_all(&[0x01, 0x00]).unwrap();
                    let mut req_head = [0u8; 4];
                    stream.read_exact(&mut req_head).unwrap();
                    assert_eq!(req_head[3], 0x01); // IPv4
                    let mut rest = [0u8; 6];
                    stream.read_exact(&mut rest).unwrap();
                    stream
                        .write_all(&[0x05, 0x00, 0x00, 0x01, 0, 0, 0, 0, 0, 0])
                        .unwrap();
                } else {
                    stream.write_all(&[0x01, 0x01]).unwrap();
                }
            }
        });

        let ok_proxy = mock_proxy(ProxyKind::Socks5, port, Some("alice"), Some("secret"));
        connect_via_socks5(&ok_proxy, "10.0.0.1", 22, Duration::from_secs(5), |_| true).unwrap();

        let bad_proxy = mock_proxy(ProxyKind::Socks5, port, Some("alice"), Some("wrong"));
        let err = connect_via_socks5(&bad_proxy, "10.0.0.1", 22, Duration::from_secs(5), |_| true)
            .unwrap_err();
        assert!(err.to_string().contains("authentication failed"), "{err:#}");
        handle.join().unwrap();
    }

    #[test]
    fn socks5_maps_connection_refused_reply() {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();
        let handle = thread::spawn(move || {
            let (mut stream, _) = listener.accept().unwrap();
            let mut greeting = [0u8; 3];
            stream.read_exact(&mut greeting).unwrap();
            stream.write_all(&[0x05, 0x00]).unwrap();
            let mut req = [0u8; 10];
            stream.read_exact(&mut req).unwrap();
            stream
                .write_all(&[0x05, 0x05, 0x00, 0x01, 0, 0, 0, 0, 0, 0])
                .unwrap();
        });

        let proxy = mock_proxy(ProxyKind::Socks5, port, None, None);
        let err = connect_via_socks5(&proxy, "127.0.0.1", 22, Duration::from_secs(5), |_| true)
            .unwrap_err();
        assert!(err.to_string().contains("connection refused"), "{err:#}");
        handle.join().unwrap();
    }

    #[test]
    fn http_connect_basic_auth_and_407_error() {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();
        let handle = thread::spawn(move || {
            for reply in [
                "HTTP/1.1 200 Connection Established\r\n\r\n",
                "HTTP/1.1 407 Proxy Authentication Required\r\n\r\n",
            ] {
                let (mut stream, _) = listener.accept().unwrap();
                let mut buf = [0u8; 512];
                let n = stream.read(&mut buf).unwrap();
                let req = String::from_utf8_lossy(&buf[..n]);
                assert!(req.starts_with("CONNECT bastion.example:2222 HTTP/1.1\r\n"));
                assert!(req.contains("Proxy-Authorization: Basic "));
                stream.write_all(reply.as_bytes()).unwrap();
            }
        });

        let proxy = mock_proxy(ProxyKind::HttpConnect, port, Some("bob"), Some("pw"));
        connect_via_http_connect(&proxy, "bastion.example", 2222, Duration::from_secs(5), |_| true)
            .unwrap();

        let err = connect_via_http_connect(
            &proxy,
            "bastion.example",
            2222,
            Duration::from_secs(5),
            |_| true,
        )
        .unwrap_err();
        assert!(err.to_string().contains("407"), "{err:#}");
        handle.join().unwrap();
    }

    #[test]
    fn http_connect_preserves_coalesced_ssh_banner_bytes() {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();
        let handle = thread::spawn(move || {
            let (mut stream, _) = listener.accept().unwrap();
            let mut buf = [0u8; 512];
            let _ = stream.read(&mut buf).unwrap();
            stream
                .write_all(b"HTTP/1.1 200 Connection Established\r\n\r\nSSH-2.0-Test\r\n")
                .unwrap();
        });

        let proxy = mock_proxy(ProxyKind::HttpConnect, port, None, None);
        let mut sock =
            connect_via_http_connect(&proxy, "10.0.0.2", 22, Duration::from_secs(5), |_| true)
                .unwrap();
        let mut banner = [0u8; 14];
        sock.read_exact(&mut banner).unwrap();
        assert_eq!(&banner, b"SSH-2.0-Test\r\n");
        handle.join().unwrap();
    }
}
