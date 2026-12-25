//! Rows of the old tables as rows of the V2 tables.

use std::collections::HashMap;

use anyhow::ensure;
use chrono::{DateTime, TimeDelta, Utc};
use opentelemetry_proto::tonic::trace::v1::{span::SpanKind, status::StatusCode};
use serde_json::json;
use uuid::Uuid;

use super::{
    identity::{hex, nanoseconds, row_id, span_id, trace_id, trace_of, without_ids},
    legacy::{Attributes, Legacy, LegacyKind, Sql, Table, as_integer, integer, text},
};
use crate::{
    db::telemetry::{Inserts, ToSql},
    ingest::native,
    time::stamp,
};

/// What an old row becomes. A run was one row, and is an entity with a span of its own now.
pub struct Converted {
    pub entity: Option<Entity>,
    pub span: Option<Span>,
}

/// A row of any V2 table but the one for spans.
pub struct Entity {
    pub table: Table,
    pub id: Uuid,
    pub project: Uuid,
    pub trace: String,
    pub span: String,
    pub at: DateTime<Utc>,
    attributes: Attributes,
    /// The columns that only its table has.
    own: Vec<(&'static str, Sql)>,
}

pub struct Span {
    pub project: Uuid,
    pub trace: String,
    pub id: String,
    parent: String,
    name: String,
    pub start: DateTime<Utc>,
    duration: i64,
    kind: SpanKind,
    status: StatusCode,
    service: String,
    attributes: Attributes,
}

/// A run as those see it that belong to it.
#[derive(Clone)]
pub struct Owner {
    trace: String,
    span: String,
    service: String,
    at: DateTime<Utc>,
}

/// Runs by their project and their old id.
#[derive(Default)]
pub struct Owners(HashMap<(Uuid, Uuid), Vec<Owner>>);

impl Owners {
    pub fn add(&mut self, table: Table, run: Legacy) {
        let key = (run.project, run.id);
        let at = run.at;
        let Converted {
            span: Some(span), ..
        } = convert(table, run, &Self::default())
        else {
            return;
        };
        self.0.entry(key).or_default().push(Owner {
            trace: span.trace,
            span: span.id,
            service: span.service,
            at,
        });
    }

