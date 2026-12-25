//! Merges the histograms of clients from minutes to hours, once nothing asks for minutes any more.

use chrono::Utc;

use crate::{
    app::App,
    error::Result,
    repositories::telemetry::metric_histogram_hours::{HOUR, Hour, hour_of},
};

/// Charts of a longer range read hours.
const KEEP_MINUTES: i64 = 6 * HOUR;

/// Merges every hour that is due, one at a time so that uploads get their turn.
pub fn compact(app: &App) -> Result<()> {
    let due = hour_of(Utc::now().timestamp()) - KEEP_MINUTES;
    loop {
        let mut db = app.store()?;
        let transaction = db.transaction()?;
        let Some(hour) = Hour::find(&transaction, due)? else {
            return Ok(());
        };
        let histograms = hour.read(&transaction)?;
        hour.replace(&transaction, histograms)?;
        transaction.commit()?;
    }
}
