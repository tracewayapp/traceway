//! The query languages: PromQL over metrics, LogQL over logs and TraceQL over traces, behind the
//! APIs of Prometheus and Loki, dashboard widgets and objectives.

pub mod engine;
mod lexical;
pub mod loki;
pub mod promql;
pub(crate) mod re2;
mod size;
mod slo;
mod trace;
mod tree;
pub mod units;
mod variables;
mod widget;

use std::{
    collections::{BTreeMap, HashMap},
    time::Duration,
};

use indexmap::IndexMap;
use serde_json::{Value, json};

use crate::{
    error::{Result, err},
    models::metric::Registry,
};

pub use loki::validate_widget as validate_logql_widget;
pub use slo::{slo, validate_slo};
pub use widget::{
    MAX_GROUPS, Widget, traceql_metrics, traceql_widget, validate_traceql_widget, validate_widget,
    widget,
};

pub const TIMEOUT: Duration = Duration::from_secs(30);
pub const TIMED_OUT: &str =
    "the query timed out after 30s; shorten the range or add label matchers";

/// What a dashboard adds to every query it shows: tags and the values they must have.
pub type TagFilters = HashMap<String, String>;
pub type Labels = BTreeMap<String, String>;
/// The points of each series, with times in milliseconds.
pub type Series = IndexMap<Labels, Vec<(i64, f64)>>;
type Vector = Vec<(Labels, f64)>;

/// The times a query is evaluated at, in milliseconds.
#[derive(Clone)]
pub struct Window {
    pub instant: bool,
    /// How far back a selector looks for the last sample.
    pub lookback: i64,
    pub timeout: Duration,
    pub start: i64,
    pub end: i64,
    pub step: i64,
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

/// A time as the query APIs write it.
pub fn seconds(milliseconds: i64) -> Value {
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

pub fn sample(milliseconds: i64, value: f64) -> Value {
    json!([seconds(milliseconds), number(value)])
}
