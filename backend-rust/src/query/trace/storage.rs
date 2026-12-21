use super::*;
use crate::telemetry;

/// What differs between the stores. `attribute` is a span attribute's stored
/// text with the key as its one placeholder: '' or NULL when the span lacks it.
pub struct Dialect {
    pub attribute: &'static str,
    pub is_array: fn(&str) -> String,
    pub start_ns: &'static str,
    pub columns: &'static str,
    /// What the outer select reads from `columns`.
    pub output: &'static str,
    pub version: &'static str,
    pub settings: &'static str,
}

#[cfg(any(test, not(any(feature = "duckdb", feature = "pgch"))))]
pub const SQLITE: Dialect = Dialect {
    attribute: r#"json_extract(span_attributes, '$."' || ? || '"')"#,
    is_array: |text| format!("substr({text}, 1, 1) = '['"),
    start_ns: "CAST(start_time_unix_nano AS INTEGER)",
    columns: "trace_id, span_id, parent_span_id, duration, otlp",
    output: "trace_id, span_id, parent_span_id, duration, otlp",
    version: "otlp",
    settings: "",
};

#[cfg(any(test, feature = "duckdb"))]
pub const DUCKDB: Dialect = Dialect {
    attribute: r#"json_extract_string(span_attributes, '$."' || ? || '"')"#,
    is_array: |text| format!("starts_with({text}, '[')"),
    start_ns: "start_time_unix_nano",
    columns: "trace_id, span_id, parent_span_id, duration, otlp",
    output: "trace_id, span_id, parent_span_id, duration, otlp",
    version: "otlp",
    settings: "",
};

/// A read is held by time and memory; a large sort spills to disk.
#[cfg(any(test, feature = "pgch"))]
pub const CLICKHOUSE: Dialect = Dialect {
    attribute: "span_attributes[?]",
    is_array: |text| format!("startsWith({text}, '[')"),
    start_ns: "start_time_unix_nano",
    columns: "trace_id, span_id, parent_span_id, duration, span_version, resource_pb, scope_pb, span_pb",
    output: "trace_id, span_id, parent_span_id, duration, base64Encode(span_version), base64Encode(resource_pb), base64Encode(scope_pb), base64Encode(span_pb)",
    version: "span_version",
    settings: " SETTINGS max_execution_time=30, timeout_overflow_mode='throw', max_memory_usage=2147483648, max_bytes_before_external_sort=536870912, optimize_read_in_order=1",
};

#[cfg(feature = "pgch")]
const DIALECT: &Dialect = &CLICKHOUSE;
#[cfg(feature = "duckdb")]
const DIALECT: &Dialect = &DUCKDB;
#[cfg(not(any(feature = "duckdb", feature = "pgch")))]
const DIALECT: &Dialect = &SQLITE;

#[derive(Clone, PartialEq, Debug)]
pub enum Arg {
    Text(String),
    Int(i64),
}

impl Arg {
    fn boxed(self) -> Box<dyn telemetry::ToSql> {
        match self {
            Arg::Text(s) => Box::new(s),
            Arg::Int(i) => Box::new(i),
        }
    }
}

/// Even a legal 16 KiB query can overflow a database parser's nesting limit.
/// Dropping a subtree here only widens the read; the full filter is evaluated
/// on every span.
const MAX_PREDICATE_DEPTH: usize = 32;

const OPS: [&str; 6] = ["=", "!=", "<", "<=", ">", ">="];

fn predicate_sql(p: &Predicate, d: &Dialect, depth: usize, args: &mut Vec<Arg>) -> String {
    if depth >= MAX_PREDICATE_DEPTH {
        return "1 = 1".into();
    }
    let (parts, sep) = if let Some(c) = &p.leaf {
        return condition_sql(c, d, args);
    } else if !p.and.is_empty() {
        (&p.and, " AND ")
    } else if !p.or.is_empty() {
        (&p.or, " OR ")
    } else {
        return "1 = 1".into();
    };
    let clauses: Vec<String> = parts
        .iter()
        .map(|part| predicate_sql(part, d, depth + 1, args))
        .collect();
    format!("({})", clauses.join(sep))
}