    /// The id of a run from OpenTelemetry was that of its span, which other traces may have too. The one
    /// recorded nearest is the owner.
    fn nearest(&self, project: Uuid, id: Uuid, at: DateTime<Utc>) -> Option<&Owner> {
        let runs = self.0.get(&(project, id))?;
        runs.iter().min_by_key(|run| (run.at - at).abs())
    }
}

pub fn convert(table: Table, row: Legacy, owners: &Owners) -> Converted {
    let service = match row.carried("server_name") {
        Some(Sql::Text(name)) => name.clone(),
        _ => String::new(),
    };
    let is_failure = table == Table::Endpoints
        && row
            .carried("status_code")
            .and_then(as_integer)
            .is_some_and(|code| code >= 500);
    let Legacy {
        id,
        project,
        at,
        attributes,
        mut carried,
        kind,
    } = row;
    match kind {
        LegacyKind::Run {
            name,
            duration,
            span,
            distributed,
        } => {
            let id = row_id(id, project, at, duration, &name);
            let trace = trace_of(&attributes, &distributed, id);
            let attributes = without_ids(attributes);
            let (span, kind, at) = run_span(table, id, &span, at, duration);
            let mut own = vec![
                ("parent_span_id", text("")),
                (table.name_column(), text(name.clone())),
                ("duration", integer(duration)),
            ];
            own.append(&mut carried);
            Converted {
                entity: Some(Entity {
                    table,
                    id,
                    project,
                    trace: trace.clone(),
                    span: span.clone(),
                    at,
                    attributes: attributes.clone(),
                    own,
                }),
                span: Some(Span {
                    project,
                    trace,
                    id: span,
                    parent: String::new(),
                    name,
                    start: at,
                    duration,
                    kind,
                    status: if is_failure {
                        StatusCode::Error
                    } else {
                        StatusCode::Unset
                    },
                    service,
                    attributes,
                }),
            }
        }
        LegacyKind::Exception {
            owner,
            trace_type,
            distributed,
        } => {
            let owner = Uuid::parse_str(&owner).ok();
            let run = owner.and_then(|id| owners.nearest(project, id, at));
            let (trace, span, trace_type) = match (owner.filter(|id| !id.is_nil()), run) {
                (_, Some(run)) => (run.trace.clone(), run.span.clone(), trace_type),
                (Some(id), None) => (hex(id), String::new(), String::new()),
                (None, None) => {
                    let trace = trace_id(&distributed).unwrap_or_default();
                    (trace, String::new(), String::new())
                }
            };
            let mut own = vec![("trace_type", text(trace_type))];
            own.append(&mut carried);
            Converted {
                entity: Some(Entity {
                    table,
                    id,
                    project,
                    trace,
                    span,
                    at,
                    attributes: without_ids(attributes),
                    own,
                }),
                span: None,
            }
        }
        LegacyKind::Span {
            name,
            duration,
            owner,
            parent,
            start,
        } => {
            let run = owners.nearest(project, owner, at);
            let own_trace = hex(row_id(owner, project, at, 0, ""));
            let mut parent = span_id(&parent);
            if parent.is_empty() {
                // Only a native span was stored without a parent, and it belongs to its run.
                parent = run.map_or_else(|| own_trace.clone(), |run| run.span.clone());
            }
            let id = row_id(id, project, start, duration, &name);
            Converted {
                entity: None,
                span: Some(Span {
                    project,
                    trace: run.map_or(own_trace, |run| run.trace.clone()),
                    id: span_id(&id.to_string()),
                    parent,
                    name,
                    start,
                    duration,
                    kind: SpanKind::Unspecified,
                    status: StatusCode::Unset,
                    service: run.map(|run| run.service.clone()).unwrap_or_default(),
                    attributes: without_ids(attributes),
                }),
            }
        }
    }
}

/// The id, the kind and the start of the span that stands for a run.
fn run_span(
    table: Table,
    id: Uuid,
    span: &str,
    at: DateTime<Utc>,
    duration: i64,
) -> (String, SpanKind, DateTime<Utc>) {
    if table == Table::AiTraces {
        return (span_id(&id.to_string()), SpanKind::Client, at);
    }
    let span = span_id(span);
    match (table, span.is_empty()) {
        (Table::Tasks, true) => (hex(id), SpanKind::Internal, at),
        // The old ingest recorded a task from OpenTelemetry at its end.
        (Table::Tasks, false) => {
            let start = at - TimeDelta::nanoseconds(duration);
            (span, SpanKind::Consumer, start)
        }
        (_, true) => (hex(id), SpanKind::Server, at),
        (_, false) => (span, SpanKind::Server, at),
    }
}

impl Entity {
    pub fn insert(&self, rows: &Inserts) -> anyhow::Result<()> {
        let mut columns = vec![
            "id",
            "project_id",
            "trace_id",
            "span_id",
            "recorded_at",
            "attributes",
        ];
        let common = [
            text(self.id.to_string()),
            text(self.project.to_string()),
            text(self.trace.clone()),
            text(self.span.clone()),
            text(stamp(self.at)),
            text(json!(self.attributes).to_string()),
        ];
        columns.extend(self.own.iter().map(|(column, _)| *column));
        let own = self.own.iter().map(|(_, value)| value);
        let row: Vec<_> = common
            .iter()
            .chain(own)
            .map(|value| value as &dyn ToSql)
            .collect();
        rows.add(self.table.successor(), &columns.join(","), &row)?;
        Ok(())
    }
}

impl Span {
    pub fn insert(self, rows: &Inserts) -> anyhow::Result<()> {
        ensure!(
            trace_id(&self.trace).is_some(),
            "invalid trace ID {:?}",
            self.trace
        );
        let is_span = |id: &str| native::export_id(id).is_some();
        ensure!(is_span(&self.id), "invalid span ID {:?}", self.id);
        ensure!(
            self.parent.is_empty() || is_span(&self.parent),
            "invalid span ID {:?}",
            self.parent
        );
        native::Span {
            trace: &self.trace,
            id: &self.id,
            parent: &self.parent,
            name: &self.name,
            kind: self.kind.into(),
            status: self.status.into(),
            service: &self.service,
            start: nanoseconds(self.start) as u64,
            duration: self.duration,
            attributes: self.attributes,
        }
        .insert(rows, &self.project.to_string())?;
        Ok(())
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const PROJECT: Uuid = Uuid::from_u128(7);

    fn at(hour: i64) -> DateTime<Utc> {
        DateTime::from_timestamp(1_714_521_600 + hour * 3600, 0).unwrap()
    }

    fn legacy(id: Uuid, at: DateTime<Utc>, kind: LegacyKind) -> Legacy {
        Legacy {
            id,
            project: PROJECT,
            at,
            attributes: Attributes::new(),
            carried: vec![("status_code", integer(503)), ("server_name", text("shop"))],
            kind,
        }
    }

    fn run(id: Uuid, at: DateTime<Utc>, span: &str) -> Legacy {
        let kind = LegacyKind::Run {
            name: "job".into(),
            duration: 3_600_000_000_000,
            span: span.into(),
            distributed: String::new(),
        };
        legacy(id, at, kind)
    }

    #[test]
    fn a_task_from_opentelemetry_starts_before_it_was_recorded() {
        let id = Uuid::from_u128(1);
        let converted = |table, span| {
            let run = run(id, at(10), span);
            convert(table, run, &Owners::default()).span.unwrap()
        };
        let task = converted(Table::Tasks, "123456789abcdef0");
        assert_eq!((task.start, task.kind), (at(9), SpanKind::Consumer));
        assert_eq!(task.id, "123456789abcdef0");
        let native = converted(Table::Tasks, "");
        assert_eq!((native.start, native.kind), (at(10), SpanKind::Internal));
        assert_eq!(native.id, hex(id));
        assert_eq!(native.status, StatusCode::Unset);
        let endpoint = converted(Table::Endpoints, "123456789abcdef0");
        assert_eq!((endpoint.start, endpoint.kind), (at(10), SpanKind::Server));
        assert_eq!(endpoint.status, StatusCode::Error);
    }

    #[test]
    fn a_span_belongs_to_the_nearest_run_with_its_owners_id() {
        let id = Uuid::from_u128(1);
        let mut owners = Owners::default();
        for (hour, span) in [(10, "00000000000000aa"), (12, "00000000000000bb")] {
            owners.add(Table::Endpoints, run(id, at(hour), span));
        }
        let span = |owner, minutes| {
            let recorded = at(11) + TimeDelta::minutes(minutes);
            let kind = LegacyKind::Span {
                name: "query".into(),
                duration: 1,
                owner,
                parent: String::new(),
                start: recorded,
            };
            let row = legacy(Uuid::from_u128(9), recorded, kind);
            convert(Table::Spans, row, &owners).span.unwrap()
        };
        assert_eq!(span(id, 30).parent, "00000000000000bb");
        assert_eq!(span(id, -30).parent, "00000000000000aa");
        assert_eq!(span(id, 0).service, "shop");
        let stranger = Uuid::from_u128(2);
        assert_eq!(span(stranger, 0).parent, hex(stranger));
        assert_eq!(span(stranger, 0).trace, hex(stranger));
    }

    #[test]
    fn an_exception_without_a_run_keeps_what_it_knows() {
        let exception = |owner: &str, distributed: &str| {
            let kind = LegacyKind::Exception {
                owner: owner.into(),
                trace_type: "endpoint".into(),
                distributed: distributed.into(),
            };
            let row = legacy(Uuid::from_u128(3), at(1), kind);
            let converted = convert(Table::Exceptions, row, &Owners::default());
            converted.entity.unwrap().trace
        };
        let trace = "0af7651916cd43dd8448eb211c80319c";
        let owner = Uuid::from_u128(5);
        assert_eq!(exception("", trace), trace);
        assert_eq!(exception(&Uuid::nil().to_string(), trace), trace);
        assert_eq!(exception("", "?"), "");
        assert_eq!(exception(&owner.to_string(), trace), hex(owner));
    }
}
