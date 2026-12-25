//! The people of an organization, what each of them may do, and the organization's own settings.

use std::sync::Arc;

use axum::{
    Json, Router,
    extract::{Path, State},
    routing::{get, put},
};
use rusqlite::{
    OptionalExtension, ToSql, params,
    types::{FromSql, FromSqlError, FromSqlResult, ToSqlOutput, ValueRef},
};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use uuid::Uuid;

use crate::{
    Connection,
    app::App,
    controllers::invitations::Invitation,
    error::{Result, err, invalid, validation},
    middleware::{
        auth::Identity,
        endpoint::{Role, allow},
        extract::{Body, Query},
    },
    models::page::{Page, Paginated},
    time::{display_date, now},
};

pub fn routes() -> Router<Arc<App>> {
    Router::new()
        .route(
            "/api/organizations/{organizationId}/settings",
            get(allow(Role::Admin, settings)).put(allow(Role::Admin, update_settings)),
        )
        .route(
            "/api/organizations/{organizationId}/agent-access",
            put(allow(Role::Admin, update_agent_access)),
        )
        .route(
            "/api/organizations/{organizationId}/agent-activity",
            get(allow(Role::Admin, agent_activity)),
        )
        .route(
            "/api/organizations/{organizationId}/members",
            get(allow(Role::Admin, list).agents_read()),
        )
        .route(
            "/api/organizations/{organizationId}/members/{userId}",
            put(allow(Role::Admin, update_role)).delete(allow(Role::Admin, remove)),
        )
        .route(
            "/api/organizations/{organizationId}/members/{userId}/project-roles",
            get(allow(Role::Admin, project_roles)),
        )
        .route(
            "/api/organizations/{organizationId}/members/{userId}/project-roles/{projectId}",
            put(allow(Role::Admin, update_project_role)),
        )
}

/// What a member of an organization may do in it, and in its projects unless one says otherwise.
#[derive(Clone, Copy, PartialEq, Eq, Debug, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum OrgRole {
    Owner,
    Admin,
    User,
    Readonly,
}

impl OrgRole {
    pub fn as_str(self) -> &'static str {
        match self {
            Self::Owner => "owner",
            Self::Admin => "admin",
            Self::User => "user",
            Self::Readonly => "readonly",
        }
    }

    pub fn parse(name: &str) -> Option<Self> {
        [Self::Owner, Self::Admin, Self::User, Self::Readonly]
            .into_iter()
            .find(|role| role.as_str() == name)
    }

    /// Whether it lets someone manage the organization, and everything in it.
    pub fn manages(self) -> bool {
        matches!(self, Self::Owner | Self::Admin)
    }
}

impl FromSql for OrgRole {
    fn column_result(value: ValueRef<'_>) -> FromSqlResult<Self> {
        let name = value.as_str()?;
        Self::parse(name)
            .ok_or_else(|| FromSqlError::Other(format!("unknown role {name:?}").into()))
    }
}

impl ToSql for OrgRole {
    fn to_sql(&self) -> rusqlite::Result<ToSqlOutput<'_>> {
        Ok(self.as_str().into())
    }
}

