//! Stores an upload of profiles, from OpenTelemetry or in pprof's own format.

use std::{collections::BTreeSet, time::Instant};

use axum::{
    Json,
    response::{IntoResponse, Response},
};
use chrono::Utc;
use serde_json::json;
use uuid::Uuid;

use super::{Labels, archives, batch::Batch, otlp, parse, project};
use crate::{
    app::App,
    error::{Result, err},
    ingest::{Received, Signal, accepted},
    monitoring, storage, unwind,
};

pub fn ingest(app: &App, upload: &Received, id: &str, data: &[u8]) -> Result<Response> {
    let started = Instant::now();
    let (name, allowed) = project(app, id)?;
    let native = upload.signal == Signal::Pprof;
    let batches = if native {
        let param = |key| upload.query.get(key).map_or("", String::as_str);
        let service = match param("service") {
            "" => &name,
            service => service,
        };
        let batch = Batch::new(service, param("serverName"), param("appVersion"));
        vec![pprof(data, batch, &allowed, app.report_limit)?]
    } else {
        otlp::decode(data, upload.protobuf, &allowed)?
    };
    let mut key = String::new();
    if native && archives() && batches.iter().any(|batch| !batch.series.is_empty()) {
        let day = Utc::now().format("%Y%m%d");
        key = format!("profiles/{id}/{day}/{}.pprof", Uuid::new_v4());
    }
    let samples = batches.iter().flat_map(|batch| batch.series.values());
    let samples = samples.map(|series| series.samples.len()).sum();
    let converted = started.elapsed();
    let _failing = monitoring::error_context(if native {
        "error inserting profiling samples"
    } else {
        "error inserting OTEL profiling samples"
    });
    let mut db = app.store()?;
    let tx = db.transaction()?;
    for batch in batches {
        batch.store(&tx, id, &key)?;
    }
    #[cfg(feature = "pgch")]
    tx.commit_in_order(&["profiling_stacks", "profiling_samples", "profiles"])?;
    #[cfg(not(feature = "pgch"))]
    tx.commit()?;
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
    Ok(if native {
        Json(json!({})).into_response()
    } else if upload.protobuf {
        ([("content-type", "application/x-protobuf")], "").into_response()
    } else {
        accepted()
    })
}

fn pprof(data: &[u8], mut batch: Batch, allowed: &BTreeSet<String>, limit: usize) -> Result<Batch> {
    let profile = parse::parse(data, limit)
        .map_err(|e| err(400, &format!("profiling: parse pprof: {e}")))?
        .ok_or_else(|| err(413, "request body exceeds the size limit"))?;
    batch.taken(profile.start, profile.duration);
    for sample in &profile.samples {
        let mut frames = Vec::new();
        for name in profile.frames(sample).rev() {
            batch.charge(name)?;
            frames.push(name.to_owned());
        }
        let mut labels = Labels::new();
        for &(key, value) in &sample.labels {
            let key = &profile.strings[key];
            if allowed.contains(key) && !labels.contains_key(key) {
                labels.insert(key.clone(), profile.strings[value].clone());
            }
        }
        for (&(kind, unit), &value) in profile.types.iter().zip(&sample.values) {
            let (kind, unit) = (&profile.strings[kind], &profile.strings[unit]);
            batch.add(kind, unit, &frames, &labels, value)?;
        }
    }
    Ok(batch)
}
