//! The query languages: PromQL over metrics, LogQL over logs and TraceQL over traces, behind the
//! APIs of Prometheus and Loki, dashboard widgets and objectives.

mod engine;
mod lexical;
mod loki;
pub(crate) mod params;
mod prometheus;
mod promql;
mod protocol;
pub(crate) mod re2;
mod size;
mod slo;
mod trace;
mod tree;
mod units;
mod variables;
mod widget;

use std::{
    collections::{BTreeMap, HashMap},
    sync::Arc,
    time::Duration,
};

use axum::Router;
use chrono::DateTime;
use indexmap::IndexMap;
use serde_json::{Value, json};

use crate::{
    app::App,
    error::{Result, err},
    time::stamp,
};

pub use loki::validate_widget as validate_logql_widget;
pub use slo::{slo, validate_slo};
pub use widget::{
    Widget, traceql_metrics, traceql_widget, validate_traceql_widget, validate_widget, widget,
};

pub const TIMEOUT: Duration = Duration::from_secs(30);
const TIMED_OUT: &str = "the query timed out after 30s; shorten the range or add label matchers";

/// The type and the unit of each registered metric, by its name.
type Registry = BTreeMap<String, (String, String)>;
/// What a dashboard adds to every query it shows: tags and the values they must have.
pub type TagFilters = HashMap<String, String>;
type Labels = BTreeMap<String, String>;
/// The points of each series, with times in milliseconds.
type Series = IndexMap<Labels, Vec<(i64, f64)>>;
type Vector = Vec<(Labels, f64)>;

/// The query APIs other tools read a project through, such as Grafana.
pub fn routes() -> Router<Arc<App>> {
    prometheus::routes().merge(loki::routes())
}

/// The times a query is evaluated at, in milliseconds.
#[derive(Clone)]
struct Window {
    instant: bool,
    /// How far back a selector looks for the last sample.
    lookback: i64,
    timeout: Duration,
    start: i64,
    end: i64,
    step: i64,
}

impl Window {
    fn check(&self) -> Result<()> {
        /// 731 days.
        const MAX_RANGE: i64 = 63_158_400_000;
        let range = self.end - self.start;
        if !(0..=MAX_RANGE).contains(&range) || self.step < 1 || range / self.step >= 11_000 {
            return Err(err(400, "invalid query range or step"));
        }
        Ok(())
    }
}

/// A time as the telemetry store keeps it.
fn timestamp(milliseconds: i64) -> Result<String> {
    let time = DateTime::from_timestamp_millis(milliseconds);
    time.map(stamp).ok_or_else(|| err(400, "invalid timestamp"))
}

/// A time as the query APIs write it.
fn seconds(milliseconds: i64) -> Value {
    if milliseconds % 1000 == 0 {
        json!(milliseconds / 1000)
    } else {
        json!(milliseconds as f64 / 1000.)
    }
}

/// A number as the query APIs write it: in text, which can also say what JSON numbers cannot.
fn number(value: f64) -> String {
    match value {
        f64::INFINITY => "+Inf".into(),
        f64::NEG_INFINITY => "-Inf".into(),
        _ => value.to_string(),
    }
}

/// Whether a selector can write the name without quotes.
fn is_label_name(name: &str) -> bool {
    !name.is_empty()
        && !name.starts_with(|c: char| c.is_ascii_digit())
        && name.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'_')
}

/// Labels the way a selector writes them.
fn display_labels(labels: &Labels) -> String {
    let labels = labels.iter().map(|(name, value)| {
        if is_label_name(name) {
            format!("{name}={value:?}")
        } else {
            format!("{name:?}={value:?}")
        }
    });
    format!("{{{}}}", labels.collect::<Vec<_>>().join(", "))
}

fn sample(milliseconds: i64, value: f64) -> Value {
    json!([seconds(milliseconds), number(value)])
}
