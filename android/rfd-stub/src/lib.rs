//! Android has no desktop file or message dialogs. This is the part of rfd's API the app
//! calls, so the same code builds there: pickers answer "nothing chosen", message
//! dialogs log what they would have said.

use std::path::{Path, PathBuf};

#[derive(Default, Clone)]
pub struct FileDialog;

impl FileDialog {
    pub fn new() -> Self {
        Self
    }
    pub fn set_title(self, _title: impl Into<String>) -> Self {
        self
    }
    pub fn set_directory<P: AsRef<Path>>(self, _path: P) -> Self {
        self
    }
    pub fn set_file_name(self, _name: impl Into<String>) -> Self {
        self
    }
    pub fn add_filter(self, _name: impl Into<String>, _extensions: &[impl ToString]) -> Self {
        self
    }
    pub fn pick_file(self) -> Option<PathBuf> {
        None
    }
    pub fn pick_files(self) -> Option<Vec<PathBuf>> {
        None
    }
    pub fn pick_folder(self) -> Option<PathBuf> {
        None
    }
    pub fn save_file(self) -> Option<PathBuf> {
        None
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, Default)]
pub enum MessageLevel {
    #[default]
    Info,
    Warning,
    Error,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, Default)]
pub enum MessageButtons {
    #[default]
    Ok,
    OkCancel,
    YesNo,
    YesNoCancel,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub enum MessageDialogResult {
    Ok,
    Cancel,
    Yes,
    No,
    Custom(String),
}

#[derive(Default, Clone)]
pub struct MessageDialog {
    title: String,
    description: String,
}

impl MessageDialog {
    pub fn new() -> Self {
        Self::default()
    }
    pub fn set_level(self, _level: MessageLevel) -> Self {
        self
    }
    pub fn set_title(mut self, title: impl Into<String>) -> Self {
        self.title = title.into();
        self
    }
    pub fn set_description(mut self, description: impl Into<String>) -> Self {
        self.description = description.into();
        self
    }
    pub fn set_buttons(self, _buttons: MessageButtons) -> Self {
        self
    }
    pub fn show(self) -> MessageDialogResult {
        eprintln!("{}: {}", self.title, self.description);
        MessageDialogResult::Ok
    }
}
