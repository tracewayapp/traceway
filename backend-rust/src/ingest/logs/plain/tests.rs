#![cfg(not(feature = "pgch"))]

use opentelemetry_proto::tonic::{
    collector::logs::v1::ExportLogsServiceRequest,
    common::v1::{AnyValue, KeyValue, any_value::Value},
    logs::v1::{LogRecord as Sent, ResourceLogs, ScopeLogs},
    resource::v1::Resource,
};
use prost::Message;

use super::{super::Import, *};
use crate::{
    db::telemetry::{self, Inserts, Rows, value::Sql},
    ext,
    ingest::exceptions::stacks::Resolved,
    models::otlp::LogsRequest,
    notifications::Events,
};

fn attribute(key: &str, value: Value) -> KeyValue {
    KeyValue {
        key: key.into(),
        value: Some(AnyValue { value: Some(value) }),
        ..KeyValue::default()
    }
}

fn text(key: &str, value: &str) -> KeyValue {
    attribute(key, Value::StringValue(value.into()))
}

fn line(body: &str, attributes: Vec<KeyValue>) -> Sent {
    Sent {
        time_unix_nano: 1_766_000_000_000_000_000,
        severity_number: 9,
        body: Some(AnyValue {
            value: Some(Value::StringValue(body.into())),
        }),
        attributes,
        ..Sent::default()
    }
}

fn upload(log_records: Vec<Sent>) -> Vec<u8> {
    let resource = |name: &str| ResourceLogs {
        resource: Some(Resource {
            attributes: vec![text("service.name", name), text("host.name", "h")],
            ..Resource::default()
        }),
        scope_logs: vec![ScopeLogs {
            log_records: log_records.clone(),
            ..ScopeLogs::default()
        }],
        ..ResourceLogs::default()
    };
    let request = ExportLogsServiceRequest {
        resource_logs: vec![resource("shop"), resource("")],
    };
    request.encode_to_vec()
}

fn project() -> TokenProject {
    TokenProject {
        id: "p".into(),
        symbols: false,
        client: false,
        org: None,
    }
}

/// The rows that `store` makes, but for their ids.
fn stored(store: impl FnOnce(Target)) -> Vec<Vec<Sql>> {
    let folder = tempfile::tempdir().unwrap();
    let path = folder.path().join("traceway.db");
    let db = telemetry::open(path.to_str().unwrap()).unwrap();
    let rows = Rows::default();
    store(Target::Memory(&rows));
    Rows::store(&[rows], &db).unwrap();
    const COLUMNS: &str = "project_id,timestamp,trace_id,span_id,trace_flags,severity_text,severity_number,service_name,body,resource_schema_url,resource_attributes,scope_schema_url,scope_name,scope_version,scope_attributes,log_attributes";
    let sql = format!("SELECT {COLUMNS} FROM log_records ORDER BY service_name,body");
    let mut statement = db.prepare(&sql).unwrap();
    let columns = COLUMNS.split(',').count();
    let row = |row: &telemetry::Row| (0..columns).map(|at| row.get(at)).collect();
    let rows = statement.query_map([], row).unwrap();
    rows.collect::<telemetry::Result<_>>().unwrap()
}

fn plain(data: &[u8]) -> Option<usize> {
    let (outline, _) = read::<LogsOutline>(data).unwrap();
    let rows = Rows::default();
    insert(Target::Memory(&rows), &project(), &outline).unwrap()
}

#[test]
fn lines_are_stored_like_any_record() {
    const ID: &str = "0190A7E5-0000-7000-8000-00000000ABCD";
    let mut traced = line("b", vec![text("z", "1"), text("a", "2"), text("z", "3")]);
    traced.trace_id = vec![7; 16];
    traced.span_id = vec![9; 8];
    traced.severity_text = "warn".into();
    traced.flags = 0x101;
    let data = upload(vec![
        line("a", vec![text("z", "1"), text("session.id", ID)]),
        traced,
        line(
            "c",
            vec![attribute("n", Value::IntValue(-5)), text("a", "")],
        ),
        line("d", vec![attribute("f", Value::DoubleValue(0.5))]),
        line("e", vec![]),
        Sent {
            observed_time_unix_nano: 1_766_000_000_000_000_001,
            ..Sent::default()
        },
    ]);
    let quick = stored(|target| {
        let (outline, _) = read::<LogsOutline>(&data).unwrap();
        assert_eq!(insert(target, &project(), &outline).unwrap(), Some(12));
    });
    let whole = stored(|target| {
        let (batch, _) = read::<LogsRequest>(&data).unwrap();
        let (rows, resolved) = (Inserts::new(target), Resolved::default());
        let (project, meter) = (project(), ext::Upload::new(None, "p"));
        let events = Events::new(&meter);
        let mut import = Import {
            project: &project,
            resolved: &resolved,
            kept: true,
            events: &events,
            rows: &rows,
            logs: Writer::new(target),
            captures: Default::default(),
            sessions: Default::default(),
        };
        for resource in &batch.resource_logs {
            import.resource(resource).unwrap();
        }
        import.logs.finish().unwrap();
        rows.finish().unwrap();
    });
    assert_eq!(quick.len(), 12);
    assert_eq!(quick, whole);
}

#[test]
fn more_than_a_line_is_left_to_others() {
    let mut event = line("a", vec![]);
    event.event_name = "exception".into();
    assert_eq!(plain(&upload(vec![line("a", vec![]), event])), None);
    for name in SPECIAL {
        let data = upload(vec![line("a", vec![text(name, "x")])]);
        assert_eq!(plain(&data), None);
    }
    assert_eq!(plain(&upload(vec![line("a", vec![])])), Some(2));
}
