use crate::*;

/// Starts an isolated SSH session.
///
/// # Safety
/// All non-null string pointers must be valid NUL-terminated UTF-8 C strings.
#[no_mangle]
pub unsafe extern "C" fn wezmobile_ios_ssh_start(
    host: *const c_char,
    user: *const c_char,
    port: i32,
    app_files_dir: *const c_char,
    identity_file: *const c_char,
    transport_json: *const c_char,
) -> *mut c_char {
    init_logging();
    let outcome = catch_unwind(AssertUnwindSafe(|| -> Result<()> {
        if UPSTREAM_WEZTERM_REVISION != SSH_UPSTREAM_WEZTERM_REVISION {
            bail!(
                "terminal/SSH WezTerm revisions differ: {} != {}",
                UPSTREAM_WEZTERM_REVISION,
                SSH_UPSTREAM_WEZTERM_REVISION,
            );
        }
        let host = unsafe { read_c_string(host)? };
        let user = unsafe { read_c_string(user)? };
        let app_files_dir = unsafe { read_c_string(app_files_dir)? };
        let identity_file = unsafe { read_c_string(identity_file)? };
        let transport_json = unsafe { read_c_string(transport_json)? };
        let port = u16::try_from(port).context("SSH port is outside 1..=65535")?;

        let endpoint = SshEndpoint::new(host, user, port)?;
        let mut config = MobileSshConfig::new(endpoint, app_files_dir)?;
        std::fs::create_dir_all(config.ssh_dir().join("identities"))
            .context("create app-private SSH directory")?;
        if !identity_file.is_empty() {
            config = config.with_identity_file(identity_file)?;
        }
        let transport = wezmobile_ssh::TransportConfig::from_json(&transport_json)?;
        if !transport.is_direct() {
            config = config.with_transport(transport)?;
        }

        let mut slot = ssh_session_slot()
            .lock()
            .map_err(|_| anyhow!("SSH session lock is poisoned"))?;
        if slot.is_some() {
            bail!("an SSH session is already active; disconnect it before reconnecting");
        }
        if mux_session_slot()
            .lock()
            .map_err(|_| anyhow!("SSHMUX session lock is poisoned"))?
            .is_some()
        {
            bail!("an SSHMUX session is active; safely detach it before using plain SSH");
        }
        reset_view_interaction();
        log::info!(
            "starting isolated iOS SSH session user={} host={} port={} proxy={} jump_hops={} revision={}",
            config.endpoint().user(),
            config.endpoint().host(),
            config.endpoint().port(),
            config.transport().proxy.is_some(),
            config.transport().jump_hosts.len(),
            SSH_UPSTREAM_WEZTERM_REVISION,
        );
        slot.replace(config.connect()?);
        Ok(())
    }));

    let error = match outcome {
        Ok(Ok(())) => None,
        Ok(Err(error)) => {
            log::error!("wezmobile_ios_ssh_start failed: {:#}", error);
            Some(format!("{:#}", error))
        }
        Err(_) => {
            log::error!("wezmobile_ios_ssh_start panicked");
            Some("wezmobile_ios_ssh_start panicked".to_string())
        }
    };
    return_c_string(error)
}

#[no_mangle]
pub extern "C" fn wezmobile_ios_ssh_has_session() -> bool {
    init_logging();
    match ssh_session_slot().lock() {
        Ok(slot) => slot.is_some(),
        Err(_) => {
            log::error!("wezmobile_ios_ssh_has_session: SSH session lock is poisoned");
            false
        }
    }
}

#[no_mangle]
pub extern "C" fn wezmobile_ios_ssh_open_pty() -> *mut c_char {
    ffi_error_string("wezmobile_ios_ssh_open_pty", || {
        let size = current_pty_size()?;
        {
            let mut slot = ssh_session_slot()
                .lock()
                .map_err(|_| anyhow!("SSH session lock is poisoned"))?;
            let session = slot
                .as_mut()
                .ok_or_else(|| anyhow!("there is no active SSH session"))?;
            session.open_pty(size)?;
        }
        feed_terminal_and_render(b"\x1b[?25h\x1b[2J\x1b[H")?;
        log::info!("requested remote PTY size={}x{}", size.cols, size.rows);
        Ok(())
    })
}