/// The role of a user in an organization, if they are a member.
pub fn role(db: &Connection, organization: i64, user: i64) -> Result<Option<OrgRole>> {
    Ok(db
        .query_row(
            "SELECT role FROM organization_users WHERE organization_id=? AND user_id=?",
            [organization, user],
            |row| row.get(0),
        )
        .optional()?)
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct Member {
    id: i64,
    email: String,
    name: String,
    role: OrgRole,
    created_at: String,
}

impl Member {
    fn list(db: &Connection, organization: i64) -> Result<Vec<Self>> {
        let members = db
            .prepare_cached(
                "SELECT u.id,u.email,u.name,m.role,m.created_at
                 FROM organization_users m JOIN users u ON m.user_id=u.id
                 WHERE m.organization_id=? ORDER BY m.created_at",
            )?
            .query_map([organization], |row| {
                Ok(Self {
                    id: row.get(0)?,
                    email: row.get(1)?,
                    name: row.get(2)?,
                    role: row.get(3)?,
                    created_at: display_date(row.get(4)?),
                })
            })?
            .collect::<rusqlite::Result<_>>()?;
        Ok(members)
    }
}

fn list(State(app): State<Arc<App>>, Path(organization): Path<i64>) -> Result<Json<Vec<Member>>> {
    Member::list(&*app.read()?, organization).map(Json)
}

fn settings(
    State(app): State<Arc<App>>,
    user: Identity,
    Path(id): Path<i64>,
) -> Result<Json<Value>> {
    let db = app.read()?;
    let (organization, agents_write) = db
        .query_row(
            "SELECT name,timezone,created_at,agent_write_enabled FROM organizations WHERE id=?",
            [id],
            |row| {
                let organization = json!({
                    "id": id,
                    "name": row.get::<_, String>(0)?,
                    "timezone": row.get::<_, String>(1)?,
                    "createdAt": display_date(row.get(2)?),
                });
                Ok((organization, row.get::<_, bool>(3)?))
            },
        )
        .optional()?
        .ok_or_else(|| err(404, "Organization not found"))?;
    Ok(Json(json!({
        "organization": organization,
        "members": Member::list(&db, id)?,
        "invitations": Invitation::pending(&db, id)?,
        "userRole": role(&db, id, user.id)?,
        "agentWriteEnabled": agents_write,
    })))
}

#[derive(Deserialize)]
struct Settings {
    timezone: String,
}

fn update_settings(
    State(app): State<Arc<App>>,
    Path(id): Path<i64>,
    Body(Settings { timezone }): Body<Settings>,
) -> Result<Json<Value>> {
    if timezone != "Local" && timezone.parse::<chrono_tz::Tz>().is_err() {
        return Err(err(400, "Invalid timezone"));
    }
    app.db()?.execute(
        "UPDATE organizations SET timezone=? WHERE id=?",
        params![timezone, id],
    )?;
    Ok(Json(json!({"timezone": timezone})))
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct AgentAccess {
    agent_write_enabled: Option<bool>,
}

fn update_agent_access(
    State(app): State<Arc<App>>,
    Path(id): Path<i64>,
    Body(input): Body<AgentAccess>,
) -> Result<Json<Value>> {
    let enabled = input
        .agent_write_enabled
        .ok_or_else(|| validation("agentWriteEnabled is required"))?;
    app.db()?.execute(
        "UPDATE organizations SET agent_write_enabled=? WHERE id=?",
        params![enabled, id],
    )?;
    Ok(Json(json!({"agentWriteEnabled": enabled})))
}

/// A change an agent made, or tried to.
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct AgentWrite {
    id: String,
    organization_id: i64,
    project_id: String,
    project_name: String,
    user_id: i64,
    user_email: String,
    credential_kind: String,
    credential_ref: String,
    credential_name: String,
    method: String,
    route: String,
    path: String,
    status_code: u16,
    created_at: String,
}

fn agent_activity(
    State(app): State<Arc<App>>,
    Path(organization): Path<i64>,
    query: Query,
) -> Result<Json<Paginated<AgentWrite>>> {
    let page = Page::from_query(query.text("page"), query.text("pageSize"));
    let db = app.read()?;
    let total = db.query_row(
        "SELECT COUNT(*) FROM agent_write_events WHERE organization_id=?",
        [organization],
        |row| row.get(0),
    )?;
    let data = db
        .prepare_cached(
            "SELECT e.*,coalesce(p.name,'') AS project_name,coalesce(u.email,'') AS user_email,
                coalesce(t.name,c.name,'') AS credential_name
             FROM agent_write_events e
             LEFT JOIN projects p ON CAST(p.id AS TEXT)=e.project_id
             LEFT JOIN users u ON u.id=e.user_id
             LEFT JOIN personal_access_tokens t
                ON t.id=e.credential_ref AND e.credential_kind='pat'
             LEFT JOIN oauth_clients c ON c.id=e.credential_ref AND e.credential_kind='oauth'
             WHERE e.organization_id=? ORDER BY e.created_at DESC LIMIT ? OFFSET ?",
        )?
        .query_map(params![organization, page.size(), page.offset()], |row| {
            Ok(AgentWrite {
                id: row.get("id")?,
                organization_id: organization,
                project_id: row.get("project_id")?,
                project_name: row.get("project_name")?,
                user_id: row.get("user_id")?,
                user_email: row.get("user_email")?,
                credential_kind: row.get("credential_kind")?,
                credential_ref: row.get("credential_ref")?,
                credential_name: row.get("credential_name")?,
                method: row.get("method")?,
                route: row.get("route")?,
                path: row.get("path")?,
                status_code: row.get("status_code")?,
                created_at: display_date(row.get("created_at")?),
            })
        })?
        .collect::<rusqlite::Result<_>>()?;
    Ok(Json(Paginated {
        data,
        pagination: page.of(total),
    }))
}

/// The role of whoever changes a membership, and of whom they change it for.
fn roles(
    db: &Connection,
    organization: i64,
    user: &Identity,
    target: i64,
) -> Result<(OrgRole, OrgRole)> {
    let own = role(db, organization, user.id)?
        .ok_or_else(|| err(403, "Admin or owner access required"))?;
    Ok((own, member(db, organization, target)?))
}

/// The role of someone who has to be a member.
fn member(db: &Connection, organization: i64, user: i64) -> Result<OrgRole> {
    role(db, organization, user)?
        .ok_or_else(|| err(404, "User is not a member of this organization"))
}

#[derive(Deserialize)]
struct NewRole {
    role: String,
}

fn update_role(
    State(app): State<Arc<App>>,
    user: Identity,
    Path((organization, target)): Path<(i64, i64)>,
    Body(input): Body<NewRole>,
) -> Result<Json<Value>> {
    let next = OrgRole::parse(&input.role)
        .filter(|role| *role != OrgRole::Owner)
        .ok_or_else(invalid)?;
    let mut db = app.db()?;
    let tx = db.transaction()?;
    let (own, current) = roles(&tx, organization, &user, target)?;
    if current == OrgRole::Owner {
        return Err(err(403, "Cannot change the owner's role"));
    }
    if current == own {
        return Err(err(403, "Only owners can change another admin's role"));
    }
    if next == OrgRole::Admin && own != OrgRole::Owner {
        return Err(err(403, "Only owners can promote members to admin"));
    }
    if target == user.id {
        return Err(err(403, "Cannot change your own role"));
    }
    tx.execute(
        "UPDATE organization_users SET role=? WHERE organization_id=? AND user_id=?",
        params![next, organization, target],
    )?;
    tx.commit()?;
    Ok(Json(json!({"message": "Role updated"})))
}

fn remove(
    State(app): State<Arc<App>>,
    user: Identity,
    Path((organization, target)): Path<(i64, i64)>,
) -> Result<Json<Value>> {
    if target == user.id {
        return Err(err(403, "Cannot remove yourself from the organization"));
    }
    let mut db = app.db()?;
    let tx = db.transaction()?;
    let (own, current) = roles(&tx, organization, &user, target)?;
    if current == OrgRole::Owner {
        return Err(err(403, "Cannot remove the owner from the organization"));
    }
    if current == own {
        return Err(err(403, "Cannot remove a member with the same role"));
    }
    forget(&tx, organization, target)?;
    tx.commit()?;
    Ok(Json(json!({"message": "Member removed"})))
}

/// Takes a member out of the organization and out of everything in it that names them.
fn forget(tx: &Connection, organization: i64, user: i64) -> Result<()> {
    tx.execute(
        "DELETE FROM organization_users WHERE organization_id=? AND user_id=?",
        [organization, user],
    )?;
    for (table, column, parent) in [
        ("team_members", "team_id", "teams"),
        ("project_user_roles", "project_id", "projects"),
        ("oncall_overrides", "schedule_id", "oncall_schedules"),
    ] {
        tx.execute(
            &format!(
                "DELETE FROM {table} WHERE user_id=? AND {column} IN
                    (SELECT id FROM {parent} WHERE organization_id=?)"
            ),
            [user, organization],
        )?;
    }
    let schedules = tx
        .prepare("SELECT id,definition FROM oncall_schedules WHERE organization_id=?")?
        .query_map([organization], |row| Ok((row.get(0)?, row.get(1)?)))?
        .collect::<rusqlite::Result<Vec<(i64, Value)>>>()?;
    for (id, mut definition) in schedules {
        if leave_rotation(&mut definition, user) {
            tx.execute(
                "UPDATE oncall_schedules SET definition=?,updated_at=? WHERE id=?",
                params![definition, now(), id],
            )?;
        }
    }
    Ok(())
}

/// Takes a user out of the layers of an on-call schedule, and the layers nobody is left in. Returns
/// whether there was anything to change.
fn leave_rotation(definition: &mut Value, user: i64) -> bool {
    let Some(layers) = definition["layers"].as_array_mut() else {
        return false;
    };
    let mut changed = false;
    layers.retain_mut(|layer| {
        let Some(users) = layer["userIds"].as_array_mut() else {
            return true;
        };
        let before = users.len();
        users.retain(|id| *id != user);
        changed |= users.len() != before;
        !users.is_empty()
    });
    changed
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct ProjectRole {
    project_id: String,
    name: String,
    framework: String,
    /// Missing when the role in the organization applies.
    role: Option<OrgRole>,
}

fn project_roles(
    State(app): State<Arc<App>>,
    Path((organization, target)): Path<(i64, i64)>,
) -> Result<Json<Value>> {
    let db = app.read()?;
    let role = member(&db, organization, target)?;
    let projects = db
        .prepare_cached(
            "SELECT p.id,p.name,p.framework,r.role FROM projects p
             LEFT JOIN project_user_roles r ON p.id=r.project_id AND r.user_id=?
             WHERE p.organization_id=? ORDER BY p.created_at",
        )?
        .query_map([target, organization], |row| {
            Ok(ProjectRole {
                project_id: row.get(0)?,
                name: row.get(1)?,
                framework: row.get(2)?,
                role: row.get(3)?,
            })
        })?
        .collect::<rusqlite::Result<Vec<_>>>()?;
    Ok(Json(json!({"orgRole": role, "projectRoles": projects})))
}

fn update_project_role(
    State(app): State<Arc<App>>,
    Path((organization, target, project)): Path<(i64, i64, Uuid)>,
    Body(input): Body<NewRole>,
) -> Result<Json<Value>> {
    let project = project.to_string();
    let next = match input.role.as_str() {
        "default" => None,
        "user" => Some(OrgRole::User),
        "readonly" => Some(OrgRole::Readonly),
        _ => return Err(invalid()),
    };
    let mut db = app.db()?;
    let tx = db.transaction()?;
    if !tx
        .prepare_cached("SELECT 1 FROM projects WHERE id=? AND organization_id=?")?
        .exists(params![project, organization])?
    {
        return Err(err(404, "Project not found in this organization"));
    }
    let current = member(&tx, organization, target)?;
    match next {
        None => {
            tx.execute(
                "DELETE FROM project_user_roles WHERE project_id=? AND user_id=?",
                params![project, target],
            )?;
        }
        Some(_) if current.manages() => {
            return Err(validation(
                "Owners and admins always have full access to every project",
            ));
        }
        Some(role) => {
            tx.execute(
                "INSERT INTO project_user_roles(project_id,user_id,role,created_at) VALUES(?,?,?,?)
                 ON CONFLICT(project_id,user_id) DO UPDATE SET role=excluded.role",
                params![project, target, role, now()],
            )?;
        }
    }
    tx.commit()?;
    Ok(Json(json!({"message": "Project role updated"})))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_member_who_left_is_on_no_rotation() {
        let mut schedule = json!({"layers": [
            {"name": "days", "userIds": [1, 2]},
            {"name": "nights", "userIds": [2]},
            {"name": "weekends", "userIds": [3]},
        ]});
        assert!(leave_rotation(&mut schedule, 2));
        assert_eq!(
            schedule,
            json!({"layers": [
                {"name": "days", "userIds": [1]},
                {"name": "weekends", "userIds": [3]},
            ]})
        );
        assert!(!leave_rotation(&mut schedule, 2));
        assert!(!leave_rotation(&mut json!({}), 2));
    }
}