fn condition_sql(c: &Condition, d: &Dialect, args: &mut Vec<Arg>) -> String {
    if !OPS.contains(&c.op.as_str()) {
        return "1 = 1".into();
    }
    let column = match c.field {
        Column::Attribute => {
            if c.op != "=" {
                return "1 = 1".into();
            }
            let array = (d.is_array)(d.attribute);
            // An array holds its values as JSON, so an element can match
            // without the whole text matching.
            if c.value == Operand::Int(0) {
                // JSON keeps a negative floating-point zero, which equals int 0.
                args.extend([Arg::Text(c.key.clone()), Arg::Text(c.key.clone())]);
                return format!("({} IN ('0', '-0') OR {array})", d.attribute);
            }
            args.extend([
                Arg::Text(c.key.clone()),
                Arg::Text(c.value.to_string()),
                Arg::Text(c.key.clone()),
            ]);
            return format!("({} = ? OR {array})", d.attribute);
        }
        Column::Name => "name",
        Column::Service => "service_name",
        Column::Status => "status_code",
        Column::Kind => "span_kind",
        Column::Duration => "duration",
        Column::TraceId => "trace_id",
    };
    args.push(match &c.value {
        Operand::Text(s) => Arg::Text(s.clone()),
        Operand::Int(i) => Arg::Int(*i),
    });
    format!("{column} {} ?", c.op)
}

fn unix_nanos(t: DateTime<Utc>) -> i64 {
    t.timestamp_nanos_opt().unwrap_or_default()
}

fn second_stamp(t: DateTime<Utc>) -> String {
    DateTime::from_timestamp(t.timestamp(), 0)
        .unwrap_or(t)
        .to_rfc3339_opts(chrono::SecondsFormat::Nanos, true)
}

impl Select {
    /// recorded_at prunes partitions, but only the original timestamp is
    /// precise enough at the edges on every store.
    fn range_clause(
        &self,
        d: &Dialect,
        from: DateTime<Utc>,
        to: DateTime<Utc>,
        args: &mut Vec<Arg>,
    ) -> String {
        args.extend([
            Arg::Text(self.project_id.to_string()),
            Arg::Text(second_stamp(from)),
            Arg::Text(second_stamp(to + TimeDelta::seconds(1))),
            Arg::Int(unix_nanos(from)),
            Arg::Int(unix_nanos(to)),
        ]);
        format!(
            "project_id=? AND recorded_at>=? AND recorded_at<=? AND {0} >= ? AND {0} <= ?",
            d.start_ns
        )
    }

    fn matching_sql(&self, d: &Dialect, args: &mut Vec<Arg>) -> String {
        let mut clause = self.range_clause(d, self.after, self.until, args);
        if !self.filter.is_true() {
            clause += " AND ";
            clause += &predicate_sql(&self.filter, d, 0, args);
        }
        clause
    }

    /// The query that reads the selected spans, ordered by trace.
    pub fn sql(&self, d: &Dialect) -> (String, Vec<Arg>) {
        let mut args = Vec::new();
        let mut matches = String::new();
        if !self.whole_traces {
            matches = predicate_sql(&self.filter, d, 0, &mut args);
        }
        let mut clause = self.range_clause(
            d,
            self.after - self.margin,
            self.until + self.margin,
            &mut args,
        );
        clause += &format!(
            " AND trace_id IN (SELECT trace_id FROM spans_v2 WHERE {})",
            self.matching_sql(d, &mut args)
        );
        let (columns, output) = (d.columns, d.output);
        let mut query = if self.whole_traces {
            format!("SELECT {output} FROM spans_v2 WHERE {clause}")
        } else {
            // Choose the same retry as the whole-trace plan, including versions
            // that moved outside the bucket range but still fall within the margin.
            let mut q = format!(
                "SELECT {output} FROM (SELECT {columns}, start_time_unix_nano, ({matches}) AS matches_span, row_number() OVER (PARTITION BY trace_id, span_id ORDER BY duration DESC, {} DESC) AS retry_rank FROM spans_v2 WHERE {clause}) AS versions WHERE retry_rank = 1 AND matches_span",
                d.version
            );
            if self.margin > TimeDelta::zero() {
                q += &format!(" AND {} BETWEEN ? AND ?", d.start_ns);
                args.extend([
                    Arg::Int(unix_nanos(self.after)),
                    Arg::Int(unix_nanos(self.until)),
                ]);
            }
            q
        };
        query += " ORDER BY trace_id";
        query += d.settings;
        (query, args)
    }
}

fn storage_failed(e: impl std::fmt::Display) -> Error {
    Error {
        kind: ErrorType::Internal,
        message: e.to_string(),
    }
}

#[cfg(feature = "pgch")]
fn read_row(r: &telemetry::Row) -> telemetry::Result<SpanRow> {
    use base64::{Engine, engine::general_purpose::STANDARD};
    let bytes = |i: usize| -> telemetry::Result<Vec<u8>> {
        STANDARD
            .decode(r.get::<_, String>(i)?)
            .map_err(|e| rusqlite::Error::ToSqlConversionFailure(e.into()))
    };
    let (resource, scope, span) = (bytes(5)?, bytes(6)?, bytes(7)?);
    Ok(SpanRow {
        trace_id: r.get(0)?,
        span_id: r.get(1)?,
        parent_span_id: r.get(2)?,
        duration: r.get(3)?,
        version: bytes(4)?,
        payload: assemble_payload(&resource, &scope, &span),
    })
}

