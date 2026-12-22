use serde::Serialize;
use smol::channel::{Receiver, TryRecvError as SmolTryRecvError};
use std::collections::VecDeque;
use std::io::{Read, Write};
use std::path::PathBuf;
use std::sync::mpsc::{channel, Receiver as ThreadReceiver, TryRecvError as ThreadTryRecvError};
use wezterm_ssh::{
    AuthenticationEvent, Child, HostVerificationEvent, MasterPty, Session, SessionEvent,
    SshChildProcess, SshPty,
};

pub use wezterm_ssh::PtySize;

mod config;
mod transport;

pub use config::{ConfigError, MobileSshConfig, SshEndpoint};
pub use transport::{
    JumpHostConfig, ProxyConfig, ProxyKind, TransportConfig, MAX_JUMP_HOPS,
    TRANSPORT_CONFIG_OPTION_KEY,
};

pub const WEZTERM_REVISION: &str = "d2f3f05b38f26a872f4b0bfbb3d2eaa7bdfc1b0b";

#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
pub struct AuthenticationPrompt {
    pub text: String,
    pub echo: bool,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(tag = "type", rename_all = "snake_case")]
pub enum ClientEvent {
    Banner {
        message: Option<String>,
    },
    VerifyHost {
        message: String,
    },
    Authenticate {
        username: String,
        instructions: String,
        prompts: Vec<AuthenticationPrompt>,
    },
    HostVerificationFailed {
        remote_address: String,
        fingerprint: String,
        known_hosts_file: Option<PathBuf>,
    },
    Authenticated,
    PtyReady,
    PtyExited {
        exit_code: Option<u32>,
    },
    PtyError {
        message: String,
    },
    Error {
        message: String,
    },
}

struct PendingAuthentication {
    upstream: AuthenticationEvent,
    answer_count: usize,
    event: ClientEvent,
}

struct PendingHostVerification {
    upstream: HostVerificationEvent,
    event: ClientEvent,
}

enum PtyOpenResult {
    Ready {
        master: SshPty,
        writer: Box<dyn Write + Send>,
        output: ThreadReceiver<PtyOutput>,
        child: SshChildProcess,
    },
    Error(String),
}

enum PtyOutput {
    Bytes(Vec<u8>),
    Eof,
    Error(String),
}

struct ActivePty {
    master: SshPty,
    writer: Box<dyn Write + Send>,
    output: ThreadReceiver<PtyOutput>,
    child: SshChildProcess,
}

/// Owns the transport thread and protocol session independently from any
/// UI surface. UI code polls events and answers challenges explicitly.
pub struct MobileSshSession {
    session: Session,
    events: Receiver<SessionEvent>,
    pending_host_verification: Option<PendingHostVerification>,
    pending_authentication: Option<PendingAuthentication>,
    authenticated: bool,
    pty_open: Option<ThreadReceiver<PtyOpenResult>>,
    pty: Option<ActivePty>,
    pending_output: VecDeque<u8>,
    pty_notice: Option<ClientEvent>,
}

impl MobileSshSession {
    pub(crate) fn new(session: Session, events: Receiver<SessionEvent>) -> Self {
        Self {
            session,
            events,
            pending_host_verification: None,
            pending_authentication: None,
            authenticated: false,
            pty_open: None,
            pty: None,
            pending_output: VecDeque::new(),
            pty_notice: None,
        }
    }

    pub fn session(&self) -> Session {
        self.session.clone()
    }

    pub fn try_next_event(&mut self) -> Result<Option<ClientEvent>, SessionControlError> {
        if self.pending_host_verification.is_some() || self.pending_authentication.is_some() {
            return Err(SessionControlError::PendingChallenge);
        }

        let event = match self.events.try_recv() {
            Ok(event) => Some(event),
            Err(SmolTryRecvError::Empty) => None,
            Err(SmolTryRecvError::Closed) => return Err(SessionControlError::EventChannelClosed),
        };

        let Some(event) = event else {
            return self.poll_pty_event();
        };

        Ok(Some(match event {
            SessionEvent::Banner(message) => ClientEvent::Banner { message },
            SessionEvent::HostVerify(event) => {
                let result = ClientEvent::VerifyHost {
                    message: event.message.clone(),
                };
                self.pending_host_verification = Some(PendingHostVerification {
                    upstream: event,
                    event: result.clone(),
                });
                result
            }
            SessionEvent::Authenticate(event) => {
                let prompts = event
                    .prompts
                    .iter()
                    .map(|prompt| AuthenticationPrompt {
                        text: prompt.prompt.clone(),
                        echo: prompt.echo,
                    })
                    .collect::<Vec<_>>();
                let result = ClientEvent::Authenticate {
                    username: event.username.clone(),
                    instructions: event.instructions.clone(),
                    prompts,
                };
                self.pending_authentication = Some(PendingAuthentication {
                    answer_count: event.prompts.len(),
                    upstream: event,
                    event: result.clone(),
                });
                result
            }
            SessionEvent::HostVerificationFailed(event) => ClientEvent::HostVerificationFailed {
                remote_address: event.remote_address,
                fingerprint: event.key,
                known_hosts_file: event.file,
            },
            SessionEvent::Authenticated => {
                self.authenticated = true;
                ClientEvent::Authenticated
            }
            SessionEvent::Error(message) => ClientEvent::Error { message },
        }))
    }

