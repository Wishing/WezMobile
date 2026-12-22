use super::JumpHopSpec;
use crate::sessioninner::SessionInner;
use anyhow::Context;
use filedescriptor::{poll, pollfd, socketpair, AsRawSocketDescriptor, POLLIN, POLLOUT};
use socket2::Socket;
use std::collections::VecDeque;
use std::io::{Read, Write};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::time::{Duration, Instant};

const MAX_BUFFER_BYTES: usize = 64 * 1024;
const POLL_TIMEOUT: Duration = Duration::from_millis(100);
const DEFAULT_KEEPALIVE: Duration = Duration::from_secs(10);

pub(crate) struct JumpTunnelHandle {
    stop: Arc<AtomicBool>,
    thread: Option<std::thread::JoinHandle<()>>,
    label: String,
}

impl Drop for JumpTunnelHandle {
    fn drop(&mut self) {
        self.stop.store(true, Ordering::SeqCst);
        if let Some(thread) = self.thread.take() {
            if let Err(err) = thread.join() {
                log::warn!("jump tunnel thread {} panicked: {err:?}", self.label);
            }
        }
    }
}

pub(crate) fn establish_jump_hop(
    inner: &mut SessionInner,
    sock: Socket,
    hop: &JumpHopSpec,
    hop_label: &str,
    next_host: &str,
    next_port: u16,
    timeout: Duration,
) -> anyhow::Result<(Socket, JumpTunnelHandle)> {
    let sess = libssh_rs::Session::new()?;
    sess.set_option(libssh_rs::SshOption::Hostname(hop.host.clone()))?;
    sess.set_option(libssh_rs::SshOption::User(Some(hop.user.clone())))?;
    sess.set_option(libssh_rs::SshOption::Port(hop.port))?;
    sess.set_option(libssh_rs::SshOption::Timeout(timeout))?;
    sess.set_option(libssh_rs::SshOption::ProcessConfig(false))?;

    if let Some(ssh_dir) = inner.config.get("wezterm_ssh_dir") {
        sess.set_option(libssh_rs::SshOption::SshDir(Some(ssh_dir.clone())))?;
    }
    if let Some(agent) = inner.config.get("identityagent") {
        sess.set_option(libssh_rs::SshOption::IdentityAgent(Some(agent.clone())))?;
    }
    if let Some(kh) = inner.config.get("userknownhostsfile") {
        if let Some(file) = kh.split_whitespace().next() {
            sess.set_option(libssh_rs::SshOption::KnownHosts(Some(file.to_string())))?;
        }
    }
    if let Some(kh) = inner.config.get("globalknownhostsfile") {
        if let Some(file) = kh.split_whitespace().next() {
            sess.set_option(libssh_rs::SshOption::GlobalKnownHosts(Some(
                file.to_string(),
            )))?;
        }
    }
    if let Some(identity) = &hop.identity_file {
        sess.set_option(libssh_rs::SshOption::AddIdentity(
            identity.to_string_lossy().into_owned(),
        ))?;
    }

    let raw = socket_to_raw(sock);
    sess.set_option(libssh_rs::SshOption::Socket(raw))?;

    sess.connect()
        .with_context(|| format!("{hop_label}: SSH handshake failed"))?;

    inner.host_verification_libssh_labeled(&sess, &hop.host, hop.port, Some(hop_label))?;
    inner.authenticate_libssh_labeled(&sess, Some(hop_label))?;

    let channel = sess
        .new_channel()
        .with_context(|| format!("{hop_label}: creating forward channel"))?;
    channel
        .open_forward(next_host, next_port, "127.0.0.1", 0)
        .with_context(|| {
            format!("{hop_label}: failed to open direct-tcpip forward to {next_host}:{next_port}")
        })?;

    let (mut pump_fd, next_fd) = socketpair()
        .with_context(|| format!("{hop_label}: creating local socketpair for tunnel"))?;
    pump_fd
        .set_non_blocking(true)
        .with_context(|| format!("{hop_label}: configuring non-blocking tunnel socket"))?;
    sess.set_blocking(false);

    let stop = Arc::new(AtomicBool::new(false));
    let thread_stop = Arc::clone(&stop);
    let keep_alive = inner.keep_alive.or(Some(DEFAULT_KEEPALIVE));
    let thread_label = hop_label.to_string();
    let thread = std::thread::Builder::new()
        .name("wezmobile-jump".into())
        .spawn(move || {
            pump_loop(sess, channel, pump_fd, thread_stop, keep_alive, &thread_label);
        })
        .with_context(|| format!("{hop_label}: spawning tunnel pump thread"))?;

    let next_sock = filedescriptor_to_socket(next_fd);
    Ok((
        next_sock,
        JumpTunnelHandle {
            stop,
            thread: Some(thread),
            label: hop_label.to_string(),
        },
    ))
}