#[cfg(not(feature = "pgch"))]
fn read_row(r: &telemetry::Row) -> telemetry::Result<SpanRow> {
    let payload: Option<Vec<u8>> = r.get(4)?;
    let payload = payload.unwrap_or_default();
    Ok(SpanRow {
        trace_id: r.get(0)?,
        span_id: r.get(1)?,
        parent_span_id: r.get(2)?,
        duration: r.get(3)?,
        version: payload.clone(),
        payload,
    })
}

/// Valid because protobuf accepts a message's fields in any order: each
/// envelope only lacks its one nested field.
#[cfg(any(test, feature = "pgch"))]
fn assemble_payload(resource: &[u8], scope: &[u8], span: &[u8]) -> Vec<u8> {
    use prost::encoding::{encode_varint, encoded_len_varint};
    // Field 2, length-delimited: ResourceSpans.scope_spans and ScopeSpans.spans.
    const TAG: u8 = 2 << 3 | 2;
    let scope_size = scope.len() + 1 + encoded_len_varint(span.len() as u64) + span.len();
    let mut payload = Vec::with_capacity(resource.len() + 1 + 10 + scope_size);
    payload.extend_from_slice(resource);
    payload.push(TAG);
    encode_varint(scope_size as u64, &mut payload);
    payload.extend_from_slice(scope);
    payload.push(TAG);
    encode_varint(span.len() as u64, &mut payload);
    payload.extend_from_slice(span);
    payload
}

/// Hands the stored spans a query reads to `f` one at a time.
fn stream_rows(
    db: &telemetry::Connection,
    sel: &Select,
    mut f: impl FnMut(SpanRow) -> Result<(), Error>,
) -> Result<(), Error> {
    let (sql, args) = sel.sql(DIALECT);
    let mut stmt = db.prepare(&sql).map_err(storage_failed)?;
    let mut rows = stmt
        .query(telemetry::params_from_iter(
            args.into_iter().map(Arg::boxed),
        ))
        .map_err(storage_failed)?;
    while let Some(r) = rows.next().map_err(storage_failed)? {
        f(read_row(r).map_err(storage_failed)?)?;
    }
    Ok(())
}

/// Reads the selected spans and hands them to `f` a trace at a time.
pub fn stream_traces(
    db: &telemetry::Connection,
    ctx: &Ctx,
    sel: &Select,
    filters: &HashMap<String, String>,
    max_spans_read: usize,
    mut f: impl FnMut(&Trace) -> Result<(), Error>,
) -> Result<(), Error> {
    let mut builder: Option<TraceBuilder> = None;
    let mut spans_read = 0usize;
    let flush = |b: Option<TraceBuilder>, f: &mut dyn FnMut(&Trace) -> Result<(), Error>| {
        let Some(b) = b else { return Ok(()) };
        let t = b.build(ctx, filters)?;
        if t.spans.is_empty() {
            return Ok(());
        }
        f(&t)
    };
    stream_rows(db, sel, |row| {
        spans_read += 1;
        if spans_read > max_spans_read {
            return Err(execution(format!(
                "the query read more than {max_spans_read} spans; shorten the range or add span filters"
            )));
        }
        if builder.as_ref().is_none_or(|b| b.id != row.trace_id) {
            flush(builder.take(), &mut f)?;
            builder = Some(TraceBuilder::new(row.trace_id.clone()));
        }
        let b = builder.as_mut().unwrap();
        b.add(row);
        if b.len() > MAX_TRACE_SPANS || b.bytes > MAX_TRACE_BYTES {
            return Err(execution(format!(
                "a trace exceeds the query limit of {MAX_TRACE_SPANS} spans or {MAX_TRACE_BYTES} bytes"
            )));
        }
        ctx.check()
    })?;
    flush(builder.take(), &mut f)
}

