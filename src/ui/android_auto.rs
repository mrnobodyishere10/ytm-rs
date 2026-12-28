//! Android Auto: the browse catalog the car shows, and playing from it.
//!
//! The Java side (`PlaybackService`, a MediaBrowserService) owns the browse
//! tree because the car can bind it in a process where Rust has not run yet.
//! So Rust pushes it a catalog — recently played, liked, downloaded, the
//! songs already on this phone or in the account's Liked Music — which Java
//! keeps in SharedPreferences, and a song picked in the car comes back as an
//! `auto:play:<section>:<video id>` event. Playing rebuilds that section's
//! list here and starts it as the queue at the song, through the same
//! `play_list` every other list uses, so next/previous walk the section.
//! Voice search (`auto:search:<query>`) matches the same catalog.

use std::collections::HashSet;
use std::sync::Mutex;

use crate::model::{Link, Thumb, Track};

use super::lists::LIKED_MUSIC;
use super::App;

/// How many songs of each section the car is offered. A car's browse list is
/// for picking, not for scrolling a whole library at the wheel.
const SECTION_CAP: usize = 100;
const RECENT_CAP: usize = 50;

impl App {
    /// One browse section's songs, as the car lists them and as playing one
    /// queues them. The two must agree, so both go through here.
    fn browse_section(&mut self, section: &str) -> Vec<Track> {
        match section {
            "recent" => self.recent_tracks(),
            "liked" => self
                .lists
                .get(LIKED_MUSIC)
                .map(|opened| opened.c.tracks.iter().take(SECTION_CAP).cloned().collect())
                .unwrap_or_default(),
            "downloads" => crate::downloads::all().into_iter().take(SECTION_CAP).collect(),
            _ => Vec::new(),
        }
    }

    /// Recently played, newest first, each song once, from the listening
    /// history on this phone — no account or network needed in the car.
    fn recent_tracks(&self) -> Vec<Track> {
        let Ok(Some(plays)) = crate::history::plays(self.backend.data_dir()) else {
            return Vec::new();
        };
        let mut seen = HashSet::new();
        let mut out = Vec::new();
        for play in plays.iter().rev() {
            let song = &play.song;
            if song.id.is_empty() || !seen.insert(song.id.clone()) {
                continue;
            }
            out.push(Track {
                id: song.id.clone(),
                title: song.title.clone(),
                artists: song
                    .artists
                    .iter()
                    .map(|(id, name)| Link { name: name.clone(), id: id.clone() })
                    .collect(),
                album: song
                    .album
                    .as_ref()
                    .map(|(id, name)| Link { name: name.clone(), id: id.clone() }),
                duration: song.length_ms.map(|ms| (ms / 1000) as u32),
                thumbs: song
                    .art
                    .as_ref()
                    .map(|url| vec![Thumb { url: url.clone(), width: 544, height: 544 }])
                    .unwrap_or_default(),
                ..Track::default()
            });
            if out.len() >= RECENT_CAP {
                break;
            }
        }
        out
    }

    /// Push the whole catalog to Java. Liked Music is asked for if it has
    /// not loaded yet (signed in only): it lands in `lists`, and the next
    /// push — the song changing, or the car asking — carries it.
    pub(super) fn push_browse_catalog(&mut self) {
        if self.backend.is_logged_in() && self.lists.get(LIKED_MUSIC).is_none() {
            self.visit_list(LIKED_MUSIC, false);
        }
        let mut encoded = String::new();
        let mut counts = Vec::new();
        for section in ["recent", "liked", "downloads"] {
            let tracks = self.browse_section(section);
            counts.push(format!("{section}={}", tracks.len()));
            for track in &tracks {
                if !encoded.is_empty() {
                    encoded.push('\n');
                }
                let clean = |s: &str| s.replace(['\u{1f}', '\n', '\r'], " ");
                encoded.push_str(&format!(
                    "{section}\u{1f}{}\u{1f}{}\u{1f}{}\u{1f}{}\u{1f}{}\u{1f}{}",
                    clean(&track.id),
                    clean(&track.title),
                    clean(&track.artist_line()),
                    clean(track.album.as_ref().map_or("", |a| a.name.as_str())),
                    track.duration.map_or(0, |d| d as u64 * 1000),
                    clean(crate::backend::art_url(track).as_deref().unwrap_or("")),
                ));
            }
        }
        log::info!("android auto: browse catalog {}", counts.join(" "));
        crate::android_bridge::set_browse_catalog(&encoded);
    }

    /// At launch, and whenever what the car would list may have changed:
    /// the song changed (the last one just entered the history), or Liked
    /// Music arrived or grew. Checked per frame, pushed only on a change.
    pub(super) fn maybe_push_browse_catalog(&mut self) {
        // No car browses the desktop app; building the catalog there would
        // read the history and scan the downloads for nothing.
        if !cfg!(target_os = "android") {
            return;
        }
        static LAST: Mutex<Option<(Option<String>, usize)>> = Mutex::new(None);
        let now = (
            self.current_id().map(str::to_owned),
            self.lists.get(LIKED_MUSIC).map_or(0, |o| o.c.tracks.len()),
        );
        let mut last = LAST.lock().unwrap();
        if last.as_ref() != Some(&now) {
            *last = Some(now);
            drop(last);
            self.push_browse_catalog();
        }
    }

    /// A song picked in the car: its section becomes the queue, at the song.
    pub(super) fn play_browse(&mut self, section: &str, video_id: &str) {
        let tracks = self.browse_section(section);
        match tracks.iter().position(|t| t.id == video_id) {
            Some(at) => {
                log::info!("android auto: playing {video_id} from {section} ({at}/{})", tracks.len());
                self.play_list(tracks, at);
            }
            None => {
                // The catalog the car browsed is stale (the song left the
                // section since). Refresh it rather than play something else.
                log::info!("android auto: {video_id} is no longer in {section}");
                self.push_browse_catalog();
            }
        }
    }

    /// "Play <query> on Aeri" from the car: the first catalog match, queued
    /// with its section. No query is the car's resume: keep listening.
    pub(super) fn play_browse_search(&mut self, query: &str) {
        let query = query.trim().to_lowercase();
        if query.is_empty() {
            if self.current_id().is_some() {
                if !self.playing() {
                    self.toggle();
                }
            } else if let Some(first) = self.recent_tracks().first().map(|t| t.id.clone()) {
                self.play_browse("recent", &first);
            }
            return;
        }
        for section in ["recent", "liked", "downloads"] {
            let tracks = self.browse_section(section);
            let hit = tracks.iter().position(|t| {
                format!("{} {} {}", t.title, t.artist_line(), t.album.as_ref().map_or("", |a| a.name.as_str()))
                    .to_lowercase()
                    .contains(&query)
            });
            if let Some(at) = hit {
                log::info!("android auto: search {query:?} -> {} in {section}", tracks[at].id);
                self.play_list(tracks, at);
                return;
            }
        }
        log::info!("android auto: search {query:?} matched nothing in the catalog");
    }
}
