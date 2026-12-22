use std::sync::{Arc, Mutex};

pub mod client;
pub mod discovery;
pub mod domain;
pub mod pane;

#[derive(Debug, Clone)]
pub struct MobileSshAuthPrompt {
    pub prompt: String,
    pub echo: bool,
}

pub trait MobileSshPromptHandler: Send + Sync {
    fn verify_host(&self, message: String) -> anyhow::Result<bool>;
    fn authenticate(
        &self,
        username: String,
        instructions: String,
        prompts: Vec<MobileSshAuthPrompt>,
    ) -> anyhow::Result<Vec<String>>;
}

fn prompt_handler_slot() -> &'static Mutex<Option<Arc<dyn MobileSshPromptHandler>>> {
    static SLOT: std::sync::OnceLock<Mutex<Option<Arc<dyn MobileSshPromptHandler>>>> =
        std::sync::OnceLock::new();
    SLOT.get_or_init(|| Mutex::new(None))
}

pub fn set_mobile_ssh_prompt_handler(handler: Option<Arc<dyn MobileSshPromptHandler>>) {
    if let Ok(mut slot) = prompt_handler_slot().lock() {
        *slot = handler;
    }
}

pub(crate) fn mobile_ssh_prompt_handler() -> Option<Arc<dyn MobileSshPromptHandler>> {
    prompt_handler_slot()
        .lock()
        .ok()
        .and_then(|slot| slot.clone())
}
