//! Projects and who sees them.

use rusqlite::{OptionalExtension, Result, params};
use serde_json::Value;

use crate::{
    Connection, Row,
    db::dialect::{EDIT_LOCK, time_column},
    models::{
        organization::{OrgRole, effective},
        project::{Details, Project, TokenProject},
    },
    time::display_date,
};

/// The projects a user (the first parameter) sees, with what decides their role in each.
const MEMBERSHIP: &str = "FROM projects p
    JOIN organization_users m ON m.organization_id=p.organization_id
    LEFT JOIN project_user_roles r ON r.user_id=m.user_id AND r.project_id=p.id
    WHERE m.user_id=?";

/// A project to store. Everything else is what a new project has.
pub struct NewProject<'a> {
    pub id: &'a str,
    pub name: &'a str,
    pub framework: &'a str,
    pub token: &'a str,
    pub organization: i64,
    pub source_map_token: Option<String>,
}

pub fn insert(db: &Connection, new: &NewProject, at: &str) -> Result<()> {
    db.execute(
        r#"INSERT INTO projects(id,name,framework,token,organization_id,source_map_token,created_at,
            drop_healthy_healthchecks,healthcheck_paths,profile_label_allowlist,ai_flagged_terms,
            ai_flagged_languages)
        VALUES(?,?,?,?,?,?,?,true,'[]','[]','[]','["en"]')"#,
        params![
            new.id,
            new.name,
            new.framework,
            new.token,
            new.organization,
            new.source_map_token,
            time_column(at)
        ],
    )?;
    Ok(())
}

/// Healthy health checks are dropped as before when `drop_healthchecks` is missing.
pub fn update(
    db: &Connection,
    id: &str,
    name: &str,
    framework: &str,
    drop_healthchecks: Option<bool>,
) -> Result<()> {
    db.execute(
        "UPDATE projects SET name=?,framework=?,
            drop_healthy_healthchecks=coalesce(?,drop_healthy_healthchecks) WHERE id=?",
        params![name, framework, drop_healthchecks, id],
    )?;
    Ok(())
}

/// `column` is one of those that hold a list.
pub fn set_list(db: &Connection, id: &str, column: &str, list: &Value) -> Result<()> {
    db.execute(
        &format!("UPDATE projects SET {column}=? WHERE id=?"),
        params![list, id],
    )?;
    Ok(())
}

/// `column` is the one of either token.
pub fn set_token(db: &Connection, id: &str, column: &str, token: &str) -> Result<()> {
    db.execute(
        &format!("UPDATE projects SET {column}=? WHERE id=?"),
        params![token, id],
    )?;
    Ok(())
}

pub fn set_source_map_token(db: &Connection, id: &str, token: &str) -> Result<()> {
    db.execute(
        "UPDATE projects SET source_map_token=? WHERE id=?",
        params![token, id],
    )?;
    Ok(())
}

/// Gives a project a token to upload source maps with, unless it has one.
pub fn add_source_map_token(db: &Connection, id: &str, token: &str) -> Result<()> {
    db.execute(
        "UPDATE projects SET source_map_token=? WHERE id=? AND source_map_token IS NULL",
        params![token, id],
    )?;
    Ok(())
}

pub fn has_name(db: &Connection, id: &str, name: &str) -> Result<bool> {
    db.prepare("SELECT 1 FROM projects WHERE id=? AND name=?")?
        .exists(params![id, name])
}

/// Deletes a project with what belongs to it, and cancels the messages it would still send.
pub fn delete(db: &Connection, id: &str, at: &str) -> Result<()> {
    // The delivery of a page may name its project through the page alone.
    db.execute(
        "UPDATE notification_outbox SET status='cancelled',sent_at=?
         WHERE status IN ('pending','sending') AND (project_id=? OR
         cancel_key IN (SELECT 'page:' || CAST(id AS TEXT) FROM pages WHERE project_id=?))",
        params![time_column(at), id, id],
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
        db.execute(&format!("DELETE FROM {table} WHERE project_id=?"), [id])?;
    }
    db.execute("DELETE FROM projects WHERE id=?", [id])?;
    Ok(())
}

/// What stands in for a token that the user may not see.
pub const HIDDEN_TOKEN: &str = "read-only-hidden-token";

/// The project as `user` may use it, if they see it.
pub fn seen_by(db: &Connection, user: i64, id: String) -> Result<Option<Project>> {
    db.prepare_cached(&format!(
        "SELECT p.organization_id,m.role,r.role {MEMBERSHIP} AND p.id=?"
    ))?
    .query_row(params![user, id], |row| {
        Ok((
            row.get(0)?,
            effective(row.get(1)?, row.get(2)?) == OrgRole::Readonly,
        ))
    })
    .optional()
    .map(|found| found.map(|(org, readonly)| Project { id, org, readonly }))
}

