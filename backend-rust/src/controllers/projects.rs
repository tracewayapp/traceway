//! The projects of an organization and their settings.

use std::sync::Arc;

use axum::{
    Json, Router,
    extract::State,
    http::StatusCode,
    routing::{get, post},
};
use rusqlite::{OptionalExtension, params};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use uuid::Uuid;

use super::account::{MEMBERSHIP, effective};
use crate::models::project::Project;
use crate::{
    Connection, Row,
    app::App,
    controllers::{
        dashboards,
        members::{self, OrgRole},
    },
    db::peers::changed,
    error::{Result, err, validation},
    ext,
    middleware::{
        auth::Identity,
        endpoint::{Role, allow},
        extract::{BaseUrl, Body},
        origin,
    },
    time::{display_date, now},
};

pub fn routes() -> Router<Arc<App>> {
    Router::new()
        .route(
            "/api/projects",
            get(allow(Role::User, list).agents_read())
                .post(allow(Role::Project, create))
                .put(allow(Role::ProjectWriter, update))
                .delete(allow(Role::ProjectWriter, delete)),
        )
        .route(
            "/api/projects/source-map-token",
            post(allow(Role::ProjectWriter, new_source_map_token)),
        )
}

/// What a project is instrumented with.
#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub struct Framework(&'static str);

impl Framework {
    const ALL: [&str; 24] = [
        "gin",
        "fiber",
        "chi",
        "fasthttp",
        "stdlib",
        "custom",
        "react",
        "svelte",
        "vuejs",
        "nextjs",
        "nestjs",
        "express",
        "remix",
        "jquery",
        "react-native",
        "hono",
        "cloudflare",
        "opentelemetry",
        "symfony",
        "laravel",
        "django",
        "flutter",
        "android",
        "ios",
    ];

    pub fn parse(name: &str) -> Result<Self> {
        match Self::ALL.into_iter().find(|known| *known == name) {
            Some(known) => Ok(Self(known)),
            None => Err(validation(&format!(
                "Framework must be one of: {}",
                Self::ALL.join(", ")
            ))),
        }
    }

    pub fn name(self) -> &'static str {
        self.0
    }

    /// Whether its builds upload source maps or debug symbols, for which a project has a token.
    pub fn uploads_symbols(self) -> bool {
        matches!(
            self.0,
            "react" | "svelte" | "vuejs" | "jquery" | "flutter" | "android" | "ios"
        )
    }
}

/// A project as its members see it.
#[derive(Clone, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Details {
    pub id: String,
    name: String,
    token: String,
    framework: String,
    organization_id: i64,
    created_at: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    source_map_token: Option<String>,
    drop_healthy_healthchecks: bool,
    healthcheck_paths: Vec<String>,
    profile_label_allowlist: Vec<String>,
    ai_flagged_terms: Vec<String>,
    ai_flagged_languages: Vec<String>,
    backend_url: String,
    role: OrgRole,
}

impl Details {
    pub fn list(db: &Connection, user: i64, base: &str) -> Result<Vec<Self>> {
        let projects = db
            .prepare_cached(&format!("{} ORDER BY p.created_at", Self::select()))?
            .query_map([user], |row| Self::read(row, base))?
            .collect::<rusqlite::Result<_>>()?;
        Ok(projects)
    }

    fn find(db: &Connection, user: i64, project: &str, base: &str) -> Result<Self> {
        db.query_row(
            &format!("{} AND p.id=?", Self::select()),
            params![user, project],
            |row| Self::read(row, base),
        )
        .optional()?
        .ok_or_else(|| err(404, "Project not found"))
    }

    fn select() -> String {
        format!("SELECT p.*,m.role AS membership,r.role AS override_role {MEMBERSHIP}")
    }

    fn read(row: &Row, base: &str) -> rusqlite::Result<Self> {
        let list = |column: &str| {
            let stored: Value = row.get(column)?;
            Ok::<Vec<String>, rusqlite::Error>(serde_json::from_value(stored).unwrap_or_default())
        };
        let role = effective(row.get("membership")?, row.get("override_role")?);
        let (token, source_map_token) = if role == OrgRole::Readonly {
            ("read-only-hidden-token".into(), None)
        } else {
            (row.get("token")?, row.get("source_map_token")?)
        };
        Ok(Self {
            id: row.get("id")?,
            name: row.get("name")?,
            token,
            framework: row.get("framework")?,
            organization_id: row.get("organization_id")?,
            created_at: display_date(row.get("created_at")?),
            source_map_token,
            drop_healthy_healthchecks: row.get("drop_healthy_healthchecks")?,
            healthcheck_paths: list("healthcheck_paths")?,
            profile_label_allowlist: list("profile_label_allowlist")?,
            ai_flagged_terms: list("ai_flagged_terms")?,
            ai_flagged_languages: list("ai_flagged_languages")?,
            backend_url: origin::instance(base),
            role,
        })
    }
}

