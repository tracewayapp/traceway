//! Stores an upload of profiles, from OpenTelemetry or in pprof's own format.

use std::{
    collections::{BTreeSet, HashMap, hash_map::Entry},
    time::Instant,
};

use chrono::Utc;
use uuid::Uuid;

use super::{
    archives,
    batch::{Batch, Stack},
    otlp, parse, project,
};
use crate::{
    app::App,
    db::telemetry,
    error::{Result, err},
    models::profile::Labels,
    monitoring, storage, unwind,
};

/// Stores `data`: in OpenTelemetry's format, or in pprof's own if there is a `query` that tells whose
/// profile it is.
pub fn ingest(
    app: &App,
    id: &str,
    data: &[u8],
    query: Option<&HashMap<String, String>>,
    protobuf: bool,
) -> Result<()> {
    let started = Instant::now();
    let (name, allowed) = project(app, id)?;
    let native = query.is_some();
    let batches = if let Some(query) = query {
        let param = |key| query.get(key).map_or("", String::as_str);
        let service = match param("service") {
            "" => &name,
            service => service,
        };
        let batch = Batch::new(service, param("serverName"), param("appVersion"));
        vec![pprof(data, batch, &allowed, app.report_limit)?]
    } else {
        otlp::decode(data, protobuf, &allowed)?
    };
    let mut key = String::new();
    if native && archives() && batches.iter().any(|batch| !batch.series.is_empty()) {
        let day = Utc::now().format("%Y%m%d");
        key = format!("profiles/{id}/{day}/{}.pprof", Uuid::new_v4());
    }
    let samples = batches.iter().flat_map(|batch| batch.series.values());
    let samples = samples.map(|series| series.samples.len()).sum();
    let converted = started.elapsed();
    let _storing = monitoring::span("storing profiles");
    let mut db = app.store()?;
    let tx = db.transaction()?;
    for batch in batches {
        batch.store(&tx, id, &key)?;
    }
    telemetry::commit_in_order(tx, &["profiling_stacks", "profiling_samples", "profiles"])?;
    if !key.is_empty() {
        let raw = data.to_vec();
        unwind::detached(move || {
            if let Err(e) = storage::write(&key, &raw) {
                monitoring::capture(format!("failed to write profile archive (key={key}): {e}"));
            }
        });
    }
    let (signal, table) = if native {
        ("native", "profiles")
    } else {
        ("profiles", "profiling_samples")
    };
    monitoring::ingest_batch(
        signal,
        table,
        converted,
        started.elapsed() - converted,
        samples,
        data.len(),
    );
    Ok(())
}

fn pprof(data: &[u8], mut batch: Batch, allowed: &BTreeSet<String>, limit: usize) -> Result<Batch> {
    let profile = parse::parse(data, limit)
        .map_err(|e| err(400, &format!("profiling: parse pprof: {e}")))?
        .ok_or_else(|| err(413, "request body exceeds the size limit"))?;
    batch.taken(profile.start, profile.duration);
    let mut stacks = HashMap::new();
    for sample in &profile.samples {
        let stack = match stacks.entry(&sample.stack) {
            Entry::Occupied(known) => known.into_mut(),
            Entry::Vacant(new) => {
                let mut frames = Vec::new();
                for name in profile.frames(sample).rev() {
                    batch.charge(name)?;
                    frames.push(name.to_owned());
                }
                new.insert(Stack::new(frames))
            }
        };
        let mut labels = Labels::new();
        for &(key, value) in &sample.labels {
            let key = &profile.strings[key];
            if allowed.contains(key) && !labels.contains_key(key) {
                labels.insert(key.clone(), profile.strings[value].clone());
            }
        }
        for (&(kind, unit), &value) in profile.types.iter().zip(&sample.values) {
            let (kind, unit) = (&profile.strings[kind], &profile.strings[unit]);
            batch.add(kind, unit, stack, &labels, value)?;
        }
    }
    Ok(batch)
}
