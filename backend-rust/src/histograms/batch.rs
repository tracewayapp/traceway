//! The distributions of an upload. Those that count from the start of a program are stored as what
//! was added since the upload before.

use std::{
    collections::{BTreeMap, HashMap},
    time::Instant,
};

use serde_json::json;

use crate::{
    db::telemetry::Target,
    error::Result,
    models::histogram::{Dims, Histogram},
    repositories::telemetry::metric_histograms::Writer,
};

/// The series that are remembered for an hour, or longer while there is room.
const REMEMBERED: usize = 50_000;

/// A series, by its project, name and tags.
type Key = (String, String, String);

/// What each series that counts from the start of a program had when it was last seen.
#[derive(Default)]
pub struct Cache(HashMap<Key, (Instant, Histogram)>);

#[derive(Default)]
pub struct Batch {
    seen: HashMap<Key, Histogram>,
    rows: Vec<(String, Dims, u64, Histogram)>,
}

pub struct Sample<'a> {
    pub project: &'a str,
    pub name: &'a str,
    pub tags: &'a BTreeMap<String, String>,
    pub time: u64,
    pub cumulative: bool,
}

impl Batch {
    /// Distributions that count from the start of a program need the `cache`.
    pub fn add(&mut self, cache: Option<&Cache>, s: Sample<'_>, mut h: Histogram) {
        if h.count <= 0. {
            return;
        }
        if s.cumulative {
            let key = (s.project.into(), s.name.into(), json!(s.tags).to_string());
            let prev = self
                .seen
                .insert(key.clone(), h.clone())
                .or_else(|| cache?.0.get(&key).map(|p| p.1.clone()));
            let Some(prev) = prev else { return };
            h.subtract(&prev);
            if h.count <= 0. {
                return;
            }
        }
        self.rows.push((s.name.into(), s.tags.clone(), s.time, h));
    }

    pub fn store<'a>(&mut self, target: impl Into<Target<'a>>, project: &str) -> Result<()> {
        let mut rows = Writer::new(target);
        for (name, tags, time, h) in self.rows.drain(..) {
            rows.add(project, &name, &tags, time, h)?;
        }
        rows.finish()
    }

    pub fn commit(self, cache: &mut Cache) -> Undo {
        let mut undo = Undo(Vec::new());
        if self.seen.is_empty() {
            return undo;
        }
        let time = Instant::now();
        if cache.0.len() + self.seen.len() > REMEMBERED {
            cache.0.retain(|_, (t, _)| t.elapsed().as_secs() < 3600);
        }
        for (k, h) in self.seen {
            if cache.0.len() < REMEMBERED || cache.0.contains_key(&k) {
                let before = cache.0.insert(k.clone(), (time, h));
                undo.0.push((k, time, before));
            }
        }
        undo
    }
}

/// What a batch replaced in the cache.
pub struct Undo(Vec<Replaced>);

type Replaced = (Key, Instant, Option<(Instant, Histogram)>);

impl Undo {
    /// For a batch that was not stored. A series another upload has moved on since stays as it is.
    pub fn revert(self, cache: &mut Cache) {
        for (key, time, before) in self.0 {
            if cache.0.get(&key).is_none_or(|(at, _)| *at != time) {
                continue;
            }
            match before {
                Some(before) => cache.0.insert(key, before),
                None => cache.0.remove(&key),
            };
        }
    }
}
