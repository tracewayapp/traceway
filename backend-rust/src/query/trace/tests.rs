use super::*;
use opentelemetry_proto::tonic::common::v1::ArrayValue;
use opentelemetry_proto::tonic::resource::v1::Resource;
use pb::span::{Event, Link, SpanKind};
use prost::Message;

const BASE_NS: u64 = 1_700_000_000_000_000_000;
const STATUS_ERROR: i32 = pb::status::StatusCode::Error as i32;

fn any(value: Field) -> Option<AnyValue> {
    Some(AnyValue { value: Some(value) })
}

fn kv(k: &str, value: Field) -> KeyValue {
    KeyValue {
        key: k.into(),
        value: any(value),
        ..KeyValue::default()
    }
}

fn str(k: &str, v: &str) -> KeyValue {
    kv(k, Field::StringValue(v.into()))
}

fn num(k: &str, v: i64) -> KeyValue {
    kv(k, Field::IntValue(v))
}

fn double(k: &str, v: f64) -> KeyValue {
    kv(k, Field::DoubleValue(v))
}

fn array(k: &str, values: &[&str]) -> KeyValue {
    let values = values
        .iter()
        .map(|v| AnyValue {
            value: Some(Field::StringValue(v.to_string())),
        })
        .collect();
    kv(k, Field::ArrayValue(ArrayValue { values }))
}

/// A span of a test trace; `parent` is the index of its parent in the trace,
/// -1 for the root. As in Go, a span that names none points at span 0.
#[derive(Clone, Default)]
struct TestSpan {
    name: &'static str,
    service: &'static str,
    parent: i64,
    start_ms: u64,
    dur_ms: u64,
    status: i32,
    kind: i32,
    attrs: Vec<KeyValue>,
    events: Vec<Event>,
    links: Vec<Link>,
    resource: Vec<KeyValue>,
}

fn span_id(trace: usize, i: usize) -> Vec<u8> {
    hex::decode(format!("{:08x}{:08x}", trace + 1, i + 1)).unwrap()
}

fn trace_id(trace: usize) -> Vec<u8> {
    hex::decode(format!("{:032x}", trace + 1)).unwrap()
}

fn build_otlp(trace: usize, base_ns: u64, spans: &[TestSpan]) -> Vec<pb::ResourceSpans> {
    spans
        .iter()
        .enumerate()
        .map(|(i, s)| {
            let span = pb::Span {
                trace_id: trace_id(trace),
                span_id: span_id(trace, i),
                name: s.name.into(),
                kind: s.kind,
                start_time_unix_nano: base_ns + s.start_ms * 1_000_000,
                end_time_unix_nano: base_ns + (s.start_ms + s.dur_ms) * 1_000_000,
                attributes: s.attrs.clone(),
                events: s.events.clone(),
                links: s.links.clone(),
                status: (s.status != 0).then(|| pb::Status {
                    code: s.status,
                    ..pb::Status::default()
                }),
                parent_span_id: if s.parent >= 0 {
                    span_id(trace, s.parent as usize)
                } else {
                    Vec::new()
                },
                ..pb::Span::default()
            };
            let mut resource = vec![str("service.name", s.service)];
            resource.extend(s.resource.iter().cloned());
            pb::ResourceSpans {
                resource: Some(Resource {
                    attributes: resource,
                    ..Resource::default()
                }),
                scope_spans: vec![pb::ScopeSpans {
                    scope: Some(InstrumentationScope {
                        name: "test".into(),
                        ..InstrumentationScope::default()
                    }),
                    spans: vec![span],
                    ..pb::ScopeSpans::default()
                }],
                ..pb::ResourceSpans::default()
            }
        })
        .collect()
}

/// Builds a Trace as the engine would from stored rows.
fn memory_trace(trace: usize, spans: &[TestSpan]) -> Trace {
    let mut b = TraceBuilder::new(hex::encode(trace_id(trace)));
    for rs in build_otlp(trace, BASE_NS, spans) {
        let s = &rs.scope_spans[0].spans[0];
        b.add(SpanRow {
            trace_id: b.id.clone(),
            span_id: hex::encode(&s.span_id),
            parent_span_id: hex::encode(&s.parent_span_id),
            payload: rs.encode_to_vec(),
            ..SpanRow::default()
        });
    }
    b.build(&Ctx::background(), &HashMap::new()).unwrap()
}

