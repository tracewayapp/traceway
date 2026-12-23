use super::*;
#[cfg(feature = "duckdb")]
use duckdb::OptionalExt;
use gobind::Go;
use ingest::{otel_time, string_attr};
use opentelemetry_proto::tonic::{
    common::v1::{KeyValue, any_value::Value as Field},
    trace::v1::Span,
};
use std::collections::BTreeMap;
type Fields = BTreeMap<String, String>;

fn field<'a>(fields: &'a Fields, key: &str) -> &'a str {
    fields.get(key).map(String::as_str).unwrap_or_default()
}

fn format_stack(ty: &str, message: &str, stack: &str) -> String {
    let header = [ty, message]
        .into_iter()
        .filter(|s| !s.is_empty())
        .collect::<Vec<_>>()
        .join(": ");
    if stack.is_empty() {
        if header.is_empty() {
            "unknown exception".into()
        } else {
            header
        }
    } else if header.is_empty() || (!ty.is_empty() && stack.starts_with(ty)) {
        stack.to_owned()
    } else {
        format!("{header}\n{stack}")
    }
}

fn strings(kvs: &[KeyValue], key: &str) -> Option<Vec<String>> {
    let kv = kvs.iter().find(|kv| {
        kv.key == key
            && matches!(
                kv.value.as_ref().and_then(|v| v.value.as_ref()),
                Some(Field::ArrayValue(_))
            )
    })?;
    let Some(Field::ArrayValue(a)) = kv.value.as_ref()?.value.as_ref() else {
        return None;
    };
    Some(
        a.values
            .iter()
            .map(|v| match v.value.as_ref() {
                Some(Field::StringValue(s)) => s.clone(),
                _ => String::new(),
            })
            .collect(),
    )
}
fn integers(kvs: &[KeyValue], key: &str) -> Vec<i64> {
    let Some(Field::ArrayValue(a)) = kvs
        .iter()
        .find(|kv| {
            kv.key == key
                && matches!(
                    kv.value.as_ref().and_then(|v| v.value.as_ref()),
                    Some(Field::ArrayValue(_))
                )
        })
        .and_then(|kv| kv.value.as_ref()?.value.as_ref())
    else {
        return vec![];
    };
    a.values
        .iter()
        .map(|v| match v.value.as_ref() {
            Some(Field::IntValue(n)) => *n,
            Some(Field::DoubleValue(n)) => *n as i64,
            _ => 0,
        })
        .collect()
}
// Honeycomb's browser SDK sends its frames as parallel arrays instead of a stack trace.
fn honeycomb(ty: &str, message: &str, kvs: &[KeyValue]) -> Option<String> {
    let urls = strings(kvs, "exception.structured_stacktrace.urls").filter(|u| !u.is_empty())?;
    let functions = strings(kvs, "exception.structured_stacktrace.functions").unwrap_or_default();
    let lines = integers(kvs, "exception.structured_stacktrace.lines");
    let columns = integers(kvs, "exception.structured_stacktrace.columns");
    let mut out = String::new();
    let header = format_stack(ty, message, "");
    if header != "unknown exception" {
        out += &header;
        out.push('\n');
    }
    for (i, url) in urls.iter().enumerate() {
        if let Some(f) = functions.get(i).filter(|f| !f.is_empty()) {
            out += &format!("{f}()\n");
        }
        out += &format!(
            "    {url}:{}:{}\n",
            lines.get(i).copied().unwrap_or_default(),
            columns.get(i).copied().unwrap_or_default()
        );
    }
    Some(out.trim_end_matches('\n').to_owned())
}
fn android_frames(kvs: &[KeyValue]) -> Option<String> {
    let classes =
        strings(kvs, "exception.structured_stacktrace.classes").filter(|c| !c.is_empty())?;
    let methods = strings(kvs, "exception.structured_stacktrace.methods").unwrap_or_default();
    let files = strings(kvs, "exception.structured_stacktrace.source_files").unwrap_or_default();
    let lines = integers(kvs, "exception.structured_stacktrace.lines");
    let mut out = String::new();
    for (i, class) in classes.iter().enumerate() {
        let method = methods.get(i).map_or("", String::as_str);
        let file = files.get(i).map_or("", String::as_str);
        let location = match lines.get(i) {
            Some(n) if *n > 0 => format!("{file}:{n}"),
            _ => file.to_owned(),
        };
        out += &format!("\tat {class}.{method}({location})\n");
    }
    Some(out.trim_end_matches('\n').to_owned())
}

