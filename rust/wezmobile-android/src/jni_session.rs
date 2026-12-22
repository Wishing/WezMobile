use crate::*;

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_wishing_wezmobile_NativeBridge_nativeSshStart(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    host: JString<'_>,
    user: JString<'_>,
    port: jint,
    app_files_dir: JString<'_>,
    identity_file: JString<'_>,
    transport_json: JString<'_>,
) -> jstring {
    init_logging();
    let outcome = catch_unwind(AssertUnwindSafe(|| -> Result<()> {
        if UPSTREAM_WEZTERM_REVISION != SSH_UPSTREAM_WEZTERM_REVISION {
            bail!(
                "terminal/SSH WezTerm revisions differ: {} != {}",
                UPSTREAM_WEZTERM_REVISION,
                SSH_UPSTREAM_WEZTERM_REVISION,
            );
        }
        let host = read_java_string(&mut env, &host)?;
        let user = read_java_string(&mut env, &user)?;
        let app_files_dir = read_java_string(&mut env, &app_files_dir)?;
        let identity_file = read_java_string(&mut env, &identity_file)?;
        let transport_json = read_java_string(&mut env, &transport_json)?;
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
            "starting isolated Android SSH session user={} host={} port={} proxy={} jump_hops={} revision={}",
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
            log::error!("nativeSshStart failed: {:#}", error);
            Some(format!("{:#}", error))
        }
        Err(_) => {
            log::error!("nativeSshStart panicked");
            Some("nativeSshStart panicked".to_string())
        }
    };
    return_java_string(&mut env, error)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_wishing_wezmobile_NativeBridge_nativeSshHasSession(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
) -> jboolean {
    init_logging();
    match ssh_session_slot().lock() {
        Ok(slot) if slot.is_some() => JNI_TRUE,
        Ok(_) => JNI_FALSE,
        Err(_) => {
            log::error!("nativeSshHasSession: SSH session lock is poisoned");
            JNI_FALSE
        }
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_wishing_wezmobile_NativeBridge_nativeSshOpenPty(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
) -> jstring {
    ffi_error_string(&mut env, "nativeSshOpenPty", || {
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

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_wishing_wezmobile_NativeBridge_nativeSshPtyReady(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
) -> jboolean {
    init_logging();
    match ssh_session_slot().lock() {
        Ok(slot) if slot.as_ref().is_some_and(MobileSshSession::pty_is_ready) => JNI_TRUE,
        _ => JNI_FALSE,
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_wishing_wezmobile_NativeBridge_nativeSshPumpTerminal(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
) -> jboolean {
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
            // No fresh PTY output; still present a frame when animated
            // imagery (GIF/APNG) is due to advance on wall-clock time.
            return render_animation_frame();
        }
        log::debug!("feeding {} remote PTY bytes into wezterm-term", bytes.len());
        feed_terminal_and_render(&bytes)?;
        Ok(true)
    }));
    match outcome {
        Ok(Ok(true)) => JNI_TRUE,
        Ok(Ok(false)) => JNI_FALSE,
        Ok(Err(error)) => {
            log::error!("nativeSshPumpTerminal failed: {:#}", error);
            JNI_FALSE
        }
        Err(_) => {
            log::error!("nativeSshPumpTerminal panicked");
            JNI_FALSE
        }
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_wishing_wezmobile_NativeBridge_nativeSshDisconnect(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
) -> jstring {
    ffi_error_string(&mut env, "nativeSshDisconnect", || {
        ssh_session_slot()
            .lock()
            .map_err(|_| anyhow!("SSH session lock is poisoned"))?
            .take();
        replace_with_idle_terminal()?;
        log::info!("dropped Android SSH session independently of the Surface");
        Ok(())
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_wishing_wezmobile_NativeBridge_nativeSshPollEvent(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
) -> jstring {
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
            log::error!("nativeSshPollEvent failed: {:#}", error);
            Some(
                serde_json::json!({"type": "control_error", "message": format!("{:#}", error)})
                    .to_string(),
            )
        }
        Err(_) => Some(
            serde_json::json!({"type": "control_error", "message": "nativeSshPollEvent panicked"})
                .to_string(),
        ),
    };
    return_java_string(&mut env, value)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_wishing_wezmobile_NativeBridge_nativeSshPendingEvent(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
) -> jstring {
    init_logging();
    let value = ssh_session_slot()
        .lock()
        .ok()
        .and_then(|slot| slot.as_ref().and_then(MobileSshSession::pending_event))
        .and_then(|event| match serialize_client_event(&event) {
            Ok(value) => Some(value),
            Err(error) => {
                log::error!("nativeSshPendingEvent failed: {:#}", error);
                None
            }
        });
    return_java_string(&mut env, value)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_wishing_wezmobile_NativeBridge_nativeSshAnswerHostVerification(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    trust: jboolean,
) -> jstring {
    ffi_error_string(&mut env, "nativeSshAnswerHostVerification", || {
        let mut slot = ssh_session_slot()
            .lock()
            .map_err(|_| anyhow!("SSH session lock is poisoned"))?;
        let session = slot
            .as_mut()
            .ok_or_else(|| anyhow!("there is no active SSH session"))?;
        session.answer_host_verification(trust != JNI_FALSE)?;
        Ok(())
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_wishing_wezmobile_NativeBridge_nativeSshAnswerAuthentication(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    answers_json: JString<'_>,
) -> jstring {
    init_logging();
    let outcome = catch_unwind(AssertUnwindSafe(|| -> Result<()> {
        let answers_json = read_java_string(&mut env, &answers_json)?;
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
            log::error!("nativeSshAnswerAuthentication failed: {:#}", error);
            Some(format!("{:#}", error))
        }
        Err(_) => Some("nativeSshAnswerAuthentication panicked".to_string()),
    };
    return_java_string(&mut env, error)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_wishing_wezmobile_NativeBridge_nativeMuxStart(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    host: JString<'_>,
    user: JString<'_>,
    port: jint,
    app_files_dir: JString<'_>,
    identity_file: JString<'_>,
    remote_wezterm_path: JString<'_>,
    preferred_remote_tab_id: jlong,
    transport_json: JString<'_>,
) -> jstring {
    init_logging();
    let outcome = catch_unwind(AssertUnwindSafe(|| -> Result<()> {
        if UPSTREAM_WEZTERM_REVISION != MUX_UPSTREAM_WEZTERM_REVISION {
            bail!(
                "terminal/SSHMUX WezTerm revisions differ: {} != {}",
                UPSTREAM_WEZTERM_REVISION,
                MUX_UPSTREAM_WEZTERM_REVISION,
            );
        }

        let host = read_java_string(&mut env, &host)?;
        let user = read_java_string(&mut env, &user)?;
        let app_files_dir = read_java_string(&mut env, &app_files_dir)?;
        let identity_file = read_java_string(&mut env, &identity_file)?;
        let remote_wezterm_path = read_java_string(&mut env, &remote_wezterm_path)?;
        let transport_json = read_java_string(&mut env, &transport_json)?;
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
        // MUX image PDUs deserialize into the process-global blob store.
        // Retain the same store across detach/re-attach: previously hydrated
        // ImageData leases may still be referenced by the rendered snapshot.
        IMAGE_BLOB_STORAGE
            .get_or_init(|| {
                let blob_dir = private_home.join("image-blob-leases");
                let blob_storage =
                    wezterm_blob_leases::simple_tempdir::SimpleTempDir::new_in(&blob_dir)
                        .map_err(|error| format!("create image blob storage: {error:#}"))?;
                wezterm_blob_leases::register_storage(Arc::new(blob_storage))
                    .map_err(|error| format!("register image blob storage: {error:#}"))?;
                log::info!("registered SSHMUX image blob lease storage in {}", blob_dir.display());
                Ok(())
            })
            .as_ref()
            .map_err(|error| anyhow!("{error}"))?;
        #[cfg(target_os = "android")]
        if !dirs_next::set_mobile_home_dir(private_home) {
            bail!("Android private home was already initialized to a different directory");
        }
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
            "starting isolated Android SSHMUX attachment user={} host={} port={} proxy={} jump_hops={} revision={}",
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
            log::error!("nativeMuxStart failed: {:#}", error);
            Some(format!("{:#}", error))
        }
        Err(_) => Some("nativeMuxStart panicked".to_string()),
    };
    return_java_string(&mut env, error)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_wishing_wezmobile_NativeBridge_nativeMuxHasSession(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
) -> jboolean {
    init_logging();
    match mux_session_slot().lock() {
        Ok(slot) if slot.is_some() => JNI_TRUE,
        Ok(_) => JNI_FALSE,
        Err(_) => {
            log::error!("nativeMuxHasSession: SSHMUX session lock is poisoned");
            JNI_FALSE
        }
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_wishing_wezmobile_NativeBridge_nativeMuxReady(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
) -> jboolean {
    if MUX_READY.load(Ordering::SeqCst) {
        JNI_TRUE
    } else {
        JNI_FALSE
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_wishing_wezmobile_NativeBridge_nativeMuxPumpTerminal(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
) -> jboolean {
    init_logging();
    let outcome = catch_unwind(AssertUnwindSafe(pump_mux_terminal));
    match outcome {
        Ok(Ok(true)) => JNI_TRUE,
        Ok(Ok(false)) => JNI_FALSE,
        Ok(Err(error)) => {
            let message = format!("{error:#}");
            log::error!("nativeMuxPumpTerminal failed: {message}");
            report_mux_transport_failure(message);
            JNI_FALSE
        }
        Err(_) => {
            log::error!("nativeMuxPumpTerminal panicked");
            report_mux_transport_failure("nativeMuxPumpTerminal panicked".to_string());
            JNI_FALSE
        }
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_wishing_wezmobile_NativeBridge_nativeMuxPollEvent(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
) -> jstring {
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
                    // The Surface may have changed while the SSHMUX handshake
                    // was pending; before this event MUX_READY suppresses all
                    // resize calls. Push the latest grid as soon as attached.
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
            log::error!("nativeMuxPollEvent failed: {:#}", error);
            Some(
                serde_json::json!({"type": "error", "message": format!("{:#}", error)}).to_string(),
            )
        }
        Err(_) => Some(
            serde_json::json!({"type": "error", "message": "nativeMuxPollEvent panicked"})
                .to_string(),
        ),
    };
    return_java_string(&mut env, value)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_wishing_wezmobile_NativeBridge_nativeMuxPendingEvent(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
) -> jstring {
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
            log::error!("nativeMuxPendingEvent failed: {:#}", error);
            None
        }
        Err(_) => None,
    };
    return_java_string(&mut env, value)
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_wishing_wezmobile_NativeBridge_nativeMuxAnswerHostVerification(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    trust: jboolean,
) -> jstring {
    ffi_error_string(&mut env, "nativeMuxAnswerHostVerification", || {
        let slot = mux_session_slot()
            .lock()
            .map_err(|_| anyhow!("SSHMUX session lock is poisoned"))?;
        let session = slot
            .as_ref()
            .ok_or_else(|| anyhow!("no active SSHMUX session"))?;
        session.answer_host_verification(trust == JNI_TRUE)
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_wishing_wezmobile_NativeBridge_nativeMuxAnswerAuthentication(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    answers_json: JString<'_>,
) -> jstring {
    let raw = match read_java_string(&mut env, &answers_json) {
        Ok(value) => value,
        Err(error) => return return_java_string(&mut env, Some(format!("{error:#}"))),
    };
    ffi_error_string(&mut env, "nativeMuxAnswerAuthentication", || {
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

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_wishing_wezmobile_NativeBridge_nativeMuxCurrentTabs(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
) -> jstring {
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
            log::error!("nativeMuxCurrentTabs failed: {:#}", error);
            None
        }
    });
    return_java_string(&mut env, value)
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

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_wishing_wezmobile_NativeBridge_nativeMuxActivateRelative(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    delta: jint,
) -> jstring {
    ffi_error_string(&mut env, "nativeMuxActivateRelative", || {
        if delta != -1 && delta != 1 {
            bail!("relative tab delta must be -1 or 1");
        }
        // No reset here: the next pump detects the active-tab change, saves
        // the outgoing tab's viewport anchor, and restores the incoming tab's
        // own anchor. Zeroing here would destroy the outgoing scroll position.
        with_mux_session("activate remote tab", |session| {
            session.activate_relative(delta as isize)
        })?;
        Ok(())
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_wishing_wezmobile_NativeBridge_nativeMuxActivateTab(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    remote_tab_id: jlong,
) -> jstring {
    ffi_error_string(&mut env, "nativeMuxActivateTab", || {
        let remote_tab_id =
            usize::try_from(remote_tab_id).context("remote tab id must be non-negative")?;
        // Same as above: the pump owns per-tab anchor save/restore on switch.
        with_mux_session("restore remote tab", |session| {
            session.activate(remote_tab_id)
        })?;
        Ok(())
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_wishing_wezmobile_NativeBridge_nativeMuxSpawnTab(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
) -> jstring {
    ffi_error_string(&mut env, "nativeMuxSpawnTab", || {
        with_mux_session("spawn remote tab", MobileMuxSession::spawn_tab)?;
        reset_view_interaction();
        Ok(())
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_wishing_wezmobile_NativeBridge_nativeMuxCloseActiveTab(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
) -> jstring {
    ffi_error_string(&mut env, "nativeMuxCloseActiveTab", || {
        with_mux_session("close active remote tab", |session| {
            session.close_active_tab()
        })?;
        reset_view_interaction();
        Ok(())
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_wishing_wezmobile_NativeBridge_nativeMuxDetach(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
) -> jstring {
    ffi_error_string(&mut env, "nativeMuxDetach", || {
        // Release the global lock before the synchronous domain detach and
        // runtime-thread join. This also prevents lock-order inversions with
        // renderer resize or input callbacks.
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
        log::info!("safely detached Android SSHMUX client; remote panes were not killed");
        Ok(())
    })
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_com_wishing_wezmobile_NativeBridge_nativeMuxPing(
    _env: JNIEnv<'_>,
    _class: JClass<'_>,
) -> jboolean {
    init_logging();
    let alive = catch_unwind(AssertUnwindSafe(|| {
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
    .unwrap_or(false);
    if alive { JNI_TRUE } else { JNI_FALSE }
}

