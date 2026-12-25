//! The profiles of one upload, on their way to the store.

use std::collections::BTreeMap;

use chrono::{DateTime, Utc};

use crate::{
    db::telemetry,
    error::{Result, err},
    models::profile::{Labels, Series},
    repositories::telemetry::profiles::{self, Upload},
};

/// What the stacks and labels in an upload may take in memory. A few bytes can name a long one.
pub(super) const MAX_EXPANDED: usize = 128 << 20;

/// The names of the functions on a stack, the outermost first.
pub struct Stack {
    frames: Vec<String>,
    hash: u64,
}

impl Stack {
    pub fn new(frames: Vec<String>) -> Self {
        let hash = hash(&frames);
        Self { frames, hash }
    }
}

pub struct Batch {
    service: String,
    host: String,
    version: String,
    start: DateTime<Utc>,
    duration: i64,
    /// The names of the functions on each stack, outermost first, by the hash of them.
    stacks: BTreeMap<u64, Vec<String>>,
    pub series: BTreeMap<String, Series>,
    /// What is left of `MAX_EXPANDED`.
    pub remaining: usize,
}

impl Batch {
    pub fn new(service: &str, host: &str, version: &str) -> Self {
        Self {
            service: service.to_owned(),
            host: host.to_owned(),
            version: version.to_owned(),
            start: Utc::now(),
            duration: 0,
            stacks: BTreeMap::new(),
            series: BTreeMap::new(),
            remaining: MAX_EXPANDED,
        }
    }

    /// When the profile was taken and for how long, in nanoseconds.
    pub fn taken(&mut self, start: i64, duration: i64) {
        if start > 0 {
            self.start = DateTime::from_timestamp_nanos(start);
        }
        self.duration = duration.max(0);
    }

    pub fn charge(&mut self, text: &str) -> Result<()> {
        self.remaining = self
            .remaining
            .checked_sub(text.len() + 32)
            .ok_or_else(|| err(413, "profile exceeds expanded size limit"))?;
        Ok(())
    }

    pub fn add(
        &mut self,
        kind: &str,
        unit: &str,
        stack: &Stack,
        labels: &Labels,
        value: i64,
    ) -> Result<()> {
        if stack.frames.is_empty() || kind.is_empty() || value == 0 {
            return Ok(());
        }
        self.charge(kind)?;
        self.charge(unit)?;
        for (key, value) in labels {
            self.charge(key)?;
            self.charge(value)?;
        }
        if !self.stacks.contains_key(&stack.hash) {
            for name in &stack.frames {
                self.charge(name)?;
            }
            self.stacks.insert(stack.hash, stack.frames.clone());
        }
        let series = self.series.entry(kind.to_owned()).or_default();
        series.unit = unit.to_owned();
        let total = series
            .samples
            .entry((stack.hash, labels.clone()))
            .or_default();
        *total = total.wrapping_add(value);
        Ok(())
    }

    /// Stores the batch. `key` is where its original upload is kept, if it is.
    pub fn store(self, tx: &telemetry::Connection, project: &str, key: &str) -> Result<()> {
        let upload = Upload {
            project,
            key,
            service: &self.service,
            host: &self.host,
            version: &self.version,
            start: self.start,
            duration: self.duration,
        };
        profiles::insert(tx, upload, self.stacks, self.series)
    }
}

/// FNV-1a over the names, each followed by a zero: it is stored, so it cannot change.
fn hash(frames: &[String]) -> u64 {
    let bytes = frames.iter().flat_map(|frame| frame.bytes().chain([0]));
    bytes.fold(0xcbf2_9ce4_8422_2325, |hash, byte| {
        (hash ^ u64::from(byte)).wrapping_mul(0x100_0000_01b3)
    })
}
