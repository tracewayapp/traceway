use super::*;
use plan::field;
fn writable(db: &Connection, user: i64, org: i64) -> Result<()> {
    let role = db
        .query_row(
            "SELECT role FROM organization_users WHERE user_id=? AND organization_id=?",
            [user, org],
            |r| r.get::<_, String>(0),
        )
        .optional()?;
    match role.as_deref() {
        None | Some("") => Err(err(404, "Organization not found")),
        Some("readonly") => Err(err(403, "You have read-only access to this organization")),
        _ => Ok(()),
    }
}
// Go binds into typed structs first: a value of another JSON type is a 400 before any validation.
fn typed(input: &Value, plan: bool) -> Result<()> {
    let text = |v: &Value, keys: &[&str]| {
        (v.is_null() || v.is_object()) && keys.iter().all(|k| v[k].is_null() || v[k].is_string())
    };
    let keys: &[&str] = if plan {
        &[
            "name",
            "framework",
            "envFile",
            "envVar",
            "envFormat",
            "urlEnvVar",
            "uploadTokenEnvFile",
            "uploadTokenEnvVar",
        ]
    } else {
        &["name", "framework"]
    };
    let ok = (input.is_null() || input.is_object())
        && match &input["projects"] {
            Value::Null => plan,
            Value::Array(items) => items.iter().all(|p| {
                text(p, keys) && (!plan || text(&p["deployment"], &["platform", "instructions"]))
            }),
            _ => false,
        };
    if ok { Ok(()) } else { Err(invalid()) }
}
fn canonical(data: &Value) -> Result {
    let payload = plan::validate(data, std::path::Path::new("")).map_err(|s| validation(&s))?;
    for p in payload["projects"].as_array().unwrap() {
        if !account::FRAMEWORKS.split(", ").any(|s| p["framework"] == s) {
            return Err(validation(&format!(
                "Framework must be one of: {}",
                account::FRAMEWORKS
            )));
        }
    }
    Ok(payload)
}

fn create(db: &Connection, org: i64, user: i64, payload: &Value) -> Result {
    let mut ids = vec![];
    for entry in payload["projects"].as_array().ok_or_else(invalid)? {
        let name = field(entry, "name");
        let framework = field(entry, "framework");
        let existing=db.query_row("SELECT id,framework FROM projects WHERE organization_id=? AND name=? ORDER BY created_at LIMIT 1",params![org,name],|r|Ok((r.get::<_,String>(0)?,r.get::<_,String>(1)?))).optional()?;
        let (id, status) = if let Some((id, old)) = existing {
            if old != framework {
                return Err(validation(&format!(
                    "Project {name} already exists with framework {old}; requested {framework}"
                )));
            }
            if matches!(
                framework,
                "react" | "svelte" | "vuejs" | "jquery" | "flutter" | "android" | "ios"
            ) {
                db.execute("UPDATE projects SET source_map_token=? WHERE id=? AND source_map_token IS NULL",params![Uuid::new_v4().simple().to_string(),id])?;
                changed(db, "project_cache_changed", &id)?;
            }
            (id, "existing")
        } else {
            (
                account::insert_project(db, org, name, framework, user, 422)?,
                "created",
            )
        };
        ids.push(json!({"id":id,"status":status}))
    }
    Ok(Value::Array(ids))
}
fn resolve(db: &Connection, org: i64, ids: &Value, url: &str) -> Result {
    let mut items = vec![];
    for entry in ids.as_array().ok_or_else(invalid)? {
        if let Some(item)=db.query_row("SELECT name,framework,token,source_map_token FROM projects WHERE organization_id=? AND id=?",params![org,field(entry,"id")],|r|{
            let mut item=json!({"id":entry["id"],"name":r.get::<_,String>(0)?,"framework":r.get::<_,String>(1)?,"token":r.get::<_,String>(2)?});
            if let Some(token)=r.get::<_,Option<String>>(3)?{item["sourceMapToken"]=json!(token)}
            item["backendUrl"]=json!(origin::instance(url));
            item["status"]=entry["status"].clone();
            Ok(item)
        }).optional()?{items.push(item)}
    }
    Ok(Value::Array(items))
}
pub fn session(app: &App, c: &Call) -> Result {
    if !c.token.starts_with("tws_") {
        return Err(err(401, ""));
    }
    let mut db = app.db()?;
    let tx = db.transaction()?;
    let (user,org,email,name)=tx.query_row("SELECT s.user_id,s.organization_id,u.email,o.name FROM setup_tokens s JOIN users u ON u.id=s.user_id JOIN organizations o ON o.id=s.organization_id JOIN organization_users m ON m.user_id=s.user_id AND m.organization_id=s.organization_id WHERE m.role<>'readonly' AND s.token_hash=? AND s.expires_at>?",params![auth::hash(&c.token),now()],|r|Ok((r.get::<_,i64>(0)?,r.get::<_,i64>(1)?,r.get::<_,String>(2)?,r.get::<_,String>(3)?))).optional()?.ok_or(err(401,""))?;
    if gobind::cut().is_some() {
        return Err(err(400, "Could not read request body"));
    }
    if c.path == "setup/session" {
        let items=tx.prepare("SELECT id,name,framework FROM projects WHERE organization_id=? ORDER BY created_at")?.query_map([org],|r|Ok(json!({"id":r.get::<_,String>(0)?,"name":r.get::<_,String>(1)?,"framework":r.get::<_,String>(2)?})))?.collect::<rusqlite::Result<Vec<_>>>()?;
        return Ok(
            json!({"organizationId":org,"organizationName":name,"email":email,"backendUrl":origin::instance(&c.base),"projects":items}),
        );
    }
    if c.method == "PUT" {
        let input = parse(&c.body)?;
        typed(&input, true)?;
        let data = canonical(&input)?;
        tx.execute(
            "DELETE FROM setup_plans WHERE user_id=? AND organization_id=?",
            [user, org],
        )?;
        tx.execute("INSERT INTO setup_plans(id,user_id,organization_id,payload,status,created_at) VALUES(?,?,?,?,'pending',?)",params![Uuid::new_v4().to_string(),user,org,data,now()])?;
        tx.commit()?;
        return Ok(json!({"status":"pending"}));
    }
    let row=tx.query_row("SELECT status,reject_reason,result FROM setup_plans WHERE user_id=? AND organization_id=? ORDER BY created_at DESC LIMIT 1",[user,org],|r|Ok((r.get::<_,String>(0)?,r.get::<_,Option<String>>(1)?,r.get::<_,Option<String>>(2)?))).optional()?;
    let Some((status, reason, result)) = row else {
        return Ok(json!({"status":"none"}));
    };
    let mut v = json!({"status":status});
    match status.as_str() {
        "approved" => {
            v["projects"] = resolve(
                &tx,
                org,
                &crate::go_json::from_str(result.as_deref().unwrap_or("[]")).map_err(internal)?,
                &c.base,
            )?
        }
        "rejected" => v["reason"] = json!(reason),
        _ => {}
    }
    Ok(crate::go_json::sorted(v))
}