fn js_language(language: &str) -> bool {
    matches!(
        language.to_lowercase().as_str(),
        "webjs" | "nodejs" | "javascript" | "typescript"
    )
}
fn android_language(language: &str) -> bool {
    matches!(
        language.trim().to_lowercase().as_str(),
        "android" | "java" | "kotlin"
    )
}
fn ios_language(language: &str) -> bool {
    matches!(language.trim().to_lowercase().as_str(), "ios" | "swift")
}
fn dart_language(language: &str) -> bool {
    language.trim().eq_ignore_ascii_case("dart")
}

pub fn client_resource(res: &Fields) -> Fields {
    res.iter()
        .filter(|(k, _)| {
            k.as_str() == "service.instance.id"
                || [
                    "browser.",
                    "os.",
                    "device.",
                    "user_agent.",
                    "user.",
                    "enduser.",
                    "session.",
                    "deployment.",
                ]
                .iter()
                .any(|prefix| k.starts_with(prefix))
        })
        .map(|(k, v)| (k.clone(), v.clone()))
        .collect()
}
/// The first non-empty session.id decides: one that is not a UUID names no session.
pub fn session_id(sets: &[&[KeyValue]]) -> Option<String> {
    let raw = sets
        .iter()
        .map(|kvs| string_attr(kvs, "session.id"))
        .find(|s| !s.is_empty())?;
    Uuid::parse_str(raw)
        .ok()
        .filter(|id| !id.is_nil())
        .map(|id| id.to_string())
}
fn exception_id(kvs: &[KeyValue]) -> Option<Uuid> {
    Uuid::parse_str(string_attr(kvs, "traceway.exception.id"))
        .ok()
        .filter(|id| !id.is_nil())
}

