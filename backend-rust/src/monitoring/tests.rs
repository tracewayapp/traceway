use std::{
    net::{IpAddr, SocketAddr},
    panic::catch_unwind,
    sync::{Mutex, OnceLock, mpsc},
};

use axum::{Router, body::Body, extract::Request, http::Response, routing::any};
use opentelemetry_proto::tonic::{
    common::v1::any_value::Value,
    trace::v1::{Span, span::SpanKind},
};
use tower::ServiceExt;

use super::{
    exception::{self, record_error},
    export::{Event, SINK, Sink},
    request::Reporter,
    span::{ClientSpan, Ctx, start_span, within},
    sql::{self, Database, Statement},
    task::task,
};
use crate::unwind::Lock;

/// The spans delivered since the last call.
fn spans() -> Vec<Span> {
    static DELIVERED: OnceLock<Mutex<mpsc::Receiver<Event>>> = OnceLock::new();
    let delivered = DELIVERED.get_or_init(|| {
        let (queue, events) = mpsc::sync_channel(1 << 16);
        let service = "test".into();
        let _ = SINK.set(Sink { queue, service });
        Mutex::new(events)
    });
    let delivered = delivered.guard();
    delivered
        .try_iter()
        .filter_map(|event| match event {
            Event::Span(span) => Some(span),
            _ => None,
        })
        .collect()
}

fn attribute<'a>(span: &'a Span, key: &str) -> Option<&'a Value> {
    span.attributes
        .iter()
        .chain(span.events.iter().flat_map(|event| &event.attributes))
        .find(|attribute| attribute.key == key)
        .and_then(|attribute| attribute.value.as_ref()?.value.as_ref())
}

#[track_caller]
fn assert_text(span: &Span, key: &str, want: &str) {
    assert_eq!(attribute(span, key), Some(&Value::StringValue(want.into())));
}

/// The span of a request, as the router sees it.
fn request(method: &str, path: &str) -> Ctx {
    let caller = "00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-00";
    let request = Request::builder()
        .method(method)
        .uri(path)
        .header("host", "example.com:8082")
        .header("traceparent", caller)
        .body(Body::empty())
        .unwrap();
    let (opened, span) = mpsc::channel();
    let open = async move |request: Request| {
        let client: IpAddr = [10, 0, 0, 1].into();
        let peer = SocketAddr::from(([127, 0, 0, 1], 5000));
        let _ = opened.send(Reporter::for_test().request(&request, peer, client));
    };
    let router = Router::new().route("/api/x/{token}", any(open));
    let runtime = tokio::runtime::Runtime::new().unwrap();
    runtime.block_on(router.oneshot(request)).unwrap();
    span.recv().unwrap().unwrap()
}

fn answer(reporter: &Reporter, ctx: Ctx, status: u16) {
    let answer = Response::builder().status(status);
    drop(reporter.record(ctx, answer.body(Body::empty()).unwrap()));
}

// One test, because all spans go to one place.
#[test]
fn what_is_reported() {
    spans();
    exception::install_panic_hook();
    tasks();
    statements();
    requests();
    let _call = ClientSpan::start("chat in background");
    drop(_call);
    let call = spans().pop().unwrap();
    assert_eq!(call.name, "chat in background");
    assert_eq!(call.kind(), SpanKind::Client);
    assert!(call.parent_span_id.is_empty());
}

fn tasks() {
    task("idle", |task| {
        start_span("idle.child").unwrap().end();
        task.skip();
    });
    assert!(spans().is_empty());

    task("idle", |task| {
        task.skip();
        task.fail("broken");
    });
    let failed = spans().pop().unwrap();
    assert_eq!(failed.kind(), SpanKind::Consumer);
    assert_eq!(
        attribute(&failed, "traceway.task.idle"),
        Some(&Value::BoolValue(true))
    );
    assert_text(&failed, "exception.message", "broken");

    task("busy", |task| {
        for _ in 0..70 {
            start_span("busy.step").unwrap().end();
        }
        task.skip();
    });
    assert_eq!(spans().len(), 71);

    task("panics", |_| {
        let _ = catch_unwind(|| panic!("boom"));
    });
    let panicked = spans().pop().unwrap();
    assert_text(&panicked, "exception.type", "panic");
    assert_text(&panicked, "exception.message", "boom");
    let Some(Value::StringValue(stack)) = attribute(&panicked, "exception.stacktrace") else {
        panic!("no stack")
    };
    assert!(stack.starts_with("{closure}()\n    "), "{stack}");
    assert!(stack.contains("tasks()\n    "), "{stack}");
    assert!(stack.contains("/src/monitoring/tests.rs:"), "{stack}");
    assert!(!stack.contains("std::"), "{stack}");
}

fn statements() {
    let database = Database {
        system: "sqlite",
        name: "main".into(),
    };
    task("statements", |_| {
        sql::begin(&database);
        for sql in ["SELECT a FROM t", "SELECT a FROM t", "DELETE FROM t"] {
            let statement = Statement {
                sql,
                start: 10,
                end: 20,
                rows: 0,
                error: None,
            };
            sql::record(&database, statement);
        }
        sql::end_transaction(&database);
    });
    let spans = spans();
    let [select, delete, _task] = &spans[..] else {
        panic!("{spans:?}")
    };
    assert_eq!([&select.name, &delete.name], ["SELECT t", "DELETE t"]);
    assert_eq!(
        attribute(select, "db.operation.batch.size"),
        Some(&Value::IntValue(2))
    );
    assert_eq!(
        (select.start_time_unix_nano, select.end_time_unix_nano),
        (10, 30)
    );
}

fn requests() {
    let reporter = Reporter::for_test();
    let failing = request("GET", "/api/x/secret");
    within(Some(failing.clone()), || record_error("disk full"));
    answer(&reporter, failing, 500);
    let failed = spans().pop().unwrap();
    assert_eq!(failed.name, "GET /api/x/:token");
    assert_eq!(failed.flags, 0x301);
    assert_eq!(hex::encode(&failed.parent_span_id), "b7ad6b7169203331");
    assert_text(&failed, "url.path", "/api/x/:token");
    assert_text(&failed, "exception.message", "disk full");
    assert_eq!(failed.status.as_ref().unwrap().message, "disk full");
    assert_eq!(
        attribute(&failed, "server.port"),
        Some(&Value::IntValue(8082))
    );

    let recovered = request("GET", "/api/x/secret");
    within(Some(recovered.clone()), || record_error("tried again"));
    answer(&reporter, recovered, 200);
    assert!(spans().pop().unwrap().events.is_empty());

    // The panic of a handler on a blocking thread is the one exception of its request.
    let panicking = request("POST", "/api/x/secret");
    let runtime = tokio::runtime::Runtime::new().unwrap();
    let handler = super::scoped(Some(panicking.clone()), async {
        super::blocking(|| panic!("kaboom")).await
    });
    let ended: Result<(), _> = runtime.block_on(handler);
    ended.unwrap_err();
    within(Some(panicking.clone()), || record_error("task panicked"));
    answer(&reporter, panicking, 500);
    let panicked = spans().pop().unwrap();
    assert_eq!(panicked.events.len(), 1);
    assert_text(&panicked, "exception.message", "kaboom");
    assert_eq!(
        attribute(&panicked, "http.response.status_code"),
        Some(&Value::IntValue(500))
    );
}
