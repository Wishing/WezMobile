use crate::*;


pub(crate) struct MuxPromptBridge {
    pub(crate) event_tx: Sender<MuxEvent>,
    pub(crate) pending_event: Mutex<Option<MuxEvent>>,
    pub(crate) pending_host_verify: Mutex<Option<Sender<bool>>>,
    pub(crate) pending_auth: Mutex<Option<Sender<Vec<String>>>>,
}

impl MuxPromptBridge {
    pub(crate) fn new(event_tx: Sender<MuxEvent>) -> Self {
        Self {
            event_tx,
            pending_event: Mutex::new(None),
            pending_host_verify: Mutex::new(None),
            pending_auth: Mutex::new(None),
        }
    }

    pub(crate) fn pending_event(&self) -> Option<MuxEvent> {
        self.pending_event
            .lock()
            .ok()
            .and_then(|slot| slot.clone())
    }

    pub(crate) fn answer_host_verification(&self, trust: bool) -> anyhow::Result<()> {
        let sender = self
            .pending_host_verify
            .lock()
            .map_err(|_| anyhow!("host verify lock poisoned"))?
            .take()
            .ok_or_else(|| anyhow!("no pending SSH host verification challenge"))?;
        if let Ok(mut pending) = self.pending_event.lock() {
            if matches!(pending.as_ref(), Some(MuxEvent::VerifyHost { .. })) {
                *pending = None;
            }
        }
        sender
            .send(trust)
            .map_err(|_| anyhow!("host verification waiter already disconnected"))
    }

    pub(crate) fn answer_authentication(&self, answers: Vec<String>) -> anyhow::Result<()> {
        let sender = self
            .pending_auth
            .lock()
            .map_err(|_| anyhow!("auth lock poisoned"))?
            .take()
            .ok_or_else(|| anyhow!("no pending SSH authentication challenge"))?;
        if let Ok(mut pending) = self.pending_event.lock() {
            if matches!(pending.as_ref(), Some(MuxEvent::Authenticate { .. })) {
                *pending = None;
            }
        }
        sender
            .send(answers)
            .map_err(|_| anyhow!("authentication waiter already disconnected"))
    }

    pub(crate) fn cancel_pending(&self) {
        if let Ok(mut slot) = self.pending_host_verify.lock() {
            slot.take();
        }
        if let Ok(mut slot) = self.pending_auth.lock() {
            slot.take();
        }
        if let Ok(mut slot) = self.pending_event.lock() {
            slot.take();
        }
    }
}

impl wezterm_client::AndroidSshPromptHandler for MuxPromptBridge {
    fn verify_host(&self, message: String) -> anyhow::Result<bool> {
        let (tx, rx) = mpsc::channel();
        {
            let mut slot = self
                .pending_host_verify
                .lock()
                .map_err(|_| anyhow!("host verify lock poisoned"))?;
            *slot = Some(tx);
        }
        let event = MuxEvent::VerifyHost { message };
        if let Ok(mut pending) = self.pending_event.lock() {
            *pending = Some(event.clone());
        }
        let _ = self.event_tx.send(event);
        rx.recv()
            .map_err(|_| anyhow!("host verification cancelled"))
    }

    fn authenticate(
        &self,
        username: String,
        instructions: String,
        prompts: Vec<wezterm_client::AndroidSshAuthPrompt>,
    ) -> anyhow::Result<Vec<String>> {
        let (tx, rx) = mpsc::channel();
        {
            let mut slot = self
                .pending_auth
                .lock()
                .map_err(|_| anyhow!("auth lock poisoned"))?;
            *slot = Some(tx);
        }
        let mux_prompts = prompts
            .into_iter()
            .map(|p| MuxAuthPrompt {
                prompt: p.prompt,
                echo: p.echo,
            })
            .collect();
        let event = MuxEvent::Authenticate {
            username,
            instructions,
            prompts: mux_prompts,
        };
        if let Ok(mut pending) = self.pending_event.lock() {
            *pending = Some(event.clone());
        }
        let _ = self.event_tx.send(event);
        rx.recv().map_err(|_| anyhow!("authentication cancelled"))
    }
}