/// Evaluates a metrics query over the stored spans.
pub fn evaluate(
    db: &telemetry::Connection,
    ctx: &Ctx,
    req: MetricsRequest,
    max_spans_read: usize,
) -> Result<MetricsResult, Error> {
    let mut m = Metrics::new(req)?;
    let sel = m.select();
    stream_traces(db, ctx, &sel, &req.query.filters, max_spans_read, |t| {
        m.observe_trace(ctx, t)
    })?;
    m.finish(ctx)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn leaf(field: Column, key: &str, op: &str, value: Operand) -> Predicate {
        Predicate {
            leaf: Some(Condition {
                field,
                key: key.into(),
                op: op.into(),
                value,
            }),
            ..Predicate::default()
        }
    }

    fn select(filter: Predicate, whole_traces: bool) -> Select {
        let after = DateTime::from_timestamp(1_700_000_000, 500).unwrap();
        Select {
            project_id: uuid::Uuid::nil(),
            after,
            until: after + TimeDelta::minutes(1),
            filter,
            whole_traces,
            margin: TRACE_MARGIN,
        }
    }

    #[test]
    fn sql_of_every_store() {
        let filter = Predicate {
            or: vec![
                leaf(Column::Name, "", "=", Operand::Text("GET /".into())),
                leaf(Column::Attribute, "zero", "=", Operand::Int(0)),
                leaf(Column::Attribute, "code", "=", Operand::Int(500)),
                leaf(Column::Attribute, "code", ">", Operand::Int(500)),
                leaf(Column::Duration, "", "~", Operand::Int(1)),
            ],
            ..Predicate::default()
        };
        for d in [&SQLITE, &DUCKDB, &CLICKHOUSE] {
            for whole in [false, true] {
                let (sql, args) = select(filter.clone(), whole).sql(d);
                assert_eq!(sql.matches('?').count(), args.len(), "{sql}");
                assert!(sql.ends_with(&format!(" ORDER BY trace_id{}", d.settings)));
                assert!(sql.contains(&format!("({} IN ('0', '-0') OR ", d.attribute)));
                assert_eq!(sql.contains("retry_rank"), !whole);
                let outer = if whole {
                    format!("SELECT {} FROM spans_v2 WHERE ", d.output)
                } else {
                    format!("SELECT {} FROM (SELECT {}, ", d.output, d.columns)
                };
                assert!(sql.starts_with(&outer), "{sql}");
            }
        }
        let (sql, args) = select(leaf(Column::Kind, "", "=", Operand::Int(2)), true).sql(&SQLITE);
        let range = "project_id=? AND recorded_at>=? AND recorded_at<=? AND CAST(start_time_unix_nano AS INTEGER) >= ? AND CAST(start_time_unix_nano AS INTEGER) <= ?";
        assert_eq!(
            sql,
            format!(
                "SELECT trace_id, span_id, parent_span_id, duration, otlp FROM spans_v2 WHERE {range} AND trace_id IN (SELECT trace_id FROM spans_v2 WHERE {range} AND span_kind = ?) ORDER BY trace_id"
            )
        );
        let s = |t: &str| Arg::Text(t.into());
        assert_eq!(
            args,
            vec![
                s("00000000-0000-0000-0000-000000000000"),
                s("2023-11-13T22:13:20.000000000Z"),
                s("2023-11-15T22:14:21.000000000Z"),
                Arg::Int(1_699_913_600_000_000_500),
                Arg::Int(1_700_086_460_000_000_500),
                s("00000000-0000-0000-0000-000000000000"),
                s("2023-11-14T22:13:20.000000000Z"),
                s("2023-11-14T22:14:21.000000000Z"),
                Arg::Int(1_700_000_000_000_000_500),
                Arg::Int(1_700_000_060_000_000_500),
                Arg::Int(2),
            ]
        );
    }

    #[test]
    fn deep_predicates_widen_the_read() {
        let mut p = leaf(Column::Name, "", "=", Operand::Text("x".into()));
        for _ in 0..40 {
            p = Predicate {
                and: vec![p],
                ..Predicate::default()
            };
        }
        let mut args = Vec::new();
        let sql = predicate_sql(&p, &SQLITE, 0, &mut args);
        assert!(sql.contains("1 = 1") && args.is_empty(), "{sql}");
    }

    #[test]
    fn assembled_payload_decodes() {
        use prost::Message;
        let resource = pb::ResourceSpans {
            schema_url: "r".into(),
            ..pb::ResourceSpans::default()
        };
        let scope = pb::ScopeSpans {
            schema_url: "s".into(),
            ..pb::ScopeSpans::default()
        };
        let span = pb::Span {
            name: "n".repeat(200),
            ..pb::Span::default()
        };
        let payload = assemble_payload(
            &resource.encode_to_vec(),
            &scope.encode_to_vec(),
            &span.encode_to_vec(),
        );
        let decoded = pb::ResourceSpans::decode(payload.as_slice()).unwrap();
        assert_eq!(decoded.schema_url, "r");
        assert_eq!(decoded.scope_spans[0].schema_url, "s");
        assert_eq!(decoded.scope_spans[0].spans[0].name, span.name);
    }
}
