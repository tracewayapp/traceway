//! The variables a dashboard query can use, such as `$__interval`.

use std::sync::LazyLock;

use promql_parser::parser::{Expr, StringLiteral};
use regex::{Captures, Regex};

use super::{
    promql::{self, selector_of},
    size,
    tree::children,
    units::query_duration,
};
use crate::error::{Error, Result, validation};

/// The start of a reference to a variable.
static VARIABLE: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(r"\$\{?[A-Za-z_][0-9A-Za-z_]*|\[\[[A-Za-z_][0-9A-Za-z_]*").unwrap()
});

/// Replaces the variables a dashboard has, given the milliseconds between two points and of the
/// whole range. The name must match as a whole, so `$__range_ms_x` stays as it is.
pub fn expand(query: &str, step: i64, range: i64) -> String {
    static REFERENCE: LazyLock<Regex> =
        LazyLock::new(|| Regex::new(r"\$(?:\{([0-9A-Za-z_]+)\}|([0-9A-Za-z_]+))").unwrap());
    // Long enough for four samples a minute apart.
    let rate = (step + 60_000).max(240_000);
    let expanded = REFERENCE.replace_all(query, |reference: &Captures| {
        let name = reference.get(1).or(reference.get(2));
        match name.map_or("", |name| name.as_str()) {
            "__rate_interval_ms" => rate.to_string(),
            "__rate_interval" => query_duration(rate),
            "__interval_ms" => step.to_string(),
            "__interval" => query_duration(step),
            "__range_ms" => range.to_string(),
            "__range_s" => (range / 1000).to_string(),
            "__range" => query_duration(range),
            _ => reference[0].to_owned(),
        }
    });
    expanded.into_owned()
}

/// Parses a PromQL query of a dashboard with its variables replaced. Any other variable is refused,
/// except in the replacement of `label_replace`, where `$1` and `${name}` are groups of its regular
/// expression.
pub fn parse_dashboard(query: &str, step: i64, range: i64) -> Result<Expr> {
    size::check(query).map_err(|e| validation(e.message()))?;
    let expanded = expand(query, step, range);
    let expr = promql::parse(&expanded).map_err(|e| match variable_in(&expanded) {
        Some(variable) => unknown(variable),
        None => validation(e.message()),
    })?;
    match unknown_variable(&expr) {
        Some(variable) => Err(unknown(variable)),
        None => Ok(expr),
    }
}

fn unknown(variable: &str) -> Error {
    validation(&format!(
        "${} is not a variable a dashboard has; use $__interval, $__rate_interval or $__range",
        variable.trim_start_matches(['$', '{', '['])
    ))
}

fn variable_in(text: &str) -> Option<&str> {
    VARIABLE.find(text).map(|found| found.as_str())
}

fn unknown_variable(expr: &Expr) -> Option<&str> {
    if let Expr::StringLiteral(StringLiteral { val, .. }) = expr {
        return variable_in(val);
    }
    if let Some(selector) = selector_of(expr) {
        let matchers = selector.matchers.matchers.iter();
        let names = selector.name.iter();
        let texts = names.chain(matchers.flat_map(|matcher| [&matcher.name, &matcher.value]));
        return texts.map(String::as_str).find_map(variable_in);
    }
    let replacement = match expr {
        Expr::Call(call) if call.func.name == "label_replace" => Some(2),
        _ => None,
    };
    let others = children(expr).into_iter().enumerate();
    others
        .filter(|(i, _)| Some(*i) != replacement)
        .find_map(|(_, child)| unknown_variable(child))
}

#[cfg(test)]
mod tests {
    use super::expand;
    use crate::query::validate_widget;

    #[test]
    fn expands_the_variables_of_a_dashboard() {
        for (query, step, range, expanded) in [
            ("rate(x[$__rate_interval])", 300_000, 0, "rate(x[6m])"),
            ("rate(x[${__rate_interval}])", 60_000, 0, "rate(x[4m])"),
            (
                "$__interval_ms $__range_s $__range_ms_x $__interval_s",
                90_500,
                3_600_000,
                "90500 3600 $__range_ms_x $__interval_s",
            ),
        ] {
            assert_eq!(expand(query, step, range), expanded);
        }
    }

    #[test]
    fn refuses_other_variables() {
        for (query, valid) in [
            (r#"label_replace(up, "a", "$1", "b", "(.*)")"#, true),
            (
                r#"label_replace(up{job="$job"}, "a", "$1", "b", "(.*)")"#,
                false,
            ),
            (r#"label_replace(up, "$a", "$1", "b", "(.*)")"#, false),
            ("rate(up[$__range_ms_x])", false),
            ("rate(up[$__rate_interval])", true),
        ] {
            assert_eq!(validate_widget(query).is_ok(), valid, "{query}");
        }
    }
}