#[no_mangle]
pub extern "C" fn wezmobile_ios_ssh_pty_ready() -> bool {
    init_logging();
    match ssh_session_slot().lock() {
        Ok(slot) => slot.as_ref().is_some_and(MobileSshSession::pty_is_ready),
        Err(_) => false,
    }
}

/// Writes UTF-8 text to the remote PTY.
///
/// # Safety
/// If `text` is non-null, it must be a valid NUL-terminated UTF-8 C string.
#[no_mangle]
pub unsafe extern "C" fn wezmobile_ios_ssh_write_text(text: *const c_char) -> *mut c_char {
    init_logging();
    let outcome = catch_unwind(AssertUnwindSafe(|| -> Result<()> {
        let text = unsafe { read_c_string(text)? };
        if text.is_empty() {
            return Ok(());
        }
        reset_view_interaction();
        if !write_remote_pty(text.as_bytes())? {
            bail!("remote PTY is not ready");
        }
        log::debug!(
            "committed input bytes={} chars={}",
            text.len(),
            text.chars().count()
        );
        Ok(())
    }));
    let error = match outcome {
        Ok(Ok(())) => None,
        Ok(Err(error)) => {
            log::error!("wezmobile_ios_ssh_write_text failed: {:#}", error);
            Some(format!("{:#}", error))
        }
        Err(_) => Some("wezmobile_ios_ssh_write_text panicked".to_string()),
    };
    return_c_string(error)
}

#[no_mangle]
pub extern "C" fn wezmobile_ios_ssh_pump_terminal() -> bool {
    init_logging();
    let outcome = catch_unwind(AssertUnwindSafe(|| -> Result<bool> {
        let bytes = {
            let mut slot = ssh_session_slot()
                .lock()
                .map_err(|_| anyhow!("SSH session lock is poisoned"))?;
            let Some(session) = slot.as_mut() else {
                return Ok(false);
            };
            session.drain_pty_output(256 * 1024)
        };
        if bytes.is_empty() {
            return render_animation_frame();
        }
        log::debug!("feeding {} remote PTY bytes into wezterm-term", bytes.len());
        feed_terminal_and_render(&bytes)?;
        Ok(true)
    }));
    match outcome {
        Ok(Ok(true)) => true,
        Ok(Ok(false)) => false,
        Ok(Err(error)) => {
            log::error!("wezmobile_ios_ssh_pump_terminal failed: {:#}", error);
            false
        }
        Err(_) => {
            log::error!("wezmobile_ios_ssh_pump_terminal panicked");
            false
        }
    }
}

#[no_mangle]
pub extern "C" fn wezmobile_ios_ssh_disconnect() -> *mut c_char {
    ffi_error_string("wezmobile_ios_ssh_disconnect", || {
        ssh_session_slot()
            .lock()
            .map_err(|_| anyhow!("SSH session lock is poisoned"))?
            .take();
        replace_with_idle_terminal()?;
        log::info!("dropped iOS SSH session independently of the Surface");
        Ok(())
    })
}

#[no_mangle]
pub extern "C" fn wezmobile_ios_ssh_poll_event() -> *mut c_char {
    init_logging();
    let result = catch_unwind(AssertUnwindSafe(|| -> Result<Option<String>> {
        let mut slot = ssh_session_slot()
            .lock()
            .map_err(|_| anyhow!("SSH session lock is poisoned"))?;
        let Some(session) = slot.as_mut() else {
            return Ok(None);
        };
        session
            .try_next_event()?
            .as_ref()
            .map(serialize_client_event)
            .transpose()
    }));

    let value = match result {
        Ok(Ok(value)) => value,
        Ok(Err(error)) => {
            log::error!("wezmobile_ios_ssh_poll_event failed: {:#}", error);
            Some(
                serde_json::json!({"type": "control_error", "message": format!("{:#}", error)})
                    .to_string(),
            )
        }
        Err(_) => Some(
            serde_json::json!({"type": "control_error", "message": "wezmobile_ios_ssh_poll_event panicked"})
                .to_string(),
        ),
    };
    return_c_string(value)
}