    /// Opens a single remote shell without blocking the UI thread.
    pub fn open_pty(&mut self, size: PtySize) -> Result<(), SessionControlError> {
        if !self.authenticated {
            return Err(SessionControlError::NotAuthenticated);
        }
        if self.pty_open.is_some() || self.pty.is_some() {
            return Err(SessionControlError::PtyAlreadyOpen);
        }

        let session = self.session.clone();
        let (result_tx, result_rx) = channel();
        std::thread::Builder::new()
            .name("wezmobile-open-pty".into())
            .spawn(move || {
                let result = (|| -> Result<PtyOpenResult, String> {
                    let (master, child) =
                        smol::block_on(session.request_pty("xterm-256color", size, None, None))
                            .map_err(|error| format!("request remote PTY: {error:#}"))?;
                    let mut reader = master
                        .try_clone_reader()
                        .map_err(|error| format!("clone remote PTY reader: {error:#}"))?;
                    let writer = master
                        .take_writer()
                        .map_err(|error| format!("take remote PTY writer: {error:#}"))?;
                    let (output_tx, output_rx) = channel();
                    std::thread::Builder::new()
                        .name("wezmobile-pty-reader".into())
                        .spawn(move || {
                            let mut buffer = vec![0_u8; 16 * 1024];
                            loop {
                                match reader.read(&mut buffer) {
                                    Ok(0) => {
                                        let _ = output_tx.send(PtyOutput::Eof);
                                        break;
                                    }
                                    Ok(count) => {
                                        if output_tx
                                            .send(PtyOutput::Bytes(buffer[..count].to_vec()))
                                            .is_err()
                                        {
                                            break;
                                        }
                                    }
                                    Err(error)
                                        if error.kind() == std::io::ErrorKind::Interrupted => {}
                                    Err(error) => {
                                        let _ = output_tx.send(PtyOutput::Error(error.to_string()));
                                        break;
                                    }
                                }
                            }
                        })
                        .map_err(|error| format!("spawn remote PTY reader: {error}"))?;

                    Ok(PtyOpenResult::Ready {
                        master,
                        writer,
                        output: output_rx,
                        child,
                    })
                })()
                .unwrap_or_else(PtyOpenResult::Error);
                let _ = result_tx.send(result);
            })
            .map_err(|error| SessionControlError::Pty(format!("spawn PTY opener: {error}")))?;
        self.pty_open = Some(result_rx);
        Ok(())
    }

    /// Drains a bounded amount of raw output for the WezTerm parser. Escape
    /// sequences are deliberately preserved.
    pub fn drain_pty_output(&mut self, limit: usize) -> Vec<u8> {
        if limit == 0 {
            return Vec::new();
        }
        let mut drained = Vec::with_capacity(limit.min(16 * 1024));
        while drained.len() < limit {
            let Some(byte) = self.pending_output.pop_front() else {
                break;
            };
            drained.push(byte);
        }

        while drained.len() < limit {
            let message = match self.pty.as_ref().map(|pty| pty.output.try_recv()) {
                Some(Ok(message)) => message,
                Some(Err(ThreadTryRecvError::Empty)) | None => break,
                Some(Err(ThreadTryRecvError::Disconnected)) => {
                    self.pty_notice
                        .get_or_insert(ClientEvent::PtyExited { exit_code: None });
                    break;
                }
            };
            match message {
                PtyOutput::Bytes(bytes) => {
                    let remaining = limit - drained.len();
                    let split = bytes.len().min(remaining);
                    drained.extend_from_slice(&bytes[..split]);
                    self.pending_output.extend(&bytes[split..]);
                }
                PtyOutput::Eof => {
                    let exit_code = self
                        .pty
                        .as_mut()
                        .and_then(|pty| pty.child.try_wait().ok().flatten())
                        .map(|status| status.exit_code());
                    self.pty_notice
                        .get_or_insert(ClientEvent::PtyExited { exit_code });
                    break;
                }
                PtyOutput::Error(message) => {
                    self.pty_notice
                        .get_or_insert(ClientEvent::PtyError { message });
                    break;
                }
            }
        }
        drained
    }