fn describe_predicate(p: &Predicate) -> String {
    if let Some(leaf) = &p.leaf {
        return format!("{}{}{}", leaf.field.as_str(), leaf.op, leaf.value);
    }
    if p.and.is_empty() && p.or.is_empty() {
        return "true".into();
    }
    let (name, parts) = if p.or.is_empty() {
        ("and", &p.and)
    } else {
        ("or", &p.or)
    };
    let out: Vec<String> = parts.iter().map(describe_predicate).collect();
    format!("{name}({})", out.join(","))
}

fn request_trace() -> Trace {
    let client = SpanKind::Client as i32;
    memory_trace(
        0,
        &[
            TestSpan {
                name: "GET /orders",
                service: "api",
                parent: -1,
                dur_ms: 300,
                kind: SpanKind::Server as i32,
                attrs: vec![str("http.route", "/orders")],
                resource: vec![str("env", "prod")],
                ..TestSpan::default()
            },
            TestSpan {
                name: "SELECT",
                service: "api",
                parent: 0,
                start_ms: 10,
                dur_ms: 30,
                kind: client,
                attrs: vec![str("db.system", "postgresql")],
                ..TestSpan::default()
            },
            TestSpan {
                name: "SELECT",
                service: "api",
                parent: 0,
                start_ms: 50,
                dur_ms: 120,
                kind: client,
                status: STATUS_ERROR,
                attrs: vec![str("db.system", "postgresql")],
                events: vec![Event {
                    name: "exception".into(),
                    time_unix_nano: BASE_NS + 100_000_000,
                    attributes: vec![str("exception.message", "deadlock detected")],
                    ..Event::default()
                }],
                ..TestSpan::default()
            },
            TestSpan {
                name: "pool.acquire",
                service: "api",
                parent: 2,
                start_ms: 51,
                dur_ms: 5,
                kind: SpanKind::Internal as i32,
                ..TestSpan::default()
            },
            TestSpan {
                name: "cache.get",
                service: "api",
                parent: 0,
                start_ms: 200,
                dur_ms: 2,
                kind: client,
                attrs: vec![num("http.status_code", 200)],
                ..TestSpan::default()
            },
            TestSpan {
                name: "process",
                service: "worker",
                parent: 0,
                start_ms: 250,
                dur_ms: 40,
                kind: SpanKind::Consumer as i32,
                attrs: vec![num("http.status_code", 500), array("tags", &["a", "b"])],
                ..TestSpan::default()
            },
        ],
    )
}

fn match_names(tr: &Trace, query: &str) -> String {
    let q = parse(query).unwrap_or_else(|e| panic!("{query}: {e}"));
    q.pipeline
        .eval(&Ctx::background(), tr, vec![Selected::all(tr)])
        .iter()
        .map(|set| {
            let names: Vec<&str> = set
                .spans
                .iter()
                .map(|b| tr.spans[b.span].s.name.as_str())
                .collect();
            names.join(",")
        })
        .collect::<Vec<_>>()
        .join(" | ")
}

fn check_names(tr: &Trace, cases: &[(&str, &str)]) {
    for (query, want) in cases {
        assert_eq!(match_names(tr, query), *want, "{query}");
    }
}

fn label(key: &str, value: Value) -> Label {
    Label {
        key: key.into(),
        value,
    }
}

fn named(name: &'static str, parent: i64) -> TestSpan {
    TestSpan {
        name,
        parent,
        ..TestSpan::default()
    }
}

// syntax_test.go

