use super::*;
use std::collections::HashSet;
const SKIP: &str = "'session.start','session.end','traceway.session.update','traceway.trigger.fired','traceway.capture.started','traceway.config.applied','traceway.collection.health','browser.web_vital','browser.resource_timing','browser.navigation_timing','browser.long_task','browser.route_timing'";
const CONTEXT: &str = "session.id event.name url path referrer userAgent language platform viewport screen timezone traceway.session.started_at traceway.capture.ids app.screen.name app.screen.route app.screen.previous app.screen.duration_ms";
fn attr<'a>(v: &'a Value, k: &str) -> &'a str {
    v[k].as_str().unwrap_or_default()
}
fn clean(mut v: Value) -> Value {
    v.as_object_mut()
        .unwrap()
        .retain(|_, x| !x.is_null() && *x != "" && !x.as_object().is_some_and(|o| o.is_empty()));
    v
}
pub(super) fn load(db: &telemetry::Connection, p: &str, id: &str, q: &Query) -> Result {
    let (a, b) = match (gobind::time(get(q, "from")), gobind::time(get(q, "to"))) {
        (Ok(a), Ok(b)) if a <= b => (a, b),
        _ => {
            return Err(err(
                400,
                "from and to must be RFC 3339 times, from before to",
            ));
        }
    };
    if b - a > Delta::hours(3) {
        return Err(validation("the timeline window can span at most 3 hours"));
    }
    let newest = match q.get("anchor").map_or("start", String::as_str) {
        "start" => false,
        "end" => true,
        _ => return Err(err(400, "anchor must be start or end")),
    };
    let order = if newest { "DESC" } else { "ASC" };
    let mut records = vec![];
    let mut spans = vec![];
    let select = |col: &str| {
        if cfg!(feature = "pgch") {
            "session_id".to_string()
        } else {
            field(col, "session.id")
        }
    };
    let mut stmt=db.prepare(&format!("SELECT timestamp,log_attributes,severity_number,body FROM log_records WHERE project_id=? AND timestamp BETWEEN ? AND ? AND {}=? AND coalesce({},'') NOT IN ({SKIP}) ORDER BY timestamp {order} LIMIT 2000",select("log_attributes"),field("log_attributes","event.name")))?;
    let mut rows = stmt.query(telemetry::params![p, stamp(a), stamp(b), id])?;
    while let Some(r) = rows.next()? {
        records.push((
            date(&display_date(r.get(0)?))?,
            r.get::<_, crate::go_json::Column>(1).map(|c| c.0)?,
            r.get::<_, i64>(2)?,
            r.get::<_, String>(3)?,
        ))
    }
    let mut stmt=db.prepare(&format!("SELECT start_time_unix_nano,span_attributes,trace_id,span_id,name,duration,status_code FROM spans_v2 WHERE project_id=? AND recorded_at BETWEEN ? AND ? AND span_kind=3 AND {}=? ORDER BY {} {order} LIMIT 2000",select("span_attributes"),spans::START))?;
    let mut rows = stmt.query(telemetry::params![p, stamp(a), stamp(b), id])?;
    while let Some(r) = rows.next()? {
        let at = spans::started(r, "start_time_unix_nano")?;
        let fields: Value = r.get::<_, crate::go_json::Column>(1)?.0;
        let value = |k| attr(&fields, k);
        let method = match value("http.request.method") {
            "" => r.get::<_, String>(4)?,
            s => s.into(),
        };
        let status = value("http.response.status_code").parse::<i64>().ok();
        let error =
            if value("error.type").is_empty() && r.get::<_, i64>(6)? == 2 && status.is_none() {
                "failed"
            } else {
                value("error.type")
            };
        spans.push((at,clean(json!({"type":"network","timestamp":display_date(stamp(at)),"method":method,"url":value("url.full"),"durationMs":r.get::<_,i64>(5)?/1000000,"statusCode":status,"error":error,"traceId":r.get::<_,String>(2)?,"spanId":r.get::<_,String>(3)?}))));
    }
    let mut start = a;
    let mut end = b;
    let truncated = records.len() == 2000 || spans.len() == 2000;
    for t in [records.get(1999).map(|r| r.0), spans.get(1999).map(|r| r.0)]
        .into_iter()
        .flatten()
    {
        if newest {
            start = start.max(t)
        } else {
            end = end.min(t)
        }
    }
    if newest {
        records.reverse();
        spans.reverse()
    }
    let mut logs = vec![];
    let mut actions = vec![];
    let mut url = String::new();
    for (at, fields, n, body) in records {
        if at < start || at > end {
            continue;
        }
        let value = |k| attr(&fields, k);
        let event = value("event.name");
        let v = match event {
            "" | "browser.console" | "traceway.message" | "exception" => {
                let mut level = match n {
                    17.. => "error",
                    13.. => "warn",
                    1..=8 => "debug",
                    _ => "info",
                };
                let mut message = body;
                if event == "exception" {
                    level = "error";
                    message = [
                        value("exception.type").trim(),
                        value("exception.message").trim(),
                    ]
                    .into_iter()
                    .filter(|s| !s.is_empty())
                    .collect::<Vec<_>>()
                    .join(": ");
                    if value("app.hang.fatal") == "true" {
                        message += " (fatal, the app was terminated)"
                    }
                } else if event == "traceway.message" {
                    level = "info"
                }
                logs.push(json!({"type":"log","timestamp":display_date(stamp(at)),"level":level,"message":message}));
                continue;
            }
            "browser.navigation" => {
                let action = match value("browser.navigation.type") {
                    "" if value("browser.navigation.hash_change") == "true" => "hash",
                    "" if value("browser.navigation.same_document") == "true" => "push",
                    "" => "load",
                    s => s,
                };
                let from = if url.is_empty() {
                    value("navigation.from").into()
                } else {
                    url
                };
                url = value("url.full").to_string();
                json!({"type":"navigation","timestamp":display_date(stamp(at)),"action":action,"from":from,"to":url,"route":value("app.screen.route")})
            }
            "browser.user_action.click" => {
                let mut data = json!({});
                for (k, a) in [
                    ("selector", "browser.css_selector"),
                    ("tag", "browser.tag_name"),
                    ("id", "app.widget.id"),
                    ("text", "app.widget.text"),
                    ("label", "app.widget.label"),
                    ("screen", "app.screen.name"),
                ] {
                    if !value(a).is_empty() {
                        data[k] = json!(value(a))
                    }
                }
                json!({"type":"custom","timestamp":display_date(stamp(at)),"category":"ui","name":"click","data":crate::go_json::sorted(data)})
            }
            "traceway.action" => {
                json!({"type":"custom","timestamp":display_date(stamp(at)),"category":value("traceway.action.category"),"name":value("traceway.action.name"),"data":crate::go_json::from_str::<Value>(value("traceway.action.data")).ok().filter(Value::is_object).map(crate::go_json::sorted_all)})
            }
            _ => {
                let data = fields
                    .as_object()
                    .into_iter()
                    .flatten()
                    .filter(|(k, _)| !CONTEXT.split_whitespace().any(|a| a == *k))
                    .collect::<BTreeMap<_, _>>()
                    .into_iter()
                    .take(20)
                    .collect::<BTreeMap<_, _>>();
                json!({"type":"custom","timestamp":display_date(stamp(at)),"category":"event","name":event,"data":data})
            }
        };
        actions.push((at, clean(v)))
    }
    let mut seen = HashSet::new();
    for (at, span) in spans {
        if at >= start && at <= end && seen.insert(attr(&span, "spanId").to_string()) {
            actions.push((at, span))
        }
    }
    actions.sort_by_key(|r| r.0);
    Ok(
        json!({"logs":logs,"actions":actions.into_iter().map(|r|r.1).collect::<Vec<_>>(),"truncated":truncated}),
    )
}

pub(super) fn field(col: &str, key: &str) -> String {
    if cfg!(feature = "pgch") {
        format!("{col}['{key}']")
    } else {
        let func = if cfg!(feature = "duckdb") {
            "json_extract_string"
        } else {
            "json_extract"
        };
        format!("{func}({col},'$.\"{key}\"')")
    }
}
