//! Suggestions of what to filter a list by, for someone who is typing.

use std::time::{Duration, Instant};

use chrono::{DateTime, TimeDelta, Utc};

use crate::{
    app::App,
    controllers::spans::unread,
    error::{Result, validation},
    models::filter::{Suggest, Suggestions},
    repositories::telemetry::suggestions::{Candidates, Source},
};

/// Someone is typing, so a late answer is of no use.
const PATIENCE: Duration = Duration::from_secs(4);
const MAX_RANGE: TimeDelta = TimeDelta::days(90);
const MAX_KEY: usize = 512;
const MAX_FIELD: usize = 64;
const MAX_SEARCH: usize = 1024;

const UNAVAILABLE: &str = "Suggestions unavailable for this selection.";

/// Reads what `source` offers. `from` and `to` are the times it is limited to.
pub fn suggestions(
    app: &App,
    suggest: &Suggest,
    (from, to): (DateTime<Utc>, DateTime<Utc>),
    source: Source,
) -> Result<Suggestions> {
    let too_long = suggest.key.len() > MAX_KEY
        || suggest.field.len() > MAX_FIELD
        || suggest.search.len() > MAX_SEARCH;
    if from >= to || to - from > MAX_RANGE || too_long {
        return Err(validation(
            "Invalid suggestion request or time range (maximum 90 days).",
        ));
    }
    let candidates = Candidates::new(suggest, &source).ok_or_else(|| validation(UNAVAILABLE))?;
    let until = Instant::now() + PATIENCE;
    candidates
        .read(&*app.view(Some(until))?)
        .map_err(|error| unread(error, until, UNAVAILABLE))
}