#[no_mangle]
pub extern "C" fn wezmobile_ios_ssh_pending_event() -> *mut c_char {
    init_logging();
    let value = ssh_session_slot()
        .lock()
        .ok()
        .and_then(|slot| slot.as_ref().and_then(MobileSshSession::pending_event))
        .and_then(|event| match serialize_client_event(&event) {
            Ok(value) => Some(value),
            Err(error) => {
                log::error!("wezmobile_ios_ssh_pending_event failed: {:#}", error);
                None
            }
        });
    return_c_string(value)
}

#[no_mangle]
pub extern "C" fn wezmobile_ios_ssh_answer_host_verification(trust: bool) -> *mut c_char {
    ffi_error_string("wezmobile_ios_ssh_answer_host_verification", || {
        let mut slot = ssh_session_slot()
            .lock()
            .map_err(|_| anyhow!("SSH session lock is poisoned"))?;
        let session = slot
            .as_mut()
            .ok_or_else(|| anyhow!("there is no active SSH session"))?;
        session.answer_host_verification(trust)?;
        Ok(())
    })
}

/// Answers an SSH authentication prompt with a JSON array of strings.
///
/// # Safety
/// If `answers_json` is non-null, it must be a valid NUL-terminated UTF-8 C string.
#[no_mangle]
pub unsafe extern "C" fn wezmobile_ios_ssh_answer_authentication(
    answers_json: *const c_char,
) -> *mut c_char {
    init_logging();
    let outcome = catch_unwind(AssertUnwindSafe(|| -> Result<()> {
        let answers_json = unsafe { read_c_string(answers_json)? };
        let answers: Vec<String> =
            serde_json::from_str(&answers_json).context("parse authentication answers")?;
        let mut slot = ssh_session_slot()
            .lock()
            .map_err(|_| anyhow!("SSH session lock is poisoned"))?;
        let session = slot
            .as_mut()
            .ok_or_else(|| anyhow!("there is no active SSH session"))?;
        session.answer_authentication(answers)?;
        Ok(())
    }));
    let error = match outcome {
        Ok(Ok(())) => None,
        Ok(Err(error)) => {
            log::error!("wezmobile_ios_ssh_answer_authentication failed: {:#}", error);
            Some(format!("{:#}", error))
        }
        Err(_) => Some("wezmobile_ios_ssh_answer_authentication panicked".to_string()),
    };
    return_c_string(error)
}

