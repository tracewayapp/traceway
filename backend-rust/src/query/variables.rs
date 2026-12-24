//! The variables a dashboard query can use, such as `$__interval`.

use super::{units::query_duration, *};

static VARIABLE_REF: std::sync::LazyLock<regex::Regex> = std::sync::LazyLock::new(|| {
    regex::Regex::new(r"\$(?:\{([0-9A-Za-z_]+)\}|([0-9A-Za-z_]+))").unwrap()
});

static VARIABLE: std::sync::LazyLock<regex::Regex> = std::sync::LazyLock::new(|| {
    regex::Regex::new(r"\$\{?[A-Za-z_][0-9A-Za-z_]*|\[\[[A-Za-z_][0-9A-Za-z_]*").unwrap()
});

/// Replaces the Grafana variables a dashboard has; a reference is matched by its
/// whole name, so $__range_ms_x is left as written.
pub fn expand(query: &str, step: i64, range: i64) -> String {
    let rate = (step + 60000).max(240000);
    VARIABLE_REF
        .replace_all(query, |c: &regex::Captures| {
            let name = c.get(1).or(c.get(2)).map_or("", |m| m.as_str());
            match name {
                "__rate_interval_ms" => rate.to_string(),
                "__rate_interval" => query_duration(rate),
                "__interval_ms" => step.to_string(),
                "__interval" => query_duration(step),
                "__range_ms" => range.to_string(),
                "__range_s" => (range / 1000).to_string(),
                "__range" => query_duration(range),
                _ => c[0].to_string(),
            }
        })
        .into_owned()
}

fn variable_error(found: &str) -> Error {
    validation(&format!(
        "${} is not a variable a dashboard has; use $__interval, $__rate_interval or $__range",
        found.trim_start_matches(['$', '{', '['])
    ))
}

fn variable_in(e: &Expr, replacement: bool) -> Option<String> {
    let find = |s: &str| VARIABLE.find(s).map(|m| m.as_str().to_string());
    let selector = |v: &VectorSelector| {
        v.name.as_deref().and_then(find).or_else(|| {
            v.matchers
                .matchers
                .iter()
                .find_map(|m| find(&format!("{} {}", m.name, m.value)))
        })
    };
    match e {
        Expr::StringLiteral(s) if !replacement => find(&s.val),
        Expr::VectorSelector(v) => selector(v),
        Expr::MatrixSelector(m) => selector(&m.vs),
        Expr::Extension(_) => modifiers::extended(e).and_then(|m| selector(&m.selector.vs)),
        Expr::Aggregate(a) => a
            .param
            .as_deref()
            .and_then(|p| variable_in(p, false))
            .or_else(|| variable_in(&a.expr, false)),
        Expr::Call(f) => f
            .args
            .args
            .iter()
            .enumerate()
            .find_map(|(i, a)| variable_in(a, f.func.name == "label_replace" && i == 2)),
        Expr::Binary(b) => variable_in(&b.lhs, false).or_else(|| variable_in(&b.rhs, false)),
        Expr::Subquery(q) => variable_in(&q.expr, false),
        Expr::Unary(u) => variable_in(&u.expr, false),
        Expr::Paren(p) => variable_in(&p.expr, false),
        _ => None,
    }
}

/// Parses a dashboard query with its variables expanded. A variable a dashboard does
/// not have is an error, except in label_replace's replacement, where $1 and ${name}
/// name the groups of its regular expression.
pub fn parse_dashboard(query: &str, step: i64, range: i64) -> Result<Expr> {
    if query.len() > 16384 {
        return Err(validation(&format!(
            "the query is {} bytes long; a query may be at most 16384",
            query.len()
        )));
    }
    let expanded = expand(query, step, range);
    let expr = parse_expr(&expanded).map_err(|e| match VARIABLE.find(&expanded) {
        Some(v) => variable_error(v.as_str()),
        None => validation(&e.message()),
    })?;
    if let Some(v) = variable_in(&expr, false) {
        return Err(variable_error(&v));
    }
    Ok(expr)
}

pub fn parse_log(query: &str, step: i64, range: i64) -> Result<loki::MetricQuery> {
    if query.len() > 16384 {
        return Err(err(400, "the query is too long"));
    }
    let text = expand(&loki::expand_auto(query), step, range);
    let open = text.trim_start().strip_prefix('{');
    if open.is_some_and(|s| s.trim().is_empty()) {
        return Err(err(
            400,
            &format!(
                "parse error at position {}: expected a label name, found end of query",
                text.len() + 1
            ),
        ));
    }
    loki::parse_metric(&text, true)
}

#[cfg(test)]
mod tests {
    use super::{
        super::{validate_widget, widget::series_key},
        *,
    };

    #[test]
    fn expands_dashboard_variables() {
        assert_eq!(
            expand("rate(x[$__rate_interval])", 300_000, 0),
            "rate(x[6m])"
        );
        assert_eq!(
            expand("rate(x[${__rate_interval}])", 60_000, 0),
            "rate(x[4m])"
        );
        assert_eq!(
            expand(
                "$__interval_ms $__range_s $__range_ms_x $__interval_s",
                90_500,
                3_600_000
            ),
            "90500 3600 $__range_ms_x $__interval_s"
        );
        assert!(validate_widget(r#"label_replace(up, "a", "$1", "b", "(.*)")"#).is_ok());
        assert!(
            validate_widget(r#"label_replace(up{job="$job"}, "a", "$1", "b", "(.*)")"#).is_err()
        );
        assert!(validate_widget(r#"label_replace(up, "$a", "$1", "b", "(.*)")"#).is_err());
        assert!(validate_widget("rate(up[$__range_ms_x])").is_err());
        assert!(validate_widget("rate(up[$__rate_interval])").is_ok());
        assert_eq!(
            series_key(&Labels::from([
                ("host.name".into(), "a\"b".into()),
                ("x".into(), "1".into())
            ])),
            r#"{"host.name"="a\"b", x="1"}"#
        );
    }
}
