//! The people of an organization, what each of them may do, and the organization's own settings.

use std::sync::Arc;

use axum::{
    Json, Router,
    extract::{Path, State},
    routing::{get, put},
};
use serde::Deserialize;
use serde_json::{Value, json};
use uuid::Uuid;

use crate::{
    Connection,
    app::App,
    error::{Result, err, invalid, validation},
    middleware::{
        auth::Identity,
        endpoint::{Role, allow},
        extract::{Body, Query},
    },
    models::{
        agent_write::AgentWrite,
        organization::{Member, OrgRole},
        page::{Page, Paginated},
    },
    repositories::transactional::{
        agent_write_events, invitations, oncall_schedules, organizations, project_user_roles,
        projects,
    },
    time::now,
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

fn list(State(app): State<Arc<App>>, Path(organization): Path<i64>) -> Result<Json<Vec<Member>>> {
    Ok(Json(organizations::members(&*app.read()?, organization)?))
}

fn settings(
    State(app): State<Arc<App>>,
    user: Identity,
    Path(id): Path<i64>,
) -> Result<Json<Value>> {
    let db = app.read()?;
    let organization =
        organizations::find(&db, id)?.ok_or_else(|| err(404, "Organization not found"))?;
    Ok(Json(json!({
        "organization": {
            "id": organization.id,
            "name": organization.name,
            "timezone": organization.timezone,
            "createdAt": organization.created_at,
        },
        "members": organizations::members(&db, id)?,
        "invitations": invitations::pending(&db, id)?,
        "userRole": organizations::role(&db, id, user.id)?,
        "agentWriteEnabled": organization.agent_write_enabled,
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
    organizations::set_timezone(&*app.db()?, id, &timezone)?;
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
    organizations::set_agent_write_enabled(&*app.db()?, id, enabled)?;
    Ok(Json(json!({"agentWriteEnabled": enabled})))
}

fn agent_activity(
    State(app): State<Arc<App>>,
    Path(organization): Path<i64>,
    query: Query,
) -> Result<Json<Paginated<AgentWrite>>> {
    let page = Page::from_query(query.text("page"), query.text("pageSize"));
    let db = app.read()?;
    let total = agent_write_events::count(&db, organization)?;
    let data = agent_write_events::list(&db, organization, page.size(), page.offset())?;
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
    let own = organizations::role(db, organization, user.id)?
        .ok_or_else(|| err(403, "Admin or owner access required"))?;
    Ok((own, member(db, organization, target)?))
}

/// The role of someone who has to be a member.
fn member(db: &Connection, organization: i64, user: i64) -> Result<OrgRole> {
    organizations::role(db, organization, user)?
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
    organizations::lock(&tx, organization)?;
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
    organizations::set_role(&tx, organization, target, next)?;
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
    organizations::lock(&tx, organization)?;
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
    organizations::remove_member(tx, organization, user)?;
    for (id, mut definition) in oncall_schedules::definitions(tx, organization)? {
        if leave_rotation(&mut definition, user) {
            oncall_schedules::set_definition(tx, id, &definition, &now())?;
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

fn project_roles(
    State(app): State<Arc<App>>,
    Path((organization, target)): Path<(i64, i64)>,
) -> Result<Json<Value>> {
    let db = app.read()?;
    let role = member(&db, organization, target)?;
    let projects = project_user_roles::list(&db, organization, target)?;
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
    organizations::lock(&tx, organization)?;
    if !projects::is_of(&tx, &project, organization)? {
        return Err(err(404, "Project not found in this organization"));
    }
    let current = member(&tx, organization, target)?;
    match next {
        None => project_user_roles::delete(&tx, &project, target)?,
        Some(_) if current.manages() => {
            return Err(validation(
                "Owners and admins always have full access to every project",
            ));
        }
        Some(role) => project_user_roles::set(&tx, &project, target, role, &now())?,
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
