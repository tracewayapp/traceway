use super::*;
use promql_parser::parser::{self, Expr, LabelModifier, VectorSelector};
use std::collections::{BTreeMap, BTreeSet};

mod binary;
mod engine;
pub(crate) mod go_regex;
mod loki;
mod modifiers;
pub(crate) mod params;
mod prometheus;
mod protocol;
mod slo;
mod trace;
mod units;
mod variables;
mod widget;
use crate::app::App;
use axum::{Json, Router};
use std::sync::Arc;

pub use loki::validate_widget as validate_logql_widget;
pub use slo::{slo, validate_slo};
pub use widget::{
    Widget, traceql_metrics, traceql_widget, validate_traceql_widget, validate_widget, widget,
};

/// The query APIs other tools read a project through, such as Grafana.
pub fn routes() -> Router<Arc<App>> {
    prometheus::routes().merge(loki::routes())
}

type Registry = BTreeMap<String, (String, String)>;
type Labels = BTreeMap<String, String>;
type Series = indexmap::IndexMap<Labels, Vec<(i64, f64)>>;
type Vector = Vec<(Labels, f64)>;

fn timestamp(ms: i64) -> Result<String> {
    Ok(stamp(
        DateTime::from_timestamp_millis(ms).ok_or(err(400, "invalid timestamp"))?,
    ))
}
fn seconds(ms: i64) -> Value {
    if ms % 1000 == 0 {
        json!(ms / 1000)
    } else {
        json!(ms as f64 / 1000.)
    }
}
fn number(x: f64) -> String {
    if x.is_infinite() {
        if x > 0. { "+Inf".into() } else { "-Inf".into() }
    } else {
        x.to_string()
    }
}
fn sample(t: i64, x: f64) -> Value {
    json!([seconds(t), number(x)])
}
fn escaped(s: &str) -> String {
    s.chars()
        .enumerate()
        .map(|(i, c)| {
            if c.is_ascii_alphabetic() || i > 0 && c.is_ascii_digit() {
                c
            } else {
                '_'
            }
        })
        .collect()
}
fn matches(v: &VectorSelector, m: &Labels) -> bool {
    v.name
        .as_ref()
        .is_none_or(|name| m.get("__name__") == Some(name))
        && v.matchers
            .matchers
            .iter()
            .all(|f| f.is_match(m.get(&f.name).map_or("", String::as_str)))
}

#[derive(Clone)]
struct Window {
    instant: bool,
    lookback: i64,
    timeout: Duration,
    start: i64,
    end: i64,
    step: i64,
}
impl Window {
    fn check(&self) -> Result<()> {
        if self.end < self.start
            || self.end - self.start > 63_158_400_000
            || self.step < 1
            || (self.end - self.start) / self.step >= 11000
        {
            return Err(err(400, "invalid query range or step"));
        }
        Ok(())
    }
}

fn parse_expr(s: &str) -> Result<Expr> {
    if s.len() > 16384 {
        return Err(err(400, "query too long"));
    }
    modifiers::parse(s)
}

fn selector(q: &str) -> Result<VectorSelector> {
    if let Expr::VectorSelector(v) = parse_expr(q)? {
        Ok(v)
    } else {
        Err(err(400, "expected selector"))
    }
}

fn execute(
    db: &telemetry::Connection,
    id: &str,
    q: &str,
    log: bool,
    window: &Window,
    filters: &Query,
    registry: &Registry,
) -> Result<(Series, engine::hist::Histograms, parser::value::ValueType)> {
    if log {
        let (data, scalar) =
            loki::evaluate(db, id, q, window, filters, true, &mut Default::default())?;
        return Ok((data, engine::hist::Histograms::new(), scalar));
    }
    window.check()?;
    let expression = parse_expr(q)?;
    let scalar = expression.value_type();
    let (data, hist, _) = engine::evaluate(db, id, &expression, None, window, filters, registry)?;
    Ok((data, hist, scalar))
}

pub const TIMEOUT: Duration = Duration::from_secs(30);
const TIMED_OUT: &str = "the query timed out after 30s; shorten the range or add label matchers";
