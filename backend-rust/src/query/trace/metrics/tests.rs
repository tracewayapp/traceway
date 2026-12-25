use std::time::Duration;

use chrono::{DateTime, TimeDelta, Utc};
use opentelemetry_proto::tonic::{common::v1::KeyValue, trace::v1::status::StatusCode};
use uuid::Uuid;

use super::{MetricsRequest, Run, Series, bucket, check_range, quantile};
use crate::{
    error::Result,
    models::traceql::MARGIN,
    query::trace::{
        Deadline, MAX_RANGE,
        fixture::{BASE, TestSpan, deadline, text, texts, trace},
        parse,
        tree::Trace,
        value::Value,
    },
};

/// Runs a query over traces, with one step that all of their spans start in.
fn run(query: &str, traces: &[Trace], limits: Option<(usize, usize)>) -> Result<Vec<Series>> {
    let query = parse(query).unwrap();
    let end = DateTime::from_timestamp_nanos(BASE as i64) + TimeDelta::minutes(1);
    let request = MetricsRequest {
        project: Uuid::nil(),
        query: &query,
        start: end,
        end,
        step: TimeDelta::minutes(2),
    };
    let mut run = Run::new(&request)?;
    if let Some((points, series)) = limits {
        (run.store.max_points, run.store.max_series) = (points, series);
    }
    for trace in traces {
        run.observe(deadline(), trace)?;
    }
    run.finish(deadline())
}

/// Each series as its labels and its values.
fn lines(series: &[Series]) -> Vec<String> {
    let line = |series: &Series| {
        let labels = series.labels().map(|(key, value)| format!("{key}={value}"));
        let values = series.samples.iter().map(|sample| sample.value.to_string());
        let labels: Vec<String> = labels.collect();
        format!(
            "{}: {}",
            labels.join(","),
            values.collect::<Vec<_>>().join(" ")
        )
    };
    series.iter().map(line).collect()
}

fn with(name: &'static str, attrs: Vec<KeyValue>) -> TestSpan {
    TestSpan {
        name,
        attrs,
        ..Default::default()
    }
}

fn check(query: &str, traces: &[Trace], want: &[&str]) {
    let series = run(query, traces, None).unwrap();
    assert_eq!(lines(&series), want, "{query}");
}

#[test]
fn functions() {
    let traces = [10, 20, 40].map(|dur_ms| {
        trace(&[TestSpan {
            name: if dur_ms == 40 { "b" } else { "a" },
            dur_ms,
            ..Default::default()
        }])
    });
    for (query, want) in [
        ("{} | rate()", &[": 0.025"][..]),
        (
            "{} | count_over_time() by (name)",
            &["name=a: 2", "name=b: 1"],
        ),
        ("{} | min_over_time(duration)", &[": 0.01"]),
        ("{} | max_over_time(duration)", &[": 0.04"]),
        (
            "{} | sum_over_time(duration) by (name)",
            &["name=a: 0.03", "name=b: 0.04"],
        ),
        (
            "{} | avg_over_time(duration) by (name)",
            &["name=a: 0.015", "name=b: 0.04"],
        ),
        (
            "{} | quantile_over_time(duration, 0, .5, 1)",
            &["p=0: 0.01", "p=0.5: 0.02", "p=1: 0.04"],
        ),
        (
            "{} | histogram_over_time(duration)",
            &[
                "__bucket=0.015625: 1",
                "__bucket=0.03125: 1",
                "__bucket=0.0625: 1",
            ],
        ),
        ("{} | count_over_time() by (name) | topk(1)", &["name=a: 2"]),
        (
            "{} | count_over_time() by (name) | bottomk(1)",
            &["name=b: 1"],
        ),
        ("{ name = \"c\" } | rate()", &[]),
        ("{} | sum_over_time(span.missing)", &[]),
    ] {
        check(query, &traces, want);
    }
}

#[test]
fn a_step_ends_with_the_time_of_its_sample() {
    let query = parse("{} | rate()").unwrap();
    let start = DateTime::from_timestamp(1_700_000_000, 0).unwrap();
    let mut request = MetricsRequest {
        project: Uuid::nil(),
        query: &query,
        start,
        end: start + TimeDelta::seconds(25),
        step: TimeDelta::seconds(10),
    };
    let steps = |request: &MetricsRequest<'_>, seconds: [i64; 5]| {
        let run = Run::new(request).unwrap();
        seconds.map(|s| run.step_of(super::nanoseconds(start + TimeDelta::seconds(s))))
    };
    assert_eq!(
        steps(&request, [-10, -9, 0, 1, 25]),
        [None, Some(0), Some(0), Some(1), None]
    );
    request.step = TimeDelta::zero();
    assert_eq!(
        steps(&request, [0, 1, 10, 25, 26]),
        [None, Some(0), Some(0), Some(0), None]
    );
}

#[test]
fn labels_of_every_type_stay_apart() {
    use opentelemetry_proto::tonic::common::v1::any_value::Value as Sent;
    let values = [
        Some(Sent::IntValue(1)),
        Some(Sent::DoubleValue(1.)),
        Some(Sent::StringValue("1".into())),
        Some(Sent::StringValue("#int:1".into())),
        Some(Sent::StringValue(String::new())),
        None,
    ];
    let traces = values.map(|value| {
        let attrs = value.map(|value| crate::query::trace::fixture::attribute("a", value));
        trace(&[with("s", attrs.into_iter().collect())])
    });
    check(
        "{} | count_over_time() by (span.a)",
        &traces,
        &[
            "span.a=#nil: 1",
            "span.a=#empty: 1",
            "span.a=##int:1: 1",
            "span.a=1: 1",
            "span.a=#int:1: 1",
            "span.a=#float:1: 1",
        ],
    );
}

