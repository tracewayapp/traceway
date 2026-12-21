use super::*;
use std::collections::BTreeMap;

fn scalar(v: &Value) -> String {
    match v {
        Value::String(s) => s.clone(),
        Value::Array(a) => format!("[{}]", a.iter().map(scalar).collect::<Vec<_>>().join(" ")),
        Value::Number(n) => ingest::go_float(n.as_f64().unwrap_or_default()),
        _ => v.to_string(),
    }
}
fn label(m: &Value) -> String {
    let set = |key: &str| m.get(key).filter(|v| !v.is_null());
    if let Some(event) = set("event") {
        return format!("{}({})", text(event, "type"), text(event, "value"));
    }
    let key = text(m, "key");
    let op = text(m, "op");
    let values = || set("values").filter(|v| !array(v).is_empty());
    if !key.is_empty() {
        return match set("value") {
            Some(v) if key == "event.name" && op == "eq" => scalar(v),
            Some(v) => format!("{key} {op} {}", scalar(v)),
            None => match values() {
                Some(v) => format!("{key} {op} {}", scalar(v)),
                None => format!("{key} {op}"),
            },
        };
    }
    if let Some(inner) = set("not") {
        return format!("not {}", label(inner));
    }
    for (key, sep) in [("any", " or "), ("all", " and ")] {
        let list = array(&m[key]);
        if !list.is_empty() {
            return format!("({})", list.iter().map(label).collect::<Vec<_>>().join(sep));
        }
    }
    "event".into()
}

type Fields = BTreeMap<String, String>;
pub fn record(
    db: &telemetry::Connection,
    p: &str,
    ts: u64,
    attrs: &Fields,
    resource: &Fields,
) -> Result<()> {
    let field = |k: &str| attrs.get(k).map_or("", String::as_str);
    let at = (ts / 1_000_000) as i64;
    let now = Utc::now().timestamp_millis();
    if field("traceway.trigger.replay") != "true"
        || !(now - 72 * 3600000..=now + 300000).contains(&at)
    {
        return Ok(());
    }
    let mut sid = field("session.id");
    if sid.is_empty() {
        sid = resource.get("session.id").map_or("", String::as_str)
    }
    let Ok(sid) = Uuid::parse_str(sid) else {
        return Ok(());
    };
    let raw = field("traceway.trigger.steps");
    if sid.is_nil() || raw.len() > 16384 {
        return Ok(());
    }
    let Ok(steps) = crate::go_json::from_str::<Value>(raw) else {
        return Ok(());
    };
    let id = field("traceway.trigger.id");
    let trigger =
        json!({"id":id,"steps":steps,"actions":[{"type":"startReplay","durationSeconds":1}]});
    if array(&steps).is_empty()
        || doc::settings_value(&json!({"schemaVersion":1,"triggers":[trigger]})).is_err()
    {
        return Ok(());
    }
    let sequence = array(&steps)
        .iter()
        .map(|s| label(&s["match"]))
        .collect::<Vec<_>>()
        .join(" → ");
    let name = field("traceway.trigger.name");
    let revision = hex::encode(Sha256::digest(format!(
        "{name}\0{}",
        policy::render("steps", &steps)
    )));
    let name = if name.is_empty() {
        id.to_owned()
    } else {
        name.chars().take(128).collect()
    };
    let mut sql="INSERT INTO session_recording_reasons(project_id,session_id,trigger_id,revision,name,sequence,fired_at) VALUES(?,?,?,?,?,?,?)".to_owned();
    if !cfg!(feature = "pgch") {
        sql.push_str(" ON CONFLICT(project_id,trigger_id,session_id,revision) DO UPDATE SET fired_at=CASE WHEN excluded.fired_at<session_recording_reasons.fired_at THEN excluded.fired_at ELSE session_recording_reasons.fired_at END")
    }
    db.execute(
        &sql,
        telemetry::params![p, sid.to_string(), id, revision, name, sequence, at],
    )?;
    Ok(())
}
