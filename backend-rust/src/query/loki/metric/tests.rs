#![cfg(not(any(feature = "duckdb", feature = "pgch")))]

use std::collections::BTreeMap;

use chrono::DateTime;
use rusqlite::params;
use serde_json::json;
use tempfile::TempDir;

use super::*;
use crate::{
    db::telemetry,
    query::loki::{
        limits::TIMEOUT,
        parse::{Parsed, parse},
    },
    time::stamp,
};

const START: i64 = 1_700_000_000_000;

fn store() -> (TempDir, Connection) {
    let dir = tempfile::tempdir().unwrap();
    let db = telemetry::open(dir.path().join("t.db").to_str().unwrap()).unwrap();
    (dir, db)
}

/// What a test varies of a log record.
struct Log<'a> {
    at: i64,
    severity: (&'a str, i64),
    service: &'a str,
    body: &'a str,
    resource: serde_json::Value,
    log: serde_json::Value,
}

fn insert(db: &mut Connection, logs: impl Iterator<Item = Log<'static>>) {
    let transaction = db.transaction().unwrap();
    for log in logs {
        let id = uuid::Uuid::new_v4().to_string();
        let at = stamp(DateTime::from_timestamp_nanos(log.at));
        let (text, number) = log.severity;
        let sql = "INSERT INTO log_records(id,project_id,timestamp,trace_id,span_id,trace_flags,severity_text,severity_number,service_name,body,resource_schema_url,resource_attributes,scope_schema_url,scope_name,scope_version,scope_attributes,log_attributes) VALUES(?,'p',?,'','',0,?,?,?,?,'',?,'','s','','{}',?)";
        let mut statement = transaction.prepare_cached(sql).unwrap();
        let attributes = (log.resource.to_string(), log.log.to_string());
        let row = params![
            id,
            at,
            text,
            number,
            log.service,
            log.body,
            attributes.0,
            attributes.1
        ];
        statement.execute(row).unwrap();
    }
    transaction.commit().unwrap();
}

fn metric(query: &str) -> MetricQuery {
    match parse(query) {
        Ok(Parsed::Metric(query)) => query,
        _ => panic!("{query}"),
    }
}

fn window(range: i64, step: i64) -> Window {
    Window {
        instant: range == 0,
        lookback: 1,
        timeout: TIMEOUT,
        start: START,
        end: START + range,
        step,
    }
}

#[test]
fn counting_in_sql_gives_what_counting_lines_does() {
    let (_dir, mut db) = store();
    let mut seed = 7u64;
    let mut pick = move |n: u64| {
        seed = seed
            .wrapping_mul(6_364_136_223_846_793_005)
            .wrapping_add(1_442_695_040_888_963_407);
        (seed >> 33) % n
    };
    let logs = (0..3000).map(|i| {
        let region = json!({"region": (["North", "South", ""][pick(3) as usize])});
        let in_resource = pick(2) == 0;
        let other = |keep: bool| if keep { region.clone() } else { json!({}) };
        Log {
            at: START * 1_000_000 + i * 97_123_457 + pick(1000) as i64,
            severity: (["", "warn", "ERROR"][pick(3) as usize], pick(24) as i64),
            service: ["api", "web", ""][pick(3) as usize],
            body: ["", "é", "a needle", "xxxxxx"][pick(4) as usize],
            resource: other(in_resource),
            log: other(!in_resource),
        }
    });
    insert(&mut db, logs.collect::<Vec<_>>().into_iter());
    for (range, step) in [(300_000, 15_000), (290_000, 60_000), (200_000, 7_000)] {
        for query in [
            r#"sum(count_over_time({detected_level=~".+"}[1m]))"#,
            r#"sum by (detected_level) (count_over_time({service_name=~"api|web"} [37s]))"#,
            r#"sum by (service_name, region) (bytes_over_time({region!="x", service_name=~"api|web|unknown_service"} |= "needle" [90s]))"#,
            r#"sum by (region) (rate({detected_level=~"warn|error"} != "needle" [2m] offset 10s))"#,
            r#"sum by (service_name) (bytes_rate({service_name="unknown_service"} [45s]))"#,
            r#"sum(count_over_time({service_name="api", region="North"} [1m])) / sum(count_over_time({detected_level=~".+"}[1m]))"#,
        ] {
            let metric = metric(query);
            let window = window(range, step);
            let run = |in_sql: bool| {
                let (tags, mut stats) = (TagFilters::new(), Stats::default());
                let evaluator =
                    Evaluator::new(&db, "p", &metric, &window, &tags, &mut stats).unwrap();
                let evaluator = Evaluator {
                    counts_in_sql: in_sql,
                    ..evaluator
                };
                let plan = evaluator.plan(&metric.ranges[0].query);
                let counted = evaluator.counted(0, &metric.ranges[0], &plan).is_some();
                let possible = step * MILLISECOND <= metric.ranges[0].range;
                assert_eq!(counted, in_sql && possible, "{query} at step {step}");
                evaluator.run(&metric, &window).unwrap()
            };
            let (lines, counted) = (run(false), run(true));
            assert!(!lines.is_empty(), "{query}");
            let sorted = |series: Series| series.into_iter().collect::<BTreeMap<_, _>>();
            assert_eq!(sorted(lines), sorted(counted), "{query} at step {step}");
        }
    }
}

#[test]
fn series_are_bounded() {
    let (_dir, mut db) = store();
    let logs = (0..=MAX_SERIES as i64).map(|i| Log {
        at: START * 1_000_000 - i * 1000,
        severity: ("", 9),
        service: "api",
        body: "x",
        resource: json!({"host": i.to_string()}),
        log: json!({}),
    });
    insert(&mut db, logs);
    let run = |query: &str| {
        let (query, mut stats) = (metric(query), Stats::default());
        evaluate(
            &db,
            "p",
            &query,
            &window(0, 1),
            &TagFilters::new(),
            &mut stats,
        )
    };
    let error = run(r#"count_over_time({service_name="api"}[1m])"#).unwrap_err();
    assert!(
        error.message().contains("more than 50000 series"),
        "{error}"
    );
    let sum = run(r#"sum by (service_name) (count_over_time({service_name="api"}[1m]))"#).unwrap();
    assert_eq!(sum[0][0].1, (MAX_SERIES + 1) as f64);
}