#[test]
fn parse_accepts() {
    for query in [
        r#"{}"#,
        r#"{ }"#,
        r#"{ .http.method = "GET" }"#,
        r#"{ span.http.status_code >= 500 && resource.service.name = "api" }"#,
        r#"{ resource.service.name =~ "api|web" || name != "health" }"#,
        r#"{ status = error && kind = server }"#,
        r#"{ duration > 1.5s && duration < 1h30m }"#,
        r#"{ span:duration > 100ms && span:status = ok && trace:rootService = "api" }"#,
        r#"{ event.exception.message =~ ".*timeout.*" }"#,
        r#"{ event:name = "exception" && link:traceID != nil }"#,
        r#"{ span."attribute with spaces" = 1 }"#,
        r#"{ .foo = nil } && { .bar != nil }"#,
        r#"{ name = "a" } > { name = "b" }"#,
        r#"{ name = "a" } >> { name = "b" } !~ { name = "c" }"#,
        r#"({ name = "a" } && { name = "b" }) || { name = "c" }"#,
        r#"{ } | count() > 2"#,
        r#"{ } | avg(duration) > 1s | { status = error }"#,
        r#"{ } | by(resource.service.name) | count() > 1"#,
        r#"{ } | select(span.http.url, resource.k8s.pod.name)"#,
        r#"{ } | coalesce()"#,
        r#"({ } | count() > 1) && { status = error }"#,
        r#"{ .a + 1 > 2 * 3 && -.b < 4 ^ 2 }"#,
        r#"{ !(.a = 1) }"#,
        r#"{ } | rate()"#,
        r#"{ status = error } | rate() by (resource.service.name, name)"#,
        r#"{ } | quantile_over_time(duration, .5, .9, .99) by (resource.service.name)"#,
        r#"{ } | histogram_over_time(duration)"#,
        r#"{ } | avg_over_time(span.http.response.size) by (name) | topk(5)"#,
        r#"{ } | count_over_time() with (sample=true)"#,
        r#"{ } | compare({ status = error })"#,
        r#"{ } | compare({ status = error }, 5, 1700000000000000000, 1700000060000000000)"#,
        r#"{ nestedSetLeft > 1 && nestedSetParent = -1 }"#,
        r#"{ .a = 1 } with(exemplars=false)"#,
    ] {
        if let Err(e) = parse(query) {
            panic!("{query}: {e}");
        }
    }
}