fn pump_loop(
    sess: libssh_rs::Session,
    channel: libssh_rs::Channel,
    mut pump_fd: filedescriptor::FileDescriptor,
    stop: Arc<AtomicBool>,
    keep_alive: Option<Duration>,
    label: &str,
) {
    let mut to_channel: VecDeque<u8> = VecDeque::with_capacity(8 * 1024);
    let mut to_local: VecDeque<u8> = VecDeque::with_capacity(8 * 1024);
    let mut read_buf = vec![0u8; 16 * 1024];
    let mut last_keep_alive = Instant::now();
    let mut local_eof = false;
    let mut remote_eof = false;
    let mut sent_eof = false;

    while !stop.load(Ordering::Relaxed) {
        if channel.is_closed() {
            break;
        }

        // 1. Drain local socket -> to_channel
        if !local_eof && to_channel.len() < MAX_BUFFER_BYTES {
            let max_read = (MAX_BUFFER_BYTES - to_channel.len()).min(read_buf.len());
            match pump_fd.read(&mut read_buf[..max_read]) {
                Ok(0) => local_eof = true,
                Ok(n) => to_channel.extend(&read_buf[..n]),
                Err(err)
                    if matches!(
                        err.kind(),
                        std::io::ErrorKind::WouldBlock | std::io::ErrorKind::Interrupted
                    ) => {}
                Err(err) => {
                    log::debug!("{label}: local tunnel read error: {err}");
                    break;
                }
            }
        }

        // 2. Flush to_channel -> SSH direct-tcpip channel
        while !to_channel.is_empty() {
            let (first, _) = to_channel.as_slices();
            match channel.stdin().write(first) {
                Ok(0) => break,
                Ok(n) => {
                    to_channel.drain(..n);
                }
                Err(err)
                    if matches!(
                        err.kind(),
                        std::io::ErrorKind::WouldBlock | std::io::ErrorKind::Interrupted
                    ) =>
                {
                    break;
                }
                Err(err) => {
                    log::debug!("{label}: channel write error: {err}");
                    remote_eof = true;
                    break;
                }
            }
        }
        if local_eof && to_channel.is_empty() && !sent_eof {
            let _ = channel.send_eof();
            sent_eof = true;
        }

        // 3. Read SSH direct-tcpip channel -> to_local
        if !remote_eof && to_local.len() < MAX_BUFFER_BYTES {
            let max_read = (MAX_BUFFER_BYTES - to_local.len()).min(read_buf.len());
            match channel.read_nonblocking(&mut read_buf[..max_read], false) {
                Ok(0) => {
                    if channel.is_eof() {
                        remote_eof = true;
                    }
                }
                Ok(n) => to_local.extend(&read_buf[..n]),
                Err(libssh_rs::Error::TryAgain) => {}
                Err(err) => {
                    log::debug!("{label}: channel read error: {err:#}");
                    remote_eof = true;
                }
            }
        }

        // 4. Flush to_local -> local socket
        while !to_local.is_empty() {
            let (first, _) = to_local.as_slices();
            match pump_fd.write(first) {
                Ok(0) => break,
                Ok(n) => {
                    to_local.drain(..n);
                }
                Err(err)
                    if matches!(
                        err.kind(),
                        std::io::ErrorKind::WouldBlock | std::io::ErrorKind::Interrupted
                    ) =>
                {
                    break;
                }
                Err(err) => {
                    log::debug!("{label}: local tunnel write error: {err}");
                    local_eof = true;
                    break;
                }
            }
        }

        if remote_eof && to_local.is_empty() {
            break;
        }
        if local_eof && sent_eof && to_local.is_empty() && remote_eof {
            break;
        }

        // 5. Keep jump hop alive across NAT/firewalls
        if let Some(interval) = keep_alive {
            if last_keep_alive.elapsed() >= interval {
                last_keep_alive = Instant::now();
                let ignore_me = [0x42; 128];
                if let Err(err) = sess.send_ignore(&ignore_me) {
                    log::warn!("{label}: keepalive failed: {err:#}");
                }
            }
        }

        // 6. Wait for readiness without busy-spinning
        let mut local_events = 0i16;
        if !local_eof && to_channel.len() < MAX_BUFFER_BYTES {
            local_events |= POLLIN;
        }
        if !to_local.is_empty() {
            local_events |= POLLOUT;
        }

        let (ssh_read, ssh_write) = sess.get_poll_state();
        let mut ssh_events = 0i16;
        if ssh_read && !remote_eof && to_local.len() < MAX_BUFFER_BYTES {
            ssh_events |= POLLIN;
        }
        if ssh_write || !to_channel.is_empty() {
            ssh_events |= POLLOUT;
        }

        let mut poll_fds = [
            pollfd {
                fd: pump_fd.as_socket_descriptor(),
                events: local_events,
                revents: 0,
            },
            pollfd {
                fd: sess.as_socket_descriptor(),
                events: ssh_events,
                revents: 0,
            },
        ];
        let _ = poll(&mut poll_fds, Some(POLL_TIMEOUT));
    }

    let _ = channel.close();
}

#[cfg(unix)]
fn socket_to_raw(sock: Socket) -> std::os::unix::io::RawFd {
    use std::os::unix::io::IntoRawFd;
    sock.into_raw_fd()
}

#[cfg(windows)]
fn socket_to_raw(sock: Socket) -> std::os::windows::io::RawSocket {
    use std::os::windows::io::IntoRawSocket;
    sock.into_raw_socket()
}

#[cfg(unix)]
fn filedescriptor_to_socket(fd: filedescriptor::FileDescriptor) -> Socket {
    use std::os::unix::io::{FromRawFd, IntoRawFd};
    unsafe { Socket::from_raw_fd(fd.into_raw_fd()) }
}

#[cfg(windows)]
fn filedescriptor_to_socket(fd: filedescriptor::FileDescriptor) -> Socket {
    use std::os::windows::io::{FromRawSocket, IntoRawSocket};
    unsafe { Socket::from_raw_socket(fd.into_raw_socket()) }
}
