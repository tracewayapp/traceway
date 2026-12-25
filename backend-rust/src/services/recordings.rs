//! Recordings, put together from the stored segments of one.

use std::collections::{BTreeSet, HashSet};

use serde_json::Value;

use crate::{
    app::App, error::Result, json::from_client, models::session_recording::Playback,
    repositories::telemetry::session_recordings, storage,
};

const MAX_SEGMENTS: usize = 2000;
const MAX_BYTES: usize = 64 << 20;

/// The recording around an exception, if there is one.
pub fn clip(app: &App, project: &str, exception: &str) -> Result<Option<Playback>> {
    let stored = session_recordings::of_exception(&*app.view(None)?, project, exception)?;
    let mut of_session = BTreeSet::new();
    let mut seen = HashSet::new();
    let mut without_session = None;
    for (file, session, index) in stored {
        if session.is_none() {
            without_session.get_or_insert(file);
        } else if seen.insert(file.clone()) {
            of_session.insert((index, file));
        }
    }
    let files: Vec<String> = of_session
        .into_iter()
        .map(|(_, file)| file)
        .chain(without_session)
        .collect();
    let merged = files.len() > 1;
    let playback = playback(project, files, merged);
    Ok((!playback.is_empty()).then_some(playback))
}

/// Puts the segments in `files` together. One that cannot be read is left out: the rest still shows.
pub fn playback(project: &str, files: Vec<String>, merged: bool) -> Playback {
    let mut playback = Playback {
        truncated: files.len() > MAX_SEGMENTS,
        ..Playback::default()
    };
    let folder = format!("recordings/{project}/");
    let mut left = MAX_BYTES;
    for file in files.into_iter().take(MAX_SEGMENTS) {
        if !file.starts_with(&folder) {
            continue;
        }
        let Ok(content) = storage::read(file) else {
            continue;
        };
        let Some(after) = left.checked_sub(content.len()) else {
            playback.truncated = true;
            break;
        };
        left = after;
        if let Ok(segment @ (Value::Object(_) | Value::Array(_))) = from_client(&content) {
            playback.add(segment, merged);
        }
    }
    playback
}
