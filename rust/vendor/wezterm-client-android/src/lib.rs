use std::sync::{Arc, Mutex};

pub mod client;
pub mod discovery;
pub mod domain;
pub mod pane;

#[derive(Debug, Clone)]
pub struct AndroidSshAuthPrompt {
    pub prompt: String,
    pub echo: bool,
}

pub trait AndroidSshPromptHandler: Send + Sync {
    fn verify_host(&self, message: String) -> anyhow::Result<bool>;
    fn authenticate(
        &self,
        username: String,
        instructions: String,
        prompts: Vec<AndroidSshAuthPrompt>,
    ) -> anyhow::Result<Vec<String>>;
}

fn prompt_handler_slot() -> &'static Mutex<Option<Arc<dyn AndroidSshPromptHandler>>> {
    static SLOT: std::sync::OnceLock<Mutex<Option<Arc<dyn AndroidSshPromptHandler>>>> =
        std::sync::OnceLock::new();
    SLOT.get_or_init(|| Mutex::new(None))
}

pub fn set_android_ssh_prompt_handler(handler: Option<Arc<dyn AndroidSshPromptHandler>>) {
    if let Ok(mut slot) = prompt_handler_slot().lock() {
        *slot = handler;
    }
}

pub(crate) fn android_ssh_prompt_handler() -> Option<Arc<dyn AndroidSshPromptHandler>> {
    prompt_handler_slot()
        .lock()
        .ok()
        .and_then(|slot| slot.clone())
}
