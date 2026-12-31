//! What filters, spansets and scalars select.

use opentelemetry_proto::tonic::{
    common::v1::any_value::Value,
    trace::v1::span::{Event, Link},
};

use crate::query::trace::{
    fixture::{TestSpan, attribute, deadline, integer, request, text, texts, trace},
    parse,
    pipeline::Set,
    tree::Trace,
};

/// The names of the spans in each spanset.
fn select(trace: &Trace, query: &str) -> String {
    let query = parse(query).unwrap_or_else(|e| panic!("{query}: {}", e.message()));
    let sets = query.pipeline.select(deadline(), trace).unwrap();
    let names = |set: &Set| {
        let names = set.iter().map(|s| trace.spans[s.span].otlp.name.as_str());
        names.collect::<Vec<_>>().join(",")
    };
    sets.iter().map(names).collect::<Vec<_>>().join(" | ")
}

fn check_names(trace: &Trace, cases: &[(&str, &str)]) {
    for (query, want) in cases {
        assert_eq!(select(trace, query), *want, "{query}");
    }
}

#[test]
fn queries_select_spans() {
    let spans = request();
    check_names(
        &spans,
        &[
            (
                r#"{ }"#,
                "GET /orders,SELECT,SELECT,pool.acquire,cache.get,process",
            ),
            (r#"{ name = "SELECT" }"#, "SELECT,SELECT"),
            (
                r#"{ name != "SELECT" && resource.service.name = "api" }"#,
                "GET /orders,pool.acquire,cache.get",
            ),
            (r#"{ status = error }"#, "SELECT"),
            (
                r#"{ status != error && kind = client }"#,
                "SELECT,cache.get",
            ),
            (r#"{ duration >= 100ms }"#, "GET /orders,SELECT"),
            (r#"{ span:duration < 5ms }"#, "cache.get"),
            (r#"{ .http.status_code >= 500 }"#, "process"),
            (r#"{ span.http.status_code = 200 }"#, "cache.get"),
            (r#"{ span.http.status_code = "200" }"#, ""),
            (r#"{ .http.status_code > 100.5 }"#, "cache.get,process"),
            (r#"{ .env = "prod" && kind = server }"#, "GET /orders"),
            (r#"{ resource.env = "prod" && span.env = "prod" }"#, ""),
            (
                r#"{ .db.system = nil && .http.status_code != nil }"#,
                "cache.get,process",
            ),
            (r#"{ name =~ "SEL.*" }"#, "SELECT,SELECT"),
            (r#"{ name =~ "SEL" }"#, ""),
            (r#"{ name !~ "S.*|p.*" }"#, "GET /orders,cache.get"),
            (r#"{ event.exception.message =~ ".*deadlock.*" }"#, "SELECT"),
            (
                r#"{ event:name = "exception" && event:timeSinceStart = 50ms }"#,
                "SELECT",
            ),
            (r#"{ span.tags = "b" }"#, "process"),
            (r#"{ span.tags != "c" }"#, "process"),
            (
                r#"{ rootName = "GET /orders" && rootServiceName = "api" && kind = consumer }"#,
                "process",
            ),
            (
                r#"{ traceDuration > 250ms && span:childCount = 4 }"#,
                "GET /orders",
            ),
            (
                r#"{ trace:id = "00000000000000000000000000000001" && span:parentID = "" }"#,
                "GET /orders",
            ),
            (r#"{ .http.status_code * 2 = 1000 }"#, "process"),
            (
                r#"{ duration * 2 > 200ms && duration - 20ms < 110ms }"#,
                "SELECT",
            ),
            (
                r#"{ !(kind = client) && name != "GET /orders" }"#,
                "pool.acquire,process",
            ),
            (
                r#"{ nestedSetLeft = 1 && nestedSetRight = 12 && nestedSetParent = -1 }"#,
                "GET /orders",
            ),
            (
                r#"{ nestedSetParent = 4 && nestedSetLeft = 5 && nestedSetRight = 6 }"#,
                "pool.acquire",
            ),
            (
                r#"{ instrumentation:name = "test" && kind = internal }"#,
                "pool.acquire",
            ),
            (
                r#"{ kind = server } > { kind = client }"#,
                "SELECT,SELECT,cache.get",
            ),
            (
                r#"{ kind = server } >> { kind = internal }"#,
                "pool.acquire",
            ),
            (r#"{ kind = server } > { kind = internal }"#, ""),
            (
                r#"{ status = error } < { name = "GET /orders" }"#,
                "GET /orders",
            ),
            (r#"{ status = error } < { name = "SELECT" }"#, ""),
            (r#"{ name = "pool.acquire" } < { }"#, "SELECT"),
            (r#"{ name = "pool.acquire" } << { }"#, "GET /orders,SELECT"),
            (
                r#"{ status = error } ~ { kind = client }"#,
                "SELECT,cache.get",
            ),
            (r#"{ kind = server } !> { }"#, "GET /orders,pool.acquire"),
            (r#"{ name = "GET /orders" } !>> { }"#, "GET /orders"),
            (r#"{ name = "pool.acquire" } &< { }"#, "SELECT,pool.acquire"),
            (
                r#"{ name = "cache.get" } &~ { kind = consumer }"#,
                "cache.get,process",
            ),
            (
                r#"{ kind = server } &> { status = error }"#,
                "GET /orders,SELECT",
            ),
            (
                r#"{ kind = server } &>> { kind = internal }"#,
                "GET /orders,pool.acquire",
            ),
            (
                r#"{ status = error } && { name = "process" }"#,
                "SELECT,process",
            ),
            (r#"{ status = error } && { name = "missing" }"#, ""),
            (
                r#"{ status = error } || { name = "process" }"#,
                "SELECT,process",
            ),
            (
                r#"{ } | count() > 5"#,
                "GET /orders,SELECT,SELECT,pool.acquire,cache.get,process",
            ),
            (r#"{ } | count() > 6"#, ""),
            (
                r#"{ kind = client } | avg(duration) > 50ms"#,
                "SELECT,SELECT,cache.get",
            ),
            (
                r#"{ kind = client } | max(duration) = 120ms"#,
                "SELECT,SELECT,cache.get",
            ),
            (r#"{ kind = client } | sum(duration) > 200ms"#, ""),
            (
                r#"{ } | by(resource.service.name)"#,
                "GET /orders,SELECT,SELECT,pool.acquire,cache.get | process",
            ),
            (
                r#"{ } | by(resource.service.name) | count() = 1"#,
                "process",
            ),
            (r#"{ } | by(kind) | { status = error }"#, "SELECT"),
            (
                r#"{ } | by(kind) | coalesce()"#,
                "GET /orders,SELECT,SELECT,pool.acquire,cache.get,process",
            ),
            (
                r#"({ kind = client } | count() > 2) && { kind = consumer }"#,
                "SELECT,SELECT,cache.get,process",
            ),
        ],
    );
}

#[test]
fn relations_in_a_deep_trace() {
    const DEPTH: usize = 20_000;
    let mut spans: Vec<TestSpan> = (0..DEPTH)
        .map(|i| TestSpan {
            name: "n",
            service: "s",
            parent: i.checked_sub(1),
            start_ms: i as u64,
            dur_ms: 1,
            ..Default::default()
        })
        .collect();
    spans[0].name = "root";
    spans[DEPTH - 1].name = "leaf";
    spans[DEPTH - 2].name = "near";
    let spans = trace(&spans);
    check_names(
        &spans,
        &[
            (r#"{} &<< { name = "near" }"#, "near,leaf"),
            (r#"{ name = "root" } >> { name = "leaf" }"#, "leaf"),
            (r#"{ name = "leaf" } << { name = "root" }"#, "root"),
            (r#"{ } >> { name = "leaf" }"#, "leaf"),
        ],
    );
}

#[test]
fn a_ring_of_parents_is_cut() {
    let span = |name, parent| TestSpan {
        name,
        service: "s",
        parent,
        ..Default::default()
    };
    let spans = trace(&[span("a", Some(1)), span("b", Some(0))]);
    let got = select(&spans, "{ } >> { }");
    assert!(
        got == "a" || got == "b",
        "a cycle must be cut once, got {got:?}"
    );
}

#[test]
fn numbers_at_the_edge_and_scalar_precedence() {
    let spans = trace(&[
        TestSpan {
            name: "a",
            attrs: vec![integer("123code", i64::MIN)],
            ..Default::default()
        },
        TestSpan {
            name: "b",
            parent: Some(0),
            start_ms: 1,
            ..Default::default()
        },
    ]);
    check_names(
        &spans,
        &[
            ("{ .123code = -9223372036854775808 }", "a"),
            ("{} | count() + 2 * 3 = 8", "a,b"),
            ("{} | (count() + 2) * 3 = 12", "a,b"),
            ("{} | count() + 2 * 3 = 12", ""),
        ],
    );
}

#[test]
fn a_span_keeps_the_event_and_link_it_was_selected_for() {
    let event = |name: &str| Event {
        name: name.into(),
        ..Default::default()
    };
    let link = |id: &str| Link {
        attributes: vec![text("id", id)],
        ..Default::default()
    };
    let spans = trace(&[
        TestSpan {
            name: "root",
            events: vec![event("a"), event("b")],
            links: vec![link("x"), link("y")],
            ..Default::default()
        },
        TestSpan {
            name: "child",
            parent: Some(0),
            events: vec![event("b")],
            links: vec![link("y")],
            ..Default::default()
        },
    ]);
    check_names(
        &spans,
        &[
            (
                r#"{event:name="a"} &> {event:name="b"} | by(event:name)"#,
                "root | child",
            ),
            (
                r#"{link.id="x"} &> {link.id="y"} | by(link.id)"#,
                "root | child",
            ),
            (
                r#"({event:name="b"} | count() > 2) || {name="root"} | by(event:name)"#,
                "root",
            ),
            (r#"{event:name=~".*"} | by(event:name)"#, "root | child"),
            (r#"{event:name="a"} || {event:name="b"}"#, "root,child"),
            (
                r#"{event:name="a"} && {link.id="x"} | by(event:name) | by(link.id)"#,
                "root",
            ),
            (
                r#"{event:name="a"} | {link.id="y"} | by(event:name)"#,
                "root",
            ),
        ],
    );
}

#[test]
fn the_first_service_name_counts() {
    let spans = trace(&[TestSpan {
        name: "root",
        service: "api",
        resource: vec![text("service.name", "worker")],
        ..Default::default()
    }]);
    assert_eq!(
        select(
            &spans,
            r#"{resource.service.name="api" && rootServiceName="api"}"#
        ),
        "root",
        "duplicate service name"
    );
}

#[test]
fn and_binds_no_tighter_than_or() {
    let spans = trace(&[TestSpan {
        name: "a",
        ..Default::default()
    }]);
    check_names(
        &spans,
        &[
            (r#"{ name = "a" || span.b = 1 && span.c = 1 }"#, ""),
            (r#"{ name = "a" || (span.b = 1 && span.c = 1) }"#, "a"),
            (r#"{ name = "a" } || { span.b = 1 } && { span.c = 1 }"#, ""),
            (
                r#"{ name = "a" } || ({ span.b = 1 } && { span.c = 1 })"#,
                "a",
            ),
        ],
    );
}

#[test]
fn no_item_of_an_empty_array_is_equal() {
    let spans = trace(&[
        TestSpan {
            name: "empty",
            attrs: vec![texts("tags", &[])],
            ..Default::default()
        },
        TestSpan {
            name: "missing",
            parent: Some(0),
            ..Default::default()
        },
    ]);
    check_names(
        &spans,
        &[
            (r#"{ span.tags != "a" }"#, "empty"),
            (r#"{ span.tags !~ "a" }"#, "empty"),
        ],
    );
}

#[test]
fn an_average_of_large_numbers_is_finite() {
    let span = |name, parent| TestSpan {
        name,
        parent,
        attrs: vec![attribute("v", Value::DoubleValue(1e308))],
        ..Default::default()
    };
    let spans = trace(&[span("a", None), span("b", Some(0))]);
    assert_eq!(
        select(&spans, "{} | avg(span.v) = 1e308"),
        "a,b",
        "average of two equal finite values"
    );
}

#[test]
fn sums_of_integers_are_exact() {
    let spans = trace(&[
        TestSpan {
            name: "a",
            attrs: vec![
                integer("offset", 9007199254740993),
                integer("over", i64::MAX),
                integer("mixed", 1),
                integer("n", 1),
            ],
            ..Default::default()
        },
        TestSpan {
            name: "b",
            parent: Some(0),
            attrs: vec![
                integer("over", 1),
                attribute("mixed", Value::DoubleValue(0.5)),
                integer("n", 2),
            ],
            ..Default::default()
        },
    ]);
    check_names(
        &spans,
        &[
            ("{} | sum(span.offset) = 9007199254740993", "a,b"),
            ("{} | sum(span.offset) = 9007199254740992", ""),
            ("{} | sum(span.over) != 0", ""),
            ("{} | sum(span.mixed) = 1.5", "a,b"),
            ("{} | avg(span.n) = 1.5", "a,b"),
        ],
    );
}
