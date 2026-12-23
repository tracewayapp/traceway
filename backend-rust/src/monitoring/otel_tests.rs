use super::*;

fn spans() -> Vec<Span> {
    static RX: OnceLock<Mutex<mpsc::Receiver<Event>>> = OnceLock::new();
    let rx = RX.get_or_init(|| {
        let (tx, rx) = mpsc::sync_channel(1 << 16);
        let _ = SINK.set(Sink {
            tx,
            service: "test".into(),
        });
        Mutex::new(rx)
    });
    let rx = rx.lock().unwrap();
    std::iter::from_fn(|| rx.try_recv().ok())
        .filter_map(|e| match e {
            Event::Span(_, s) => Some(s),
            _ => None,
        })
        .collect()
}
fn attr<'a>(s: &'a Span, key: &str) -> Option<&'a Any> {
    s.attributes
        .iter()
        .chain(s.events.iter().flat_map(|e| &e.attributes))
        .find(|a| a.key == key)
        .and_then(|a| a.value.as_ref()?.value.as_ref())
}

// One test: the sink is process-wide, so the cases must not drain each other's spans.
#[test]
fn spans_follow_gos_task_request_and_panic_rules() {
    spans();
    install_panic_hook();
    task("test.idle", |t| {
        start_span("test.idle.child").unwrap().end();
        t.skip();
    });
    task("test.idle_failed", |t| {
        t.skip();
        t.fail("broken");
    });
    task("test.busy", |t| {
        for _ in 0..70 {
            start_span("test.busy.step").unwrap().end();
        }
        t.skip();
    });
    task("test.panics", |_| {
        let _ = std::panic::catch_unwind(|| panic!("boom"));
    });
    task("test.statements", |_| {
        super::super::sql::begin("sqlite", "main");
        for sql in ["SELECT a FROM t", "SELECT a FROM t", "DELETE FROM t"] {
            super::super::sql::record("sqlite", "main", sql, 10, 20, None, 0);
        }
        super::super::sql::end_tx("sqlite", "main");
    });
    let ctx = request(RequestInfo {
        name: "GET /api/x/:token".into(),
        method: "GET",
        route: "/api/x/:token",
        path: "/api/x/secret",
        traceparent: Some("00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-00"),
        host: "example.com:8082",
        peer: "127.0.0.1:5000".parse().unwrap(),
        client: "10.0.0.1".parse().unwrap(),
        user_agent: "",
        version: "1.1",
        statements: true,
    })
    .unwrap();
    within(Some(ctx.clone()), || record_error("disk full".into()));
    respond(ctx, 500, Some(12), false);
    let panicking = request(RequestInfo {
        name: "POST /api/y".into(),
        method: "POST",
        route: "/api/y",
        path: "/api/y",
        traceparent: None,
        host: "example.com",
        peer: "127.0.0.1:5000".parse().unwrap(),
        client: "127.0.0.1".parse().unwrap(),
        user_agent: "",
        version: "1.1",
        statements: true,
    })
    .unwrap();
    within(Some(panicking.clone()), || {
        let _ = std::panic::catch_unwind(|| panic!("kaboom"));
        record_error("task panicked".into());
    });
    respond(panicking, 500, None, false);
    // A handler panicking on a blocking thread, as a request runs it: Go's 500 with no body from
    // the recovery, and the hook's one exception on the request span.
    let handler = request(RequestInfo {
        name: "GET /api/z".into(),
        method: "GET",
        route: "/api/z",
        path: "/api/z",
        traceparent: None,
        host: "example.com",
        peer: "127.0.0.1:5000".parse().unwrap(),
        client: "127.0.0.1".parse().unwrap(),
        user_agent: "",
        version: "1.1",
        statements: true,
    })
    .unwrap();
    let runtime = tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .build()
        .unwrap();
    let response = runtime.block_on(crate::recovered(scoped(Some(handler.clone()), async {
        crate::blocking(|| -> axum::response::Response { panic!("handler failed") })
            .await
            .unwrap()
    })));
    assert_eq!(response.status(), 500);
    assert_eq!(http_body::Body::size_hint(response.body()).exact(), Some(0));
    respond(handler, 500, Some(0), false);

    let all = spans();
    let named = |n: &str| all.iter().filter(|s| s.name == n).collect::<Vec<_>>();
    assert!(named("test.idle").is_empty() && named("test.idle.child").is_empty());
    let failed = named("test.idle_failed");
    assert_eq!(failed.len(), 1);
    assert_eq!(failed[0].kind, CONSUMER);
    assert_eq!(
        attr(failed[0], "traceway.task.idle"),
        Some(&Any::BoolValue(true))
    );
    assert_eq!(failed[0].status.as_ref().unwrap().message, "broken");
    assert_eq!(named("test.busy.step").len(), 70);
    assert_eq!(named("test.busy").len(), 1);
    let panicked = named("test.panics");
    let Some(Any::StringValue(stack)) = attr(panicked[0], "exception.stacktrace") else {
        panic!("no stack")
    };
    assert!(stack.starts_with("{closure}()\n    "), "{stack}");
    assert!(
        stack.contains("spans_follow_gos_task_request_and_panic_rules()\n    "),
        "{stack}"
    );
    assert!(stack.contains("/src/monitoring/otel_tests.rs:"), "{stack}");
    assert!(
        !stack.contains("std::") && !stack.contains("core::"),
        "{stack}"
    );
    assert_eq!(
        attr(panicked[0], "exception.message"),
        Some(&Any::StringValue("boom".into()))
    );
    let selects = named("SELECT t");
    assert_eq!((selects.len(), named("DELETE t").len()), (1, 1));
    assert_eq!(
        attr(selects[0], "db.operation.batch.size"),
        Some(&Any::IntValue(2))
    );
    assert_eq!(
        selects[0].end_time_unix_nano - selects[0].start_time_unix_nano,
        20
    );
    let req = named("GET /api/x/:token");
    assert_eq!(req[0].flags, 0x301);
    assert_eq!(hex::encode(&req[0].parent_span_id), "b7ad6b7169203331");
    assert_eq!(
        attr(req[0], "url.path"),
        Some(&Any::StringValue("/api/x/:token".into()))
    );
    assert_eq!(attr(req[0], "server.port"), Some(&Any::IntValue(8082)));
    assert_eq!(
        attr(req[0], "error.type"),
        Some(&Any::StringValue(STACK_ERROR.into()))
    );
    assert_eq!(
        req[0].status.as_ref().unwrap().message,
        "Error #01: disk full\n"
    );
    assert_eq!(
        attr(req[0], "exception.message"),
        Some(&Any::StringValue("disk full".into()))
    );
    let panicked = named("POST /api/y");
    assert_eq!(panicked[0].events.len(), 1);
    assert_eq!(
        attr(panicked[0], "exception.message"),
        Some(&Any::StringValue("kaboom".into()))
    );
    assert_eq!(panicked[0].status.as_ref().unwrap().message, "");
    let handler = named("GET /api/z");
    assert_eq!((handler.len(), handler[0].events.len()), (1, 1));
    assert_eq!(
        attr(handler[0], "exception.message"),
        Some(&Any::StringValue("handler failed".into()))
    );
    assert_eq!(
        attr(handler[0], "http.response.status_code"),
        Some(&Any::IntValue(500))
    );

    drop(ClientSpan::start("chat in background"));
    let call = spans().pop().unwrap();
    assert_eq!(
        (&call.name[..], call.kind, call.parent_span_id.len()),
        ("chat in background", CLIENT, 0)
    );
}

#[test]
fn traceparent_is_read_like_the_w3c_propagator() {
    assert!(traceparent("00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-01").is_some());
    assert!(traceparent("00-0AF7651916CD43DD8448EB211C80319C-b7ad6b7169203331-01").is_none());
    assert!(traceparent("00-00000000000000000000000000000000-b7ad6b7169203331-01").is_none());
    assert!(traceparent("01-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-01-x").is_some());
    assert!(traceparent("00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-01-x").is_none());
    assert!(traceparent("ff-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-01").is_none());
}
