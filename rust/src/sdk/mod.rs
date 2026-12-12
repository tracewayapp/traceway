use super::*;
use account::Project;
mod policy;
pub mod progress;
pub mod reasons;
mod wire;
pub use wire::poll;

pub fn agent(c: &Call) -> Option<(&'static str, bool)> {
    match (
        c.method.as_str(),
        c.path.split('/').collect::<Vec<_>>().as_slice(),
    ) {
        ("GET", ["sdk-config", "rules"]) | ("POST", ["sdk-config", "preview"]) => Some(("", false)),
        ("POST", ["sdk-config", "rules"]) => Some(("sdk-config/rules", true)),
        ("PUT", ["sdk-config", "rules", "reorder"]) => Some(("sdk-config/rules/reorder", true)),
        ("PUT" | "DELETE", ["sdk-config", "rules", _]) => Some(("sdk-config/rules/:id", true)),
        _ => None,
    }
}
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
fn check(db: &Connection, p: &str) -> Result<()> {
    let framework: String =
        db.query_row("SELECT framework FROM projects WHERE id=?", [p], |r| {
            r.get(0)
        })?;
    if !matches!(
        framework.as_str(),
        "react" | "svelte" | "vuejs" | "jquery" | "react-native" | "flutter" | "android" | "ios"
    ) {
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
        "conditions":r.get::<_,Value>(4)?,"settings":r.get::<_,Value>(5)?,"createdBy":r.get::<_,Option<i64>>(6)?,"createdAt":display_date(r.get(7)?),"updatedAt":display_date(r.get(8)?)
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
        Ok(json!({"id":r.get::<_,String>(0)?,"label":r.get::<_,String>(1)?,"projectId":p,"conditions":r.get::<_,Value>(2)?,"actions":r.get::<_,Value>(3)?,"expiresAt":expires,"cancelledAt":cancelled,"createdBy":r.get::<_,Option<i64>>(6)?,"createdAt":display_date(r.get(7)?),"active":active,"status":status,"deliveredAt":delivered,"appliedAt":applied,"receivedAt":received}))
    })?.collect::<rusqlite::Result<_>>()?)
}
fn evaluate(db: &Connection, p: &str, attrs: &Query, uid: &Uuid) -> Result {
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
    let hash = auth::hash(&policy::render("settings", &settings));
    Ok(
        json!({"settings":settings,"matchedRules":matched,"matchedCaptures":ids,"configHash":hash,"heartbeatIntervalSeconds":if ids.is_empty(){heartbeat()}else{60}}),
    )
}
fn create_capture(db: &Connection, p: &str, user: i64, req: &Value) -> Result {
    let target = &req["target"];
    let key = match text(target, "kind") {
        "instance" => "service.instance.id",
        "user" => "user.id",
        "session" => "session.id",
        "attribute" => text(target, "key"),
        _ => "",
    };
    let value = text(target, "value").trim();
    if key.is_empty() || value.is_empty() || key.len() > 128 || value.len() > 256 {
        return Err(validation("target needs a kind and a value"));
    }
    let minutes = req["durationMinutes"]
        .as_i64()
        .filter(|n| (1..=1440).contains(n))
        .ok_or_else(|| validation("durationMinutes must be between 1 and 1440"))?;
    let lookback = req["lookbackSeconds"].as_f64().unwrap_or(600.);
    if !(0.0..=86400.).contains(&lookback) {
        return Err(validation("lookbackSeconds must be between 0 and 86400"));
    }
    if captures(db, p)?
        .iter()
        .filter(|r| r["active"] == true)
        .count()
        >= 20
    {
        return Err(validation("a project can have at most 20 active captures"));
    }
    let conditions = json!({"all":[{"key":key,"op":"eq","value":value}]});
    let actions = json!({"lookbackSeconds":lookback,"signals":["*"],"replay":req["replay"]!=false});
    let id = Uuid::now_v7().to_string();
    let label = match text(req, "label").trim() {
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
fn manage(db: &Connection, c: &Call, p: &str, user: &auth::Identity) -> Result {
    check(db, p)?;
    let method = c.method.as_str();
    let parts = c.path.split('/').skip(1).collect::<Vec<_>>();
    let v: Value = if matches!(method, "POST" | "PUT") {
        parse(&c.body)?
    } else {
        Value::Null
    };
    if method != "GET" && c.path != "sdk-config/preview" {
        db.execute("UPDATE projects SET name=name WHERE id=?", [p])?;
    }
    match (method, parts.as_slice()) {
        ("POST", ["preview"]) => {
            let attrs = if v["attributes"].is_null() {
                Query::new()
            } else {
                serde_json::from_value(v["attributes"].clone()).map_err(|_| invalid())?
            };
            let uid = match text(&v, "instanceUid") {
                "" => Uuid::nil(),
                s => Uuid::parse_str(s).map_err(|_| validation("Invalid instanceUid"))?,
            };
            return evaluate(db, p, &attrs, &uid);
        }
        ("GET", ["rules"]) => {
            return Ok(json!({"data":rules(db,p)?,"heartbeatIntervalSeconds":heartbeat()}));
        }
        ("GET", ["captures"]) => {
            return Ok(json!({"data":captures(db,p)?,"heartbeatIntervalSeconds":heartbeat()}));
        }
        ("POST", ["captures"]) => return create_capture(db, p, user.id, &v),
        ("DELETE", ["captures", id]) => {
            let id = Uuid::parse_str(id).map_err(|_| invalid())?.to_string();
            if db.execute("UPDATE sdk_captures SET cancelled_at=? WHERE project_id=? AND id=? AND cancelled_at IS NULL",params![now(),p,id])?==0{return Err(err(404,"Capture not found"))}
            return Ok(json!({}));
        }
        _ => {}
    }
    let missing = || err(404, "Rule not found");
    let list = rules(db, p)?;
    let current = match (method, parts.as_slice()) {
        ("PUT", ["rules", "reorder"]) => {
            let ids: Vec<i64> = serde_json::from_value(v["ids"].clone()).map_err(|_| invalid())?;
            if ids.len() != list.len() || !list.iter().all(|r| ids.iter().any(|id| r["id"] == *id))
            {
                return Err(validation("List every rule once."));
            }
            for (position, id) in ids.into_iter().enumerate() {
                db.execute(
                    "UPDATE sdk_config_rules SET position=? WHERE project_id=? AND id=?",
                    params![position, p, id],
                )?;
            }
            return Ok(json!({}));
        }
        ("POST", ["rules"]) => {
            if list.len() >= 50 {
                return Err(validation("A project can have at most 50 rules"));
            }
            None
        }
        ("DELETE" | "PUT", ["rules", id]) => {
            let id = id.parse::<i64>().map_err(|_| invalid())?;
            let old = list.iter().find(|r| r["id"] == id).ok_or_else(missing)?;
            if method == "DELETE" {
                db.execute(
                    "DELETE FROM sdk_config_rules WHERE project_id=? AND id=?",
                    params![p, id],
                )?;
                return Ok(json!({}));
            }
            let expected = text(&v, "expectedUpdatedAt");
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
                return Err(err(409, "The rule changed since you read it"));
            }
            Some((id, old))
        }
        _ => return Err(missing()),
    };
    let name = text(&v, "name").trim();
    if name.is_empty() || name.len() > 100 {
        return Err(validation(
            "name is required and must be at most 100 characters",
        ));
    }
    let settings = policy::settings(v["settings"].clone())?.to_string();
    let conditions = policy::conditions(v["conditions"].clone())?.to_string();
    let time = Utc::now().to_rfc3339_opts(SecondsFormat::Micros, true);
    let enabled = v["enabled"]
        .as_bool()
        .unwrap_or_else(|| current.is_none_or(|(_, old)| old["enabled"] == true));
    let id = if let Some((id, _)) = current {
        db.execute("UPDATE sdk_config_rules SET name=?,enabled=?,conditions=?,settings=?,updated_at=? WHERE id=? AND project_id=?",params![name,enabled,conditions,settings,time,id,p])?;
        id
    } else {
        let pos = list
            .last()
            .and_then(|r| r["position"].as_i64())
            .unwrap_or(-1)
            + 1;
        db.query_row("INSERT INTO sdk_config_rules(project_id,name,position,enabled,conditions,settings,created_by,created_at,updated_at) VALUES(?,?,?,?,?,?,?,?,?) RETURNING id",params![p,name,pos,enabled,conditions,settings,user.id,time,time],|r|r.get(0))?
    };
    rules(db, p)?
        .into_iter()
        .find(|r| r["id"] == id)
        .ok_or_else(missing)
}
pub fn handle(app: &App, c: &Call, p: &Project, user: &auth::Identity) -> Result {
    let write = c.method != "GET" && c.path != "sdk-config/preview";
    let action = || {
        if write && p.readonly {
            return Err(err(403, "Access denied"));
        }
        let mut db = app.db()?;
        let tx = db.transaction()?;
        let result = manage(&tx, c, &p.id, user)?;
        tx.commit()?;
        Ok(result)
    };
    if write {
        account::agent_write(
            app,
            c,
            p,
            user,
            if c.method == "POST" { 201 } else { 200 },
            action,
        )
    } else {
        action()
    }
}
