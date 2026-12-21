use super::*;
#[cfg(feature = "duckdb")]
use duckdb::OptionalExt;
use serde::Serialize;

pub const FRAMEWORKS: &str = "gin, fiber, chi, fasthttp, stdlib, custom, react, svelte, vuejs, nextjs, nestjs, express, remix, jquery, react-native, hono, cloudflare, opentelemetry, symfony, laravel, django, flutter, android, ios";
const MEMBERSHIP: &str =
    "FROM projects p JOIN organization_users m ON m.organization_id=p.organization_id
 LEFT JOIN project_user_roles r ON r.user_id=m.user_id AND r.project_id=p.id WHERE m.user_id=?";

#[derive(Clone)]
pub struct Project {
    pub id: String,
    pub org: i64,
    pub readonly: bool,
}
fn effective(role: String, override_role: Option<String>) -> String {
    if matches!(role.as_str(), "admin" | "owner") {
        role
    } else {
        override_role.unwrap_or(role)
    }
}
pub fn access(app: &App, c: &Call, user: i64) -> Result<Project> {
    if let Some(p) = &c.project {
        return Ok(p.clone());
    }
    let id = Uuid::parse_str(
        query::route(&c.path).map_or_else(|| get(&c.query, "projectId"), |(id, _, _)| id),
    )
    .ok()
    .filter(|v| !v.is_nil())
    .ok_or(err(400, ""))?
    .to_string();
    app.read()?
        .query_row(
            &format!("SELECT p.organization_id,m.role,r.role {MEMBERSHIP} AND p.id=?"),
            params![user, id],
            |r| {
                Ok(Project {
                    id: id.clone(),
                    org: r.get(0)?,
                    readonly: effective(r.get(1)?, r.get(2)?) == "readonly",
                })
            },
        )
        .optional()?
        .ok_or(err(403, "Access denied"))
}
pub fn projects(db: &Connection, user: i64, url: &str) -> Result<Vec<Value>> {
    let mut stmt = db.prepare_cached(&format!(
        "SELECT p.*,m.role AS membership,r.role AS override_role {MEMBERSHIP} ORDER BY p.created_at"
    ))?;
    let rows=stmt.query_map([user],|r|{
        let role=effective(r.get("membership")?,r.get("override_role")?);
        let text=|col:&str|r.get::<_,String>(col);
        let list=|col:&str|r.get::<_, crate::go_json::Column>(col).map(|c| c.0);
        let readonly=role=="readonly";
        let mut row=json!({"id":text("id")?,"name":text("name")?,
            "token":if readonly{"read-only-hidden-token".into()}else{text("token")?},"framework":text("framework")?,
            "organizationId":r.get::<_,i64>("organization_id")?,"createdAt":display_date(text("created_at")?)});
        if !readonly && let Some(t)=r.get::<_,Option<String>>("source_map_token")?{row["sourceMapToken"]=json!(t)}
        for (key,value) in [("dropHealthyHealthchecks",json!(r.get::<_,bool>("drop_healthy_healthchecks")?)),
            ("healthcheckPaths",list("healthcheck_paths")?),("profileLabelAllowlist",list("profile_label_allowlist")?),
            ("aiFlaggedTerms",list("ai_flagged_terms")?),("aiFlaggedLanguages",list("ai_flagged_languages")?),
            ("backendUrl",json!(origin::instance(url))),("role",json!(role))]{row[key]=value}
        Ok(row)
    })?;
    Ok(rows.collect::<rusqlite::Result<_>>()?)
}
pub fn bundle(db: &Connection, user: i64, url: &str) -> Result {
    let account=db.query_row("SELECT email,name,created_at FROM users WHERE id=?",[user],|r|Ok(json!({
        "id":user,"email":r.get::<_,String>(0)?,"name":r.get::<_,String>(1)?,"createdAt":display_date(r.get(2)?)
    }))).optional()?.ok_or(err(401,""))?;
    let orgs=db.prepare("SELECT o.id,o.name,o.timezone,m.role FROM organizations o JOIN organization_users m ON m.organization_id=o.id WHERE m.user_id=? ORDER BY o.id")?.query_map([user],|r|Ok(json!({
        "id":r.get::<_,i64>(0)?,"name":r.get::<_,String>(1)?,"role":r.get::<_,String>(3)?,"timezone":r.get::<_,String>(2)?
    })))?.collect::<rusqlite::Result<Vec<_>>>()?;
    Ok(json!({"token":"","user":account,"projects":projects(db,user,url)?,"organizations":orgs}))
}
pub fn insert_project(
    db: &Connection,
    org: i64,
    name: &str,
    framework: &str,
    user: i64,
    code: u16,
) -> Result<String> {
    if !FRAMEWORKS.split(", ").any(|s| s == framework) {
        return Err(err(
            code,
            &format!("Framework must be one of: {FRAMEWORKS}"),
        ));
    }
    let id = Uuid::new_v4().to_string();
    let source = matches!(
        framework,
        "react" | "svelte" | "vuejs" | "jquery" | "flutter" | "android" | "ios"
    )
    .then(|| Uuid::new_v4().simple().to_string());
    db.execute(r#"INSERT INTO projects(id,name,framework,token,organization_id,source_map_token,created_at,drop_healthy_healthchecks,healthcheck_paths,profile_label_allowlist,ai_flagged_terms,ai_flagged_languages)
        VALUES(?,?,?,?,?,?,?,true,'[]','[]','[]','["en"]')"#,params![id,name,framework,Uuid::new_v4().simple().to_string(),org,source,now()])?;
    changed(db, "project_cache_changed", &id)?;
    dashboards::populate(db, org, user, &id, name, framework)?;
    Ok(id)
}
// Go answers these routes with its binder's own sentence.
fn bind(body: &[u8], name: &str, fields: gobind::Fields, required: &[&str]) -> Result {
    let req = gobind::bind(body, name, fields)?;
    let missing: Vec<String> = required
        .iter()
        .filter(|key| plan::field(&req, key).is_empty())
        .map(|key| {
            let field = key[..1].to_uppercase() + &key[1..];
            format!("Key: '{name}.{field}' Error:Field validation for '{field}' failed on the 'required' tag")
        })
        .collect();
    if missing.is_empty() {
        Ok(req)
    } else {
        Err(err(400, &missing.join("\n")))
    }
}
const CREATE: gobind::Fields = &[
    ("name", gobind::Go::Text),
    ("framework", gobind::Go::Text),
    ("organizationId", gobind::Go::Int),
];
const UPDATE: gobind::Fields = &[
    ("name", gobind::Go::Text),
    ("framework", gobind::Go::Text),
    ("dropHealthyHealthchecks", gobind::Go::Flag),
    ("healthcheckPaths", gobind::Go::Texts),
    ("profileLabelAllowlist", gobind::Go::Texts),
    ("aiFlaggedTerms", gobind::Go::Texts),
    ("aiFlaggedLanguages", gobind::Go::Texts),
];
pub fn create(app: &App, c: &Call, user: i64, org: i64) -> Result {
    let req = bind(&c.body, "CreateProjectRequest", CREATE, &["framework"])?;
    let (name, framework) = (plan::field(&req, "name"), plan::field(&req, "framework"));
    validate_name(name)?;
    let org = req["organizationId"].as_i64().unwrap_or(org);
    let allowed = |db: &Connection| -> Result<()> {
        if !db.prepare_cached("SELECT 1 FROM organization_users WHERE user_id=? AND organization_id=? AND role!='readonly'")?.exists([user,org])?{
            return Err(err(403,"You don't have permission to create projects in this organization"))
        }
        Ok(())
    };
    if companion::get().is_some() && FRAMEWORKS.split(", ").any(|s| s == framework) {
        allowed(&*app.read()?)?;
        companion::limit("project", org, 0)?;
    }
    let mut db = app.db()?;
    let tx = db.transaction()?;
    allowed(&tx)?;
    let id = insert_project(&tx, org, name, framework, user, 422)?;
    let mut row = projects(&tx, user, &c.base)?
        .into_iter()
        .find(|r| r["id"] == id)
        .ok_or(err(500, ""))?;
    row["healthcheckPaths"] = Value::Null;
    tx.commit()?;
    Ok(row)
}

#[derive(Default, Serialize, Deserialize)]
#[serde(default, rename_all = "camelCase")]
struct Viewer {
    layout: String,
    self_time: bool,
    breakdown: bool,
    parent_box: bool,
}
#[derive(Default, Serialize, Deserialize)]
#[serde(default)]
struct Language {
    locale: String,
}
fn preference(key: &str, bytes: &[u8]) -> Result {
    if key == "language" {
        let lang: Language = parse(bytes)?;
        if !matches!(lang.locale.as_str(), "" | "en" | "zh-CN") {
            return Err(validation(
                "locale must be empty (browser default) or one of en, zh-CN",
            ));
        }
        Ok(json!(lang))
    } else {
        let viewer: Viewer = parse(bytes)?;
        if !matches!(viewer.layout.as_str(), "tree" | "flame") {
            return Err(validation("layout must be tree or flame"));
        }
        Ok(json!(viewer))
    }
}
pub fn preferences(app: &App, c: &Call, user: i64) -> Result {
    if user == 0 {
        return Err(err(401, ""));
    }
    let db = app.db()?;
    if c.method == "GET" {
        let read = |key: &str, default: Value| -> Result {
            let value: Option<String> = db
                .query_row(
                    "SELECT value FROM user_preferences WHERE user_id=? AND pref_key=?",
                    params![user, key],
                    |r| r.get(0),
                )
                .optional()?;
            Ok(value
                .and_then(|s| preference(key, s.as_bytes()).ok())
                .unwrap_or(default))
        };
        return Ok(
            json!({"language":read("language",json!(Language::default()))?,
            "spanViewer":read("span_viewer",json!(Viewer{layout:"tree".into(),..Default::default()}))?}),
        );
    }
    let key = if c.path.ends_with("/language") {
        "language"
    } else {
        "span_viewer"
    };
    let pref = preference(key, &c.body)?;
    db.execute("INSERT INTO user_preferences(user_id,pref_key,value,updated_at) VALUES (?,?,?,?)
        ON CONFLICT(user_id,pref_key) DO UPDATE SET value=excluded.value,updated_at=excluded.updated_at",params![user,key,pref,now()])?;
    Ok(pref)
}
pub fn slow(app: &App, c: &Call, p: &Project) -> Result {
    if c.method == "GET" {
        let endpoint = get(&c.query, "endpoint");
        if endpoint.is_empty() {
            return Err(err(400, "endpoint is required"));
        }
        let endpoint = &gobind::unescape(endpoint);
        return Ok(app
            .view(None)?
            .query_row(
                "SELECT offset_ms,reason FROM slow_endpoints WHERE project_id=? AND endpoint=?",
                [&p.id, endpoint],
                |r| Ok(json!({"offsetMs":r.get::<_,u32>(0)?,"reason":r.get::<_,String>(1)?})),
            )
            .optional()?
            .unwrap_or(json!({"offsetMs":0,"reason":""})));
    }

    if p.readonly {
        return Err(err(403, "Access denied"));
    }
    #[derive(Deserialize, Default)]
    #[serde(default, rename_all = "camelCase")]
    struct Mark {
        endpoint: String,
        offset_ms: u32,
        reason: String,
    }
    let mark: Mark = gobind::read(
        &c.body,
        "SetSlowEndpointRequest",
        &[
            ("endpoint", gobind::Go::Text),
            ("offsetMs", gobind::Go::Uint32),
            ("reason", gobind::Go::Text),
        ],
    )?;
    if mark.endpoint.is_empty() {
        return Err(err(
            400,
            "Key: 'SetSlowEndpointRequest.Endpoint' Error:Field validation for 'Endpoint' failed on the 'required' tag",
        ));
    }
    app.store()?.execute("INSERT OR REPLACE INTO slow_endpoints(project_id,endpoint,offset_ms,reason) VALUES(?,?,?,?)",telemetry::params![p.id,mark.endpoint,mark.offset_ms,mark.reason])?;
    Ok(json!({"offsetMs":mark.offset_ms}))
}

pub fn validate_name(name: &str) -> Result<()> {
    if !(1..=100).contains(&name.chars().count()) {
        return Err(validation(
            "Project name must be between 1 and 100 characters",
        ));
    }
    if !name
        .chars()
        .all(|v| v.is_ascii_alphanumeric() || v.is_ascii_whitespace() || matches!(v, '-' | '_'))
    {
        return Err(validation(
            "Project name can only contain letters, numbers, spaces, hyphens, and underscores",
        ));
    }
    Ok(())
}
fn clean(values: &Value, key: &str) -> Result<Option<Value>> {
    if values.is_null() {
        return Ok(None);
    }
    let raw: Vec<String> = serde_json::from_value(values.clone()).map_err(|_| invalid())?;
    let limit = match key {
        "healthcheckPaths" => Some((50, "healthcheck paths")),
        "profileLabelAllowlist" => Some((20, "profile label keys")),
        "aiFlaggedTerms" => Some((200, "flagged terms")),
        _ => None,
    };
    if let Some((max, what)) = limit
        && raw.len() > max
    {
        return Err(validation(&format!("At most {max} {what} are allowed")));
    }
    let mut out = Vec::new();
    for x in raw {
        let s = x.trim();
        if s.is_empty() {
            continue;
        }
        let mut value = s.to_string();
        match key {
            "healthcheckPaths" => {
                if s.chars().count() > 200 {
                    return Err(validation(
                        "Healthcheck paths must be at most 200 characters",
                    ));
                }
                let path = s.strip_prefix('*').unwrap_or(s);
                let path = path.strip_suffix('*').unwrap_or(path);
                if !path.starts_with('/') {
                    return Err(validation(
                        "Healthcheck paths must start with / (a leading or trailing * is allowed as a wildcard)",
                    ));
                }
                if path.contains('*') {
                    return Err(validation(
                        "Wildcards are only allowed as a single leading or trailing *",
                    ));
                }
                if path == "/" && path != s {
                    return Err(validation(
                        "Wildcard healthcheck paths need at least one character besides /",
                    ));
                }
            }
            "profileLabelAllowlist" => {
                if s.eq_ignore_ascii_case("endpoint") {
                    continue;
                }
                if s.chars().count() > 100 {
                    return Err(validation(
                        "Profile label keys must be at most 100 characters",
                    ));
                }
                if !s
                    .bytes()
                    .all(|b| b.is_ascii_alphanumeric() || b"._:-".contains(&b))
                {
                    return Err(validation(
                        "Profile label keys may only contain letters, numbers, and . _ : -",
                    ));
                }
            }
            "aiFlaggedTerms" => {
                value = s.to_lowercase();
                if value.chars().count() > 100 {
                    return Err(validation("Flagged terms must be at most 100 characters"));
                }
            }
            _ => {
                value = s.to_lowercase();
                if !matches!(
                    value.as_str(),
                    "en" | "de" | "es" | "fr" | "it" | "pt" | "sr"
                ) {
                    return Err(validation(&format!(
                        "Unknown flagged-term language pack: {value}"
                    )));
                }
            }
        }
        if key == "healthcheckPaths" || !out.contains(&value) {
            out.push(value)
        }
    }
    Ok(Some(json!(out)))
}
pub fn edit(app: &App, c: &Call, p: &Project, user: i64) -> Result {
    if p.readonly {
        return Err(err(403, "Access denied"));
    }
    let req = if c.method == "DELETE" {
        bind(
            &c.body,
            "DeleteProjectRequest",
            &[("name", gobind::Go::Text)],
            &["name"],
        )?
    } else {
        bind(
            &c.body,
            "UpdateProjectRequest",
            UPDATE,
            &["name", "framework"],
        )?
    };
    let name = plan::field(&req, "name");
    let mut db = app.db()?;
    let tx = db.transaction()?;
    if c.method == "DELETE" {
        if !tx
            .prepare("SELECT 1 FROM projects WHERE id=? AND name=?")?
            .exists(params![p.id, name])?
        {
            return Err(validation("Project name does not match"));
        }
        // Page deliveries queued by Go identify the project only through the page.
        tx.execute(
            "UPDATE notification_outbox SET status='cancelled',sent_at=?
             WHERE status IN ('pending','sending') AND (project_id=? OR
             cancel_key IN (SELECT 'page:' || CAST(id AS TEXT) FROM pages WHERE project_id=?))",
            params![now(), p.id, p.id],
        )?;
        for table in [
            "notification_rules",
            "notification_channels",
            "widget_groups",
            "project_dashboards",
            "starred_dashboard_widgets",
            "source_maps",
            "metric_registry",
            "project_user_roles",
            "sdk_config_rules",
            "sdk_captures",
        ] {
            tx.execute(&format!("DELETE FROM {table} WHERE project_id=?"), [&p.id])?;
        }
        tx.execute(
            "DELETE FROM projects WHERE id=? AND name=?",
            params![p.id, name],
        )?;
        changed(&tx, "project_cache_changed", &p.id)?;
        tx.commit()?;
        return Ok(json!({}));
    }
    validate_name(name)?;
    let framework = plan::field(&req, "framework");
    if framework.is_empty() {
        return Err(invalid());
    }
    if !FRAMEWORKS.split(", ").any(|s| s == framework) {
        return Err(validation(&format!(
            "Framework must be one of: {FRAMEWORKS}"
        )));
    }
    let drop_healthy = req["dropHealthyHealthchecks"].as_bool();
    tx.execute("UPDATE projects SET name=?,framework=?,drop_healthy_healthchecks=coalesce(?,drop_healthy_healthchecks) WHERE id=?",params![name,framework,drop_healthy,p.id])?;
    for (key, column) in [
        ("healthcheckPaths", "healthcheck_paths"),
        ("profileLabelAllowlist", "profile_label_allowlist"),
        ("aiFlaggedTerms", "ai_flagged_terms"),
        ("aiFlaggedLanguages", "ai_flagged_languages"),
    ] {
        if let Some(value) = clean(&req[key], key)? {
            tx.execute(
                &format!("UPDATE projects SET {column}=? WHERE id=?"),
                params![value, p.id],
            )?;
        }
    }
    let mut project = projects(&tx, user, &c.base)?
        .into_iter()
        .find(|r| r["id"] == p.id)
        .ok_or(err(404, "Project not found"))?;
    project["role"] = json!("");
    changed(&tx, "project_cache_changed", &p.id)?;
    tx.commit()?;
    Ok(project)
}
