use super::{Parsed, parse, parse_dashboard, parse_selector};
use crate::query::loki::ast::{LabelFilter, LogQuery, Stage};

fn message(query: &str) -> String {
    match parse(query) {
        Ok(_) => String::new(),
        Err(e) => {
            assert_eq!(e.status(), 400);
            e.message().to_owned()
        }
    }
}

fn log(query: &str) -> LogQuery {
    match parse(query) {
        Ok(Parsed::Log(query)) => query,
        Ok(Parsed::Metric(_)) => panic!("{query} is a metric query"),
        Err(e) => panic!("{query}: {e}"),
    }
}

/// The filter with its joints written out.
fn shape(filter: &LabelFilter) -> String {
    let joined = |filters: &[LabelFilter], sign: &str| {
        let parts: Vec<_> = filters.iter().map(shape).collect();
        format!("({})", parts.join(sign))
    };
    match filter {
        LabelFilter::Text(matcher) => matcher.name.clone(),
        LabelFilter::Number { label, .. } => label.clone(),
        LabelFilter::All(filters) => joined(filters, "&"),
        LabelFilter::Any(filters) => joined(filters, "|"),
    }
}

#[test]
fn refusals_say_where() {
    for (query, want) in [
        (
            "{",
            "position 2: expected a label name, found the end of the query",
        ),
        (
            "{}",
            "position 1: a stream selector needs at least one label matcher",
        ),
        (
            r#"{a="b""#,
            r#"position 7: expected "," or "}" in the stream selector, found the end of the query"#,
        ),
        (
            r#"{a="b"} | json | line_format "{{""#,
            "position 30: invalid line_format template",
        ),
        (
            r#"{a=~"(a"}"#,
            r#"position 5: invalid regular expression "(a""#,
        ),
        (
            r#"{a="b"} | x > "1""#,
            r#"position 13: > compares numbers, durations or sizes, not the string "1""#,
        ),
        (
            r#"{a="b"} | x > 1q"#,
            r#"position 15: "1q" is not a number, a duration or a size"#,
        ),
        (
            r#"{a="b"} x"#,
            r#"position 9: unexpected "x" after the log query"#,
        ),
        (
            r#"{a="b"} | unwrap x"#,
            "position 9: unwrap can only be used inside a range aggregation",
        ),
        (
            r#"sum_over_time({a="b"}[5m])"#,
            "position 1: sum_over_time needs an unwrapped value",
        ),
        (
            r#"count_over_time({a="b"}[5x])"#,
            r#"position 25: invalid range "5x""#,
        ),
        (
            r#"rate({a="b"}[5m] offset 1e30)"#,
            r#"position 25: invalid offset "1e30""#,
        ),
        (
            r#"temp{a="b"}"#,
            "position 5: a stream selector can only appear in a log query",
        ),
        (
            r#"{a="b"} |= $x"#,
            "position 12: $x is not a variable anything replaced",
        ),
        (
            r#"rate_counter({a="b"}[5m])"#,
            "position 1: rate_counter is not supported",
        ),
        ("__logql_0__ + 1", "position 1: reserved selector name"),
        (
            r#"{a=~".*"}"#,
            "position 1: a stream selector needs a matcher that does not match an empty value",
        ),
    ] {
        let message = message(query);
        assert!(
            message.starts_with(&format!("parse error at {want}")),
            "{query}: {message}"
        );
    }
}

#[test]
fn only_range_aggregations_stand_in_a_metric_query() {
    for query in [
        "up",
        r#"rate({a="b"}[5m]) offset 1h"#,
        r#"rate({a="b"}[5m]) @ 5"#,
        r#"max_over_time(rate({a="b"}[5m])[1h:1m])"#,
        r#"rate({a="b"}[5m]) by (a)"#,
        r#"sum by (a, a) (rate({a="b"}[5m]))"#,
        r#"quantile_over_time(2, {a="b"} | unwrap x [5m])"#,
        r#"count_over_time({a="b"}[721h] offset 1h)"#,
    ] {
        assert_ne!(message(query), "", "{query}");
    }
}

#[test]
fn queries_in_every_form() {
    for query in [
        r#"{a="b"}"#,
        r#"{"host.name"="b", c!=""} # comment "{"#,
        r#"({a="b"} |= `x` or "y" | logfmt --strict --keep-empty a, b="c" | d > 5m and e = "f")"#,
        r#"sum by (a) (rate({a=~".+"} | json x="a.b[0]" | unwrap bytes(x) | x > 1KB [5m] offset 1h))"#,
        r#"avg_over_time(({a="b"} | unwrap x)[5m]) by (a) / 2"#,
        r#"{a="b"} | json | json = "x""#,
    ] {
        assert_eq!(message(query), "", "{query}");
    }
}

#[test]
fn and_binds_tighter_than_or() {
    for (filter, want) in [
        ("a=1 or b=2 and c=3", "(a|(b&c))"),
        ("a=1, b=2 or c=3", "((a&b)|c)"),
        ("(a=1 or b=2) c=3", "((a|b)&c)"),
        (r#"a="x""#, "a"),
    ] {
        let query = log(&format!(r#"{{x="y"}} | {filter}"#));
        let [Stage::Labels(filter)] = &query.stages[..] else {
            panic!("{want}")
        };
        assert_eq!(shape(filter), want);
    }
}

#[test]
fn a_dashboard_needs_numbers_and_known_variables() {
    let refused =
        |query| parse_dashboard(query).map_or_else(|e| e.message().to_owned(), |_| String::new());
    assert!(refused(r#"{a="b"}"#).contains("must be a metric query"));
    assert!(refused(r#"rate({a="$app"}[5m])"#).contains("$app is not a variable"));
    assert!(refused(r#"rate({a="b"} |= "[[app]]" [5m])"#).contains("[[app is not a variable"));
    assert_eq!(refused(r#"rate({a="b"} | regexp "(?P<x>a$)" [5m])"#), "");
}

#[test]
fn a_selector_has_no_pipeline() {
    assert!(parse_selector(" ").unwrap().is_none());
    assert!(parse_selector(r#"{a="b"}"#).unwrap().is_some());
    assert!(parse_selector(r#"{a="b"} | json"#).is_err());
}
