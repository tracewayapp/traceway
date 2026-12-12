use super::*;
#[cfg(feature = "duckdb")]
use duckdb::OptionalExt;
use serde::Serialize;

pub const FRAMEWORKS: &str = "gin, fiber, chi, fasthttp, stdlib, custom, react, svelte, vuejs, nextjs, nestjs, express, remix, jquery, react-native, hono, cloudflare, opentelemetry, symfony, laravel, django, flutter, android, ios";
const MEMBERSHIP: &str =
    "FROM projects p JOIN organization_users m ON m.organization_id=p.organization_id
 LEFT JOIN project_user_roles r ON r.user_id=m.user_id AND r.project_id=p.id WHERE m.user_id=?";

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
    let id = Uuid::parse_str(
        query::route(&c.path).map_or_else(|| get(&c.query, "projectId"), |(id, _, _)| id),
    )
    .ok()
    .filter(|v| !v.is_nil())
    .ok_or(err(400, ""))?
    .to_string();
    app.db()?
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
        let list=|col:&str|r.get::<_,Value>(col);
        let mut row=json!({"id":text("id")?,"name":text("name")?,"framework":text("framework")?,
            "organizationId":r.get::<_,i64>("organization_id")?,"role":role,"backendUrl":url,
            "createdAt":display_date(text("created_at")?),"token":"read-only-hidden-token",
            "dropHealthyHealthchecks":r.get::<_,bool>("drop_healthy_healthchecks")?,
            "healthcheckPaths":list("healthcheck_paths")?,"profileLabelAllowlist":list("profile_label_allowlist")?,
            "aiFlaggedTerms":list("ai_flagged_terms")?,"aiFlaggedLanguages":list("ai_flagged_languages")?});
        if role!="readonly"{
            row["token"]=json!(text("token")?);
            if let Some(t)=r.get::<_,Option<String>>("source_map_token")?{row["sourceMapToken"]=json!(t)}
        }
        Ok(row)
    })?;
    Ok(rows.collect::<rusqlite::Result<_>>()?)
}
pub fn bundle(db: &Connection, user: i64, url: &str) -> Result {
    let account=db.query_row("SELECT email,name,created_at FROM users WHERE id=?",[user],|r|Ok(json!({
        "id":user,"email":r.get::<_,String>(0)?,"name":r.get::<_,String>(1)?,"createdAt":display_date(r.get(2)?)
    }))).optional()?.ok_or(err(401,""))?;
    let orgs=db.prepare("SELECT o.id,o.name,o.timezone,m.role FROM organizations o JOIN organization_users m ON m.organization_id=o.id WHERE m.user_id=? ORDER BY o.id")?.query_map([user],|r|Ok(json!({
        "id":r.get::<_,i64>(0)?,"name":r.get::<_,String>(1)?,"timezone":r.get::<_,String>(2)?,"role":r.get::<_,String>(3)?
    })))?.collect::<rusqlite::Result<Vec<_>>>()?;
    Ok(json!({"user":account,"projects":projects(db,user,url)?,"organizations":orgs,"token":""}))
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
    dashboards::populate(db, org, user, &id, name, framework)?;
    Ok(id)
}
pub fn create(app: &App, c: &Call, user: i64, org: i64) -> Result {
    #[derive(Deserialize)]
    #[serde(rename_all = "camelCase")]
    struct Create {
        #[serde(default)]
        name: String,
        framework: String,
        organization_id: Option<i64>,
    }
    let req: Create = parse(&c.body)?;
    if req.framework.is_empty() {
        return Err(invalid());
    }
    if !(1..=100).contains(&req.name.chars().count()) {
        return Err(validation(
            "Project name must be between 1 and 100 characters",
        ));
    }
    if !req
        .name
        .chars()
        .all(|v| v.is_ascii_alphanumeric() || v.is_ascii_whitespace() || matches!(v, '-' | '_'))
    {
        return Err(validation(
            "Project name can only contain letters, numbers, spaces, hyphens, and underscores",
        ));
    }
    let org = req.organization_id.unwrap_or(org);
    let mut db = app.db()?;
    let tx = db.transaction()?;
    if !tx.prepare_cached("SELECT 1 FROM organization_users WHERE user_id=? AND organization_id=? AND role!='readonly'")?.exists([user,org])?{
        return Err(err(403,"You don't have permission to create projects in this organization"))
    }
    let id = insert_project(&tx, org, &req.name, &req.framework, user, 422)?;
    let mut row = projects(&tx, user, &app.url)?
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
    parent_box: bool,
    self_time: bool,
    breakdown: bool,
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
pub fn slow(app: &App, c: &Call, p: &Project, user: &auth::Identity) -> Result {
    if c.method == "GET" {
        let endpoint = get(&c.query, "endpoint");
        if endpoint.is_empty() {
            return Err(err(400, "endpoint is required"));
        }
        return Ok(app
            .store()?
            .query_row(
                "SELECT offset_ms,reason FROM slow_endpoints WHERE project_id=? AND endpoint=?",
                [&p.id, endpoint],
                |r| Ok(json!({"offsetMs":r.get::<_,u32>(0)?,"reason":r.get::<_,String>(1)?})),
            )
            .optional()?
            .unwrap_or(json!({"offsetMs":0,"reason":""})));
    }
    agent_write(app, c, p, user, 200, || {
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
        let mark: Mark = parse(&c.body)?;
        if mark.endpoint.is_empty() {
            return Err(invalid());
        }
        app.store()?.execute("INSERT OR REPLACE INTO slow_endpoints(project_id,endpoint,offset_ms,reason) VALUES(?,?,?,?)",telemetry::params![p.id,mark.endpoint,mark.offset_ms,mark.reason])?;
        Ok(json!({"offsetMs":mark.offset_ms}))
    })
}

pub fn agent_write(
    app: &App,
    c: &Call,
    p: &Project,
    user: &auth::Identity,
    success: u16,
    action: impl FnOnce() -> Result,
) -> Result {
    let agent = user.kind != "session";
    let write = || -> Result {
        if agent
            && !app.db()?.query_row(
                "SELECT agent_write_enabled FROM organizations WHERE id=?",
                [p.org],
                |r| r.get::<_, bool>(0),
            )?
        {
            return Err(err(
                403,
                "Agent write access is turned off for this organization. An organization admin can turn it on in Settings > Agent Access.",
            ));
        }
        action()
    };
    let result = write();
    if agent {
        let path = format!("/api/{}", c.path);
        let route = if let Some((route, true)) = documents::agent(c)
            .or_else(|| sdk::agent(c))
            .or_else(|| slo::agent(c))
            .or_else(|| monitor::paging::agent(c))
        {
            format!("/api/{route}")
        } else if let Some((base, id, action, _)) = monitor::route(c)
            && id > 0
        {
            format!(
                "/api/{base}/:id{}",
                if action.is_empty() {
                    String::new()
                } else {
                    format!("/{action}")
                }
            )
        } else {
            path.clone()
        };
        app.db()?.execute("INSERT INTO agent_write_events(id,organization_id,project_id,user_id,credential_kind,credential_ref,method,route,path,status_code,created_at)
            VALUES(?,?,?,?,?,?,?,?,?,?,?)",params![Uuid::new_v4().to_string(),p.org,p.id,user.id,user.kind,user.reference,c.method,route,path,result.as_ref().map_or_else(|e|e.0,|_|success),now()])?;
    }
    result
}
