//! For PromQL that Traceway cannot run: a chart of the metric it reads, with its aggregation,
//! grouping and exact filters where they are recognizable.

use std::sync::LazyLock;

use regex::Regex;
use serde_json::{Value, json};

macro_rules! patterns {
    ($($name:ident = $pattern:literal;)*) => {
        $(static $name: LazyLock<Regex> =
            LazyLock::new(|| Regex::new($pattern).expect("a valid pattern"));)*
    };
}
patterns! {
    AGGREGATION = r"^(sum|avg|max|min|count)\s*(?:by\s*\(([^)]*)\)\s*)?\(";
    TRAILING_GROUPING = r"\)\s*by\s*\(([^)]*)\)\s*$";
    RATE = r"^(rate|irate|increase|delta|deriv)\s*\(";
    METRIC = r"^[a-zA-Z_:][a-zA-Z0-9_:.]*";
    MATCHER = r#"([a-zA-Z_][a-zA-Z0-9_]*)\s*(=~|!~|!=|=)\s*"((?:[^"\\]|\\.)*)""#;
}

pub fn source(query: &str, legend: &str, panel: &str, warnings: &mut Vec<String>) -> Option<Value> {
    let mut rest = query;
    let mut aggregation = "avg";
    let mut group = "";
    loop {
        if let Some(call) = AGGREGATION.captures(rest) {
            aggregation = call.get(1).map_or("avg", |name| name.as_str());
            let grouping = call.get(2).or_else(|| {
                let trailing = TRAILING_GROUPING.captures(query)?;
                trailing.get(1).filter(|_| group.is_empty())
            });
            let label = grouping.map_or("", |labels| first_label(labels.as_str()));
            if !label.is_empty() {
                group = label;
            }
            rest = argument(rest, call[0].len());
        } else if let Some(call) = RATE.captures(rest) {
            warnings.push(format!(
                "Approximated {}() in {panel} with the {aggregation} aggregation over time buckets.",
                &call[1]
            ));
            let inner = argument(rest, call[0].len());
            rest = inner.rfind('[').map_or(inner, |range| &inner[..range]);
        } else {
            break;
        }
    }
    let rest = rest.trim();
    let Some(name) = METRIC.find(rest) else {
        warnings.push(format!(
            "Skipped a query of {panel}: could not extract a metric name from {query:?}."
        ));
        return None;
    };
    let mut source = json!({"type": "metric", "name": name.as_str(), "aggregation": aggregation});
    let selector = rest
        .find('{')
        .and_then(|open| Some(&rest[open..open + rest[open..].find('}')?]));
    for matcher in MATCHER.captures_iter(selector.unwrap_or_default()) {
        let [label, operator, value] = [&matcher[1], &matcher[2], &matcher[3]];
        if operator == "=" {
            source["tagFilters"][label] = json!(value);
        } else {
            warnings.push(format!(
                "Dropped the {label}{operator}\"{value}\" matcher in {panel}: only exact matches are supported."
            ));
        }
    }
    if !group.is_empty() {
        source["groupBy"] = json!(group);
    }
    super::panel::set_label(&mut source, legend);
    Some(source)
}

/// What is between the parentheses of a call that opens before `at`.
fn argument(call: &str, at: usize) -> &str {
    let argument = call[at..].trim();
    argument.strip_suffix(')').unwrap_or(argument)
}

fn first_label(labels: &str) -> &str {
    let mut labels = labels.split(',').map(str::trim);
    labels.find(|label| !label.is_empty()).unwrap_or_default()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn the_metric_of_a_query_keeps_its_aggregation_and_exact_filters() {
        let mut warnings = vec![];
        let query = r#"sum by (job) (rate(http_requests_total{code="200",path=~"/a"}[5m]))"#;
        let found = source(query, "Requests", "panel", &mut warnings);
        let expected = json!({
            "type": "metric", "name": "http_requests_total", "aggregation": "sum",
            "groupBy": "job", "tagFilters": {"code": "200"}, "label": "Requests",
        });
        assert_eq!(found, Some(expected));
        assert_eq!(warnings.len(), 2);
        let trailing = source("max(up) by (, host)", "", "panel", &mut warnings);
        assert_eq!(trailing.unwrap()["groupBy"], "host");
        assert_eq!(source("5 * 3", "", "panel", &mut warnings), None);
    }
}