fn list(
    State(app): State<Arc<App>>,
    user: Identity,
    BaseUrl(base): BaseUrl,
) -> Result<Json<Vec<Details>>> {
    Details::list(&*app.read()?, user.id, &base).map(Json)
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Create {
    #[serde(default)]
    name: String,
    framework: String,
    /// The organization of the request's project when it is missing.
    organization_id: Option<i64>,
}

fn create(
    State(app): State<Arc<App>>,
    project: Project,
    user: Identity,
    BaseUrl(base): BaseUrl,
    Body(input): Body<Create>,
) -> Result<(StatusCode, Json<Details>)> {
    check_name(&input.name)?;
    let organization = input.organization_id.unwrap_or(project.org);
    let mut db = app.db()?;
    let tx = db.transaction()?;
    if members::role(&tx, organization, user.id)?.is_none_or(|role| role == OrgRole::Readonly) {
        return Err(err(
            403,
            "You don't have permission to create projects in this organization",
        ));
    }
    let framework = Framework::parse(&input.framework)?;
    ext::limit_project(&tx, organization)?;
    let id = insert(&tx, organization, &input.name, framework, user.id)?;
    let created = Details::find(&tx, user.id, &id, &base)?;
    tx.commit()?;
    Ok((StatusCode::CREATED, Json(created)))
}

/// Adds a project with new tokens and the dashboards of its framework, and returns its id.
pub fn insert(
    db: &Connection,
    organization: i64,
    name: &str,
    framework: Framework,
    creator: i64,
) -> Result<String> {
    let id = Uuid::new_v4().to_string();
    db.execute(
        r#"INSERT INTO projects(id,name,framework,token,organization_id,source_map_token,created_at,
            drop_healthy_healthchecks,healthcheck_paths,profile_label_allowlist,ai_flagged_terms,
            ai_flagged_languages)
        VALUES(?,?,?,?,?,?,?,true,'[]','[]','[]','["en"]')"#,
        params![
            id,
            name,
            framework.name(),
            new_token(),
            organization,
            framework.uploads_symbols().then(new_token),
            now()
        ],
    )?;
    changed(db, "project_cache_changed", &id)?;
    dashboards::populate(db, organization, creator, &id, name, framework.name())?;
    Ok(id)
}

pub fn new_token() -> String {
    Uuid::new_v4().simple().to_string()
}

pub fn check_name(name: &str) -> Result<()> {
    if !(1..=100).contains(&name.chars().count()) {
        return Err(validation(
            "Project name must be between 1 and 100 characters",
        ));
    }
    if !name
        .chars()
        .all(|c| c.is_ascii_alphanumeric() || c.is_ascii_whitespace() || matches!(c, '-' | '_'))
    {
        return Err(validation(
            "Project name can only contain letters, numbers, spaces, hyphens, and underscores",
        ));
    }
    Ok(())
}

/// The lists are left as they are when they are missing.
#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Update {
    name: String,
    framework: String,
    drop_healthy_healthchecks: Option<bool>,
    healthcheck_paths: Option<Vec<String>>,
    profile_label_allowlist: Option<Vec<String>>,
    ai_flagged_terms: Option<Vec<String>>,
    ai_flagged_languages: Option<Vec<String>>,
}

fn update(
    State(app): State<Arc<App>>,
    project: Project,
    user: Identity,
    BaseUrl(base): BaseUrl,
    Body(input): Body<Update>,
) -> Result<Json<Details>> {
    check_name(&input.name)?;
    let framework = Framework::parse(&input.framework)?;
    let lists = [
        (
            "healthcheck_paths",
            checked(
                input.healthcheck_paths,
                50,
                "healthcheck paths",
                healthcheck_path,
            )?,
        ),
        (
            "profile_label_allowlist",
            checked(
                input.profile_label_allowlist,
                20,
                "profile label keys",
                profile_label,
            )?,
        ),
        (
            "ai_flagged_terms",
            checked(input.ai_flagged_terms, 200, "flagged terms", flagged_term)?,
        ),
        (
            "ai_flagged_languages",
            checked(
                input.ai_flagged_languages,
                20,
                "flagged languages",
                flagged_language,
            )?,
        ),
    ];
    let mut db = app.db()?;
    let tx = db.transaction()?;
    tx.execute(
        "UPDATE projects SET name=?,framework=?,
            drop_healthy_healthchecks=coalesce(?,drop_healthy_healthchecks) WHERE id=?",
        params![
            input.name,
            framework.name(),
            input.drop_healthy_healthchecks,
            project.id
        ],
    )?;
    for (column, list) in lists {
        if let Some(list) = list {
            tx.execute(
                &format!("UPDATE projects SET {column}=? WHERE id=?"),
                params![json!(list), project.id],
            )?;
        }
    }
    let updated = Details::find(&tx, user.id, &project.id, &base)?;
    changed(&tx, "project_cache_changed", &project.id)?;
    tx.commit()?;
    Ok(Json(updated))
}

