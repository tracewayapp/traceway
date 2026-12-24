//! Stores what the pipeline has added up.

use std::{
    collections::{BTreeMap, HashMap},
    mem,
    time::Instant,
};

use chrono::{DateTime, Utc};
use rusqlite::params;
use serde_json::json;

use super::{Cell, Example, Key, catalog};
use crate::{
    app::App,
    error::{Result, invalid},
    metrics::histogram::Writer,
    monitoring, now, stamp, telemetry,
    unwind::Lock,
};

/// What the registry says about new metrics: the type and unit by project and name.
type Registrations = BTreeMap<(String, String), (&'static str, &'static str)>;

pub fn flush(app: &App) -> Result<()> {
    let _flushing = app.client_flush.guard();
    let start = Instant::now();
    let (cells, examples) = {
        let state = &mut *app.client_metrics.guard();
        let hour = Utc::now().timestamp().div_euclid(3600);
        state.kept.retain(|k, _| k.minute >= (hour - 1) * 60);
        (mem::take(&mut state.cells), mem::take(&mut state.examples))
    };
    if cells.is_empty() {
        return Ok(());
    }
    let rows = cells.len();
    let registrations = registrations(&cells);
    let stored = store(app, cells, examples);
    {
        let mut state = app.client_metrics.guard();
        state.flushes += 1;
        state.flush_ms = start.elapsed().as_millis();
        state.flush_rows = rows;
        if stored.is_err() {
            state.drop_n("flush_failed", rows);
        }
    }
    stored?;
    // The cells are stored: a registry that cannot be written now is written by a later flush.
    if let Err(e) = register(app, registrations) {
        monitoring::capture_error("failed to auto-register OTLP metrics", &e.message());
    }
    Ok(())
}

fn registrations(cells: &HashMap<Key, Cell>) -> Registrations {
    let mut found = Registrations::new();
    for (key, cell) in cells {
        let is_distribution = cell.histogram.count > 0.;
        let (kind, unit) = if is_distribution {
            ("histogram", "")
        } else {
            ("counter", "count")
        };
        let unit = catalog(&key.name).map_or(unit, |(unit, _)| unit);
        let metric = (key.project.clone(), key.name.clone());
        found.entry(metric).or_insert((kind, unit));
    }
    found
}

fn store(app: &App, cells: HashMap<Key, Cell>, examples: Vec<Example>) -> Result<()> {
    let mut db = app.store()?;
    let tx = db.transaction()?;

    let columns = "project_id,name,value,tags,recorded_at";
    let mut points = telemetry::Inserter::new(&tx, "metric_points", columns);
    for (key, cell) in cells.iter().filter(|(_, cell)| cell.count > 0.) {
        let at = DateTime::from_timestamp(key.minute * 60, 0).ok_or_else(invalid)?;
        points.add(telemetry::params![
            key.project,
            key.name,
            cell.count,
            json!(key.dims),
            stamp(at)
        ])?;
    }
    points.finish()?;

    let mut rows = Writer::new(&tx);
    let distributions = cells.into_iter();
    for (key, cell) in distributions.filter(|(_, cell)| cell.histogram.count > 0.) {
        let time = key.minute as u64 * 60_000_000_000;
        rows.add(&key.project, &key.name, &key.dims, time, cell.histogram)?;
    }
    rows.finish()?;

    let columns = "project_id,name,recorded_at,dims,value,session_id,target";
    let mut rows = telemetry::Inserter::new(&tx, "metric_exemplars", columns);
    for e in examples {
        // ClickHouse keeps the second alone.
        let grain = if cfg!(feature = "pgch") {
            1_000_000_000
        } else {
            1
        };
        let at = DateTime::from_timestamp_nanos(e.nanos / grain * grain);
        rows.add(telemetry::params![
            e.project,
            e.name,
            stamp(at),
            json!(e.dims),
            e.value,
            e.session,
            e.target
        ])?;
    }
    rows.finish()?;
    Ok(tx.commit()?)
}

fn register(app: &App, metrics: Registrations) -> Result<()> {
    let metrics = metrics.into_iter().map(|((project, name), (kind, unit))| {
        let known = (project.clone(), format!("{name}\0{kind}"));
        (known, project, name, kind, unit)
    });
    let new: Vec<_> = {
        let registered = app.registered.names.guard();
        metrics
            .filter(|(known, ..)| !registered.contains(known))
            .collect()
    };
    if new.is_empty() {
        return Ok(());
    }
    let mut db = app.db()?;
    let tx = db.transaction()?;
    for (_, project, name, kind, unit) in &new {
        tx.execute(
            "INSERT INTO metric_registry(project_id,name,metric_type,unit,created_at) VALUES(?,?,?,?,?)
            ON CONFLICT(project_id,name) DO UPDATE SET metric_type=excluded.metric_type
            WHERE metric_registry.metric_type='gauge' AND excluded.metric_type='histogram'",
            params![project, name, kind, unit, now()],
        )?;
    }
    tx.commit()?;
    drop(db);
    let mut registered = app.registered.names.guard();
    registered.extend(new.into_iter().map(|(known, ..)| known));
    Ok(())
}