#[test]
fn compare_counts_each_attribute_of_a_span_once() {
    let spans = [
        with("a", vec![text("key", "old"), text("key", "one")]),
        with("a", vec![texts("key", &["x", "y"])]),
        with("b", vec![text("key", "one")]),
    ];
    let traces = spans.map(|span| trace(&[span]));
    let series = run("{} | compare({ name = \"a\" })", &traces, None).unwrap();
    let lines = lines(&series);
    let of_key: Vec<&String> = lines.iter().filter(|l| l.contains("span.key")).collect();
    // An array only counts towards the total.
    assert_eq!(
        of_key,
        [
            "__meta_type=baseline,span.key=one: 1",
            "__meta_type=baseline_total,span.key=#nil: 1",
            "__meta_type=selection,span.key=one: 1",
            "__meta_type=selection_total,span.key=#nil: 2",
        ]
    );
}

#[test]
fn compare_keeps_the_most_frequent_values_of_each_attribute() {
    let span = |a: &str, b: &str| trace(&[with("s", vec![text("a", a), text("b", b)])]);
    let traces = [span("rare", "x"), span("common", "x"), span("common", "y")];
    let series = run("{} | compare({}, 1)", &traces, None).unwrap();
    let lines = lines(&series);
    let has = |line: &str| lines.contains(&format!("__meta_type={line}"));
    assert!(has("selection,span.a=common: 2") && has("selection,span.b=x: 2"));
    assert!(
        !lines
            .iter()
            .any(|line| line.contains("rare") || line.contains("=y"))
    );
    assert!(has("selection_total,span.a=#nil: 3"));
}

#[test]
fn compare_totals_count_values_past_its_limit() {
    const NAMES: [&str; 3] = ["a", "b", "c"];
    let traces: Vec<Trace> = (0..=super::compare::MAX_VALUES)
        .map(|i| {
            let value = i.to_string();
            trace(&[with(NAMES[i % 3], vec![text("key", &value)])])
        })
        .collect();
    let series = run("{} | compare({}, 1000)", &traces, None).unwrap();
    let lines = lines(&series);
    let total = format!(
        "__meta_type=selection_total,span.key=#nil: {}",
        traces.len()
    );
    assert!(lines.contains(&total), "{lines:?}");
    let values = lines.iter().filter(|l| l.contains("selection,span.key"));
    assert_eq!(values.count(), super::compare::MAX_VALUES);
}

#[test]
fn limits() {
    let traces = [("a", 10), ("b", 11), ("c", 12)].map(|(name, dur_ms)| {
        trace(&[TestSpan {
            name,
            dur_ms,
            status: if name == "a" {
                StatusCode::Error
            } else {
                StatusCode::Unset
            },
            ..Default::default()
        }])
    });
    for limits in [(1, 100), (1000, 1)] {
        for query in [
            "{} | count_over_time() by (name)",
            "{} | quantile_over_time(duration, .5, .9)",
            "{} | compare({ status = error })",
        ] {
            let result = run(query, &traces, Some(limits));
            assert_eq!(result.unwrap_err().status(), 422, "{query} {limits:?}");
        }
    }
}

#[test]
fn a_query_past_its_deadline_fails() {
    let query = parse("{} | compare({})").unwrap();
    let end = DateTime::from_timestamp_nanos(BASE as i64) + TimeDelta::minutes(1);
    let request = MetricsRequest {
        project: Uuid::nil(),
        query: &query,
        start: end - TimeDelta::hours(1),
        end,
        step: TimeDelta::zero(),
    };
    let trace = trace(&[with("a", vec![])]);
    let late = Deadline::after(Duration::ZERO);
    let error = Run::new(&request).unwrap().observe(late, &trace);
    assert_eq!(error.unwrap_err().status(), 504);
}

#[test]
fn ranges_that_are_refused() {
    let start = DateTime::from_timestamp(1_767_268_800, 0).unwrap();
    let nanosecond = TimeDelta::nanoseconds(1);
    let min: DateTime<Utc> = DateTime::from_timestamp_nanos(i64::MIN);
    let max = DateTime::from_timestamp_nanos(i64::MAX);
    for (start, end) in [
        (start, start + MAX_RANGE + nanosecond),
        (start, start - nanosecond),
        (min + MAX_RANGE, min + MAX_RANGE + TimeDelta::seconds(1)),
        (max - MARGIN, max),
    ] {
        let refused = check_range(start, end).unwrap_err();
        assert_eq!(refused.status(), 400, "{start} {end}");
    }
    assert!(check_range(start, start + MAX_RANGE).is_ok());
}

#[test]
fn quantiles_and_buckets() {
    assert_eq!(quantile(&[1., 2., 3., 4.], 0.5), 2.5);
    assert_eq!(quantile(&[1., 2.], 1.), 2.);
    assert_eq!((bucket(-1.), bucket(0.), bucket(0.3)), (0., 0., 0.5));
    for bound in [
        f64::from_bits(1),
        1. / 1024.,
        1.,
        1024.,
        (1u64 << 50) as f64,
    ] {
        assert_eq!(bucket(bound), bound);
        assert_eq!(bucket(bound.next_up()), 2. * bound);
    }
    assert_eq!(Value::Duration(-1_500_000_000).measure(), Some(-1.5));
}