pub struct Source<'a> {
    pub events: &'a monitor::Events<'a>,
    pub symbols_enabled: bool,
    pub client: bool,
    pub project: &'a str,
    pub scope: &'a str,
    pub debug_ids: Option<Fields>,
    pub trace: &'a str,
    pub span: &'a str,
    pub resource: &'a Fields,
    pub resource_raw: &'a [KeyValue],
    pub version: &'a str,
}
impl Source<'_> {
    fn language(&self) -> &str {
        string_attr(self.resource_raw, "telemetry.sdk.language")
    }
    fn js(&self, stack: String, ids: Option<&Fields>) -> String {
        if !symbols::js(self.language(), self.scope) {
            return stack;
        }
        let canonical = symbols::canonicalize(&stack);
        if self.symbols_enabled {
            symbols::resolve(
                self.project,
                &canonical,
                ids.or(self.debug_ids.as_ref()),
                false,
            )
        } else {
            canonical
        }
    }
    fn android(&self, stack: String) -> String {
        if self.symbols_enabled && android_language(self.language()) {
            symbols::android(
                self.project,
                string_attr(self.resource_raw, "app.debug.proguard_uuid"),
                &stack,
            )
        } else {
            stack
        }
    }
    fn native(&self, stack: String) -> String {
        if !self.symbols_enabled {
            stack
        } else if dart_language(self.language()) {
            symbols::dwarf::resolve(self.project, &stack, "dart")
        } else if ios_language(self.language()) {
            symbols::dwarf::resolve(self.project, &stack, "ios")
        } else {
            stack
        }
    }
    fn mark_language(&self, stored: &mut Fields) {
        let language = self.language();
        if js_language(language) || android_language(language) {
            stored.insert("telemetry.sdk.language".into(), language.to_owned());
        }
    }
    /// A stored log record carries its exception's stack symbolicated, as the issue shows it.
    pub fn symbolicate_record(&self, fields: &mut Fields, ids: Option<&Fields>) {
        let Some(stack) = fields
            .get("exception.stacktrace")
            .filter(|s| !s.is_empty())
            .cloned()
        else {
            return;
        };
        let stack = self.js(stack, ids);
        let stack = if self.symbols_enabled && ios_language(self.language()) {
            symbols::dwarf::resolve(self.project, &stack, "ios")
        } else {
            stack
        };
        fields.insert("exception.stacktrace".into(), stack);
    }
    // R8 retraces the stored record's type and frames together; the issue keeps its own formatted trace.
    fn retrace_record(&self, fields: &mut Fields) -> bool {
        let stack = field(fields, "exception.stacktrace");
        if stack.is_empty() || !self.symbols_enabled || !android_language(self.language()) {
            return false;
        }
        let mut ty = field(fields, "exception.type");
        if ty.contains(['\r', '\n']) {
            ty = "";
        }
        let text = format!("{ty}\n{stack}");
        let retraced = self.android(text.clone());
        if retraced == text {
            return false;
        }
        let Some((line, trace)) = retraced.split_once('\n').filter(|(_, t)| !t.is_empty()) else {
            return false;
        };
        let restore = !ty.is_empty() && !line.is_empty();
        let (line, trace) = (line.to_owned(), trace.to_owned());
        fields.insert("exception.stacktrace".into(), trace);
        if restore {
            fields.insert("exception.type".into(), line);
        }
        true
    }
    pub fn log(
        &self,
        rows: &telemetry::Inserts<'_>,
        ts: u64,
        event: &str,
        body: &str,
        fields: &mut Fields,
        raw: &[KeyValue],
    ) -> Result<()> {
        let stack = match event {
            "exception" => {
                let stack = format_stack(
                    field(fields, "exception.type"),
                    field(fields, "exception.message"),
                    field(fields, "exception.stacktrace"),
                );
                self.native(self.android(stack))
            }
            "traceway.message" => {
                let text = if body.is_empty() {
                    field(fields, "exception.message")
                } else {
                    body
                };
                if text.is_empty() {
                    self.retrace_record(fields);
                    return Ok(());
                }
                text.to_owned()
            }
            _ => {
                self.retrace_record(fields);
                return Ok(());
            }
        };
        let mut stored = if self.client {
            client_resource(self.resource)
        } else {
            Fields::new()
        };
        stored.extend(fields.iter().map(|(k, v)| (k.clone(), v.clone())));
        for key in [
            "event.name",
            "exception.stacktrace",
            "traceway.exception.id",
        ] {
            stored.remove(key);
        }
        self.mark_language(&mut stored);
        if self.retrace_record(fields)
            && event == "exception"
            && let Some(ty) = fields.get("exception.type")
        {
            stored.insert("exception.type".into(), ty.clone());
        }
        let message = event == "traceway.message";
        let hash = fingerprint::hash(&stack, message);
        let id = match exception_id(raw) {
            Some(id) => id,
            None => Uuid::new_v5(
                &Uuid::parse_str(self.project).map_err(internal)?,
                format!("log|{ts}|{}|{}|{hash}", self.trace, self.span).as_bytes(),
            ),
        };
        self.write(
            rows,
            Issue {
                id,
                ts,
                stack,
                hash,
                message,
                kind: "",
                stored: &stored,
                session: session_id(&[raw, self.resource_raw]),
                version: string_attr(self.resource_raw, "service.version"),
            },
        )
    }

    pub fn span_events(
        &self,
        rows: &telemetry::Inserts<'_>,
        span: &Span,
        kind: &str,
        fields: &Fields,
    ) -> Result<()> {
        let mut stored = if self.client {
            let mut out = client_resource(self.resource);
            out.extend(fields.iter().map(|(k, v)| (k.clone(), v.clone())));
            out.remove("traceway.exception.id");
            out
        } else {
            fields.clone()
        };
        self.mark_language(&mut stored);
        let record = |ts, raw: &[KeyValue]| {
            let ty = string_attr(raw, "exception.type");
            let message = string_attr(raw, "exception.message");
            let stack = honeycomb(ty, message, raw).unwrap_or_else(|| {
                let mut stack = string_attr(raw, "exception.stacktrace").to_owned();
                if stack.is_empty() {
                    stack = android_frames(raw).unwrap_or_default();
                }
                format_stack(ty, message, &stack)
            });
            let stack = self.native(self.android(self.js(stack, symbols::ids(raw).as_ref())));
            let message = raw
                .iter()
                .find_map(|kv| match kv.value.as_ref()?.value.as_ref()? {
                    Field::BoolValue(b) if kv.key == "traceway.is_message" => Some(*b),
                    _ => None,
                })
                .unwrap_or_default();
            let hash = fingerprint::hash(&stack, message);
            self.write(
                rows,
                Issue {
                    id: exception_id(raw).unwrap_or_else(Uuid::new_v4),
                    ts,
                    stack,
                    hash,
                    message,
                    kind,
                    stored: &stored,
                    session: session_id(&[raw, &span.attributes, self.resource_raw]),
                    version: self.version,
                },
            )
        };
        let mut found = false;
        for event in span.events.iter().filter(|e| e.name == "exception") {
            found = true;
            record(event.time_unix_nano, &event.attributes)?;
        }
        if !found && spans::has_exception(&span.attributes) {
            record(span.start_time_unix_nano, &span.attributes)?;
        }
        Ok(())
    }

    fn write(&self, rows: &telemetry::Inserts<'_>, issue: Issue<'_>) -> Result<()> {
        if !self.events.allowed() {
            return Ok(());
        }
        let recorded = if issue.ts == 0 || issue.ts > 4_294_967_295_000_000_000 {
            now()
        } else {
            otel_time(issue.ts)
        };
        rows.add(
            "exceptions_v2",
            EXCEPTION,
            telemetry::params![
                issue.id.to_string(),
                self.project,
                self.trace,
                self.span,
                issue.kind,
                issue.hash,
                issue.stack,
                recorded,
                json!(issue.stored),
                issue.version,
                string_attr(self.resource_raw, "service.name"),
                issue.message,
                issue.session
            ],
        )?;
        self.events
            .add(issue.hash, &issue.stack, issue.version, issue.message);
        Ok(())
    }
}
/// The columns of an occurrence, in the order every writer binds them.
pub const EXCEPTION: &str = "id,project_id,trace_id,span_id,trace_type,exception_hash,stack_trace,recorded_at,attributes,app_version,server_name,is_message,session_id";
struct Issue<'a> {
    id: Uuid,
    ts: u64,
    stack: String,
    hash: String,
    message: bool,
    kind: &'a str,
    stored: &'a Fields,
    session: Option<String>,
    version: &'a str,
}

