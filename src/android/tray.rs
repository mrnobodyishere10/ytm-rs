//! Android has no system tray. This is tray.rs's API with a tray that can't be made, so
//! "Close to tray" turns itself off and says why, as it does on a Linux desktop without one.
#![allow(dead_code)]

use std::sync::atomic::{AtomicBool, Ordering};

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum Cmd {
    Click,
    Toggle,
    PlayPause,
    Next,
    Prev,
    Recognize,
    Quit,
}

static INTERACTING: AtomicBool = AtomicBool::new(false);

/// Mirrors tray.rs: written from Settings, never read (no tray icon to scroll over).
pub static VOLUME_STEP: std::sync::atomic::AtomicU32 = std::sync::atomic::AtomicU32::new(0);

pub fn double_click_time() -> std::time::Duration {
    std::time::Duration::from_millis(500)
}

#[derive(Debug)]
pub struct Unsupported(pub String);

impl std::fmt::Display for Unsupported {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str(&self.0)
    }
}

impl std::error::Error for Unsupported {}

pub struct Tray;

impl Tray {
    pub fn new(_icon: &crate::appicon::Variant, _wait: bool, _wake: impl Fn() + Send + Sync + Clone + 'static, _turn: impl Fn(f32) + Send + Sync + 'static) -> anyhow::Result<Self> {
        Err(Unsupported("Android has no system tray".to_owned()).into())
    }

    pub fn visible(&self) -> bool {
        false
    }

    pub fn set_shown(&mut self, _shown: bool) {}

    pub fn set_now(&mut self, _song: Option<(&str, &str)>, _playing: bool) {}
}

pub fn take() -> Vec<Cmd> {
    Vec::new()
}

pub fn interacting() -> bool {
    INTERACTING.load(Ordering::Relaxed)
}

pub fn finish_interaction() {
    INTERACTING.store(false, Ordering::Relaxed);
}