/// Starts an isolated SSHMUX session.
///
/// # Safety
/// All non-null string pointers must be valid NUL-terminated UTF-8 C strings.
#[no_mangle]
pub unsafe extern "C" fn wezmobile_ios_mux_start(
    host: *const c_char,
    user: *const c_char,
    port: i32,
    app_files_dir: *const c_char,
    identity_file: *const c_char,
    remote_wezterm_path: *const c_char,
    preferred_remote_tab_id: i64,
    transport_json: *const c_char,
) -> *mut c_char {
    init_logging();
    let outcome = catch_unwind(AssertUnwindSafe(|| -> Result<()> {
        if UPSTREAM_WEZTERM_REVISION != MUX_UPSTREAM_WEZTERM_REVISION {
            bail!(
                "terminal/SSHMUX WezTerm revisions differ: {} != {}",
                UPSTREAM_WEZTERM_REVISION,
                MUX_UPSTREAM_WEZTERM_REVISION,
            );
        }

        let host = unsafe { read_c_string(host)? };
        let user = unsafe { read_c_string(user)? };
        let app_files_dir = unsafe { read_c_string(app_files_dir)? };
        let identity_file = unsafe { read_c_string(identity_file)? };
        let remote_wezterm_path = unsafe { read_c_string(remote_wezterm_path)? };
        let transport_json = unsafe { read_c_string(transport_json)? };
        let port = u16::try_from(port).context("SSH port is outside 1..=65535")?;
        let preferred_remote_tab_id = (preferred_remote_tab_id >= 0)
            .then(|| usize::try_from(preferred_remote_tab_id))
            .transpose()
            .context("preferred remote tab id is outside the platform range")?;

        if ssh_session_slot()
            .lock()
            .map_err(|_| anyhow!("SSH session lock is poisoned"))?
            .is_some()
        {
            bail!("a plain SSH session is active; disconnect it before attaching SSHMUX");
        }
        {
            let slot = mux_session_slot()
                .lock()
                .map_err(|_| anyhow!("SSHMUX session lock is poisoned"))?;
            if slot.is_some() {
                bail!("an SSHMUX session is already active");
            }
        }

        let private_home = PathBuf::from(&app_files_dir);
        for relative in ["ssh/identities", "cache", "config", "data", "runtime"] {
            std::fs::create_dir_all(private_home.join(relative))
                .with_context(|| format!("create app-private {relative} directory"))?;
        }
        IMAGE_BLOB_STORAGE
            .get_or_init(|| {
                let blob_dir = private_home.join("image-blob-leases");
                let blob_storage =
                    wezterm_blob_leases::simple_tempdir::SimpleTempDir::new_in(&blob_dir)
                        .map_err(|error| format!("create image blob storage: {error:#}"))?;
                wezterm_blob_leases::register_storage(Arc::new(blob_storage))
                    .map_err(|error| format!("register image blob storage: {error:#}"))?;
                log::info!(
                    "registered SSHMUX image blob lease storage in {}",
                    blob_dir.display()
                );
                Ok(())
            })
            .as_ref()
            .map_err(|error| anyhow!("{error}"))?;
        let identity = (!identity_file.is_empty()).then(|| PathBuf::from(identity_file));
        let mut endpoint = MuxEndpoint::new(
            &host,
            &user,
            port,
            &app_files_dir,
            identity,
            &remote_wezterm_path,
        )?;
        let transport = wezmobile_mux::TransportConfig::from_json(&transport_json)?;
        let has_proxy = transport.proxy.is_some();
        let jump_hops = transport.jump_hosts.len();
        if !transport.is_direct() {
            endpoint = endpoint.with_transport(transport)?;
        }
        let session =
            MobileMuxSession::start(endpoint, current_mux_size()?, preferred_remote_tab_id)?;

        reset_view_interaction();
        MUX_READY.store(false, Ordering::SeqCst);
        mux_session_slot()
            .lock()
            .map_err(|_| anyhow!("SSHMUX session lock is poisoned"))?
            .replace(session);
        log::info!(
            "starting isolated iOS SSHMUX attachment user={} host={} port={} proxy={} jump_hops={} revision={}",
            user,
            host,
            port,
            has_proxy,
            jump_hops,
            MUX_UPSTREAM_WEZTERM_REVISION,
        );
        Ok(())
    }));

    let error = match outcome {
        Ok(Ok(())) => None,
        Ok(Err(error)) => {
            log::error!("wezmobile_ios_mux_start failed: {:#}", error);
            Some(format!("{:#}", error))
        }
        Err(_) => Some("wezmobile_ios_mux_start panicked".to_string()),
    };
    return_c_string(error)
}

#[no_mangle]
pub extern "C" fn wezmobile_ios_mux_has_session() -> bool {
    init_logging();
    match mux_session_slot().lock() {
        Ok(slot) => slot.is_some(),
        Err(_) => {
            log::error!("wezmobile_ios_mux_has_session: SSHMUX session lock is poisoned");
            false
        }
    }
}

#[no_mangle]
pub extern "C" fn wezmobile_ios_mux_ready() -> bool {
    MUX_READY.load(Ordering::SeqCst)
}

#[no_mangle]
pub extern "C" fn wezmobile_ios_mux_pump_terminal() -> bool {
    init_logging();
    let outcome = catch_unwind(AssertUnwindSafe(pump_mux_terminal));
    match outcome {
        Ok(Ok(true)) => true,
        Ok(Ok(false)) => false,
        Ok(Err(error)) => {
            let message = format!("{error:#}");
            log::error!("wezmobile_ios_mux_pump_terminal failed: {message}");
            report_mux_transport_failure(message);
            false
        }
        Err(_) => {
            log::error!("wezmobile_ios_mux_pump_terminal panicked");
            report_mux_transport_failure("wezmobile_ios_mux_pump_terminal panicked".to_string());
            false
        }
    }
}

