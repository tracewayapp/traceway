//! `V2_MOVE_OVER`: copies the history of the trace tables that the V2 tables replaced. It is opt-in, for
//! one server of an instance, because it competes with live ingest for the telemetry store.

mod convert;
mod day;
mod identity;
mod legacy;
mod pass;

use std::{env, sync::Arc, thread, time::Duration};

use chrono::{Days, NaiveDate, Utc};

use crate::{app::App, environment, monitoring, retention, unwind::tick};
use pass::Limits;

const INTERVAL: Duration = Duration::from_secs(3600);
const MAX_WORKERS: i64 = 16;
/// The largest number of rows read and written at once.
const PAGE: usize = 20_000;

/// Moves the history in the background, and once an hour what was not moved before.
pub fn start(app: &Arc<App>) {
    if environment::flag("V2_MOVE_OVER") != Some(true) {
        return;
    }
    let oldest = env::var("V2_MOVE_OVER_OLDEST").unwrap_or_default();
    let Ok(oldest) = parse_oldest(oldest.trim()) else {
        log(&format!(
            "V2_MOVE_OVER_OLDEST {:?} is not a YYYY-MM-DD date, not starting",
            oldest.trim()
        ));
        return;
    };
    let workers = workers(environment::number("V2_MOVE_OVER_WORKERS"));
    let weak = Arc::downgrade(app);
    thread::spawn(move || {
        while let Some(app) = weak.upgrade() {
            let limits = Limits {
                oldest: within_retention(
                    oldest,
                    retention::history_days(),
                    Utc::now().date_naive(),
                ),
                workers,
                page: PAGE,
            };
            if let Some(Err(e)) = tick(|| pass::run(&app, &limits)) {
                log(&format!("stopped, retrying in 1h0m0s: {e:#}"));
                monitoring::capture(format!("V2 move-over stopped: {e:#}"));
            }
            drop(app);
            thread::sleep(INTERVAL);
        }
    });
}

fn log(message: &str) {
    monitoring::log(&format!("move-over: {message}"));
}

fn parse_oldest(day: &str) -> chrono::ParseResult<Option<NaiveDate>> {
    if day.is_empty() {
        return Ok(None);
    }
    NaiveDate::parse_from_str(day, "%Y-%m-%d").map(Some)
}

fn workers(wanted: Option<i64>) -> usize {
    wanted.unwrap_or(1).clamp(1, MAX_WORKERS) as usize
}

/// The oldest day worth moving: an older one would be pruned at once.
fn within_retention(
    oldest: Option<NaiveDate>,
    retention: Option<u32>,
    today: NaiveDate,
) -> Option<NaiveDate> {
    let kept = retention.and_then(|days| today.checked_sub_days(Days::new(days.into())));
    oldest.max(kept)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn settings_are_kept_within_limits() {
        assert_eq!(workers(None), 1);
        assert_eq!(workers(Some(0)), 1);
        assert_eq!(workers(Some(40)), 16);
        assert_eq!(parse_oldest(""), Ok(None));
        assert!(parse_oldest("2024-05").is_err());
    }

    #[test]
    fn what_would_be_pruned_is_not_moved() {
        let day = |text| parse_oldest(text).unwrap();
        let today = day("2024-05-31").unwrap();
        let oldest = day("2024-01-01");
        assert_eq!(within_retention(oldest, None, today), oldest);
        assert_eq!(within_retention(oldest, Some(30), today), day("2024-05-01"));
        assert_eq!(within_retention(None, Some(30), today), day("2024-05-01"));
        assert_eq!(within_retention(oldest, Some(u32::MAX), today), oldest);
        assert_eq!(within_retention(None, None, today), None);
    }
}
