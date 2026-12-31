//! Housekeeping: deletes what was kept long enough, each kind on a schedule of its own, so that a slow
//! pass delays no other.

mod accounts;
mod disk;
mod histograms;
mod metric_rollup_repair;
mod telemetry;

use std::{sync::Arc, thread, time::Duration};

use crate::{
    app::App,
    config,
    repositories::telemetry::{expiry, metric_rollup_repair as repair},
    unwind::tick,
};

const HOUR: Duration = Duration::from_secs(60 * 60);
const DAY: Duration = Duration::from_secs(24 * 60 * 60);

const DEFAULT_DAYS: u32 = 30;

pub fn start(app: &Arc<App>) {
    if !expiry::IN_STORE {
        telemetry::start(app);
    }
    disk::start(app);
    accounts::start(app);
    if repair::HAS_ROLLUPS && config::flag("METRIC_ROLLUP_REPAIR") == Some(true) {
        metric_rollup_repair::start(app);
    }
}

/// For how many days this server keeps telemetry. ClickHouse decides that itself, by table.
pub fn history_days() -> Option<u32> {
    if expiry::IN_STORE {
        return None;
    }
    telemetry::days().0
}

/// The days a variable sets, where 0 keeps everything.
fn days(name: &str) -> Option<u32> {
    let days = config::number(name).unwrap_or(DEFAULT_DAYS);
    (days > 0).then_some(days)
}

/// Runs `work` at once and then every `period`, for as long as the server is there.
fn every(app: &Arc<App>, period: Duration, work: impl Fn(&App) + Send + 'static) {
    let weak = Arc::downgrade(app);
    thread::spawn(move || {
        while let Some(app) = weak.upgrade() {
            tick(|| work(&app));
            drop(app);
            thread::sleep(period);
        }
    });
}