#[no_mangle]
pub extern "C" fn wezmobile_ios_mux_poll_event() -> *mut c_char {
    init_logging();
    let result = catch_unwind(AssertUnwindSafe(|| -> Result<Option<String>> {
        let event = {
            let slot = mux_session_slot()
                .lock()
                .map_err(|_| anyhow!("SSHMUX session lock is poisoned"))?;
            slot.as_ref().and_then(MobileMuxSession::try_next_event)
        };
        if let Some(event) = event {
            match event {
                MuxEvent::Attached { .. } => {
                    MUX_READY.store(true, Ordering::SeqCst);
                    if let Err(error) = resize_remote_pty_if_ready() {
                        log::warn!("unable to size newly attached SSHMUX pane: {error:#}");
                    }
                }
                MuxEvent::Detached | MuxEvent::Error { .. } => {
                    MUX_READY.store(false, Ordering::SeqCst)
                }
                MuxEvent::Connecting
                | MuxEvent::VerifyHost { .. }
                | MuxEvent::Authenticate { .. }
                | MuxEvent::TabsChanged { .. } => {}
            }
            return serialize_mux_event(&event).map(Some);
        }
        Ok(None)
    }));

    let value = match result {
        Ok(Ok(value)) => value,
        Ok(Err(error)) => {
            log::error!("wezmobile_ios_mux_poll_event failed: {:#}", error);
            Some(
                serde_json::json!({"type": "error", "message": format!("{:#}", error)}).to_string(),
            )
        }
        Err(_) => Some(
            serde_json::json!({"type": "error", "message": "wezmobile_ios_mux_poll_event panicked"})
                .to_string(),
        ),
    };
    return_c_string(value)
}

#[no_mangle]
pub extern "C" fn wezmobile_ios_mux_pending_event() -> *mut c_char {
    init_logging();
    let value = match catch_unwind(AssertUnwindSafe(|| -> Result<Option<String>> {
        let event = {
            let slot = mux_session_slot()
                .lock()
                .map_err(|_| anyhow!("SSHMUX session lock is poisoned"))?;
            slot.as_ref().and_then(MobileMuxSession::pending_event)
        };
        match event {
            Some(event) => serialize_mux_event(&event).map(Some),
            None => Ok(None),
        }
    })) {
        Ok(Ok(value)) => value,
        Ok(Err(error)) => {
            log::error!("wezmobile_ios_mux_pending_event failed: {:#}", error);
            None
        }
        Err(_) => None,
    };
    return_c_string(value)
}

#[no_mangle]
pub extern "C" fn wezmobile_ios_mux_answer_host_verification(trust: bool) -> *mut c_char {
    ffi_error_string("wezmobile_ios_mux_answer_host_verification", || {
        let slot = mux_session_slot()
            .lock()
            .map_err(|_| anyhow!("SSHMUX session lock is poisoned"))?;
        let session = slot
            .as_ref()
            .ok_or_else(|| anyhow!("no active SSHMUX session"))?;
        session.answer_host_verification(trust)
    })
}

/// Answers an SSHMUX authentication prompt with a JSON array of strings.
///
/// # Safety
/// If `answers_json` is non-null, it must be a valid NUL-terminated UTF-8 C string.
#[no_mangle]
pub unsafe extern "C" fn wezmobile_ios_mux_answer_authentication(
    answers_json: *const c_char,
) -> *mut c_char {
    let raw = match unsafe { read_c_string(answers_json) } {
        Ok(value) => value,
        Err(error) => return return_c_string(Some(format!("{error:#}"))),
    };
    ffi_error_string("wezmobile_ios_mux_answer_authentication", || {
        let answers: Vec<String> = serde_json::from_str(&raw)?;
        let slot = mux_session_slot()
            .lock()
            .map_err(|_| anyhow!("SSHMUX session lock is poisoned"))?;
        let session = slot
            .as_ref()
            .ok_or_else(|| anyhow!("no active SSHMUX session"))?;
        session.answer_authentication(answers)
    })
}