#[test]
fn parse_rejects() {
    for (query, want) in [
        (r#""#, "empty"),
        (r#"count() > 2"#, "starts with a spanset filter"),
        (r#"{ .a = }"#, "expected a value"),
        (r#"{ .a = 1"#, r#"expected "}""#),
        (r#"{ foo = 1 }"#, "unknown identifier"),
        (r#"{ span:bogus = 1 }"#, "unknown intrinsic"),
        (r#"{ .a =~ 1 }"#, "string regular expression"),
        (r#"{ .a =~ "(" }"#, "invalid regular expression"),
        (
            r#"{ } | quantile_over_time(duration)"#,
            "at least one quantile",
        ),
        (
            r#"{ } | quantile_over_time(duration, 2)"#,
            "between 0 and 1",
        ),
        (r#"{ } | rate() | topk(0)"#, "positive whole number"),
        (r#"{ .a = "unterminated }"#, "unterminated"),
        (r#"{ .a = 1 } $"#, "unexpected character"),
        (r#"{ parent.span.a = 1 }"#, "not supported"),
        (r#"{ } | compare({ status = error }) | topk(2)"#, "compare"),
        (r#"{ } | compare({ status = error }, 2000)"#, "1 and 1000"),
    ] {
        match parse(query) {
            Ok(_) => panic!("{query:?}: expected an error containing {want:?}"),
            Err(e) => assert!(
                e.to_string().contains(want),
                "{query:?}: error {e}, want {want:?}"
            ),
        }
    }
}

#[test]
fn parse_limits_length() {
    let long = format!("{{ .a = \"{}\" }}", "x".repeat(MAX_QUERY_LENGTH));
    assert!(parse(&long).is_err(), "an oversized query must be refused");
}

#[test]
fn precedence() {
    let q = parse("{ .a = 1 || .b = 2 && .c = 3 }").unwrap();
    let Stage::Spanset(Spanset::Filter(f)) = &q.pipeline.stages[0] else {
        panic!("not a spanset filter");
    };
    let Some(Expr::Binary(top)) = &f.cond else {
        panic!("not a binary condition");
    };
    let left_op = match &top.l {
        Expr::Binary(l) => l.op.as_str(),
        _ => "",
    };
    assert!(
        top.op == "&&" && left_op == "||",
        "&& and || must associate left to right: top {}, left {left_op}",
        top.op
    );

    let q = parse(r#"{ name = "a" } || { name = "b" } > { name = "c" }"#).unwrap();
    let Stage::Spanset(Spanset::Op { op, r, .. }) = &q.pipeline.stages[0] else {
        panic!("not a spanset operation");
    };
    let right_op = match r.as_ref() {
        Spanset::Op { op, .. } => op.as_str(),
        _ => "",
    };
    assert!(
        op == "||" && right_op == ">",
        "a structural operator must bind tighter than ||: top {op}, right {right_op}"
    );
}

#[test]
fn predicate_pushdown() {
    for (query, want) in [
        (
            r#"{ resource.service.name = "api" && span.http.status_code = 500 }"#,
            "and(service=api,attribute=500)",
        ),
        (r#"{ name = "a" || status = error }"#, "or(name=a,status=2)"),
        (r#"{ name = "a" || .x = 1 }"#, "true"),
        (r#"{ duration > 1s }"#, "duration>1000000000"),
        (r#"{ name = "a" } > { status = error }"#, "status=2"),
        (r#"{ name = "a" } && { }"#, "true"),
        (r#"{ name = "a" } !> { kind = client }"#, "kind=3"),
        (r#"{ .x = "y" && span.session.id = "S" }"#, "true"),
        (r#"{ !(name = "a") }"#, "true"),
        (r#"{ trace:id = "ABCDEF" }"#, "trace_id=abcdef"),
    ] {
        let q = parse(query).unwrap_or_else(|e| panic!("{query}: {e}"));
        assert_eq!(describe_predicate(&q.predicate()), want, "{query}");
    }
}

// eval_test.go

#[test]
fn evaluate() {
    let tr = request_trace();
    check_names(
        &tr,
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
fn compare_arrays_and_types() {
    let arr = Value::array(vec![Value::int(1), Value::int(5)]);
    for (op, l, r, want) in [
        ("=", arr.clone(), Value::int(5), true),
        ("!=", arr.clone(), Value::int(5), false),
        (">", arr.clone(), Value::int(4), true),
        ("<", arr.clone(), Value::int(1), false),
        ("=", Value::int(3), Value::float(3.0), true),
        ("=", Value::string("3"), Value::int(3), false),
        ("!=", Value::string("3"), Value::int(3), false),
        ("=", Value::bool(true), Value::bool(true), true),
        ("<", Value::bool(false), Value::bool(true), false),
        (
            "=",
            Value::duration(1_000_000_000),
            Value::int(1_000_000_000),
            true,
        ),
        ("=", Value::default(), Value::default(), false),
    ] {
        assert_eq!(
            compare(op, &l, &r, None),
            want,
            "compare({op}, {l:?}, {r:?})"
        );
    }
}

#[test]
fn structural_on_deep_trace() {
    const DEPTH: usize = 20_000;
    let mut spans: Vec<TestSpan> = (0..DEPTH)
        .map(|i| TestSpan {
            name: "n",
            service: "s",
            parent: i as i64 - 1,
            start_ms: i as u64,
            dur_ms: 1,
            ..TestSpan::default()
        })
        .collect();
    spans[0].name = "root";
    spans[DEPTH - 1].name = "leaf";
    spans[DEPTH - 2].name = "near";
    let tr = memory_trace(1, &spans);
    check_names(
        &tr,
        &[
            (r#"{} &<< { name = "near" }"#, "near,leaf"),
            (r#"{ name = "root" } >> { name = "leaf" }"#, "leaf"),
            (r#"{ name = "leaf" } << { name = "root" }"#, "root"),
            (r#"{ } >> { name = "leaf" }"#, "leaf"),
        ],
    );
}

#[test]
fn parent_cycle_is_cut() {
    let span = |name, parent| TestSpan {
        name,
        service: "s",
        parent,
        ..TestSpan::default()
    };
    let tr = memory_trace(2, &[span("a", 1), span("b", 0)]);
    let got = match_names(&tr, "{ } >> { }");
    assert!(
        got == "a" || got == "b",
        "a cycle must be cut once, got {got:?}"
    );
}

#[test]
fn quantile_and_histogram() {
    assert_eq!(quantile(&mut [4.0, 1.0, 3.0, 2.0], 0.5), 2.5);
    assert_eq!(histogram_bucket(0.3), 0.5);
    assert_eq!(histogram_bucket(1.0), 1.0);
}

#[test]
fn traceql_values() {
    for (a, b) in [
        (
            Value::int(9007199254740993),
            Value::float(9007199254740992.0),
        ),
        (Value::float(9223372036854775808.0), Value::int(i64::MAX)),
        (Value::int(-3), Value::float(-3.5)),
    ] {
        assert!(
            !compare("=", &a, &b, None) && compare(">", &a, &b, None) && compare("<", &b, &a, None),
            "ordering {a:?} > {b:?}"
        );
    }
    let arr = |v: Value| Value::array(vec![v]);
    assert!(
        !compare("!=", &arr(Value::int(1)), &Value::default(), None),
        "missing operand matched"
    );
    let mut keys = HashSet::new();
    for v in [
        Value::float(f64::NAN),
        Value::float(f64::INFINITY),
        Value::int(1),
        Value::string("NaN"),
        Value::float(1.0),
    ] {
        let a = arr(v);
        assert!(
            !keys.contains(&a.key()) && !a.text().is_empty(),
            "array {a:?}: {:?}",
            a.key()
        );
        keys.insert(a.key());
    }
    let group = |a: &str, b: &str| {
        labels_key(&[
            label("span.a", Value::string(a)),
            label("span.b", Value::string(b)),
        ])
    };
    assert_ne!(
        group("a", "u,\"span.b\"=bv"),
        group("a,\"span.b\"=bu", "v"),
        "label boundary collision"
    );
    let mut display = HashSet::new();
    for v in [
        Value::int(1),
        Value::float(1.0),
        Value::string("1"),
        Value::string("#int:1"),
        Value::default(),
        Value::string(""),
    ] {
        let series = Series {
            labels: vec![label("span.a", v)],
            ..Series::default()
        };
        let key: Vec<String> = series
            .prom_labels()
            .iter()
            .map(|(name, value)| format!("{name}={}", go_quote(value)))
            .collect();
        let key = format!("{{{}}}", key.join(", "));
        assert!(!display.contains(&key), "duplicate widget key {key}");
        display.insert(key);
    }
}

#[test]
fn traceql_grammar_edges() {
    let tr = memory_trace(
        1,
        &[
            TestSpan {
                name: "a",
                parent: -1,
                attrs: vec![num("123code", i64::MIN)],
                ..TestSpan::default()
            },
            TestSpan {
                name: "b",
                parent: 0,
                start_ms: 1,
                ..TestSpan::default()
            },
        ],
    );
    check_names(
        &tr,
        &[
            ("{ .123code = -9223372036854775808 }", "a"),
            ("{} | count() + 2 * 3 = 8", "a,b"),
            ("{} | (count() + 2) * 3 = 12", "a,b"),
            ("{} | count() + 2 * 3 = 12", ""),
        ],
    );
    for q in [
        "{ .v = 9223372036854775808 }",
        "{ .v = -9223372036854775809 }",
        "{} | compare({},2,0)",
        "{} | compare({},2,8,7)",
        "{} | rate() by (link:spanID)",
        "{} | rate() by (event:name)",
        "{} | max_over_time(event.n)",
        "by(name) | rate()",
    ] {
        assert!(parse(q).is_err(), "accepted {q}");
    }
    if let Err(e) = parse("{} | compare({},2,0,9)") {
        panic!("{e}");
    }
    match parse("{name = \"v\" \"100%s\"}") {
        Ok(_) => panic!("diagnostic: no error"),
        Err(e) => assert!(!e.to_string().contains("%!"), "diagnostic: {e}"),
    }
}

#[test]
fn compare_overflow_totals() {
    let q = parse("{} | compare({}, 1)").unwrap();
    let m = q.metrics.as_ref().unwrap();
    let mut store = MetricStore::new(1, 1);
    let mut c = Comparison::new(m).unwrap();
    let mut tr = request_trace();
    let root = tr.root.unwrap();
    let ctx = Ctx::background();
    for i in 0..=MAX_COMPARE_VALUES {
        tr.spans[root].s.name = i.to_string();
        let span = Bound {
            span: root,
            ..Bound::default()
        };
        if let Err(e) = c.observe(&ctx, m, &mut store, &tr, span, 0) {
            panic!("{e}");
        }
    }
    let key = labels_key(&[
        label(COMPARE_TYPE_LABEL, Value::string("selection_total")),
        label("span:name", Value::default()),
    ]);
    let series = c.series(m, &store);
    assert_eq!(series[&key].cells[&0].count, MAX_COMPARE_VALUES as i64 + 1);
}

#[test]
fn ranked_samples() {
    let series = |a: f64, b: f64| Series {
        samples: vec![
            Sample {
                t: DateTime::from_timestamp_nanos(10),
                v: a,
            },
            Sample {
                t: DateTime::from_timestamp_nanos(20),
                v: b,
            },
        ],
        ..Series::default()
    };
    for (op, want) in [("topk", 2.0), ("bottomk", 1.0)] {
        let stage = SecondStage {
            func: op.into(),
            n: 1,
        };
        let out = apply_second_stage(
            &Ctx::background(),
            &stage,
            vec![series(1.0, 2.0), series(2.0, 1.0)],
        );
        assert_eq!(out.len(), 2, "{out:?}");
        for s in &out {
            assert!(
                s.samples.len() == 1 && s.samples[0].v == want,
                "{op} retained {:?}, want one sample with value {want}",
                s.samples
            );
        }
    }
}

#[test]
fn compare_independent_attribute_rankings() {
    let q = parse("{} | compare({}, 1)").unwrap();
    let m = q.metrics.as_ref().unwrap();
    let mut store = MetricStore::new(1, 1);
    let mut c = Comparison::new(m).unwrap();
    let mut tr = request_trace();
    let root = tr.root.unwrap();
    let ctx = Ctx::background();
    let second = format!("a\0{}", Value::string("x").key());
    for v in ["rare", "common", "common"] {
        tr.spans[root].s.attributes = vec![
            str("a", &format!("x\0{}", Value::string("rare").key())),
            str(&second, v),
        ];
        let span = Bound {
            span: root,
            ..Bound::default()
        };
        if let Err(e) = c.observe(&ctx, m, &mut store, &tr, span, 0) {
            panic!("{e}");
        }
    }
    let key = labels_key(&[
        label(COMPARE_TYPE_LABEL, Value::string("selection")),
        label(&format!("span.{second}"), Value::string("rare")),
    ]);
    assert!(
        !c.series(m, &store).contains_key(&key),
        "an unrelated attribute let a low-ranked value through"
    );
}

#[test]
fn nested_array_text() {
    let value = Value::array(vec![
        Value::string("a"),
        Value::default(),
        Value::float(f64::INFINITY),
    ]);
    let value = Value::array(vec![value, Value::int(2)]);
    assert_eq!(value.text(), r#"[["a",null,"+Inf"],2]"#);
}

#[test]
fn signed_filters_require_unambiguous_strings() {
    let bytes = kv("tenant", Field::BytesValue(b"abc".to_vec()));
    let tr = memory_trace(
        0,
        &[
            TestSpan {
                name: "bytes",
                service: "api",
                attrs: vec![bytes],
                ..TestSpan::default()
            },
            TestSpan {
                name: "conflict",
                service: "api",
                resource: vec![str("service.name", "worker")],
                ..TestSpan::default()
            },
            TestSpan {
                name: "valid",
                service: "api",
                attrs: vec![str("tenant", "YWJj")],
                ..TestSpan::default()
            },
        ],
    );
    let server = HashMap::from([("server_name".to_string(), "api".to_string())]);
    let mut filters = server.clone();
    filters.insert("tenant".into(), "YWJj".into());
    assert_eq!(tr.spans.len(), 3);
    for s in &tr.spans {
        assert!(
            s.in_scope(&filters) == (s.s.name == "valid")
                && s.in_scope(&server) == (s.s.name != "conflict"),
            "filter mismatch on {}",
            s.s.name
        );
    }
}

#[test]
fn filter_bindings_follow_retained_spans() {
    let event = |name: &str| Event {
        name: name.into(),
        ..Event::default()
    };
    let link = |id: &str| Link {
        attributes: vec![str("id", id)],
        ..Link::default()
    };
    let tr = memory_trace(
        0,
        &[
            TestSpan {
                name: "root",
                parent: -1,
                events: vec![event("a"), event("b")],
                links: vec![link("x"), link("y")],
                ..TestSpan::default()
            },
            TestSpan {
                name: "child",
                parent: 0,
                events: vec![event("b")],
                links: vec![link("y")],
                ..TestSpan::default()
            },
        ],
    );
    check_names(
        &tr,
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
fn duplicate_resource_service_uses_ingested_name() {
    let tr = memory_trace(
        0,
        &[TestSpan {
            name: "root",
            parent: -1,
            service: "api",
            resource: vec![str("service.name", "worker")],
            ..TestSpan::default()
        }],
    );
    assert_eq!(
        match_names(
            &tr,
            r#"{resource.service.name="api" && rootServiceName="api"}"#
        ),
        "root",
        "duplicate service name"
    );
}

#[test]
fn boolean_operator_precedence() {
    let tr = memory_trace(0, &[named("a", -1)]);
    check_names(
        &tr,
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
fn empty_array_negation() {
    let tr = memory_trace(
        0,
        &[
            TestSpan {
                name: "empty",
                parent: -1,
                attrs: vec![array("tags", &[])],
                ..TestSpan::default()
            },
            named("missing", 0),
        ],
    );
    check_names(
        &tr,
        &[
            (r#"{ span.tags != "a" }"#, "empty"),
            (r#"{ span.tags !~ "a" }"#, "empty"),
        ],
    );
}

#[test]
fn scalar_average_does_not_overflow() {
    let span = |name, parent| TestSpan {
        name,
        parent,
        attrs: vec![double("v", 1e308)],
        ..TestSpan::default()
    };
    let tr = memory_trace(0, &[span("a", -1), span("b", 0)]);
    assert_eq!(
        match_names(&tr, "{} | avg(span.v) = 1e308"),
        "a,b",
        "average of two equal finite values"
    );
}

#[test]
fn scalar_sums() {
    let tr = memory_trace(
        0,
        &[
            TestSpan {
                name: "a",
                parent: -1,
                attrs: vec![
                    num("offset", 9007199254740993),
                    num("over", i64::MAX),
                    num("mixed", 1),
                    num("n", 1),
                ],
                ..TestSpan::default()
            },
            TestSpan {
                name: "b",
                parent: 0,
                attrs: vec![num("over", 1), double("mixed", 0.5), num("n", 2)],
                ..TestSpan::default()
            },
        ],
    );
    check_names(
        &tr,
        &[
            ("{} | sum(span.offset) = 9007199254740993", "a,b"),
            ("{} | sum(span.offset) = 9007199254740992", ""),
            ("{} | sum(span.over) != 0", ""),
            ("{} | sum(span.mixed) = 1.5", "a,b"),
            ("{} | avg(span.n) = 1.5", "a,b"),
        ],
    );
}

#[test]
fn traceql_durations() {
    const HOUR: i64 = 3_600_000_000_000;
    for (literal, want) in [
        ("1d", 24 * HOUR),
        ("1w", 7 * 24 * HOUR),
        ("1y", 365 * 24 * HOUR),
        ("1w1d1h30m", 193 * HOUR + HOUR / 2),
        ("1h30m", HOUR + HOUR / 2),
        ("1.5s", 1_500_000_000),
    ] {
        match lex_number(literal) {
            Ok((tok, n)) => assert!(
                n == literal.len() && tok.kind == Tok::Duration && tok.i == want,
                "{literal}: got {tok:?}"
            ),
            Err(e) => panic!("{literal}: {e}"),
        }
    }
}

// compare_test.go

fn compare_fixture() -> (Query, MetricStore, Trace, usize) {
    let q = parse("{} | compare({})").unwrap();
    let tr = request_trace();
    let root = tr.root.unwrap();
    (q, MetricStore::new(1, 1), tr, root)
}

#[test]
fn compare_counts_each_attribute_once_per_span() {
    let (q, mut store, mut tr, root) = compare_fixture();
    let m = q.metrics.as_ref().unwrap();
    let mut c = Comparison::new(m).unwrap();
    tr.spans[root].s.attributes = vec![str("key", "obsolete"), str("key", "one")];
    let span = Bound {
        span: root,
        ..Bound::default()
    };
    if let Err(e) = c.observe(&Ctx::background(), m, &mut store, &tr, span, 0) {
        panic!("{e}");
    }
    let series = c.series(m, &store);
    for (side, value) in [
        ("selection", Value::string("one")),
        ("selection_total", Value::default()),
    ] {
        let key = labels_key(&[
            label(COMPARE_TYPE_LABEL, Value::string(side)),
            label("span.key", value),
        ]);
        let got = series.get(&key).map(|s| s.cells[&0].count);
        assert_eq!(got, Some(1), "{side}: got {got:?}");
    }
}

#[test]
fn compare_cancellation() {
    let (q, mut store, tr, root) = compare_fixture();
    let m = q.metrics.as_ref().unwrap();
    let mut c = Comparison::new(m).unwrap();
    let ctx = Ctx::background().with_cancel(Arc::new(AtomicBool::new(true)));
    let span = Bound {
        span: root,
        ..Bound::default()
    };
    let err = c.observe(&ctx, m, &mut store, &tr, span, 0);
    assert!(
        matches!(&err, Err(e) if e.kind == ErrorType::Canceled) && store.series.is_empty(),
        "error {err:?}, series {}",
        store.series.len()
    );
}

#[test]
fn compare_counts_arrays_in_totals_only() {
    let (q, mut store, mut tr, root) = compare_fixture();
    let m = q.metrics.as_ref().unwrap();
    let mut c = Comparison::new(m).unwrap();
    let tags = array("tags", &[]);
    tr.spans[root].s.attributes = vec![
        tags.clone(),
        tags,
        KeyValue {
            key: "missing".into(),
            ..KeyValue::default()
        },
    ];
    let span = Bound {
        span: root,
        ..Bound::default()
    };
    if let Err(e) = c.observe(&Ctx::background(), m, &mut store, &tr, span, 0) {
        panic!("{e}");
    }
    let series = c.series(m, &store);
    let total = labels_key(&[
        label(COMPARE_TYPE_LABEL, Value::string("selection_total")),
        label("span.tags", Value::default()),
    ]);
    let got = series.get(&total).map(|s| s.cells[&0].count);
    assert_eq!(got, Some(1), "array total: {got:?}");
    for (key, s) in &series {
        assert!(
            !(s.labels[1].key == "span.missing"
                || s.labels[1].key == "span.tags" && **key != total),
            "unexpected series {:?}",
            s.labels
        );
    }
}

// metrics_test.go

#[test]
fn histogram_bucket_power_of_two_boundaries() {
    for bound in [f64::from_bits(1), 1.0 / 1024.0, 1024.0, (1u64 << 50) as f64] {
        assert_eq!(histogram_bucket(bound), bound, "bucket({bound:e})");
        let above = f64::from_bits(bound.to_bits() + 1);
        assert_eq!(
            histogram_bucket(above),
            2.0 * bound,
            "bucket above {bound:e}"
        );
    }
}

// engine_sqlite_test.go: TestMetricBudgetsAndMissingBuckets, over memory traces.

#[test]
fn metric_budgets() {
    let start = DateTime::from_timestamp_nanos(BASE_NS as i64);
    let traces: Vec<Trace> = ["a", "b", "c"]
        .iter()
        .enumerate()
        .map(|(i, name)| {
            memory_trace(
                i,
                &[TestSpan {
                    status: if i == 0 { 2 } else { 0 },
                    dur_ms: 10 + i as u64,
                    ..named(name, -1)
                }],
            )
        })
        .collect();
    let ctx = Ctx::background();
    for (points, series) in [(3, 100), (1000, 1)] {
        for text in [
            "{} | count_over_time() by (name)",
            "{} | quantile_over_time(duration,.5,.9)",
            "{} | compare({status=error})",
        ] {
            let q = parse(text).unwrap();
            let mut m = Metrics::new(MetricsRequest {
                project_id: uuid::Uuid::nil(),
                query: &q,
                start,
                end: start + TimeDelta::minutes(1),
                step: TimeDelta::minutes(1),
            })
            .unwrap()
            .with_limits(points, series);
            let result = traces
                .iter()
                .try_for_each(|t| m.observe_trace(&ctx, t))
                .and_then(|()| m.finish(&ctx).map(|_| ()));
            assert_eq!(
                result.map_err(|e| e.kind),
                Err(ErrorType::Execution),
                "{text} with limits {points}, {series}"
            );
        }
    }
}

// engine_sqlite_test.go: TestTraceReadRange.

#[test]
fn trace_read_range() {
    let t0 = DateTime::from_timestamp(1_767_268_800, 0).unwrap();
    let ns = TimeDelta::nanoseconds(1);
    let min = DateTime::from_timestamp_nanos(i64::MIN);
    let max = DateTime::from_timestamp_nanos(i64::MAX);
    for (start, end) in [
        (t0, t0 + MAX_RANGE + ns),
        (t0, t0 - ns),
        (min + MAX_RANGE, min + MAX_RANGE + TimeDelta::seconds(1)),
        (max - TimeDelta::seconds(1), max),
    ] {
        assert_eq!(
            validate_range(start, end).map_err(|e| e.kind),
            Err(ErrorType::BadData),
            "{start} {end}"
        );
    }
    assert!(validate_range(t0, t0 + MAX_RANGE).is_ok());
}
