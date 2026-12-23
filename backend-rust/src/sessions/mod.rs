use super::*;
use chrono::Duration as Delta;
use std::collections::BTreeMap;
mod list;
mod timeline;
pub mod visitor;

const MAX: Delta = Delta::minutes(65);
const IDLE: Delta = Delta::minutes(15);
type Time = DateTime<Utc>;
type Attributes = BTreeMap<String, String>;
pub struct Session {
    pub id: String,
    pub start: Time,
    pub end: Option<Time>,
    pub duration: i64,
    pub attrs: Attributes,
    pub version: String,
    pub server: String,
}
#[derive(Default)]
pub struct Batch(BTreeMap<String, Session>);
impl Batch {
    pub fn record(
        &mut self,
        event: &str,
        ts: u64,
        fields: &Attributes,
        res: &Attributes,
        scope: &str,
        scope_version: &str,
    ) {
        if !matches!(
            event,
            "session.start" | "session.end" | "traceway.session.update"
        ) {
            return;
        }
        let Some(id) = fields
            .get("session.id")
            .filter(|s| !s.is_empty())
            .or_else(|| res.get("session.id").filter(|s| !s.is_empty()))
            .and_then(|s| Uuid::parse_str(s).ok())
            .filter(|id| !id.is_nil())
        else {
            return;
        };
        let id = id.to_string();
        let at = if ts == 0 || ts > 4_294_967_295_000_000_000 {
            Utc::now()
        } else {
            DateTime::from_timestamp_nanos(ts as i64)
        };
        let start = fields
            .get("traceway.session.started_at")
            .and_then(|s| {
                s.parse::<i64>()
                    .ok()
                    .and_then(DateTime::from_timestamp_millis)
                    .or_else(|| date(s).ok())
            })
            .filter(|t| *t >= at - Delta::days(1) && *t <= at + Delta::minutes(5));
        if start.is_none() && event != "session.start" {
            return;
        }
        let start = start.unwrap_or(at);
        let mut attrs = issues::client_resource(res);
        attrs.extend(fields.clone());
        attrs.retain(|k, _| {
            !k.starts_with("traceway.session.")
                && !matches!(k.as_str(), "session.id" | "event.name")
        });
        if matches!(
            scope,
            "@tracewayapp/frontend"
                | "traceway-flutter"
                | "traceway-ios"
                | "traceway-android"
                | "@tracewayapp/react-native"
        ) && !scope_version.is_empty()
        {
            attrs.insert("traceway.sdk.name".into(), scope.into());
            attrs.insert("traceway.sdk.version".into(), scope_version.into());
        }
        let end = if event == "session.end" {
            Some(at)
        } else {
            self.0.get(&id).and_then(|s| s.end)
        };
        let duration = end
            .and_then(|t| (t - start).num_nanoseconds())
            .unwrap_or_default()
            .max(0);
        self.0.insert(
            id.clone(),
            Session {
                id,
                start,
                end,
                duration,
                attrs,
                version: res.get("service.version").cloned().unwrap_or_default(),
                server: res.get("service.name").cloned().unwrap_or_default(),
            },
        );
    }
    pub fn write(self, db: &telemetry::Connection, p: &str, ip: IpAddr) -> Result<()> {
        let mut sessions = self.0.into_values().collect::<Vec<_>>();
        for s in &mut sessions {
            s.attrs.insert("client.ip".into(), ip.to_string());
        }
        save(db, p, sessions, &ip.to_string())
    }
}
// Rows are ranked by version in ClickHouse, and one that records an end ranks above every one that does
// not: an update that missed an end written at the same moment must not survive it.
const END_LEAD: Delta = Delta::days(100 * 365);
/// Stores the sessions. An end that is recorded stays when a later update comes without one.
pub fn save(db: &telemetry::Connection, p: &str, mut rows: Vec<Session>, ip: &str) -> Result<()> {
    if cfg!(feature = "pgch") {
        // ClickHouse keeps both times as DateTime and refuses to compare one with a time it cannot hold.
        let held = |t: Time| {
            t.clamp(
                Time::UNIX_EPOCH,
                Time::UNIX_EPOCH + Delta::seconds(u32::MAX.into()),
            )
        };
        for s in &mut rows {
            s.start = held(s.start);
            s.end = s.end.map(held);
        }
    }
    let mut ends = recorded_ends(db, p, &rows)?;
    let (column, value) = if cfg!(feature = "pgch") {
        (",version", ",?")
    } else {
        ("", "")
    };
    let mut stmt = db.prepare_cached(&format!("INSERT INTO sessions(id,project_id,started_at,ended_at,duration,client_ip,attributes,app_version,server_name,trace_id{column})
        VALUES(?,?,?,?,?,?,?,?,?,?{value}) ON CONFLICT(id) DO UPDATE SET ended_at=coalesce(excluded.ended_at,sessions.ended_at),
        duration=CASE WHEN excluded.duration>0 THEN excluded.duration ELSE sessions.duration END,
        attributes=excluded.attributes,app_version=excluded.app_version,server_name=excluded.server_name,trace_id=''
        WHERE sessions.project_id=excluded.project_id"))?;
    for s in rows {
        let mut end = s.end.map(stamp);
        let mut duration = s.duration;
        if end.is_none()
            && let Some(stored) = ends.remove(&(s.id.clone(), s.start.timestamp()))
        {
            (end, duration) = (Some(stored.0), stored.1)
        }
        let attrs = json!(s.attrs);
        let start = stamp(s.start);
        if cfg!(feature = "pgch") {
            let lead = end.as_ref().map_or(Delta::zero(), |_| END_LEAD);
            let version = stamp(Utc::now() + lead);
            stmt.execute(telemetry::params![
                s.id, p, start, end, duration, ip, attrs, s.version, s.server, "", version
            ])?;
        } else {
            stmt.execute(telemetry::params![
                s.id, p, start, end, duration, ip, attrs, s.version, s.server, ""
            ])?;
        }
    }
    Ok(())
}
type Ends = HashMap<(String, i64), (String, i64)>;
/// ClickHouse has no upsert: the end and duration it holds for each session that arrives without one, by
/// the id and start (in whole seconds, as stored) that make a row.
fn recorded_ends(db: &telemetry::Connection, p: &str, rows: &[Session]) -> Result<Ends> {
    let open = rows.iter().filter(|s| s.end.is_none()).collect::<Vec<_>>();
    let starts = || open.iter().map(|s| s.start);
    let (Some(first), Some(last)) = (starts().min(), starts().max()) else {
        return Ok(Ends::new());
    };
    if !cfg!(feature = "pgch") {
        return Ok(Ends::new());
    }
    let sql = format!(
        "SELECT toString(id),toUnixTimestamp(started_at),argMax(assumeNotNull(ended_at),version),argMax(duration,version) FROM sessions
         WHERE project_id=? AND started_at BETWEEN ? AND ? AND id IN ({}) AND ended_at IS NOT NULL GROUP BY id,started_at",
        vec!["?"; open.len()].join(",")
    );
    let window = [p.into(), stamp(first - Delta::seconds(1)), stamp(last)];
    let args = window.into_iter().chain(open.iter().map(|s| s.id.clone()));
    let mut stmt = db.prepare(&sql)?;
    let mut rows = stmt.query(telemetry::params_from_iter(args))?;
    let mut ends = Ends::new();
    while let Some(r) = rows.next()? {
        ends.insert((r.get(0)?, r.get(1)?), (r.get(2)?, r.get(3)?));
    }
    Ok(ends)
}
struct Segment {
    path: String,
    activity: Time,
    received: Time,
}
/// A session's telemetry is read within a day of its start, which keeps the read to a few partitions.
fn day_around(at: Time) -> Result<[String; 2]> {
    let day = Delta::days(1);
    Ok([
        stamp(at.checked_sub_signed(day).ok_or_else(invalid)?),
        stamp(at.checked_add_signed(day).ok_or_else(invalid)?),
    ])
}
fn segments(db: &telemetry::Connection, p: &str, id: &str, start: Time) -> Result<Vec<Segment>> {
    let [from, to] = day_around(start)?;
    let mut stmt=db.prepare("SELECT file_path,recorded_at,ended_at FROM session_recordings WHERE project_id=? AND session_id=? AND recorded_at BETWEEN ? AND ? ORDER BY segment_index,recorded_at DESC")?;
    let mut rows = stmt.query(telemetry::params![p, id, from, to])?;
    let mut data = vec![];
    let mut seen = std::collections::HashSet::new();
    while let Some(r) = rows.next()? {
        let path: String = r.get(0)?;
        if !seen.insert(path.clone()) {
            continue;
        }
        let received = date(&display_date(r.get(1)?))?;
        let activity = r
            .get::<_, Option<String>>(2)?
            .map(display_date)
            .and_then(|s| date(&s).ok())
            .unwrap_or(received);
        data.push(Segment {
            path,
            activity,
            received,
        })
    }
    Ok(data)
}
pub fn clip(app: &App, p: &str, id: &str) -> Result<Option<Value>> {
    let mut parts = std::collections::BTreeMap::new();
    let mut seen = std::collections::HashSet::new();
    let mut legacy = None;
    {
        let db = app.view(None)?;
        let mut stmt=db.prepare("SELECT file_path,session_id,segment_index FROM session_recordings WHERE project_id=? AND exception_id=? ORDER BY recorded_at DESC")?;
        let mut rows = stmt.query(telemetry::params![p, id])?;
        while let Some(row) = rows.next()? {
            let path: String = row.get(0)?;
            if row.get::<_, Option<String>>(1)?.is_none() {
                legacy.get_or_insert(path);
            } else if seen.insert(path.clone()) {
                parts.insert((row.get::<_, i64>(2)?, path), ());
            }
        }
    }
    let keys = parts
        .into_keys()
        .map(|(_, key)| key)
        .chain(legacy)
        .collect::<Vec<_>>();
    if keys.is_empty() {
        return Ok(None);
    }
    let merge = keys.len() > 1;
    let v = playback(p, keys, merge);
    Ok(["events", "logs", "actions"]
        .iter()
        .any(|k| v[*k].as_array().is_some_and(|a| !a.is_empty()))
        .then_some(v))
}

fn playback(p: &str, keys: Vec<String>, merge: bool) -> Value {
    let mut result = json!({"events":[]});
    if keys.len() > 2000 {
        result["truncated"] = json!(true)
    }
    let mut budget = 64usize << 20;
    for key in keys.into_iter().take(2000) {
        if !key.starts_with(&format!("recordings/{p}/")) {
            continue;
        }
        let Ok(file) = storage::read(key) else {
            continue;
        };
        if file.len() > budget {
            result["truncated"] = json!(true);
            break;
        }
        budget -= file.len();
        let Ok(mut v) = crate::go_json::from_slice::<Value>(&file) else {
            continue;
        };
        if v.is_array() {
            v = json!({"events":v})
        }
        if !v.is_object() {
            continue;
        }
        let start = v["startedAt"].clone();
        let end = v["endedAt"].clone();
        for k in ["events", "logs", "actions"] {
            if let Some(items) = v[k].as_array_mut() {
                for mut item in items.drain(..).filter(Value::is_object) {
                    if merge
                        && k == "events"
                        && item["type"] == "flutter_video"
                        && item.get("startedAt").is_none()
                        && !start.is_null()
                    {
                        item["startedAt"] = start.clone();
                        if !end.is_null() {
                            item["endedAt"] = end.clone()
                        }
                    }
                    if result[k].is_null() {
                        result[k] = json!([])
                    }
                    result[k].as_array_mut().unwrap().push(item);
                }
            }
        }
        for k in ["startedAt", "endedAt"] {
            let instant = |v: &Value| v.as_str().and_then(|s| date(s).ok());
            if let Some(t) = instant(&v[k])
                && instant(&result[k])
                    .is_none_or(|old| if k == "startedAt" { t < old } else { t > old })
            {
                result[k] = json!(t);
            }
        }
    }
    result
}
fn resolve(row: &mut Value, segments: &[Segment]) -> Result<Time> {
    let start = date(row["startedAt"].as_str().ok_or_else(invalid)?)?;
    let limit = start.checked_add_signed(MAX).ok_or_else(invalid)?;
    let explicit = row["endedAt"].as_str().and_then(|t| date(t).ok());
    let Some(last) = segments.iter().map(|s| s.activity).max() else {
        if explicit.is_some_and(|t| t > limit) {
            row["endedAt"] = json!(limit)
        }
        row["duration"] = json!(
            row["duration"]
                .as_i64()
                .unwrap_or_default()
                .min(3900000000000)
        );
        return Ok(limit);
    };
    row["hasRecording"] = json!(true);
    let past = last > limit;
    let last = segments
        .iter()
        .map(|s| s.activity)
        .filter(|t| *t <= limit)
        .max()
        .unwrap_or(start)
        .max(start);
    let end = explicit
        .filter(|t| *t > last && *t < last + IDLE)
        .unwrap_or(last)
        .min(limit);
    row["duration"] = json!((end - start).num_nanoseconds());
    if past
        || explicit.is_some_and(|t| t >= last - Delta::seconds(1))
        || segments.iter().all(|s| s.received <= Utc::now() - IDLE)
    {
        row["endedAt"] = json!(end)
    } else {
        row.as_object_mut().unwrap().shift_remove("endedAt");
    }
    Ok(if past { end } else { limit })
}
fn reason(r: &telemetry::Row) -> Result {
    Ok(
        json!({"triggerId":r.get::<_,String>(0)?,"name":r.get::<_,String>(1)?,"sequence":r.get::<_,String>(2)?,"revision":r.get::<_,String>(3)?,"firedAt":DateTime::from_timestamp_millis(r.get(4)?)}),
    )
}
fn reasons(db: &telemetry::Connection, p: &str) -> Result<Vec<Value>> {
    let mut stmt=db.prepare("SELECT trigger_id,name,sequence,revision,MAX(fired_at) FROM session_recording_reasons WHERE project_id=? GROUP BY trigger_id,name,sequence,revision ORDER BY MAX(fired_at) DESC LIMIT 200")?;
    let mut rows = stmt.query(telemetry::params![p])?;
    let mut data = vec![];
    while let Some(r) = rows.next()? {
        data.push(reason(r)?)
    }
    Ok(data)
}
fn session_row(r: &telemetry::Row) -> telemetry::Result<Value> {
    let s = |k: &str| r.get::<_, String>(k);
    let mut v = json!({"id":s("id")?,"projectId":s("project_id")?,"startedAt":display_date(s("started_at")?),"duration":r.get::<_,i64>("duration")?,"clientIP":s("client_ip")?,"attributes":r.get::<_, crate::go_json::Column>("attributes").map(|c| c.0)?,"appVersion":s("app_version")?,"serverName":s("server_name")?,"hasRecording":false});
    if let Some(end) = r.get::<_, Option<String>>("ended_at")? {
        v["endedAt"] = json!(display_date(end))
    }
    let trace = s("trace_id")?;
    if !trace.is_empty() {
        v["traceId"] = json!(trace)
    }
    if v["attributes"] == json!({}) {
        v["attributes"] = Value::Null
    }
    Ok(v)
}
pub fn handle(app: &App, c: &Call, p: &str) -> Result {
    let parts = c.path.split('/').collect::<Vec<_>>();
    let table = if cfg!(feature = "pgch") {
        "sessions FINAL"
    } else {
        "sessions"
    };
    if c.method == "POST" && parts.len() == 1 {
        return list::read(app, c, p, table);
    }
    let db = app.view(None)?;
    let (raw, action) = match (c.method.as_str(), parts.as_slice()) {
        ("GET", [_, "recording-reasons"]) => return Ok(json!({"reasons":reasons(&db,p)?})),
        ("POST", [_, id]) => (*id, "detail"),
        ("GET", [_, id, act @ ("timeline" | "recording")]) => (*id, *act),
        _ => return Err(err(404, "")),
    };
    let id = Uuid::parse_str(&gobind::unescape(raw))
        .map_err(|_| {
            err(
                400,
                if action == "timeline" {
                    "Invalid session id"
                } else {
                    "Invalid sessionId"
                },
            )
        })?
        .to_string();
    if action == "timeline" {
        return timeline::load(&db, p, &id, &c.query);
    }
    let loading = monitoring::span("loading session");
    let failing = monitoring::error_context("error loading session");
    let find = |around: Option<Time>| -> Result<Option<Value>> {
        let mut args = vec![p.to_string(), id.clone()];
        let mut bounds = "";
        if let Some(at) = around {
            args.extend(day_around(at)?);
            bounds = " AND started_at BETWEEN ? AND ?";
        }
        let mut stmt = db.prepare(&format!(
            "SELECT * FROM {table} WHERE project_id=? AND id=?{bounds} ORDER BY started_at DESC LIMIT 1"
        ))?;
        let mut rows = stmt.query(telemetry::params_from_iter(args))?;
        Ok(rows.next()?.map(session_row).transpose()?)
    };
    let hint = if action == "recording" {
        get(&c.query, "startedAt").to_string()
    } else {
        serde_json::from_slice::<Value>(&c.body)
            .ok()
            .and_then(|b| b["startedAt"].as_str().map(String::from))
            .unwrap_or_default()
    };
    let found = match gobind::time(&hint).ok().map(|at| find(Some(at))) {
        Some(Ok(Some(row))) => Some(row),
        _ => find(None)?,
    };
    let (mut row, segs) = match found {
        Some(row) => {
            let segs = segments(
                &db,
                p,
                &id,
                date(row["startedAt"].as_str().unwrap_or_default())?,
            )?;
            (row, segs)
        }
        None => {
            drop(loading);
            return Err(err(404, "Session not found"));
        }
    };
    let cutoff = resolve(&mut row, &segs)?;
    drop(failing);
    drop(loading);
    if action == "recording" {
        drop(db);
        let keys = monitoring::spanned("loading session segments", &[], || {
            segs.into_iter()
                .filter(|s| s.activity <= cutoff)
                .map(|s| s.path)
                .collect()
        });
        return Ok(monitoring::spanned("reading session segments", &[], || {
            playback(p, keys, true)
        }));
    }
    let _loading = monitoring::span("loading session exceptions");
    let _failing = monitoring::error_context("error loading session exceptions");
    list::attach_reasons(&db, p, std::slice::from_mut(&mut row))?;
    let mut stmt=db.prepare("SELECT id,exception_hash,stack_trace,recorded_at,is_message FROM exceptions_v2 WHERE project_id=? AND session_id=? AND recorded_at BETWEEN ? AND ? AND recorded_at<=? ORDER BY recorded_at")?;
    let [from, to] = day_around(date(row["startedAt"].as_str().unwrap_or_default())?)?;
    let mut rows = stmt.query(telemetry::params![p, id, from, to, stamp(cutoff)])?;
    let mut exceptions = vec![];
    while let Some(r) = rows.next()? {
        exceptions.push(json!({"id":r.get::<_,String>(0)?,"exceptionHash":r.get::<_,String>(1)?,"stackTrace":r.get::<_,String>(2)?,"recordedAt":display_date(r.get(3)?),"isMessage":r.get::<_,bool>(4)?}))
    }
    Ok(json!({"session":row,"exceptions":exceptions}))
}
