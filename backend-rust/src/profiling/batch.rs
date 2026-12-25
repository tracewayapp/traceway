//! The profiles of one upload, on their way to the store.

use std::collections::BTreeMap;

use chrono::{DateTime, Duration, Utc};
use serde_json::json;
use uuid::Uuid;

use crate::controllers::profiles::Labels;
use crate::{
    db::telemetry,
    error::{Result, err},
    time::stamp,
};

/// What the names in an upload may add up to once every sample carries its own.
pub(super) const MAX_EXPANDED: usize = 64 << 20;

/// The samples of one type, by stack and labels.
#[derive(Default)]
pub struct Series {
    unit: String,
    pub samples: BTreeMap<(u64, Labels), i64>,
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
        frames: &[String],
        labels: &Labels,
        value: i64,
    ) -> Result<()> {
        if frames.is_empty() || kind.is_empty() || value == 0 {
            return Ok(());
        }
        self.charge(kind)?;
        self.charge(unit)?;
        for (key, value) in labels {
            self.charge(key)?;
            self.charge(value)?;
        }
        let hash = hash(frames);
        self.stacks.entry(hash).or_insert_with(|| frames.to_owned());
        let series = self.series.entry(kind.to_owned()).or_default();
        series.unit = unit.to_owned();
        let total = series.samples.entry((hash, labels.clone())).or_default();
        *total = total.wrapping_add(value);
        Ok(())
    }

    /// Stores the batch. `key` is where its original upload is kept, if it is.
    pub fn store(self, tx: &telemetry::Connection, project: &str, key: &str) -> Result<()> {
        let start = stamp(self.start);
        let end = stamp(self.start + Duration::nanoseconds(self.duration));
        for (hash, frames) in self.stacks {
            tx.prepare_cached(
                "INSERT OR REPLACE INTO profiling_stacks(project_id,service_name,stack_hash,stack,last_seen)
                VALUES(?,?,?,?,?)",
            )?
            .execute(telemetry::params![
                project,
                self.service,
                hash as i64,
                json!(frames).to_string(),
                end
            ])?;
        }
        let rows = telemetry::Inserts::new(tx);
        for (kind, series) in self.series {
            let id = Uuid::new_v4().to_string();
            let count = series.samples.len() as i64;
            let gauge = i64::from(is_gauge(&kind));
            let mut sum = 0i64;
            for ((hash, labels), value) in series.samples {
                sum = sum.wrapping_add(value);
                rows.add(
                    "profiling_samples",
                    "project_id,profile_id,service_name,type,unit,is_gauge,start_time,end_time,stack_hash,value,labels,server_name,app_version",
                    telemetry::params![
                        project,
                        id,
                        self.service,
                        kind,
                        series.unit,
                        gauge,
                        start,
                        end,
                        hash as i64,
                        value,
                        json!(labels).to_string(),
                        self.host,
                        self.version
                    ],
                )?;
            }
            rows.add(
                "profiles",
                "id,project_id,recorded_at,duration,service_name,profile_type,unit,is_gauge,sample_count,total_value,server_name,app_version,storage_key",
                telemetry::params![
                    id,
                    project,
                    start,
                    self.duration,
                    self.service,
                    kind,
                    series.unit,
                    gauge,
                    count,
                    sum,
                    self.host,
                    self.version,
                    key
                ],
            )?;
        }
        rows.finish()?;
        Ok(())
    }
}

/// FNV-1a over the names, each followed by a zero: it is stored, so it cannot change.
fn hash(frames: &[String]) -> u64 {
    let bytes = frames.iter().flat_map(|frame| frame.bytes().chain([0]));
    bytes.fold(0xcbf2_9ce4_8422_2325, |hash, byte| {
        (hash ^ u64::from(byte)).wrapping_mul(0x100_0000_01b3)
    })
}

/// Whether a type counts what there is at a moment rather than what happened since the last profile.
fn is_gauge(kind: &str) -> bool {
    let kind = kind.to_ascii_lowercase();
    matches!(kind.as_str(), "goroutine" | "goroutines" | "threads")
        || ["inuse", "in_use", "live"]
            .iter()
            .any(|word| kind.contains(word))
}