#[derive(Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
struct Search {
    from_date: String,
    to_date: String,
    search: String,
    search_type: String,
    order_by: String,
    include_archived: bool,
    pagination: groups::Page,
}
const SEARCH: gobind::Fields = &[
    ("fromDate", Go::Time),
    ("toDate", Go::Time),
    ("orderBy", Go::Text),
    ("pagination", gobind::PAGE),
    ("search", Go::Text),
    ("searchType", Go::Text),
    ("includeArchived", Go::Flag),
];
const PAGE: gobind::Fields = &[("pagination", gobind::PAGE)];
const CHANGE: gobind::Fields = &[("hashes", Go::Texts), ("resolvePages", Go::Flag)];

const BASE: &str = "exception-stack-traces";

pub fn read_path(path: &str) -> bool {
    match path.split('/').collect::<Vec<_>>().as_slice() {
        [BASE] | [BASE, "by-id", _] => true,
        [BASE, hash] => !matches!(*hash, "archive" | "unarchive"),
        _ => false,
    }
}

fn occurrence(r: &telemetry::Row) -> telemetry::Result<Value> {
    let mut row = json!({
        "id":r.get::<_,String>("id")?, "projectId":r.get::<_,String>("project_id")?,
        "traceId":r.get::<_,String>("trace_id")?, "spanId":r.get::<_,String>("span_id")?,
        "traceType":r.get::<_,String>("trace_type")?, "exceptionHash":r.get::<_,String>("exception_hash")?,
        "stackTrace":r.get::<_,String>("stack_trace")?, "recordedAt":display_date(r.get("recorded_at")?),
        "attributes":r.get::<_, crate::go_json::Column>("attributes").map(|c| c.0)?, "appVersion":r.get::<_,String>("app_version")?,
        "serverName":r.get::<_,String>("server_name")?, "isMessage":r.get::<_,bool>("is_message")?
    });
    if let Some(session) = r.get::<_, Option<String>>("session_id")? {
        row["sessionId"] = json!(session)
    }
    if row["attributes"] == json!({}) {
        row["attributes"] = Value::Null
    }
    Ok(row)
}

