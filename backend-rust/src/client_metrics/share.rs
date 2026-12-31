//! Shares the caps on dimensions between the replicas of a deployment.

use std::mem;

use chrono::{DateTime, TimeDelta, Utc};

use super::{
    DAY,
    dims::{self, SERIES_BUDGET},
};
use crate::{
    app::App,
    error::{Result, invalid},
    repositories::{
        telemetry::metric_histograms,
        transactional::client_metric_guards::{self, NewEntry},
    },
    time::stamp,
    unwind::Lock,
};

/// How often the stored series are counted.
const COUNT_EVERY: TimeDelta = TimeDelta::seconds(60);
/// Entries that wait for a main database that cannot be written.
const MAX_UNSAVED: usize = 20_000;

/// An entry of a guard with its project.
type Entry = (String, dims::Entry);

/// Saves what the guards admitted and reads what the other replicas did, so a cap is one number for
/// the deployment and a restart does not start it again.
pub(super) fn sync(app: &App) -> Result<()> {
    let _flushing = app.client_flush.guard();
    let now = Utc::now();
    let day = now.timestamp_millis() / DAY;
    let (mut unsaved, synced, counted) = {
        let state = &mut *app.client_metrics.guard();
        for (project, guard) in &mut state.guards {
            let admitted = guard.take_pending().into_iter();
            state.unsaved.extend(admitted.map(|e| (project.clone(), e)));
        }
        let unsaved = mem::take(&mut state.unsaved);
        (unsaved, state.synced, state.counted)
    };
    match exchange(app, &unsaved, synced, now) {
        Ok(entries) => {
            let mut state = app.client_metrics.guard();
            state.synced = Some(now);
            for (project, scope, value) in entries {
                let guard = state.guards.entry(project).or_default();
                guard.merge(day, &scope, value);
            }
        }
        Err(e) => {
            let excess = unsaved.len().saturating_sub(MAX_UNSAVED);
            unsaved.drain(..excess);
            app.client_metrics.guard().unsaved.splice(0..0, unsaved);
            return Err(e);
        }
    }
    if counted.is_none_or(|at| now - at >= COUNT_EVERY) {
        app.client_metrics.guard().counted = Some(now);
        count(app, day)?;
    }
    Ok(())
}

/// Stores the entries of this replica and answers with those of all since it last asked, by project,
/// scope and value.
fn exchange(
    app: &App,
    unsaved: &[Entry],
    synced: Option<DateTime<Utc>>,
    now: DateTime<Utc>,
) -> Result<Vec<(String, String, String)>> {
    let day = now.timestamp_millis() / DAY;
    let today = synced.filter(|at| at.timestamp_millis() / DAY == day);
    let mut db = app.db()?;
    let tx = db.transaction()?;
    for (project, (day, scope, value)) in unsaved {
        let entry = NewEntry {
            project,
            day: *day,
            scope,
            value,
        };
        client_metric_guards::insert(&tx, &entry, &stamp(now))?;
    }
    if synced.is_some() && today.is_none() {
        client_metric_guards::delete_before(&tx, day - 1)?;
    }
    // The clocks of the replicas differ, and a transaction may commit after a later one.
    let since = stamp(today.unwrap_or_default() - TimeDelta::minutes(2));
    let entries = client_metric_guards::since(&tx, day, &since)?;
    tx.commit()?;
    Ok(entries)
}

/// Tells the guards how many series the busiest metrics have today.
fn count(app: &App, day: i64) -> Result<()> {
    let midnight = DateTime::from_timestamp_millis(day * DAY).ok_or_else(invalid)?;
    let (least, most) = (SERIES_BUDGET / 2, SERIES_BUDGET * 2);
    let stored = metric_histograms::busy(&*app.view(None)?, midnight, least, most)?;
    let mut state = app.client_metrics.guard();
    for (project, name, series) in stored {
        let guard = state.guards.entry(project).or_default();
        guard.count(day, name, &series);
    }
    Ok(())
}