/// Reads each entry of a list with `read`, without the blank and repeated ones and those that `read`
/// has no use for.
fn checked(
    list: Option<Vec<String>>,
    most: usize,
    what: &str,
    read: impl Fn(&str) -> Result<Option<String>>,
) -> Result<Option<Vec<String>>> {
    let Some(list) = list else {
        return Ok(None);
    };
    if list.len() > most {
        return Err(validation(&format!("At most {most} {what} are allowed")));
    }
    let mut kept = Vec::with_capacity(list.len());
    for entry in list.iter().map(|entry| entry.trim()) {
        if !entry.is_empty()
            && let Some(entry) = read(entry)?
            && !kept.contains(&entry)
        {
            kept.push(entry);
        }
    }
    Ok(Some(kept))
}

fn healthcheck_path(pattern: &str) -> Result<Option<String>> {
    if pattern.chars().count() > 200 {
        return Err(validation(
            "Healthcheck paths must be at most 200 characters",
        ));
    }
    let path = pattern.strip_prefix('*').unwrap_or(pattern);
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
    if path == "/" && path != pattern {
        return Err(validation(
            "Wildcard healthcheck paths need at least one character besides /",
        ));
    }
    Ok(Some(pattern.to_owned()))
}

fn profile_label(key: &str) -> Result<Option<String>> {
    // Profiles always keep this one.
    if key.eq_ignore_ascii_case("endpoint") {
        return Ok(None);
    }
    if key.chars().count() > 100 {
        return Err(validation(
            "Profile label keys must be at most 100 characters",
        ));
    }
    if !key
        .bytes()
        .all(|b| b.is_ascii_alphanumeric() || b"._:-".contains(&b))
    {
        return Err(validation(
            "Profile label keys may only contain letters, numbers, and . _ : -",
        ));
    }
    Ok(Some(key.to_owned()))
}

fn flagged_term(term: &str) -> Result<Option<String>> {
    let term = term.to_lowercase();
    if term.chars().count() > 100 {
        return Err(validation("Flagged terms must be at most 100 characters"));
    }
    Ok(Some(term))
}

fn flagged_language(language: &str) -> Result<Option<String>> {
    let language = language.to_lowercase();
    if !matches!(
        language.as_str(),
        "en" | "de" | "es" | "fr" | "it" | "pt" | "sr"
    ) {
        return Err(validation(&format!(
            "Unknown flagged-term language pack: {language}"
        )));
    }
    Ok(Some(language))
}

#[derive(Deserialize)]
struct Delete {
    /// Typed by the user, to be sure they mean this project.
    name: String,
}

fn delete(
    State(app): State<Arc<App>>,
    project: Project,
    Body(input): Body<Delete>,
) -> Result<Json<Value>> {
    let mut db = app.db()?;
    let tx = db.transaction()?;
    if !tx
        .prepare("SELECT 1 FROM projects WHERE id=? AND name=?")?
        .exists(params![project.id, input.name])?
    {
        return Err(validation("Project name does not match"));
    }
    // The delivery of a page may name its project through the page alone.
    tx.execute(
        "UPDATE notification_outbox SET status='cancelled',sent_at=?
         WHERE status IN ('pending','sending') AND (project_id=? OR
         cancel_key IN (SELECT 'page:' || CAST(id AS TEXT) FROM pages WHERE project_id=?))",
        params![now(), project.id, project.id],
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
        tx.execute(
            &format!("DELETE FROM {table} WHERE project_id=?"),
            [&project.id],
        )?;
    }
    tx.execute("DELETE FROM projects WHERE id=?", [&project.id])?;
    changed(&tx, "project_cache_changed", &project.id)?;
    tx.commit()?;
    Ok(Json(json!({})))
}

fn new_source_map_token(State(app): State<Arc<App>>, project: Project) -> Result<Json<Value>> {
    let token = new_token();
    let db = app.db()?;
    db.execute(
        "UPDATE projects SET source_map_token=? WHERE id=?",
        params![token, project.id],
    )?;
    changed(&db, "project_cache_changed", &project.id)?;
    Ok(Json(json!({"sourceMapToken": token})))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_healthcheck_path_has_one_wildcard_at_an_end() {
        for path in ["/", "/up", "*/up", "/up*", "*/up*"] {
            assert_eq!(healthcheck_path(path).unwrap().as_deref(), Some(path));
        }
        for path in ["up", "*", "/*", "*/", "/a*b", "**/up"] {
            assert!(healthcheck_path(path).is_err(), "{path}");
        }
    }

    #[test]
    fn a_list_keeps_what_says_something_once() {
        let list = |entries: &[&str]| Some(entries.iter().map(|&e| e.to_owned()).collect());
        let labels = |entries| checked(list(entries), 3, "labels", profile_label);
        assert_eq!(
            labels(&["endpoint", " db.id ", "db.id"]).unwrap(),
            Some(vec!["db.id".to_owned()])
        );
        assert_eq!(labels(&[" "]).unwrap(), Some(vec![]));
        assert!(labels(&["a b"]).is_err());
        assert!(labels(&["a", "b", "c", "d"]).is_err());
        assert!(checked(None, 3, "labels", profile_label).unwrap().is_none());
    }
}
