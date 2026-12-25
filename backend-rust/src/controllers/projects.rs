//! The projects of an organization and their settings.

use std::sync::Arc;

use axum::{
    Json, Router,
    extract::State,
    http::StatusCode,
    routing::{get, post},
};
use serde::Deserialize;
use serde_json::{Value, json};

use crate::{
    Connection,
    app::App,
    db::peers::changed,
    error::{Result, err, validation},
    ext,
    middleware::{
        auth::Identity,
        endpoint::{Role, allow},
        extract::{BaseUrl, Body},
    },
    models::{
        organization::OrgRole,
        project::{Details, Framework, Project},
    },
    repositories::transactional::{organizations, projects},
    services::{
        self, origin,
        projects::{check_name, new_token},
    },
    time::now,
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

fn find(db: &Connection, user: i64, project: &str, base: &str) -> Result<Details> {
    projects::find(db, user, project, &origin::instance(base))?
        .ok_or_else(|| err(404, "Project not found"))
}

fn list(
    State(app): State<Arc<App>>,
    user: Identity,
    BaseUrl(base): BaseUrl,
) -> Result<Json<Vec<Details>>> {
    Ok(Json(projects::list(
        &*app.read()?,
        user.id,
        &origin::instance(&base),
    )?))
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
    if organizations::role(&tx, organization, user.id)?.is_none_or(|role| role == OrgRole::Readonly)
    {
        return Err(err(
            403,
            "You don't have permission to create projects in this organization",
        ));
    }
    let framework = Framework::parse(&input.framework)?;
    organizations::lock(&tx, organization)?;
    ext::limit_project(&tx, organization)?;
    let id = services::projects::create(&tx, organization, &input.name, framework, user.id)?;
    let created = find(&tx, user.id, &id, &base)?;
    tx.commit()?;
    Ok((StatusCode::CREATED, Json(created)))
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
    projects::update(
        &tx,
        &project.id,
        &input.name,
        framework.name(),
        input.drop_healthy_healthchecks,
    )?;
    for (column, list) in lists {
        if let Some(list) = list {
            projects::set_list(&tx, &project.id, column, &json!(list))?;
        }
    }
    let updated = find(&tx, user.id, &project.id, &base)?;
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
    if !projects::has_name(&tx, &project.id, &input.name)? {
        return Err(validation("Project name does not match"));
    }
    projects::delete(&tx, &project.id, &now())?;
    changed(&tx, "project_cache_changed", &project.id)?;
    tx.commit()?;
    Ok(Json(json!({})))
}

fn new_source_map_token(State(app): State<Arc<App>>, project: Project) -> Result<Json<Value>> {
    let token = new_token();
    let db = app.db()?;
    projects::set_source_map_token(&db, &project.id, &token)?;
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