    pub fn write_pty(&mut self, bytes: &[u8]) -> Result<(), SessionControlError> {
        let pty = self.pty.as_mut().ok_or(SessionControlError::PtyNotReady)?;
        pty.writer
            .write_all(bytes)
            .and_then(|()| pty.writer.flush())
            .map_err(|error| SessionControlError::Pty(format!("write remote PTY: {error}")))
    }

    pub fn resize_pty(&mut self, size: PtySize) -> Result<(), SessionControlError> {
        let pty = self.pty.as_ref().ok_or(SessionControlError::PtyNotReady)?;
        pty.master
            .resize(size)
            .map_err(|error| SessionControlError::Pty(format!("resize remote PTY: {error:#}")))
    }

    pub fn pty_is_ready(&self) -> bool {
        self.pty.is_some()
    }

    fn poll_pty_event(&mut self) -> Result<Option<ClientEvent>, SessionControlError> {
        if let Some(notice) = self.pty_notice.take() {
            return Ok(Some(notice));
        }
        let Some(open) = self.pty_open.as_ref() else {
            return Ok(None);
        };
        match open.try_recv() {
            Ok(PtyOpenResult::Ready {
                master,
                writer,
                output,
                child,
            }) => {
                self.pty_open = None;
                self.pty = Some(ActivePty {
                    master,
                    writer,
                    output,
                    child,
                });
                Ok(Some(ClientEvent::PtyReady))
            }
            Ok(PtyOpenResult::Error(message)) => {
                self.pty_open = None;
                Ok(Some(ClientEvent::PtyError { message }))
            }
            Err(ThreadTryRecvError::Empty) => Ok(None),
            Err(ThreadTryRecvError::Disconnected) => {
                self.pty_open = None;
                Ok(Some(ClientEvent::PtyError {
                    message: "remote PTY opener exited without a result".into(),
                }))
            }
        }
    }

    /// Returns a copy of the currently unanswered challenge.
    pub fn pending_event(&self) -> Option<ClientEvent> {
        self.pending_host_verification
            .as_ref()
            .map(|pending| pending.event.clone())
            .or_else(|| {
                self.pending_authentication
                    .as_ref()
                    .map(|pending| pending.event.clone())
            })
    }

    pub fn answer_host_verification(&mut self, trust: bool) -> Result<(), SessionControlError> {
        let challenge = self
            .pending_host_verification
            .take()
            .ok_or(SessionControlError::NoHostVerificationChallenge)?;
        challenge
            .upstream
            .try_answer(trust)
            .map_err(|error| SessionControlError::Reply(error.to_string()))
    }

    pub fn answer_authentication(
        &mut self,
        answers: Vec<String>,
    ) -> Result<(), SessionControlError> {
        let expected = self
            .pending_authentication
            .as_ref()
            .ok_or(SessionControlError::NoAuthenticationChallenge)?
            .answer_count;
        if answers.len() != expected {
            return Err(SessionControlError::WrongAnswerCount {
                expected,
                actual: answers.len(),
            });
        }
        let challenge = self.pending_authentication.take().unwrap();
        challenge
            .upstream
            .try_answer(answers)
            .map_err(|error| SessionControlError::Reply(error.to_string()))
    }
}

#[derive(Debug, thiserror::Error)]
pub enum SessionControlError {
    #[error(transparent)]
    Config(#[from] ConfigError),
    #[error("unable to start SSH session: {0}")]
    Start(String),
    #[error("an SSH challenge must be answered before polling another event")]
    PendingChallenge,
    #[error("SSH event channel closed")]
    EventChannelClosed,
    #[error("SSH session is not authenticated")]
    NotAuthenticated,
    #[error("a remote PTY is already opening or active")]
    PtyAlreadyOpen,
    #[error("remote PTY is not ready")]
    PtyNotReady,
    #[error("remote PTY error: {0}")]
    Pty(String),
    #[error("there is no pending host-verification challenge")]
    NoHostVerificationChallenge,
    #[error("there is no pending authentication challenge")]
    NoAuthenticationChallenge,
    #[error("authentication expected {expected} answers but received {actual}")]
    WrongAnswerCount { expected: usize, actual: usize },
    #[error("unable to send SSH challenge response: {0}")]
    Reply(String),
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn client_events_have_a_stable_tagged_json_shape() {
        let event = ClientEvent::Authenticate {
            username: "robot".into(),
            instructions: "second factor".into(),
            prompts: vec![AuthenticationPrompt {
                text: "Code: ".into(),
                echo: false,
            }],
        };
        assert_eq!(
            serde_json::to_string(&event).unwrap(),
            r#"{"type":"authenticate","username":"robot","instructions":"second factor","prompts":[{"text":"Code: ","echo":false}]}"#
        );
        assert_eq!(
            serde_json::to_string(&ClientEvent::Authenticated).unwrap(),
            r#"{"type":"authenticated"}"#
        );
    }
}
