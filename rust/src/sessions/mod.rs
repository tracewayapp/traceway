use super::*;
use chrono::Duration as Delta;
use std::collections::BTreeMap;
mod timeline;
pub mod visitor;

const MAX: Delta = Delta::minutes(65);
const IDLE: Delta = Delta::minutes(15);
type Time = DateTime<Utc>;
type Attributes = BTreeMap<String, String>;
struct Session {
    id: String,
    start: Time,
    end: Option<Time>,
    duration: i64,
    attrs: Attributes,
    version: String,
    server: String,
}
#[derive(Default)]
pub struct Batch(BTreeMap<String, Session>);
impl Batch {
    pub fn record(&mut self, event: &str, ts: u64, fields: &Attributes, res: &Attributes) {
        if !matches!(
            event,
            "session.start" | "session.end" | "traceway.session.update"
        ) {
            return;
        }
        let Some(id) = fields
            .get("session.id")
            .or_else(|| res.get("session.id"))
            .and_then(|s| Uuid::parse_str(s).ok())
            .filter(|id| !id.is_nil())
        else {
            return;
        };
        let id = id.to_string();
        let at = if ts == 0 {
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
        let mut attrs: Attributes = res
            .iter()
            .filter(|(k, _)| {
                [
                    "browser.",
                    "os.",
                    "device.",
                    "user_agent.",
                    "user.",
                    "enduser.",
                    "session.",
                    "deployment.",
                    "service.instance.id",
                ]
                .iter()
                .any(|prefix| k.starts_with(prefix))
            })
            .map(|(k, v)| (k.clone(), v.clone()))
            .collect();
        attrs.extend(fields.clone());
        attrs.retain(|k, _| {
            !k.starts_with("traceway.session.")
                && !matches!(k.as_str(), "session.id" | "event.name")
        });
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
        for mut s in self.0.into_values() {
            s.attrs.insert("client.ip".into(), ip.to_string());
            save(db, p, &s, ip.to_string())?;
        }
        Ok(())
    }
}
fn save(db: &telemetry::Connection, p: &str, s: &Session, ip: String) -> Result<()> {
    db.prepare_cached("INSERT INTO sessions(id,project_id,started_at,ended_at,duration,client_ip,attributes,app_version,server_name,trace_id)
        VALUES(?,?,?,?,?,?,?,?,?,?) ON CONFLICT(id) DO UPDATE SET ended_at=coalesce(excluded.ended_at,sessions.ended_at),
        duration=CASE WHEN excluded.ended_at IS NOT NULL THEN excluded.duration ELSE sessions.duration END,
        attributes=excluded.attributes,app_version=excluded.app_version,server_name=excluded.server_name,trace_id=''
        WHERE sessions.project_id=excluded.project_id")?.execute(telemetry::params![s.id,p,stamp(s.start),s.end.map(stamp),s.duration,ip,json!(s.attrs),s.version,s.server,""])?;
    Ok(())
}
struct Segment {
    path: String,
    activity: Time,
    received: Time,
}
fn segments(db: &telemetry::Connection, p: &str, id: &str) -> Result<Vec<Segment>> {
    let mut stmt=db.prepare("SELECT file_path,recorded_at,ended_at FROM session_recordings WHERE project_id=? AND session_id=? ORDER BY segment_index,recorded_at DESC")?;
    let mut rows = stmt.query(telemetry::params![p, id])?;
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
        let db = app.store()?;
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
        let Ok(mut v) = serde_json::from_slice::<Value>(&file) else {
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
        row.as_object_mut().unwrap().remove("endedAt");
    }
    Ok(if past { end } else { limit })
}
fn reasons(db: &telemetry::Connection, p: &str, id: Option<&str>) -> Result<Vec<Value>> {
    let sql = if id.is_some() {
        "SELECT trigger_id,MIN(name),MIN(sequence),revision,MIN(fired_at) FROM session_recording_reasons WHERE project_id=? AND session_id=? GROUP BY trigger_id,revision ORDER BY MIN(fired_at) LIMIT 2000"
    } else {
        "SELECT trigger_id,name,sequence,revision,MAX(fired_at) FROM session_recording_reasons WHERE project_id=? GROUP BY trigger_id,name,sequence,revision ORDER BY MAX(fired_at) DESC LIMIT 200"
    };
    let mut stmt = db.prepare(sql)?;
    let mut rows = stmt.query(telemetry::params_from_iter(std::iter::once(p).chain(id)))?;
    let mut data = vec![];
    while let Some(r) = rows.next()? {
        data.push(json!({"triggerId":r.get::<_,String>(0)?,"name":r.get::<_,String>(1)?,"sequence":r.get::<_,String>(2)?,"revision":r.get::<_,String>(3)?,"firedAt":DateTime::from_timestamp_millis(r.get(4)?)}))
    }
    Ok(data)
}
fn session_row(r: &telemetry::Row) -> telemetry::Result<Value> {
    let s = |k: &str| r.get::<_, String>(k);
    let mut v = json!({"id":s("id")?,"projectId":s("project_id")?,"startedAt":display_date(s("started_at")?),"duration":r.get::<_,i64>("duration")?,"clientIP":s("client_ip")?,"attributes":r.get::<_,Value>("attributes")?,"appVersion":s("app_version")?,"serverName":s("server_name")?,"hasRecording":false});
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
    let db = app.store()?;
    let (raw, action) = match (c.method.as_str(), parts.as_slice()) {
        ("GET", [_, "recording-reasons"]) => return Ok(json!({"reasons":reasons(&db,p,None)?})),
        ("POST", [_]) => {
            let query: details::Search = parse(&c.body)?;
            let (from, to) = query.times()?;
            let mut stmt=db.prepare(&format!("SELECT * FROM {table} WHERE project_id=? AND started_at BETWEEN ? AND ? ORDER BY started_at DESC"))?;
            let mut rows = stmt.query(telemetry::params![p, stamp(from), stamp(to)])?;
            let mut data = vec![];
            while let Some(r) = rows.next()? {
                let mut row = session_row(r)?;
                if !query.matching(&row, &["id", "clientIP"]) {
                    continue;
                }
                let id = r.get::<_, String>("id")?;
                let segs = segments(&db, p, &id)?;
                resolve(&mut row, &segs)?;
                let why = reasons(&db, p, Some(&id))?;
                if !query.trigger_id.is_empty()
                    && !why.iter().any(|v| v["triggerId"] == query.trigger_id)
                {
                    continue;
                }
                if !why.is_empty() {
                    row["recordingReasons"] = json!(why)
                }
                data.push(row)
            }
            return query.paginate(
                data,
                if query.order_by == "duration" {
                    "duration"
                } else {
                    "startedAt"
                },
            );
        }
        ("POST", [_, id]) => (*id, "detail"),
        ("GET", [_, id, act @ ("timeline" | "recording")]) => (*id, *act),
        _ => return Err(err(404, "")),
    };
    let id = Uuid::parse_str(raw).map_err(|_| invalid())?.to_string();
    if action == "timeline" {
        return timeline::load(&db, p, &id, &c.query);
    }
    let mut stmt = db.prepare(&format!(
        "SELECT * FROM {table} WHERE project_id=? AND id=? ORDER BY started_at DESC LIMIT 1"
    ))?;
    let mut rows = stmt.query(telemetry::params![p, id])?;
    let mut row = session_row(rows.next()?.ok_or(err(404, "Session not found"))?)?;
    let segs = segments(&db, p, &id)?;
    let cutoff = resolve(&mut row, &segs)?;
    if action == "recording" {
        drop(rows);
        drop(stmt);
        drop(db);
        let keys = segs
            .into_iter()
            .filter(|s| s.activity <= cutoff)
            .map(|s| s.path)
            .collect();
        return Ok(playback(p, keys, true));
    }
    let mut stmt=db.prepare("SELECT id,exception_hash,stack_trace,recorded_at,is_message FROM exceptions_v2 WHERE project_id=? AND session_id=? AND recorded_at<=? ORDER BY recorded_at")?;
    let mut rows = stmt.query(telemetry::params![p, id, stamp(cutoff)])?;
    let mut exceptions = vec![];
    while let Some(r) = rows.next()? {
        exceptions.push(json!({"id":r.get::<_,String>(0)?,"exceptionHash":r.get::<_,String>(1)?,"stackTrace":r.get::<_,String>(2)?,"recordedAt":display_date(r.get(3)?),"isMessage":r.get::<_,bool>(4)?}))
    }
    Ok(json!({"session":row,"exceptions":exceptions}))
}