#[no_mangle]
pub extern "C" fn wezmobile_ios_mux_current_tabs() -> *mut c_char {
    init_logging();
    let value = catch_unwind(AssertUnwindSafe(|| -> Result<Option<String>> {
        if !MUX_READY.load(Ordering::SeqCst) {
            return Ok(None);
        }
        let slot = mux_session_slot()
            .lock()
            .map_err(|_| anyhow!("SSHMUX session lock is poisoned"))?;
        let Some(session) = slot.as_ref() else {
            return Ok(None);
        };
        let tabs = session.tabs()?;
        Ok(Some(
            serde_json::to_string(&tabs).context("serialize current SSHMUX tabs")?,
        ))
    }))
    .ok()
    .and_then(|result| match result {
        Ok(value) => value,
        Err(error) => {
            log::error!("wezmobile_ios_mux_current_tabs failed: {:#}", error);
            None
        }
    });
    return_c_string(value)
}

pub(crate) fn with_mux_session(
    operation: &str,
    callback: impl FnOnce(&MobileMuxSession) -> Result<()>,
) -> Result<()> {
    let slot = mux_session_slot()
        .lock()
        .map_err(|_| anyhow!("SSHMUX session lock is poisoned"))?;
    let session = slot
        .as_ref()
        .ok_or_else(|| anyhow!("there is no active SSHMUX session"))?;
    callback(session).with_context(|| operation.to_string())
}

#[no_mangle]
pub extern "C" fn wezmobile_ios_mux_activate_relative(delta: i32) -> *mut c_char {
    ffi_error_string("wezmobile_ios_mux_activate_relative", || {
        if delta != -1 && delta != 1 {
            bail!("relative tab delta must be -1 or 1");
        }
        with_mux_session("activate remote tab", |session| {
            session.activate_relative(delta as isize)
        })?;
        Ok(())
    })
}

#[no_mangle]
pub extern "C" fn wezmobile_ios_mux_activate_tab(remote_tab_id: i64) -> *mut c_char {
    ffi_error_string("wezmobile_ios_mux_activate_tab", || {
        let remote_tab_id =
            usize::try_from(remote_tab_id).context("remote tab id must be non-negative")?;
        with_mux_session("restore remote tab", |session| {
            session.activate(remote_tab_id)
        })?;
        Ok(())
    })
}

#[no_mangle]
pub extern "C" fn wezmobile_ios_mux_spawn_tab() -> *mut c_char {
    ffi_error_string("wezmobile_ios_mux_spawn_tab", || {
        with_mux_session("spawn remote tab", MobileMuxSession::spawn_tab)?;
        reset_view_interaction();
        Ok(())
    })
}

#[no_mangle]
pub extern "C" fn wezmobile_ios_mux_close_active_tab() -> *mut c_char {
    ffi_error_string("wezmobile_ios_mux_close_active_tab", || {
        with_mux_session("close active remote tab", |session| {
            session.close_active_tab()
        })?;
        reset_view_interaction();
        Ok(())
    })
}

#[no_mangle]
pub extern "C" fn wezmobile_ios_mux_detach() -> *mut c_char {
    ffi_error_string("wezmobile_ios_mux_detach", || {
        let session = mux_session_slot()
            .lock()
            .map_err(|_| anyhow!("SSHMUX session lock is poisoned"))?
            .take();
        MUX_READY.store(false, Ordering::SeqCst);
        LAST_MUX_SNAPSHOT.with(|last| last.borrow_mut().take());
        LAST_MUX_FRAME.with(|frame| frame.borrow_mut().take());
        let detach_result = if let Some(session) = session {
            let result = session.detach();
            drop(session);
            result
        } else {
            Ok(())
        };
        replace_with_idle_terminal()?;
        detach_result?;
        log::info!("safely detached iOS SSHMUX client; remote panes were not killed");
        Ok(())
    })
}

#[no_mangle]
pub extern "C" fn wezmobile_ios_mux_ping() -> bool {
    init_logging();
    catch_unwind(AssertUnwindSafe(|| {
        if !MUX_READY.load(Ordering::SeqCst) {
            return false;
        }
        let Ok(guard) = mux_session_slot().lock() else {
            return false;
        };
        let Some(session) = guard.as_ref() else {
            return false;
        };
        session.ping().is_ok()
    }))
    .unwrap_or(false)
}
