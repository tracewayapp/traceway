//! Queries that score the slices of an objective.

use super::{
    variables::{expand, parse_dashboard, parse_log},
    *,
};

fn relative(e: &Expr) -> bool {
    let bad = |offset: &Option<parser::Offset>, at: &Option<parser::AtModifier>| {
        matches!(offset, Some(parser::Offset::Neg(_)))
            || matches!(
                at,
                Some(parser::AtModifier::Start | parser::AtModifier::End)
            )
    };
    match e {
        Expr::VectorSelector(v) => bad(&v.offset, &v.at),
        Expr::MatrixSelector(m) => bad(&m.vs.offset, &m.vs.at),
        Expr::Subquery(s) => bad(&s.offset, &s.at) || relative(&s.expr),
        Expr::Extension(_) => {
            modifiers::extended(e).is_some_and(|m| bad(&m.selector.vs.offset, &m.selector.vs.at))
        }
        Expr::Aggregate(a) => relative(&a.expr) || a.param.as_deref().is_some_and(relative),
        Expr::Call(f) => f.args.args.iter().any(|a| relative(a)),
        Expr::Binary(b) => relative(&b.lhs) || relative(&b.rhs),
        Expr::Unary(u) => relative(&u.expr),
        Expr::Paren(p) => relative(&p.expr),
        _ => false,
    }
}

/// Checks an SLO query the way it is evaluated: its macros come from the slice
/// alone, and nothing may refer to the boundaries of the chunk being read.
pub fn validate_slo(query: &str, log: bool, step: i64) -> Result<()> {
    if log {
        let parsed = parse_log(query, step, step)
            .map_err(|e| validation(&format!("LogQL: {}", e.message())))?;
        if parsed.looks_ahead() {
            return Err(validation(
                "SLO queries cannot look ahead with a negative offset",
            ));
        }
        return Ok(());
    }
    let expr = parse_dashboard(query, step, step)
        .map_err(|e| validation(&format!("PromQL: {}", e.message())))?;
    if !matches!(
        expr.value_type(),
        parser::value::ValueType::Vector | parser::value::ValueType::Scalar
    ) {
        return Err(validation("an SLO needs a number per slice"));
    }
    if relative(&expr) {
        return Err(validation(
            "SLO queries cannot use @ start(), @ end() or a negative offset",
        ));
    }
    Ok(())
}

fn selectors(e: &Expr, back: i64, out: &mut Vec<(String, i64)>) {
    let offset = |o: &Option<parser::Offset>| match o {
        Some(parser::Offset::Pos(d)) => d.as_millis() as i64,
        _ => 0,
    };
    let mut add = |v: &VectorSelector, range: i64| {
        let name = v.name.clone().or_else(|| {
            v.matchers
                .matchers
                .iter()
                .find(|m| m.name == "__name__" && m.op == promql_parser::label::MatchOp::Equal)
                .map(|m| m.value.clone())
        });
        if let Some(name) = name {
            out.push((name, back + range + offset(&v.offset)))
        }
    };
    match e {
        Expr::VectorSelector(v) => add(v, 0),
        Expr::MatrixSelector(m) => add(&m.vs, m.range.as_millis() as i64),
        Expr::Extension(_) => {
            if let Some(m) = modifiers::extended(e) {
                add(&m.selector.vs, m.selector.range.as_millis() as i64)
            }
        }
        Expr::Subquery(s) => selectors(
            &s.expr,
            back + s.range.as_millis() as i64 + offset(&s.offset),
            out,
        ),
        Expr::Aggregate(a) => {
            selectors(&a.expr, back, out);
            if let Some(p) = &a.param {
                selectors(p, back, out)
            }
        }
        Expr::Call(f) => f.args.args.iter().for_each(|a| selectors(a, back, out)),
        Expr::Binary(b) => {
            selectors(&b.lhs, back, out);
            selectors(&b.rhs, back, out)
        }
        Expr::Unary(u) => selectors(&u.expr, back, out),
        Expr::Paren(p) => selectors(&p.expr, back, out),
        _ => {}
    }
}

// Counters that collapse into one label set are added up from the start of the
// read, so an objective scored in chunks would depend on where a chunk begins.
fn distinct_counters(
    db: &telemetry::Connection,
    id: &str,
    e: &Expr,
    w: &Window,
    registry: &Registry,
) -> Result<()> {
    let mut read = vec![];
    selectors(e, w.lookback, &mut read);
    for (stored, (kind, _)) in registry {
        let Some(back) = read
            .iter()
            .filter(|(name, _)| name == stored || *name == escaped(stored))
            .map(|r| r.1)
            .max()
        else {
            continue;
        };
        if kind != "counter" {
            continue;
        }
        let mut statement = db.prepare(
            "SELECT DISTINCT tags FROM metric_points WHERE project_id=? AND name=? AND recorded_at BETWEEN ? AND ?",
        )?;
        let mut rows = statement.query(telemetry::params![
            id,
            stored,
            timestamp(w.start - back)?,
            timestamp(w.end)?
        ])?;
        let mut seen = BTreeSet::new();
        while let Some(row) = rows.next()? {
            let mut labels: Labels =
                serde_json::from_str(&row.get::<_, String>(0)?).map_err(internal)?;
            labels.retain(|_, v| !v.is_empty());
            if !seen.insert(labels) {
                return Err(validation(
                    "expanding series: multiple counters map to the same PromQL labels; use distinct, nonempty labels for each counter",
                ));
            }
        }
    }
    Ok(())
}

/// Evaluates an SLO query at the right edge of every slice from start to end.
pub fn slo(
    db: &telemetry::Connection,
    id: &str,
    query: &str,
    log: bool,
    (start, end, step): (i64, i64, i64),
    registry: &Registry,
) -> Result<Vec<Vec<(i64, f64)>>> {
    let w = Window {
        instant: false,
        lookback: 300000,
        timeout: TIMEOUT,
        start,
        end,
        step,
    };
    let text = if log {
        expand(&loki::expand_auto(query), step, step)
    } else {
        let text = expand(query, step, step);
        distinct_counters(db, id, &parse_expr(&text)?, &w, registry)?;
        text
    };
    let (data, hist, _) = execute(db, id, &text, log, &w, &Query::new(), registry)?;
    if !hist.is_empty() {
        return Err(validation(
            "reduce histograms to numbers with histogram_quantile or histogram_avg",
        ));
    }
    Ok(data.into_values().collect())
}