/// The projects a request is about to create, against the plan's limit. What the request gets wrong
/// is left for the handler to answer.
fn within_limit(app: &App, c: &Call, user: i64) -> Result<()> {
    let (org, payload) = if c.path == "projects/batch" {
        let input = parse(&c.body).unwrap_or_default();
        let valid = typed(&input, false).and_then(|_| canonical(&input));
        match (input["organizationId"].as_i64(), valid) {
            (Some(org), Ok(payload)) => (org, payload),
            _ => return Ok(()),
        }
    } else {
        let id = c
            .path
            .strip_prefix("setup/drafts/")
            .and_then(|p| p.strip_suffix("/approve"));
        let Some(id) = id else { return Ok(()) };
        let plan = app
            .read()?
            .query_row(
                "SELECT organization_id,payload FROM setup_plans WHERE id=? AND status='pending'",
                [id],
                |r| {
                    Ok((
                        r.get::<_, i64>(0)?,
                        r.get::<_, crate::go_json::Column>(1).map(|c| c.0)?,
                    ))
                },
            )
            .optional()?;
        match plan {
            Some(plan) => plan,
            None => return Ok(()),
        }
    };
    let new = {
        let db = app.read()?;
        if writable(&db, user, org).is_err() {
            return Ok(());
        }
        let mut statement =
            db.prepare("SELECT 1 FROM projects WHERE organization_id=? AND name=?")?;
        let mut new = 0;
        for entry in payload["projects"].as_array().into_iter().flatten() {
            if !statement.exists(params![org, field(entry, "name")])? {
                new += 1;
            }
        }
        new
    };
    if new == 0 {
        return Ok(());
    }
    companion::limit("project", org, new - 1)
}

