use super::parse;
use crate::query::trace::ast::{Expr, Filter, Pipeline, Relation, Spanset, Stage};

fn refusal(query: &str) -> String {
    match parse(query) {
        Ok(_) => panic!("{query} was read"),
        Err(e) => {
            assert_eq!(e.status(), 400, "{query}");
            e.message().to_owned()
        }
    }
}

#[test]
fn what_is_read() {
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
        r#"{} | compare({}, 2, 0, 9)"#,
    ] {
        if let Err(e) = parse(query) {
            panic!("{query}: {}", e.message());
        }
    }
}

#[test]
fn what_is_refused() {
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
        (r#"{} | compare({}, 2, 0)"#, "a start and a later end"),
        (r#"{} | compare({}, 2, 8, 7)"#, "a start and a later end"),
        (r#"{ .v = 9223372036854775808 }"#, "out of range"),
        (r#"{ .v = -9223372036854775809 }"#, "out of range"),
        (r#"{ .v = --9223372036854775808 }"#, "out of range"),
        (
            r#"{} | rate() by (link:spanID)"#,
            "several events and links",
        ),
        (r#"{} | rate() by (event:name)"#, "several events and links"),
        (r#"{} | rate() by (name, name)"#, "duplicate"),
        (r#"{} | max_over_time(event.n)"#, "several events and links"),
        (r#"by(name) | rate()"#, "starts with a spanset filter"),
        (
            r#"{ name = "v" "100%s" }"#,
            r#"expected "}", found "\"100%s\"""#,
        ),
        (r#"{ .a = 1 "#, "found the end of the query"),
    ] {
        let reason = refusal(query);
        assert!(reason.contains(want), "{query}: {reason}");
    }
    let long = format!("{{ .a = \"{}\" }}", "x".repeat(16 << 10));
    assert!(refusal(&long).contains("bytes long"));
}

fn first_stage(query: &str) -> Spanset {
    let Pipeline { mut stages } = parse(query).unwrap().pipeline;
    match stages.remove(0) {
        Stage::Spanset(spanset) => spanset,
        stage => panic!("{stage:?}"),
    }
}

#[test]
fn and_and_or_bind_alike_and_relations_tighter() {
    let Spanset::Filter(Filter { condition, .. }) = first_stage("{ .a = 1 || .b = 2 && .c = 3 }")
    else {
        panic!("not a filter");
    };
    let Some(Expr::And(left, _)) = condition else {
        panic!("{condition:?}");
    };
    assert!(matches!(*left, Expr::Or(..)), "{left:?}");

    let related = first_stage(r#"{ name = "a" } || { name = "b" } > { name = "c" }"#);
    let Spanset::Or(_, right) = related else {
        panic!("{related:?}");
    };
    assert!(
        matches!(
            *right,
            Spanset::Related {
                relation: Relation::Child,
                ..
            }
        ),
        "{right:?}"
    );
}