/// The organization of a project, the role of `user` there and the one they have in the project
/// instead, by name.
pub fn roles(
    db: &Connection,
    id: &str,
    user: i64,
) -> Result<Option<(i64, String, Option<String>)>> {
    db.query_row(
        "SELECT p.organization_id, m.role, r.role \
                 FROM projects p \
                 JOIN organization_users m ON m.organization_id = p.organization_id AND m.user_id = ? \
                 LEFT JOIN project_user_roles r ON r.project_id = p.id AND r.user_id = m.user_id \
                 WHERE p.id = ?",
        params![user, id],
        |row| Ok((row.get(0)?, row.get(1)?, row.get(2)?)),
    )
    .optional()
}

/// The projects `user` sees. Their SDKs send to `backend_url`.
pub fn list(db: &Connection, user: i64, backend_url: &str) -> Result<Vec<Details>> {
    db.prepare_cached(&format!("{} ORDER BY p.created_at", select()))?
        .query_map([user], |row| read(row, backend_url))?
        .collect()
}

pub fn find(
    db: &Connection,
    user: i64,
    project: &str,
    backend_url: &str,
) -> Result<Option<Details>> {
    db.query_row(
        &format!("{} AND p.id=?", select()),
        params![user, project],
        |row| read(row, backend_url),
    )
    .optional()
}

fn select() -> String {
    format!("SELECT p.*,m.role AS membership,r.role AS override_role {MEMBERSHIP}")
}

fn read(row: &Row, backend_url: &str) -> Result<Details> {
    let list = |column: &str| {
        let stored: Value = row.get(column)?;
        Ok::<Vec<String>, rusqlite::Error>(serde_json::from_value(stored).unwrap_or_default())
    };
    let role = effective(row.get("membership")?, row.get("override_role")?);
    let (token, source_map_token) = if role == OrgRole::Readonly {
        (HIDDEN_TOKEN.into(), None)
    } else {
        (row.get("token")?, row.get("source_map_token")?)
    };
    Ok(Details {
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
        backend_url: backend_url.into(),
        role,
    })
}

/// The ids, names and frameworks of the projects of an organization, the oldest one first.
pub fn with_frameworks(
    db: &Connection,
    organization: i64,
) -> Result<Vec<(String, String, String)>> {
    db.prepare(
        "SELECT id,name,framework FROM projects WHERE organization_id=? ORDER BY created_at",
    )?
    .query_map([organization], |row| {
        Ok((row.get(0)?, row.get(1)?, row.get(2)?))
    })?
    .collect()
}

/// The id and the framework of the oldest project with a name.
pub fn by_name(db: &Connection, organization: i64, name: &str) -> Result<Option<(String, String)>> {
    db.query_row(
        "SELECT id,framework FROM projects WHERE organization_id=? AND name=?
                 ORDER BY created_at LIMIT 1",
        params![organization, name],
        |row| Ok((row.get(0)?, row.get(1)?)),
    )
    .optional()
}

/// What an SDK needs to report to a project.
pub struct Credentials {
    pub name: String,
    pub framework: String,
    pub token: String,
    pub source_map_token: Option<String>,
}

pub fn credentials(db: &Connection, organization: i64, id: &str) -> Result<Option<Credentials>> {
    db.query_row(
        "SELECT name,framework,token,source_map_token FROM projects
                     WHERE organization_id=? AND id=?",
        params![organization, id],
        |row| {
            Ok(Credentials {
                name: row.get(0)?,
                framework: row.get(1)?,
                token: row.get(2)?,
                source_map_token: row.get(3)?,
            })
        },
    )
    .optional()
}

pub fn token(db: &Connection, id: &str) -> Result<String> {
    db.query_row("SELECT token FROM projects WHERE id=?", [id], |row| {
        row.get(0)
    })
}

/// The ids and names of the projects of an organization, by name.
pub fn names(db: &Connection, organization: i64) -> Result<Vec<(String, String)>> {
    db.prepare("SELECT id,name FROM projects WHERE organization_id=? ORDER BY name")?
        .query_map([organization], |row| Ok((row.get(0)?, row.get(1)?)))?
        .collect()
}

/// `names`, the oldest project first.
pub fn names_by_age(db: &Connection, organization: i64) -> Result<Vec<(String, String)>> {
    db.prepare("SELECT id,name FROM projects WHERE organization_id=? ORDER BY created_at")?
        .query_map([organization], |row| Ok((row.get(0)?, row.get(1)?)))?
        .collect()
}

/// The ids and names of every project of every organization `user` is in.
pub fn names_for_user(db: &Connection, user: i64) -> Result<Vec<(String, String)>> {
    db.prepare(
        "SELECT p.id,p.name FROM projects p
            JOIN organization_users m ON m.organization_id=p.organization_id WHERE m.user_id=?",
    )?
    .query_map([user], |row| Ok((row.get(0)?, row.get(1)?)))?
    .collect()
}

