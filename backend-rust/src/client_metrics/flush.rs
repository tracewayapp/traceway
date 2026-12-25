//! Stores what the pipeline has added up.

use std::{
    collections::{BTreeMap, HashMap},
    mem,
    time::Instant,
};

use chrono::{DateTime, Utc};
use serde_json::json;

use super::{Cell, Example, Key, catalog};
use crate::{
    app::App,
    error::{Result, invalid},
    monitoring,
    repositories::{
        telemetry::{
            metric_exemplars::{self, NewExemplar},
            metric_histograms, metric_points,
        },
        transactional::metric_registry,
    },
    time::stamp,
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
        monitoring::capture_error("failed to auto-register OTLP metrics", &e);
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

    let mut points = metric_points::Writer::new(&tx);
    for (key, cell) in cells.iter().filter(|(_, cell)| cell.count > 0.) {
        let at = DateTime::from_timestamp(key.minute * 60, 0).ok_or_else(invalid)?;
        points.add(
            &key.project,
            &key.name,
            cell.count,
            json!(key.dims),
            stamp(at),
        )?;
    }
    points.finish()?;

    let mut rows = metric_histograms::Writer::new(&tx);
    let distributions = cells.into_iter();
    for (key, cell) in distributions.filter(|(_, cell)| cell.histogram.count > 0.) {
        let time = key.minute as u64 * 60_000_000_000;
        rows.add(&key.project, &key.name, &key.dims, time, cell.histogram)?;
    }
    rows.finish()?;

    let mut rows = metric_exemplars::Writer::new(&tx);
    for e in examples {
        rows.add(&NewExemplar {
            project: &e.project,
            name: &e.name,
            at: e.nanos,
            dims: json!(e.dims),
            value: e.value,
            session: &e.session,
            target: &e.target,
        })?;
    }
    rows.finish()?;
    Ok(tx.commit()?)
}

fn register(app: &App, metrics: Registrations) -> Result<()> {
    let registry = &app.registered;
    let metrics = metrics.into_iter();
    let new: Vec<_> = metrics
        .map(|((project, name), (kind, unit))| ((project, name, kind), unit))
        .filter(|(metric, _)| !registry.knows(metric))
        .collect();
    if new.is_empty() {
        return Ok(());
    }
    let mut db = app.db()?;
    let transaction = db.transaction()?;
    for ((project, name, kind), unit) in &new {
        metric_registry::register(&transaction, project, name, kind, unit)?;
    }
    transaction.commit()?;
    drop(db);
    registry.remember(new.into_iter().map(|(metric, _)| metric));
    Ok(())
}