const STACK: &str = if cfg!(feature = "pgch") {
    "argMax(stack_trace,recorded_at)"
} else if cfg!(feature = "duckdb") {
    "arg_max(stack_trace,recorded_at)"
} else {
    "stack_trace"
};
pub fn read(app: &App, c: &Call, project: &str) -> Result {
    listing(app, &c.path, &c.body, project, false, true)
}
pub fn list(app: &App, path: &str, body: &[u8], project: &str, org: bool) -> Result {
    listing(app, path, body, project, org, false)
}
// `traced` adds the loading spans of Go's exception pages.
fn listing(app: &App, path: &str, body: &[u8], project: &str, org: bool, traced: bool) -> Result {
    let missing = || err(404, "Exception not found");
    if let Some(id) = path.strip_prefix("exception-stack-traces/by-id/") {
        let id =
            Uuid::parse_str(&gobind::unescape(id)).map_err(|_| err(400, "Invalid exception id"))?;
        let at = crate::go_json::from_slice::<Value>(body)
            .ok()
            .and_then(|v| {
                v["recordedAt"]
                    .as_str()
                    .and_then(|at| gobind::time(at).ok())
            });
        let db = app.view(None)?;
        let loading = traced.then(|| monitoring::span("loading exception by id"));
        let _failing = traced.then(|| monitoring::error_context("error loading the exception"));
        let item = db
            .query_row(
                "SELECT * FROM exceptions_v2 WHERE project_id=? AND id=?
            ORDER BY recorded_at=? DESC LIMIT 1",
                telemetry::params![project, id.to_string(), at.map(stamp)],
                occurrence,
            )
            .optional()?;
        drop(loading);
        let item = item.ok_or_else(missing)?;
        let mut reply = json!({"exception":item});
        drop(db);
        attach(app, project, &item, &mut reply);
        return Ok(crate::go_json::sorted(reply));
    }
    if let Some(hash) = path.strip_prefix("exception-stack-traces/") {
        let hash = &gobind::unescape(hash);
        let q = gobind::read(body, "ExceptionDetailRequest", PAGE).unwrap_or(Search {
            pagination: groups::Page {
                page: 1,
                page_size: 20,
            },
            ..Search::default()
        });
        let (size, offset) = (q.pagination.page_size, q.pagination.offset()?);
        let db = app.view(None)?;
        let loading = traced.then(|| monitoring::span("loading exception by hash"));
        let _failing = traced.then(|| monitoring::error_context("error loading the group"));
        let group=db.query_row(&format!("SELECT {STACK}, MAX(recorded_at), MIN(recorded_at), COUNT(*)
            FROM exceptions_v2 WHERE project_id=? AND exception_hash=? GROUP BY exception_hash"),
            [project,hash], |r| Ok(json!({"exceptionHash":hash,"stackTrace":r.get::<_,String>(0)?,
            "lastSeen":display_date(r.get(1)?),"firstSeen":display_date(r.get(2)?),"count":r.get::<_,usize>(3)?})))
            .optional()?.ok_or_else(missing)?;
        let rows=db.prepare_cached("SELECT * FROM exceptions_v2 WHERE project_id=? AND exception_hash=? ORDER BY recorded_at DESC LIMIT ? OFFSET ?")?
            .query_map(telemetry::params![project,hash,size,offset],occurrence)?.collect::<telemetry::Result<Vec<_>>>()?;
        drop(loading);
        let total = group["count"].as_u64().unwrap() as usize;
        drop(db);
        let mut reply = json!({"group":group,"pagination":q.pagination.response(total)});
        if let Some(item) = rows.first() {
            attach(app, project, item, &mut reply);
        }
        reply["occurrences"] = Value::Array(rows);
        crate::go_json::order(
            &mut reply,
            &[
                "group",
                "occurrences",
                "pagination",
                "sessionRecording",
                "relatedEntity",
                "sessionId",
            ],
        );
        return Ok(reply);
    }
    let q: Search = if org {
        parse(body)?
    } else {
        gobind::read(body, "ExceptionSearchRequest", SEARCH)?
    };
    let offset = if org && q.pagination.page == 1 && q.pagination.page_size <= 1000 {
        0
    } else {
        q.pagination.offset()?
    };
    let size = q.pagination.page_size;
    let db = app.view(None)?;
    let from = stamp(date(&q.from_date)?);
    let to = stamp(date(&q.to_date)?);
    let column = match q.order_by.trim_end_matches("_asc") {
        "last_seen" => "last_seen",
        "first_seen" => "first_seen",
        _ => "n",
    };
    let direction = if q.order_by.ends_with("_asc") {
        "ASC"
    } else {
        "DESC"
    };
    let kind = match q.search_type.as_str() {
        "messages" => Some(true),
        "issues" => Some(false),
        _ => None,
    };
    let grouped = if cfg!(feature = "pgch") {
        "FROM exceptions_v2 e LEFT JOIN (SELECT exception_hash,MAX(archived_at) AS cutoff
        FROM archived_exceptions WHERE project_id=?1 GROUP BY exception_hash) a USING (exception_hash)
        WHERE e.project_id=?1 AND e.recorded_at BETWEEN ?2 AND ?3
          AND (?4='' OR position(lower(e.stack_trace),lower(?4))>0)
          AND (?5 IS NULL OR e.is_message=?5) GROUP BY exception_hash
        HAVING ?6 OR MAX(e.recorded_at)>MAX(a.cutoff)"
    } else {
        "FROM exceptions_v2 e
        WHERE project_id=?1 AND recorded_at BETWEEN ?2 AND ?3
          AND (?4='' OR instr(lower(stack_trace),lower(?4))>0)
          AND (?5 IS NULL OR is_message=?5) GROUP BY exception_hash
        HAVING ?6 OR MAX(recorded_at)>COALESCE((SELECT MAX(a.archived_at) FROM archived_exceptions a
            WHERE a.project_id=?1 AND a.exception_hash=e.exception_hash),'0001-01-01')"
    };
    let loading = traced.then(|| monitoring::span("loading grouped exceptions"));
    let failing = traced.then(|| monitoring::error_context("error loading exceptions"));
    let total: usize = db.query_row(
        &format!("SELECT COUNT(*) FROM (SELECT 1 {grouped})"),
        telemetry::params![project, from, to, q.search, kind, q.include_archived],
        |r| r.get(0),
    )?;
    let sql=format!("SELECT exception_hash,{STACK},MIN(recorded_at) AS first_seen,MAX(recorded_at) AS last_seen,COUNT(*) AS n
        {grouped} ORDER BY {column} {direction}, exception_hash LIMIT ?7 OFFSET ?8");
    let mut stmt = db.prepare_cached(&sql)?;
    let mut rows = stmt.query(telemetry::params![
        project,
        from,
        to,
        q.search,
        kind,
        q.include_archived,
        size,
        offset
    ])?;
    let mut groups = Vec::new();
    while let Some(row) = rows.next()? {
        groups.push((
            row.get::<_, String>(0)?,
            row.get::<_, String>(1)?,
            display_date(row.get(2)?),
            display_date(row.get(3)?),
            row.get::<_, u64>(4)?,
        ));
    }
    drop(rows);
    drop(stmt);
    drop(loading);
    drop(failing);
    let trends = (traced && !groups.is_empty()).then(|| monitoring::span("loading hourly trends"));
    let _failing = traced.then(|| monitoring::error_context("error loading trends"));
    let points = if org {
        HashMap::new()
    } else {
        let hashes: Vec<&str> = groups.iter().map(|g| g.0.as_str()).collect();
        hourly(&db, project, &hashes)?
    };
    drop(trends);
    let mut data = Vec::new();
    for (hash, stack, first, last, count) in groups {
        let mut item = json!({"exceptionHash":hash,"stackTrace":stack,
            "lastSeen":last,"firstSeen":first,"count":count});
        if let Some(points) = points.get(&hash) {
            item["hourlyTrend"] = json!(points);
        }
        data.push(item);
    }
    Ok(json!({"data":go_list(data),"pagination":q.pagination.response(total)}))
}
/// The last day of each group, by hour (Go's GetHourlyTrendForHashes): hashes without
/// occurrences are left out.
pub fn hourly(
    db: &telemetry::Connection,
    project: &str,
    hashes: &[&str],
) -> Result<HashMap<String, Vec<Value>>> {
    let end = Utc::now();
    let start = stamp(end - chrono::Duration::days(1));
    let end = stamp(end);
    let mut out = HashMap::<_, Vec<_>>::new();
    if hashes.is_empty() {
        return Ok(out);
    }
    let marks = vec!["?"; hashes.len()].join(",");
    let mut args = vec![project, &start, &end];
    args.extend(hashes);
    let mut stmt = db.prepare(&format!(
        "SELECT exception_hash,replace(substr(CAST(recorded_at AS VARCHAR),1,13),' ','T') AS hour,COUNT(*) FROM exceptions_v2
        WHERE project_id=? AND recorded_at BETWEEN ? AND ? AND exception_hash IN ({marks}) GROUP BY exception_hash,hour ORDER BY exception_hash,hour"
    ))?;
    let mut rows = stmt.query(telemetry::params_from_iter(args))?;
    while let Some(r) = rows.next()? {
        out.entry(r.get(0)?).or_default().push(json!({
            "timestamp":format!("{}:00:00Z",r.get::<_,String>(1)?),"count":r.get::<_,u64>(2)?
        }));
    }
    Ok(out)
}

pub fn archive(app: &App, c: &Call, p: &account::Project, user: &auth::Identity) -> Result {
    if p.readonly {
        return Err(err(403, "Access denied"));
    }
    #[derive(Default, Deserialize)]
    #[serde(default, rename_all = "camelCase")]
    struct Change {
        hashes: Vec<String>,
        resolve_pages: bool,
    }
    let change: Change = gobind::read(&c.body, "ArchiveRequest", CHANGE)?;
    let archive = c.path.ends_with("/archive");
    if change.hashes.is_empty() {
        return Err(err(400, "hashes array is required"));
    }
    if change.hashes.len() > 100 {
        return Err(validation(if archive {
            "a maximum of 100 issues can be archived at once"
        } else {
            "a maximum of 100 issues can be unarchived at once"
        }));
    }
    let at = now();
    {
        let mut store = app.store()?;
        let tx = store.transaction()?;
        for hash in &change.hashes {
            if archive {
                tx.prepare_cached("INSERT OR REPLACE INTO archived_exceptions(project_id,exception_hash,archived_at) VALUES(?,?,?)")?.execute(telemetry::params![p.id,hash,at])?;
            } else {
                tx.prepare_cached(
                    "DELETE FROM archived_exceptions WHERE project_id=? AND exception_hash=?",
                )?
                .execute([&p.id, hash])?;
            }
        }
        tx.commit()?;
    }
    if !archive {
        return Ok(json!({"unarchived":change.hashes.len()}));
    }
    let mut resolved = 0;
    if change.resolve_pages {
        let mut db = app.db()?;
        let tx = db.transaction()?;
        for hash in &change.hashes {
            let pages=tx.prepare_cached("UPDATE pages SET status='resolved',resolved_by=?1,resolved_at=?2,next_escalation_at=NULL,updated_at=?2
                    WHERE project_id=?3 AND status<>'resolved' AND rule_type IN ('new_error','error_regression')
                    AND substr(dedup_key,-length(?4)-1)='|'||?4 RETURNING id")?
                    .query_map(params![user.id,at,p.id,hash],|r|r.get::<_,i64>(0))?.collect::<rusqlite::Result<Vec<_>>>()?;
            resolved += pages.len();
            for page in pages {
                let ids=tx.prepare_cached("UPDATE notification_outbox SET status='cancelled',sent_at=?
                        WHERE cancel_key=? AND status IN ('pending','sending') RETURNING page_notification_id")?
                        .query_map(params![at,format!("page:{page}")],|r|r.get::<_,Option<i64>>(0))?.collect::<rusqlite::Result<Vec<_>>>()?;
                for id in ids.into_iter().flatten() {
                    tx.prepare_cached("UPDATE page_notifications SET status='cancelled',sent_at=? WHERE id=? AND status='pending'")?.execute(params![at,id])?;
                }
            }
        }
        tx.commit()?;
    }
    Ok(json!({"archived":change.hashes.len(),"resolvedPages":resolved}))
}

fn attach(app: &App, p: &str, item: &Value, response: &mut Value) {
    if let Some(session) = item.get("sessionId") {
        response["sessionId"] = session.clone()
    }
    match owner(app, p, item) {
        Ok(Some(entity)) => response["relatedEntity"] = entity,
        Ok(None) => {}
        Err(e) => monitoring::capture_error(
            &format!(
                "failed to find the related entity of exception {}",
                item["id"].as_str().unwrap_or_default()
            ),
            &e.1,
        ),
    }
    if let Some(id) = item["id"].as_str()
        && let Ok(Some(clip)) = sessions::clip(app, p, id)
    {
        response["sessionRecording"] = clip;
    }
}

pub(crate) fn owner(app: &App, p: &str, item: &Value) -> Result<Option<Value>> {
    let s = |k: &str| item[k].as_str().unwrap_or_default();
    let trace = s("traceId");
    let span = s("spanId");
    if trace.is_empty() || span.is_empty() {
        return Ok(None);
    }
    let db = app.view(None)?;
    let at = date(s("recordedAt"))?;
    let lookback = chrono::Duration::hours(24);
    let from = stamp(at.checked_sub_signed(lookback).ok_or_else(invalid)?);
    let to = stamp(at.checked_add_signed(lookback).ok_or_else(invalid)?);
    let mut owners = HashMap::new();
    // The last of several on one span owns it, so an endpoint comes before a task and an AI trace.
    for (kind, table, name, status) in [
        ("ai_trace", "ai_traces_v2", "trace_name", "0"),
        ("task", "tasks_v2", "task_name", "0"),
        ("endpoint", "endpoints_v2", "endpoint", "status_code"),
    ] {
        let mut stmt = db.prepare(&format!("SELECT span_id,id,{name},duration,recorded_at,{status} FROM {table}
            WHERE project_id=? AND trace_id=? AND recorded_at BETWEEN ? AND ? ORDER BY {table}.recorded_at"))?;
        let mut rows = stmt.query(telemetry::params![p, trace, from, to])?;
        while let Some(r) = rows.next()? {
            let info = json!({"traceType":kind,"id":r.get::<_,String>(1)?,"name":r.get::<_,String>(2)?,"statusCode":r.get::<_,i64>(5)?,"duration":r.get::<_,i64>(3)?,"recordedAt":display_date(r.get(4)?),"traceId":trace});
            owners.insert(r.get::<_, String>(0)?, info);
        }
    }
    if owners.is_empty() || owners.contains_key(span) {
        return Ok(owners.remove(span));
    }
    let mut parents = details::graph::parents(&db, [p, trace, &from, &to])?;
    let mut current = span.to_owned();
    for _ in 0..10_000 {
        let Some(next) = parents.remove(&current) else {
            break;
        };
        if next.is_empty() {
            break;
        }
        if let Some(info) = owners.remove(&next) {
            return Ok(Some(info));
        }
        current = next;
    }
    Ok(None)
}
