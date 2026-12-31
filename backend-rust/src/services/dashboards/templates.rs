//! Making a dashboard of an organization from a template.

use super::{apply, create, cut_name, named};
use crate::{
    Connection,
    error::{Result, err, internal},
    models::dashboard::{Dashboard, Definition, Draft, Summary, Template},
    repositories::transactional::{dashboard_templates, dashboards},
    time::now,
};

pub fn find(db: &Connection, key: &str) -> Result<Template> {
    dashboard_templates::find(db, key)?.ok_or_else(|| err(404, "Template not found"))
}

pub fn definition(template: &Template) -> Result<Definition> {
    serde_json::from_str(&template.definition).map_err(internal)
}

/// Adds a dashboard with a name that is still free: with `project` in it when the plain one is
/// taken, and then with a number.
pub fn install(
    db: &Connection,
    template: Template,
    organization: i64,
    user: Option<i64>,
    project: &str,
) -> Result<Dashboard> {
    let mut name = cut_name(&template.name);
    if !project.is_empty() && named(db, organization, &name)?.is_some() {
        name = cut_name(&format!("{name} · {project}"));
    }
    let stem = name.clone();
    let mut number = 1;
    while named(db, organization, &name)?.is_some() {
        number += 1;
        let suffix = format!(" {number}");
        let kept: String = stem.chars().take(100 - suffix.len()).collect();
        name = kept + &suffix;
    }
    let mut definition = definition(&template)?;
    definition.complete()?;
    let draft = Draft {
        organization,
        name,
        description: template.description,
        template_key: Some(template.key),
        definition,
    };
    create(db, draft, user)
}

/// The template a project of this framework starts with.
pub fn default_key(framework: &str) -> Option<&'static str> {
    Some(match framework {
        "opentelemetry" => "traceway-otel-agent",
        "gin" | "fiber" | "chi" | "fasthttp" | "stdlib" | "custom" => "golang",
        "react" | "svelte" | "vuejs" | "jquery" => "browser-performance",
        "flutter" => "flutter-performance",
        "react-native" => "react-native-performance",
        "android" | "ios" => "mobile-performance",
        _ => return None,
    })
}

/// Gives a project the dashboards its framework starts with, if there are any.
pub fn populate(
    db: &Connection,
    organization: i64,
    user: i64,
    project: &str,
    name: &str,
    framework: &str,
) -> Result<Vec<Summary>> {
    let Some(key) = default_key(framework) else {
        return Ok(vec![]);
    };
    let board = install(db, find(db, key)?, organization, Some(user), name)?;
    apply(db, &board, user, [&project.to_owned()])?;
    Ok(vec![board.summary()])
}

/// Gives a project a dashboard that nobody asked for.
pub fn add(
    db: &Connection,
    organization: i64,
    project: &str,
    project_name: &str,
    key: &str,
) -> Result<()> {
    let board = install(db, find(db, key)?, organization, None, project_name)?;
    dashboards::apply(db, board.id, project, &now())
}
