use super::*;
#[cfg(feature = "duckdb")]
use duckdb::OptionalExt;
use ingest::{attrs, otel_time};
use opentelemetry_proto::tonic::trace::v1::Span;
use std::collections::BTreeMap;
type Fields = BTreeMap<String, String>;

fn field<'a>(fields: &'a Fields, key: &str) -> &'a str {
    fields.get(key).map(String::as_str).unwrap_or_default()
}

fn format_stack(fields: &Fields) -> String {
    let ty = field(fields, "exception.type");
    let message = field(fields, "exception.message");
    let stack = field(fields, "exception.stacktrace");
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

pub struct Source<'a> {
    pub events: &'a monitor::Events,
    pub symbols_enabled: bool,
    pub project: &'a str,
    pub scope: &'a str,
    pub debug_ids: Option<Fields>,
    pub trace: &'a str,
    pub span: &'a str,
    pub resource: &'a Fields,
}
impl Source<'_> {
    fn stack(&self, fields: &Fields, ids: Option<&Fields>) -> String {
        let stack = format_stack(fields);
        let language = field(self.resource, "telemetry.sdk.language");
        let lang = language.trim().to_ascii_lowercase();
        if self.symbols_enabled && matches!(lang.as_str(), "ios" | "swift" | "dart") {
            return symbols::dwarf::resolve(self.project, &stack, &lang);
        }
        if matches!(
            language.trim().to_ascii_lowercase().as_str(),
            "java" | "android" | "kotlin"
        ) {
            symbols::android(
                self.project,
                field(self.resource, "app.debug.proguard_uuid"),
                &stack,
            )
        } else if symbols::js(language, self.scope) {
            symbols::resolve(self.project, &stack, ids.or(self.debug_ids.as_ref()), true)
        } else {
            stack
        }
    }
    pub fn log(
        &self,
        db: &telemetry::Connection,
        ts: u64,
        event: &str,
        body: &str,
        fields: &Fields,
    ) -> Result<()> {
        let stack = match event {
            "exception" => self.stack(fields, None),
            "traceway.message" => {
                let text = if body.is_empty() {
                    field(fields, "exception.message")
                } else {
                    body
                };
                if text.is_empty() {
                    return Ok(());
                }
                text.to_owned()
            }
            _ => return Ok(()),
        };
        let mut stored = fields.clone();
        for key in [
            "event.name",
            "exception.stacktrace",
            "traceway.exception.id",
        ] {
            stored.remove(key);
        }
        self.write(
            db,
            Issue {
                ts,
                stack,
                message: event == "traceway.message",
                kind: None,
                fields,
                stored: &stored,
            },
        )
    }

    pub fn span_events(
        &self,
        db: &telemetry::Connection,
        span: &Span,
        kind: &str,
        fields: &Fields,
    ) -> Result<()> {
        let record = |ts, own: &Fields, ids: Option<Fields>| {
            self.write(
                db,
                Issue {
                    ts,
                    stack: self.stack(own, ids.as_ref()),
                    message: field(own, "traceway.is_message") == "true",
                    kind: Some(kind),
                    fields: own,
                    stored: fields,
                },
            )
        };
        let mut found = false;
        for event in span.events.iter().filter(|e| e.name == "exception") {
            found = true;
            record(
                event.time_unix_nano,
                &attrs(&event.attributes),
                symbols::ids(&event.attributes),
            )?;
        }
        if !found
            && span.attributes.iter().any(|a| {
                matches!(
                    a.key.as_str(),
                    "exception.type" | "exception.message" | "exception.stacktrace"
                )
            })
        {
            let own = attrs(&span.attributes);
            if [
                "exception.type",
                "exception.message",
                "exception.stacktrace",
            ]
            .iter()
            .any(|k| !field(&own, k).is_empty())
            {
                record(span.start_time_unix_nano, &own, None)?;
            }
        }
        Ok(())
    }

    fn write(&self, db: &telemetry::Connection, issue: Issue<'_>) -> Result<()> {
        let Issue {
            ts,
            stack,
            message,
            kind,
            fields,
            stored,
        } = issue;
        let hash = fingerprint::hash(&stack, message);
        let id = match Uuid::parse_str(field(fields, "traceway.exception.id")) {
            Ok(id) => id,
            Err(_) if kind.is_some() => Uuid::new_v4(),
            Err(_) => Uuid::new_v5(
                &Uuid::parse_str(self.project).map_err(internal)?,
                format!("log|{ts}|{}|{}|{hash}", self.trace, self.span).as_bytes(),
            ),
        };
        let session = [fields, stored, self.resource]
            .iter()
            .find_map(|f| Uuid::parse_str(field(f, "session.id")).ok())
            .map(|v| v.to_string());
        let recorded = if ts == 0 || ts > 4_294_967_295_000_000_000 {
            now()
        } else {
            otel_time(ts)
        };
        db.prepare_cached("INSERT INTO exceptions_v2
            (id, project_id, trace_id, span_id, trace_type, exception_hash, stack_trace, recorded_at,
            attributes, app_version, server_name, is_message, session_id) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)")?
            .execute(telemetry::params![id.to_string(),self.project,self.trace,self.span,kind.unwrap_or_default(),hash,stack,recorded,json!(stored),field(self.resource,"service.version"),field(self.resource,"service.name"),message,session])?;
        self.events.add(hash);
        Ok(())
    }
}
struct Issue<'a> {
    ts: u64,
    stack: String,
    message: bool,
    kind: Option<&'a str>,
    fields: &'a Fields,
    stored: &'a Fields,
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
    recorded_at: Option<DateTime<Utc>>,
}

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
        "attributes":r.get::<_,Value>("attributes")?, "appVersion":r.get::<_,String>("app_version")?,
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
    list(app, &c.path, &c.body, project, false)
}
pub fn list(app: &App, path: &str, body: &[u8], project: &str, org: bool) -> Result {
    let q: Search = parse(body)?;
    let db = app.store()?;
    let missing = || err(404, "Exception not found");
    if let Some(id) = path.strip_prefix("exception-stack-traces/by-id/") {
        let id = Uuid::parse_str(id).map_err(|_| err(400, "Invalid exception id"))?;
        let item = db
            .query_row(
                "SELECT * FROM exceptions_v2 WHERE project_id=? AND id=?
            ORDER BY recorded_at=? DESC LIMIT 1",
                telemetry::params![project, id.to_string(), q.recorded_at.map(stamp)],
                occurrence,
            )
            .optional()?
            .ok_or_else(missing)?;
        let mut reply = json!({"exception":item});
        drop(db);
        attach(app, project, &item, &mut reply);
        return Ok(reply);
    }
    let offset = if org && q.pagination.page == 1 && q.pagination.page_size <= 1000 {
        0
    } else {
        q.pagination.offset()?
    };
    let size = q.pagination.page_size;
    if let Some(hash) = path.strip_prefix("exception-stack-traces/") {
        let group=db.query_row(&format!("SELECT {STACK}, MAX(recorded_at), MIN(recorded_at), COUNT(*)
            FROM exceptions_v2 WHERE project_id=? AND exception_hash=? GROUP BY exception_hash"),
            [project,hash], |r| Ok(json!({"exceptionHash":hash,"stackTrace":r.get::<_,String>(0)?,
            "lastSeen":display_date(r.get(1)?),"firstSeen":display_date(r.get(2)?),"count":r.get::<_,usize>(3)?})))
            .optional()?.ok_or_else(missing)?;
        let rows=db.prepare_cached("SELECT * FROM exceptions_v2 WHERE project_id=? AND exception_hash=? ORDER BY recorded_at DESC LIMIT ? OFFSET ?")?
            .query_map(telemetry::params![project,hash,size,offset],occurrence)?.collect::<telemetry::Result<Vec<_>>>()?;
        let total = group["count"].as_u64().unwrap() as usize;
        drop(db);
        let mut reply = json!({"group":group,"pagination":q.pagination.response(total)});
        if let Some(item) = rows.first() {
            attach(app, project, item, &mut reply);
        }
        reply["occurrences"] = Value::Array(rows);
        return Ok(reply);
    }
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
    let end = Utc::now();
    let start = stamp(end - chrono::Duration::days(1));
    let end = stamp(end);
    let mut trend=db.prepare_cached("SELECT replace(substr(CAST(recorded_at AS VARCHAR),1,13),' ','T') AS hour,COUNT(*) FROM exceptions_v2
        WHERE project_id=? AND exception_hash=? AND recorded_at BETWEEN ? AND ? GROUP BY hour ORDER BY hour")?;
    let mut data = Vec::new();
    while let Some(row) = rows.next()? {
        let hash: String = row.get(0)?;
        let points=trend.query_map([project,&hash,&start,&end],|r|Ok(json!({
            "timestamp":format!("{}:00:00Z",r.get::<_,String>(0)?),"count":r.get::<_,u64>(1)?
        })))?.collect::<telemetry::Result<Vec<_>>>()?;
        let mut item = json!({"exceptionHash":hash,"stackTrace":row.get::<_,String>(1)?,
            "firstSeen":display_date(row.get(2)?),"lastSeen":display_date(row.get(3)?),
            "count":row.get::<_,u64>(4)?});
        if !points.is_empty() {
            item["hourlyTrend"] = json!(points);
        }
        data.push(item);
    }
    Ok(json!({"data":data,"pagination":q.pagination.response(total)}))
}

pub fn archive(app: &App, c: &Call, p: &account::Project, user: &auth::Identity) -> Result {
    account::agent_write(app, c, p, user, 200, || {
        if p.readonly {
            return Err(err(403, "Access denied"));
        }
        #[derive(Default, Deserialize)]
        #[serde(default, rename_all = "camelCase")]
        struct Change {
            hashes: Vec<String>,
            resolve_pages: bool,
        }
        let change: Change = parse(&c.body)?;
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
    })
}

fn attach(app: &App, p: &str, item: &Value, response: &mut Value) {
    if let Some(session) = item.get("sessionId") {
        response["sessionId"] = session.clone()
    }
    if let Ok(Some(entity)) = owner(app, p, item) {
        response["relatedEntity"] = entity
    }
    if let Some(id) = item["id"].as_str()
        && let Ok(Some(clip)) = sessions::clip(app, p, id)
    {
        response["sessionRecording"] = clip;
    }
}

fn owner(app: &App, p: &str, item: &Value) -> Result<Option<Value>> {
    let s = |k: &str| item[k].as_str().unwrap_or_default();
    let trace = s("traceId");
    let span = s("spanId");
    if trace.is_empty() || span.is_empty() {
        return Ok(None);
    }
    let db = app.store()?;
    let at = date(s("recordedAt"))?;
    let lookback = chrono::Duration::hours(24);
    let from = stamp(at.checked_sub_signed(lookback).ok_or_else(invalid)?);
    let to = stamp(at.checked_add_signed(lookback).ok_or_else(invalid)?);
    let window =
        "WHERE project_id=? AND trace_id=? AND recorded_at BETWEEN ? AND ? ORDER BY recorded_at";
    let mut owners = HashMap::new();
    for (kind, table, name, status) in [
        ("endpoint", "endpoints_v2", "endpoint", "status_code"),
        ("task", "tasks_v2", "task_name", "0"),
        ("ai_trace", "ai_traces_v2", "trace_name", "0"),
    ] {
        let mut stmt = db.prepare(&format!(
            "SELECT span_id,id,{name},duration,recorded_at,{status} FROM {table} {window}"
        ))?;
        let mut rows = stmt.query(telemetry::params![p, trace, from, to])?;
        while let Some(r) = rows.next()? {
            let key: String = r.get(0)?;
            let info = json!({"id":r.get::<_,String>(1)?,"traceId":trace,"traceType":kind,"name":r.get::<_,String>(2)?,"duration":r.get::<_,i64>(3)?,"recordedAt":display_date(r.get(4)?),"statusCode":r.get::<_,i64>(5)?});
            if key == span {
                return Ok(Some(info));
            }
            owners.entry(key).or_insert(info);
        }
    }
    if owners.is_empty() {
        return Ok(None);
    }
    let mut stmt = db.prepare(&format!(
        "SELECT span_id,parent_span_id FROM spans_v2 {window}"
    ))?;
    let mut parents = stmt
        .query_map(telemetry::params![p, trace, from, to], |r| {
            Ok((r.get::<_, String>(0)?, r.get::<_, String>(1)?))
        })?
        .collect::<telemetry::Result<HashMap<_, _>>>()?;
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
