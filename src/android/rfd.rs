//! Android stand-in for the `rfd` file/message dialogs, backed by the Storage
//! Access Framework through the Java bridge (`src/android_bridge.rs`).
//!
//! Callers keep the desktop shape — pick a file, get a path, read or write it:
//! - picks copy the chosen document into the app cache and return that path;
//! - saves ask SAF where the file goes first, return a cache path to write, and
//!   a watcher thread copies it to the chosen document once writing settles;
//! - picking a folder records the SAF tree (downloads are mirrored into it and
//!   published to MediaStore) and returns the app's real downloads folder, since
//!   the downloads module works with plain paths throughout.
//!
//! All of these block the calling thread, as the desktop dialogs do; callers
//! already run them off the UI thread (one history export aside).

#[allow(dead_code)]
use std::path::{Path, PathBuf};
use std::time::{Duration, SystemTime};

#[derive(Default, Clone)]
pub struct FileDialog {
    title: String,
    directory: Option<PathBuf>,
    file_name: Option<String>,
    filters: Vec<(String, Vec<String>)>,
}

impl FileDialog {
    pub fn new() -> Self {
        Self::default()
    }
    pub fn set_title(mut self, title: impl Into<String>) -> Self {
        self.title = title.into();
        self
    }
    pub fn set_directory<P: AsRef<Path>>(mut self, path: P) -> Self {
        self.directory = Some(path.as_ref().to_path_buf());
        self
    }
    pub fn set_file_name(mut self, name: impl Into<String>) -> Self {
        self.file_name = Some(name.into());
        self
    }
    pub fn add_filter(mut self, name: impl Into<String>, extensions: &[impl ToString]) -> Self {
        self.filters.push((name.into(), extensions.iter().map(ToString::to_string).collect()));
        self
    }

    fn extensions(&self) -> Vec<String> {
        self.filters.iter().flat_map(|(_, exts)| exts.clone()).collect()
    }

    pub fn pick_file(self) -> Option<PathBuf> {
        log::debug!("SAF pick: {}", self.title);
        crate::android_bridge::pick_files(&self.extensions(), false).into_iter().next()
    }

    pub fn pick_files(self) -> Option<Vec<PathBuf>> {
        let picked = crate::android_bridge::pick_files(&self.extensions(), true);
        if picked.is_empty() { None } else { Some(picked) }
    }

    pub fn pick_folder(self) -> Option<PathBuf> {
        // The chosen SAF tree is remembered by the bridge and downloads are
        // mirrored into it; the path handed back is where files are really
        // written (the app's external Music folder), as before.
        crate::android_bridge::pick_folder()?;
        let base = crate::android_bridge::external_music_dir()
            .or(self.directory)
            .unwrap_or_else(|| PathBuf::from("."));
        let folder = base.join("Aeri");
        let _ = std::fs::create_dir_all(&folder);
        Some(folder)
    }

    pub fn save_file(self) -> Option<PathBuf> {
        let name = self.file_name.clone().unwrap_or_else(|| "aeri-export".to_owned());
        let mime = mime_for(&name, &self.extensions());
        let uri = crate::android_bridge::create_document(&name, mime)?;
        let unique = format!("export-{}-{}", std::process::id(), std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).map(|d| d.as_nanos()).unwrap_or(0));
        let dir = crate::android_bridge::cache_dir()?.join("exports").join(unique);
        std::fs::create_dir_all(&dir).ok()?;
        let path = dir.join(&name);
        let _ = std::fs::remove_file(&path);
        // The caller writes the file after this returns (sometimes via a temp
        // file renamed over it); copy it to the chosen document once it has
        // existed unchanged for a moment.
        let watch = path.clone();
        std::thread::Builder::new()
            .name("saf-export".into())
            .spawn(move || {
                let mut last: Option<(u64, SystemTime)> = None;
                let mut stable = 0;
                for _ in 0..600 {
                    std::thread::sleep(Duration::from_millis(500));
                    let now = std::fs::metadata(&watch)
                        .and_then(|m| Ok((m.len(), m.modified()?)))
                        .ok();
                    match now {
                        Some(state) if Some(state) == last => {
                            stable += 1;
                            if stable >= 6 {
                                if crate::android_bridge::copy_to_uri(&uri, &watch) {
                                    let _ = std::fs::remove_file(&watch);
                                } else {
                                    log::warn!("export: could not copy {} to the chosen document", watch.display());
                                }
                                return;
                            }
                        }
                        other => {
                            last = other;
                            stable = 0;
                        }
                    }
                }
                log::warn!("export: {} was never written", watch.display());
            })
            .ok()?;
        Some(path)
    }
}

fn mime_for(name: &str, extensions: &[String]) -> &'static str {
    let ext = Path::new(name)
        .extension()
        .map(|e| e.to_string_lossy().to_lowercase())
        .or_else(|| extensions.first().cloned())
        .unwrap_or_default();
    match ext.as_str() {
        "json" | "jsonl" => "application/json",
        "csv" => "text/csv",
        "txt" | "lrc" => "text/plain",
        _ => "*/*",
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, Default)]
#[allow(dead_code)] // rfd API parity; not every variant is used yet
pub enum MessageLevel {
    #[default]
    Info,
    Warning,
    Error,
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, Default)]
#[allow(dead_code)] // rfd API parity; not every variant is used yet
pub enum MessageButtons {
    #[default]
    Ok,
    OkCancel,
    YesNo,
    YesNoCancel,
}

#[derive(Clone, Debug, PartialEq, Eq)]
#[allow(dead_code)] // rfd API parity; not every variant is used yet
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
        // No modal dialogs on Android here: the message goes to a toast and the
        // log. The only caller is the startup-error dialog, which only needs Ok.
        log::warn!("{}: {}", self.title, self.description);
        crate::android_bridge::toast(&format!("{}: {}", self.title, self.description));
        MessageDialogResult::Ok
    }
}