pub fn dashboard(app: &App, c: &Call, user: i64) -> Result {
    if companion::get().is_some() {
        within_limit(app, c, user)?;
    }
    let mut db = app.db()?;
    let tx = db.transaction()?;
    let input = if c.body.is_empty() {
        Value::Null
    } else if c.path.starts_with("setup/drafts") {
        decode(&c.body).unwrap_or(Value::Null)
    } else {
        parse(&c.body)?
    };
    let v = match c.path.as_str() {
        "projects/batch" | "setup-tokens" => {
            let org = input["organizationId"]
                .as_i64()
                .filter(|n| *n != 0 && input.is_object())
                .ok_or_else(invalid)?;
            if c.path == "projects/batch" {
                typed(&input, false)?;
            }
            writable(&tx, user, org)?;
            if c.path == "projects/batch" {
                let ids = create(&tx, org, user, &canonical(&input)?)?;
                json!({"projects":resolve(&tx,org,&ids,&c.base)?})
            } else {
                let token = auth::opaque("tws_");
                let prefix = &token[..12];
                let end = stamp(Utc::now() + chrono::Duration::hours(6));
                tx.execute(
                    "DELETE FROM setup_tokens WHERE user_id=? AND organization_id=?",
                    [user, org],
                )?;
                tx.execute("INSERT INTO setup_tokens(id,token_hash,prefix,user_id,organization_id,created_at,expires_at) VALUES(?,?,?,?,?,?,?)",params![Uuid::new_v4().to_string(),auth::hash(&token),prefix,user,org,now(),end])?;
                json!({"token":token,"prefix":prefix,"expiresAt":end,"organizationId":org,"backendUrl":origin::instance(&c.base)})
            }
        }
        "setup/drafts" => {
            let org = get(&c.query, "organizationId")
                .parse::<i64>()
                .map_err(|_| err(400, "organizationId is required"))?;
            writable(&tx, user, org)?;
            let row=tx.query_row("SELECT p.id,p.status,p.payload,p.created_at,u.email,p.reject_reason,p.result FROM setup_plans p JOIN users u ON u.id=p.user_id WHERE p.organization_id=? ORDER BY CASE WHEN p.status='pending' THEN 0 ELSE 1 END,p.created_at DESC LIMIT 1",[org],|r|Ok((json!({"id":r.get::<_,String>(0)?,"status":r.get::<_,String>(1)?,"payload":r.get::<_, crate::go_json::Column>(2).map(|c| c.0)?,"createdAt":display_date(r.get(3)?),"requestedByEmail":r.get::<_,String>(4)?,"backendUrl":origin::instance(&c.base)}),r.get::<_,Option<String>>(5)?,r.get::<_,Option<String>>(6)?))).optional()?;
            let Some((mut draft, reason, result)) = row else {
                return Ok(json!({"draft":null}));
            };
            if let Some(s) = reason.filter(|s| !s.is_empty()) {
                draft["rejectReason"] = json!(s)
            }
            if let Some(s) = result.filter(|s| !s.is_empty()) {
                draft["projects"] = resolve(
                    &tx,
                    org,
                    &crate::go_json::from_str(&s).map_err(internal)?,
                    &c.base,
                )?
            }
            crate::go_json::order(
                &mut draft,
                &[
                    "id",
                    "status",
                    "payload",
                    "createdAt",
                    "requestedByEmail",
                    "rejectReason",
                    "backendUrl",
                    "projects",
                ],
            );
            json!({"draft":draft})
        }
        path => {
            let (key, action) = path
                .trim_start_matches("setup/drafts/")
                .split_once('/')
                .ok_or_else(invalid)?;
            let (org, status, payload) = tx
                .query_row(
                    "SELECT organization_id,status,payload FROM setup_plans WHERE id=?",
                    [key],
                    |r| {
                        Ok((
                            r.get::<_, i64>(0)?,
                            r.get::<_, String>(1)?,
                            r.get::<_, crate::go_json::Column>(2).map(|c| c.0)?,
                        ))
                    },
                )
                .optional()?
                .ok_or(err(404, "Proposal not found"))?;
            writable(&tx, user, org)?;
            let decided = || err(409, "This proposal was already decided");
            let rejected;
            if status != "pending" {
                return Err(decided());
            }
            let (state, reason, ids) = match action {
                "reject" => {
                    rejected = sdk::doc::members(&c.body)
                        .unwrap_or_default()
                        .into_iter()
                        .filter(|(k, ..)| k.eq_ignore_ascii_case("reason"))
                        .fold(String::new(), |reason, (_, v, _)| match v {
                            sdk::doc::J::Str(s) => s,
                            _ => reason,
                        });
                    let reason = rejected.trim();
                    if reason.chars().count() > 500 {
                        return Err(validation("Reason must be 500 characters or fewer"));
                    }
                    ("rejected", reason, None)
                }
                "approve" => ("approved", "", Some(create(&tx, org, user, &payload)?)),
                _ => return Err(err(404, "")),
            };
            if tx.execute("UPDATE setup_plans SET status=?,reject_reason=?,result=?,decided_at=?,decided_by=? WHERE id=? AND status='pending'",params![state,reason,ids,now(),user,key])?!=1{return Err(decided())}
            if let Some(ids) = ids {
                json!({"projects":resolve(&tx,org,&ids,&c.base)?})
            } else {
                json!({"status":state})
            }
        }
    };
    tx.commit()?;
    Ok(v)
}
