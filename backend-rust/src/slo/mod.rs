//! Service level objectives: the error budgets a worker keeps up to date.

mod compute;
mod count;
pub mod shards;
mod sli;

use std::sync::atomic::{AtomicI64, Ordering};

use chrono::Utc;

pub use compute::{DAY, start};
pub use count::Window;
pub use sli::Definition;

use crate::{
    app::App,
    error::Result,
    models::slo::{self, Slo},
    repositories::{telemetry::slo_buckets, transactional::slos},
};

/// The live replicas, as the shard leases count them: 1 until the first pass and on the embedded stores.
static INSTANCES: AtomicI64 = AtomicI64::new(1);

pub fn instances() -> i64 {
    INSTANCES.load(Ordering::Relaxed)
}

impl Slo {
    /// How many times faster than allowed the last complete slices spent the error budget, and how
    /// many minutes they cover: `minutes`, in whole slices.
    pub fn burn_rate(&self, app: &App, minutes: i64) -> Result<(f64, i64)> {
        let slice = self.bucket_minutes;
        let minutes = (minutes + slice - 1) / slice * slice;
        let to = slo::align(Utc::now().timestamp(), slice * 60);
        let from = to - minutes * 60;
        let key = (self.project_id.as_str(), self.id);
        let slices = slo_buckets::read(&*app.view(None)?, key, (from, to), minutes * 60)?;
        let good = slo::sum(&slices, from).ratio().unwrap_or(1.);
        Ok(((1. - good) / (1. - self.target_percent / 100.), minutes))
    }
}

/// The objective an alert rule watches, unless it is gone.
pub fn watched(app: &App, project: &str, id: i64) -> Result<Option<Slo>> {
    Ok(slos::find(&*app.read()?, project, id)?)
}

/// The worker computes what changed without waiting for its next tick.
pub fn wake(app: &App) {
    // A full channel means that it is about to run anyway.
    let _ = app.slo_wake.try_send(());
}
