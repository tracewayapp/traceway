//! Queries that score the slices of an objective.

use std::{collections::BTreeSet, time::Duration};

use promql_parser::{
    label::MatchOp,
    parser::{AtModifier, Expr, Offset, VectorSelector, value::ValueType},
};

use super::{
    Labels, Registry, TIMEOUT, Window,
    engine::{self, Source, store::escape_metric},
    loki,
    promql::{extended, matchers, selector_of},
    timestamp,
    tree::{children, walk},
    variables::parse_dashboard,
};
use crate::{
    db::telemetry::{Connection, params},
    error::{Result, internal, validation},
    query::TagFilters,
};

/// Checks the query of an objective whose slices are `step` milliseconds long. An objective is read
/// in parts, so nothing in it may refer to where a part begins or ends.
pub fn validate_slo(query: &str, log: bool, step: i64) -> Result<()> {
    if log {
        let query = loki::parse_dashboard(query, step, step)
            .map_err(|e| validation(&format!("LogQL: {}", e.message())))?;
        if query.ranges.iter().any(|range| range.offset < 0) {
            return Err(validation(
                "SLO queries cannot look ahead with a negative offset",
            ));
        }
        return Ok(());
    }
    let expr = parse_dashboard(query, step, step)
        .map_err(|e| validation(&format!("PromQL: {}", e.message())))?;
    if !matches!(expr.value_type(), ValueType::Vector | ValueType::Scalar) {
        return Err(validation("an SLO needs a number per slice"));
    }
    if depends_on_part(&expr) {
        return Err(validation(
            "SLO queries cannot use @ start(), @ end() or a negative offset",
        ));
    }
    Ok(())
}

fn depends_on_part(expr: &Expr) -> bool {
    let mut depends = false;
    walk(expr, &mut |expr| {
        let (offset, at) = match (expr, selector_of(expr)) {
            (_, Some(selector)) => (&selector.offset, &selector.at),
            (Expr::Subquery(subquery), _) => (&subquery.offset, &subquery.at),
            _ => return,
        };
        depends |= matches!(offset, Some(Offset::Neg(_)))
            || matches!(at, Some(AtModifier::Start | AtModifier::End));
    });
    depends
}

/// The metrics an expression names and how far before its evaluation it reads each of them.
fn metrics_read(expr: &Expr, back: i64, read: &mut Vec<(String, i64)>) {
    let before = |width: Duration, offset: &Option<Offset>| {
        let offset = match offset {
            Some(Offset::Pos(offset)) => offset.as_millis() as i64,
            _ => 0,
        };
        back + width.as_millis() as i64 + offset
    };
    if let Some(selector) = selector_of(expr) {
        let width = match expr {
            Expr::MatrixSelector(matrix) => matrix.range,
            _ => extended(expr).map_or(Duration::ZERO, |extended| extended.selector.range),
        };
        let back = before(width, &selector.offset);
        read.extend(metric_name(selector).map(|name| (name, back)));
        return;
    }
    let back = match expr {
        Expr::Subquery(subquery) => before(subquery.range, &subquery.offset),
        _ => back,
    };
    for child in children(expr) {
        metrics_read(child, back, read);
    }
}

fn metric_name(selector: &VectorSelector) -> Option<String> {
    let mut matchers = matchers(selector).into_iter();
    matchers
        .find(|matcher| matcher.name == "__name__" && matcher.op == MatchOp::Equal)
        .map(|matcher| matcher.value)
}

/// Refuses counters that show the same labels. They are added up from the start of what is read, so
/// the score would depend on where a part begins.
fn check_counters(
    db: &Connection,
    project: &str,
    expr: &Expr,
    window: &Window,
    registry: &Registry,
) -> Result<()> {
    let mut read = vec![];
    metrics_read(expr, window.lookback, &mut read);
    let counters = registry.iter().filter(|(_, (kind, _))| kind == "counter");
    for (counter, _) in counters {
        let is_named = |name: &str| name == counter || name == escape_metric(counter);
        let named = read.iter().filter(|(name, _)| is_named(name));
        let Some(back) = named.map(|(_, back)| back).max() else {
            continue;
        };
        let mut statement = db.prepare(
            "SELECT DISTINCT tags FROM metric_points WHERE project_id=? AND name=? AND recorded_at BETWEEN ? AND ?",
        )?;
        let from = timestamp(window.start - back)?;
        let mut rows = statement.query(params![project, counter, from, timestamp(window.end)?])?;
        let mut seen = BTreeSet::new();
        while let Some(row) = rows.next()? {
            let tags: String = row.get(0)?;
            let mut labels: Labels = serde_json::from_str(&tags).map_err(internal)?;
            labels.retain(|_, value| !value.is_empty());
            if !seen.insert(labels) {
                return Err(validation(
                    "expanding series: multiple counters map to the same PromQL labels; use distinct, nonempty labels for each counter",
                ));
            }
        }
    }
    Ok(())
}

/// Evaluates the query of an objective at the end of every slice from `start` to `end`, in
/// milliseconds.
pub fn slo(
    db: &Connection,
    project: &str,
    query: &str,
    log: bool,
    (start, end, step): (i64, i64, i64),
    registry: &Registry,
) -> Result<Vec<Vec<(i64, f64)>>> {
    let window = Window {
        instant: false,
        lookback: 300_000,
        timeout: TIMEOUT,
        start,
        end,
        step,
    };
    let tags = &TagFilters::new();
    let series = if log {
        let query = loki::parse_dashboard(query, step, step)?;
        let mut stats = loki::Stats::default();
        loki::evaluate(db, project, &query, &window, tags, &mut stats)?
    } else {
        let expr = parse_dashboard(query, step, step)?;
        check_counters(db, project, &expr, &window, registry)?;
        window.check()?;
        let source = Source::Metrics {
            db,
            project,
            registry,
            tags,
        };
        let found = engine::evaluate(&expr, source, &window)?;
        if !found.histograms.is_empty() {
            return Err(validation(
                "reduce histograms to numbers with histogram_quantile or histogram_avg",
            ));
        }
        found.series
    };
    Ok(series.into_values().collect())
}