pub fn ids(db: &Connection, organization: i64) -> Result<Vec<String>> {
    db.prepare("SELECT id FROM projects WHERE organization_id=?")?
        .query_map([organization], |row| row.get(0))?
        .collect()
}

/// The `most` oldest projects of an organization, and one more when there are others.
pub fn oldest_ids(db: &Connection, organization: i64, most: usize) -> Result<Vec<String>> {
    db.prepare(&format!(
        "SELECT id FROM projects WHERE organization_id=? ORDER BY created_at LIMIT {}",
        most + 1
    ))?
    .query_map([organization], |row| row.get(0))?
    .collect()
}

pub fn framework(db: &Connection, id: &str) -> Result<String> {
    db.query_row("SELECT framework FROM projects WHERE id=?", [id], |row| {
        row.get(0)
    })
}

pub fn name_and_framework(db: &Connection, id: &str) -> Result<(String, String)> {
    db.query_row(
        "SELECT name,framework FROM projects WHERE id=?",
        [id],
        |row| Ok((row.get(0)?, row.get(1)?)),
    )
}

/// Whether the project belongs to the organization.
pub fn is_of(db: &Connection, id: &str, organization: i64) -> Result<bool> {
    db.prepare("SELECT 1 FROM projects WHERE id=? AND organization_id=?")?
        .exists(params![id, organization])
}

/// The role of a user in one project, which can differ from the one in its organization.
pub fn role(db: &Connection, id: &str, user: i64) -> Result<Option<String>> {
    db.query_row(
        "SELECT CASE WHEN m.role IN ('owner','admin') THEN m.role
                ELSE COALESCE(r.role,m.role) END
            FROM projects p JOIN organization_users m ON m.organization_id=p.organization_id
            LEFT JOIN project_user_roles r ON r.project_id=p.id AND r.user_id=m.user_id
            WHERE p.id=? AND m.user_id=?",
        params![id, user],
        |row| row.get(0),
    )
    .optional()
}

/// Makes transactions that change something of the project take turns.
pub fn lock(db: &Connection, id: &str) -> Result<()> {
    let sql = format!("SELECT id FROM projects WHERE id=?{EDIT_LOCK}");
    db.query_row(&sql, [id], |_| Ok(())).optional()?;
    Ok(())
}

/// Whether the project is of a browser or of a mobile app.
pub fn is_client(db: &Connection, id: &str) -> Result<bool> {
    let sql = "SELECT framework IN ('react','svelte','vuejs','jquery','react-native','flutter','ios','android')
        FROM projects WHERE id=?";
    db.query_row(sql, [id], |row| row.get(0))
}

/// The project that `token` uploads telemetry to.
pub fn by_token(db: &Connection, token: &str) -> Result<Option<TokenProject>> {
    db.query_row(
                "SELECT id,source_map_token IS NOT NULL,framework IN ('react','svelte','vuejs','jquery','react-native','flutter','ios','android'),organization_id
                FROM projects WHERE token=?",
                [token],
                |row| {
                    Ok(TokenProject {
                        id: row.get(0)?,
                        symbols: row.get(1)?,
                        client: row.get(2)?,
                        org: row.get(3)?,
                    })
                },
            )
            .optional()
}

/// Whether the project drops its healthy healthchecks, and which paths are ones.
pub fn healthchecks(db: &Connection, id: &str) -> Result<(bool, Value)> {
    db.query_row(
        "SELECT drop_healthy_healthchecks,healthcheck_paths FROM projects WHERE id=?",
        [id],
        |row| Ok((row.get(0)?, row.get(1)?)),
    )
}

/// `healthchecks`, and the framework.
pub fn healthchecks_and_framework(db: &Connection, id: &str) -> Result<(bool, Value, String)> {
    db.query_row(
        "SELECT drop_healthy_healthchecks,healthcheck_paths,framework FROM projects WHERE id=?",
        [id],
        |row| Ok((row.get(0)?, row.get(1)?, row.get(2)?)),
    )
}

/// The languages whose words are flagged in AI conversations, and the terms of the project's own.
pub fn flagged_languages_and_terms(db: &Connection, id: &str) -> Result<(Value, Value)> {
    db.query_row(
        "SELECT ai_flagged_languages,ai_flagged_terms FROM projects WHERE id=?",
        [id],
        |row| Ok((row.get(0)?, row.get(1)?)),
    )
}

/// The project whose builds upload source maps with this token.
pub fn by_source_map_token(db: &Connection, token: &str) -> Result<Option<String>> {
    db.query_row(
        "SELECT id FROM projects WHERE source_map_token=?",
        [token],
        |row| row.get(0),
    )
    .optional()
}

/// The name of a project, and the labels its profiles keep besides those that all do.
pub fn profile_labels(db: &Connection, id: &str) -> Result<(String, Value)> {
    db.query_row(
        "SELECT name,profile_label_allowlist FROM projects WHERE id=?",
        [id],
        |row| Ok((row.get(0)?, row.get(1)?)),
    )
}
