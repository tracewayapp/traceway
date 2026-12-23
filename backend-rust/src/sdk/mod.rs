use super::*;
use account::Project;
pub mod doc;
mod policy;
pub use policy::compare_versions;
pub mod progress;
pub mod reasons;
mod wire;
pub use wire::poll;

fn text<'a>(v: &'a Value, k: &str) -> &'a str {
    v[k].as_str().unwrap_or_default()
}
fn array(v: &Value) -> &[Value] {
    v.as_array().map(Vec::as_slice).unwrap_or_default()
}
fn heartbeat() -> i64 {
    env::var("OPAMP_POLL_INTERVAL_SECONDS")
        .ok()
        .and_then(|v| v.parse::<i64>().ok())
        .unwrap_or(300)
        .clamp(60, 86400)
}
/// The projects instrumented by a browser or app SDK.
pub fn is_client(framework: &str) -> bool {
    matches!(
        framework,
        "react" | "svelte" | "vuejs" | "jquery" | "react-native" | "flutter" | "android" | "ios"
    )
}
fn check(db: &Connection, p: &str) -> Result<()> {
    let framework: String =
        db.query_row("SELECT framework FROM projects WHERE id=?", [p], |r| {
            r.get(0)
        })?;
    if !is_client(&framework) {
        return Err(err(
            403,
            "Remote SDK configuration is only available for browser, Flutter, iOS, Android and React Native projects",
        ));
    }
    Ok(())
}
fn rules(db: &Connection, p: &str) -> Result<Vec<Value>> {
    Ok(db.prepare("SELECT id,name,position,enabled,conditions,settings,created_by,created_at,updated_at FROM sdk_config_rules WHERE project_id=? ORDER BY position,id")?.query_map([p],|r|Ok(json!({
        "id":r.get::<_,i64>(0)?,"projectId":p,"name":r.get::<_,String>(1)?,"position":r.get::<_,i64>(2)?,"enabled":r.get::<_,bool>(3)?,
        "conditions":r.get::<_, crate::go_json::Column>(4).map(|c| c.0)?,"settings":r.get::<_, crate::go_json::Column>(5).map(|c| c.0)?,"createdBy":r.get::<_,Option<i64>>(6)?,"createdAt":display_date(r.get(7)?),"updatedAt":display_date(r.get(8)?)
    })))?.collect::<rusqlite::Result<_>>()?)
}
fn captures(db: &Connection, p: &str) -> Result<Vec<Value>> {
    let time = now();
    Ok(db.prepare("SELECT id,label,conditions,actions,expires_at,cancelled_at,created_by,created_at,delivered_at,applied_at,received_at FROM sdk_captures WHERE project_id=? ORDER BY CASE WHEN cancelled_at IS NULL AND expires_at>? THEN 0 ELSE 1 END,created_at DESC LIMIT 50")?.query_map(params![p,time],|r|{
        let stamp=|i:usize|r.get::<_,Option<String>>(i).map(|s|s.map(display_date));
        let expires=display_date(r.get(4)?);
        let cancelled=stamp(5)?;
        let delivered=stamp(8)?;let applied=stamp(9)?;let received=stamp(10)?;
        let active=cancelled.is_none()&&date(&expires).is_ok_and(|t|t>Utc::now());
        let status=if cancelled.is_some(){"Cancelled"}else if !active{if received.is_some(){"Completed"}else{"Expired · no data received"}}else if received.is_some(){"Collecting"}else if applied.is_some(){"Applied · awaiting data"}else if delivered.is_some(){"Delivered · awaiting acknowledgement"}else{"Waiting for client"};
        Ok(json!({"deliveredAt":delivered,"appliedAt":applied,"receivedAt":received,"id":r.get::<_,String>(0)?,"projectId":p,"label":r.get::<_,String>(1)?,"conditions":r.get::<_, crate::go_json::Column>(2).map(|c| c.0)?,"actions":r.get::<_, crate::go_json::Column>(3).map(|c| c.0)?,"expiresAt":expires,"cancelledAt":cancelled,"createdBy":r.get::<_,Option<i64>>(6)?,"createdAt":display_date(r.get(7)?),"active":active,"status":status}))
    })?.collect::<rusqlite::Result<_>>()?)
}
fn evaluate(
    db: &Connection,
    p: &str,
    attrs: &Query,
    uid: &Uuid,
    allowed: ext::Permission,
) -> Result {
    let mut matched = vec![];
    let mut settings = json!({"schemaVersion":1});
    for r in rules(db, p)? {
        if r["enabled"] == true
            && policy::matches(&r["conditions"], attrs, uid, &format!("rule:{}", r["id"]))
        {
            matched.push(json!({"id":r["id"],"name":r["name"]}));
            policy::overlay(&mut settings, &r["settings"]);
        }
    }
    let mut ids = vec![];
    let mut overlays = vec![];
    for cap in captures(db, p)? {
        if cap["active"] == true
            && policy::matches(&cap["conditions"], attrs, uid, text(&cap, "id"))
        {
            let mut item = cap["actions"].clone();
            item["id"] = cap["id"].clone();
            item["until"] =
                json!(date(text(&cap, "expiresAt"))?.to_rfc3339_opts(SecondsFormat::Secs, true));
            ids.push(cap["id"].clone());
            overlays.push(item)
        }
    }
    if !ids.is_empty() {
        settings["captures"] = json!(overlays)
    }
    policy::limit(&mut settings, allowed);
    let body = policy::render("settings", &settings);
    let hash = auth::hash(&body);
    let settings: Value = crate::go_json::from_str(&body).map_err(internal)?;
    Ok(
        json!({"configHash":hash,"heartbeatIntervalSeconds":if ids.is_empty(){heartbeat()}else{60},"matchedCaptures":ids,"matchedRules":matched,"settings":settings}),
    )
}
#[derive(Deserialize, Default)]
#[serde(default)]
struct Target {
    kind: Option<String>,
    key: Option<String>,
    value: Option<String>,
}
#[derive(Deserialize, Default)]
#[serde(default, rename_all = "camelCase")]
struct CaptureRequest {
    target: Option<Target>,
    duration_minutes: Option<i64>,
    lookback_seconds: Option<f64>,
    replay: Option<bool>,
    label: Option<String>,
}
#[derive(Deserialize, Default)]
#[serde(default, rename_all = "camelCase")]
struct PreviewRequest {
    attributes: Option<HashMap<String, Option<String>>>,
    instance_uid: Option<String>,
}
#[derive(Deserialize, Default)]
#[serde(default)]
struct ReorderRequest {
    ids: Option<Vec<i64>>,
}
// Go's binder leaves a field at its zero value for null and refuses a value of another type.
fn bind<T: serde::de::DeserializeOwned + Default>(body: &[u8]) -> Result<T> {
    match parse::<Value>(body)? {
        Value::Null => Ok(T::default()),
        v if v.is_object() => serde_json::from_value(v).map_err(|_| invalid()),
        _ => Err(invalid()),
    }
}
fn create_capture(db: &Connection, p: &str, user: i64, body: &[u8]) -> Result {
    let req: CaptureRequest = bind(body)?;
    let target = req.target.unwrap_or_default();
    let key = match target.kind.as_deref().unwrap_or_default() {
        "instance" => "service.instance.id",
        "user" => "user.id",
        "session" => "session.id",
        "attribute" => target.key.as_deref().unwrap_or_default(),
        _ => "",
    };
    let value = target.value.as_deref().unwrap_or_default().trim();
    if key.is_empty() || value.is_empty() || key.len() > 128 || value.len() > 256 {
        return Err(validation(
            "target needs a kind (instance, user, session or attribute with a key) and a value",
        ));
    }
    let minutes = req
        .duration_minutes
        .filter(|n| (1..=1440).contains(n))
        .ok_or_else(|| validation("durationMinutes must be between 1 and 1440"))?;
    let lookback = req.lookback_seconds.unwrap_or(600.);
    if !(0.0..=86400.).contains(&lookback) {
        return Err(validation("lookbackSeconds must be between 0 and 86400"));
    }
    db.execute("UPDATE projects SET name=name WHERE id=?", [p])?;
    if captures(db, p)?
        .iter()
        .filter(|r| r["active"] == true)
        .count()
        >= 20
    {
        return Err(validation("a project can have at most 20 active captures"));
    }
    let conditions = json!({"all":[{"key":key,"op":"eq","value":value}]});
    let lookback = if lookback.fract() == 0. {
        json!(lookback as i64)
    } else {
        json!(lookback)
    };
    let actions =
        json!({"lookbackSeconds":lookback,"signals":["*"],"replay":req.replay != Some(false)});
    let id = Uuid::now_v7().to_string();
    let label = match req.label.as_deref().unwrap_or_default().trim() {
        "" => format!("{key} = {value}"),
        s => s.into(),
    };
    let expires = stamp(Utc::now() + chrono::Duration::minutes(minutes));
    db.execute("INSERT INTO sdk_captures(id,project_id,label,conditions,actions,expires_at,created_by,created_at) VALUES(?,?,?,?,?,?,?,?)",params![id,p,label,conditions.to_string(),actions.to_string(),expires,user,now()])?;
    captures(db, p)?
        .into_iter()
        .find(|r| r["id"] == id)
        .ok_or(err(500, ""))
}
fn manage(
    db: &Connection,
    c: &Call,
    p: &str,
    user: &auth::Identity,
    allowed: ext::Permission,
) -> Result {
    check(db, p)?;
    let method = c.method.as_str();
    let parts = c.path.split('/').skip(1).collect::<Vec<_>>();
    let lock = || db.execute("UPDATE projects SET name=name WHERE id=?", [p]);
    let missing = || err(404, "Rule not found");
    let id = match (method, parts.as_slice()) {
        ("POST", ["preview"]) => {
            let req: PreviewRequest = bind(&c.body)?;
            let instance = req.instance_uid.unwrap_or_default();
            let uid = match instance.as_str() {
                "" => Uuid::nil(),
                s => Uuid::parse_str(s).map_err(|_| validation("instanceUid must be a UUID"))?,
            };
            let mut attrs: Query = req
                .attributes
                .unwrap_or_default()
                .into_iter()
                .map(|(k, v)| (k, v.unwrap_or_default()))
                .collect();
            if !instance.is_empty()
                && attrs
                    .get("service.instance.id")
                    .is_none_or(|v| v.is_empty())
            {
                attrs.insert("service.instance.id".into(), instance);
            }
            return evaluate(db, p, &attrs, &uid, allowed);
        }
        ("GET", ["rules"]) => {
            return Ok(json!({"data":rules(db,p)?,"heartbeatIntervalSeconds":heartbeat()}));
        }
        ("GET", ["captures"]) => {
            return Ok(json!({"data":captures(db,p)?,"heartbeatIntervalSeconds":heartbeat()}));
        }
        ("POST", ["captures"]) => return create_capture(db, p, user.id, &c.body),
        ("DELETE", ["captures", id]) => {
            let id = Uuid::parse_str(id)
                .map_err(|_| err(400, "Invalid capture id"))?
                .to_string();
            db.execute("UPDATE sdk_captures SET cancelled_at=? WHERE project_id=? AND id=? AND cancelled_at IS NULL",params![now(),p,id])?;
            return Ok(json!({}));
        }
        ("PUT", ["rules", "reorder"]) => {
            let ids = bind::<ReorderRequest>(&c.body)?.ids.unwrap_or_default();
            lock()?;
            let list = rules(db, p)?;
            let known = |id: &i64| list.iter().any(|r| r["id"] == *id);
            if ids.len() != list.len()
                || !ids.iter().all(known)
                || ids.iter().enumerate().any(|(i, id)| ids[..i].contains(id))
            {
                return Err(validation(
                    "ids must list every rule of the project exactly once",
                ));
            }
            for (position, id) in ids.into_iter().enumerate() {
                db.execute(
                    "UPDATE sdk_config_rules SET position=? WHERE project_id=? AND id=?",
                    params![position, p, id],
                )?;
            }
            return Ok(json!({}));
        }
        ("DELETE", ["rules", id]) => {
            let id = rule_id(id)?;
            lock()?;
            if db.execute(
                "DELETE FROM sdk_config_rules WHERE project_id=? AND id=?",
                params![p, id],
            )? == 0
            {
                return Err(missing());
            }
            return Ok(json!({}));
        }
        ("PUT", ["rules", id]) => Some(rule_id(id)?),
        ("POST", ["rules"]) => None,
        _ => return Err(missing()),
    };
    let members = doc::members(&c.body)?;
    let field = |name, pointer| doc::scalar(&members, name, pointer);
    let (name, enabled, expected) = (
        field("name", false)?,
        field("enabled", true)?.and_then(|v| v.as_bool()),
        field("expectedUpdatedAt", false)?,
    );
    let name = name.as_ref().and_then(Value::as_str).unwrap_or_default();
    if name.trim().is_empty() || name.len() > 100 {
        return Err(validation(
            "name is required and must be at most 100 characters",
        ));
    }
    let name = name.trim();
    let conditions = doc::conditions(doc::member(&members, "conditions"))?.to_string();
    let settings = doc::settings(doc::member(&members, "settings"))?.to_string();
    lock()?;
    let list = rules(db, p)?;
    let time = Utc::now().to_rfc3339_opts(SecondsFormat::Micros, true);
    let id = if let Some(id) = id {
        let old = list.iter().find(|r| r["id"] == id).ok_or_else(missing)?;
        let expected = expected
            .as_ref()
            .and_then(Value::as_str)
            .unwrap_or_default();
        if expected.is_empty() && user.kind != "session" {
            return Err(validation(
                "expectedUpdatedAt is required for agent updates; use updatedAt from the rule list",
            ));
        }
        if !expected.is_empty()
            && date(expected)
                .map_err(|_| validation("expectedUpdatedAt must be an RFC3339 timestamp"))?
                != date(text(old, "updatedAt"))?
        {
            return Err(err(
                409,
                "Rule changed since it was read; list rules again and reapply the change",
            ));
        }
        let enabled = enabled.unwrap_or(old["enabled"] == true);
        db.execute("UPDATE sdk_config_rules SET name=?,enabled=?,conditions=?,settings=?,updated_at=? WHERE id=? AND project_id=?",params![name,enabled,conditions,settings,time,id,p])?;
        id
    } else {
        if list.len() >= 50 {
            return Err(validation("a project can have at most 50 rules"));
        }
        let pos = list
            .last()
            .and_then(|r| r["position"].as_i64())
            .unwrap_or(-1)
            + 1;
        db.query_row("INSERT INTO sdk_config_rules(project_id,name,position,enabled,conditions,settings,created_by,created_at,updated_at) VALUES(?,?,?,?,?,?,?,?,?) RETURNING id",params![p,name,pos,enabled.unwrap_or(true),conditions,settings,user.id,time,time],|r|r.get(0))?
    };
    rules(db, p)?
        .into_iter()
        .find(|r| r["id"] == id)
        .ok_or_else(missing)
}
fn rule_id(id: &str) -> Result<i64> {
    id.parse().map_err(|_| err(400, "Invalid rule id"))
}
pub fn handle(app: &App, c: &Call, p: &Project, user: &auth::Identity) -> Result {
    let write = c.method != "GET" && c.path != "sdk-config/preview";

    if write && p.readonly {
        return Err(err(403, "Access denied"));
    }
    // Asked before the database is taken, which the companion may need to answer.
    let allowed = if c.path == "sdk-config/preview" {
        ext::permission(Some(p.org))
    } else {
        ext::ALL
    };
    let mut db = app.serve(c)?;
    let tx = db.transaction()?;
    let result = manage(&tx, c, &p.id, user, allowed)?;
    if write {
        changed(&tx, "sdk_config_changed", &p.id)?;
    }
    tx.commit()?;
    Ok(result)
}
