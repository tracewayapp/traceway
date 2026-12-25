//! Teams: who works together, and which projects are theirs.

use std::{collections::BTreeSet, sync::Arc};

use axum::{
    Json, Router,
    extract::{Path, State},
    http::StatusCode,
    routing::{get, put},
};
use rusqlite::{OptionalExtension, params};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use uuid::Uuid;

use super::escalation_policies;
use crate::oncall::{Named, is_member};
use crate::{
    Connection, Row,
    app::App,
    error::{Result, err, validation},
    middleware::{
        endpoint::{Role, allow},
        extract::Body,
    },
    time::{display_date, now},
};

pub fn routes() -> Router<Arc<App>> {
    use Role::{Admin, Member};
    Router::new()
        .route(
            "/api/organizations/{organizationId}/teams",
            get(allow(Member, list).agents_read()).post(allow(Admin, create).agents_write()),
        )
        .route(
            "/api/organizations/{organizationId}/teams/{teamId}",
            put(allow(Admin, update).agents_write()).delete(allow(Admin, delete).agents_write()),
        )
        .route(
            "/api/organizations/{organizationId}/teams/{teamId}/members",
            put(allow(Admin, replace_members).agents_write()),
        )
        .route(
            "/api/organizations/{organizationId}/teams/{teamId}/projects",
            put(allow(Admin, replace_projects).agents_write()),
        )
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Team {
    pub id: i64,
    organization_id: i64,
    name: String,
    description: String,
    created_at: String,
    updated_at: String,
}

impl Team {
    fn read(row: &Row) -> rusqlite::Result<Self> {
        Ok(Self {
            id: row.get("id")?,
            organization_id: row.get("organization_id")?,
            name: row.get("name")?,
            description: row.get("description")?,
            created_at: display_date(row.get("created_at")?),
            updated_at: display_date(row.get("updated_at")?),
        })
    }

    fn find(db: &Connection, org: i64, id: i64) -> Result<Self> {
        db.query_row(
            "SELECT * FROM teams WHERE organization_id=? AND id=?",
            [org, id],
            Self::read,
        )
        .optional()?
        .ok_or_else(|| err(404, "Team not found"))
    }

    /// The team a project belongs to.
    pub fn owning(db: &Connection, project: &str) -> Result<Option<Self>> {
        Ok(db
            .query_row(
                "SELECT t.* FROM teams t JOIN project_teams p ON p.team_id=t.id WHERE p.project_id=?",
                [project],
                Self::read,
            )
            .optional()?)
    }
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Summary {
    #[serde(flatten)]
    pub team: Team,
    member_count: i64,
    project_count: i64,
    schedule_count: i64,
}

impl Summary {
    pub fn all(db: &Connection, org: i64) -> Result<Vec<Self>> {
        Ok(db
            .prepare(
                "SELECT t.*,
                    (SELECT count(*) FROM team_members m WHERE m.team_id=t.id) AS members,
                    (SELECT count(*) FROM project_teams p WHERE p.team_id=t.id) AS projects,
                    (SELECT count(*) FROM oncall_schedules s WHERE s.team_id=t.id) AS schedules
                FROM teams t WHERE t.organization_id=? ORDER BY t.name,t.id",
            )?
            .query_map([org], |row| {
                Ok(Self {
                    team: Team::read(row)?,
                    member_count: row.get("members")?,
                    project_count: row.get("projects")?,
                    schedule_count: row.get("schedules")?,
                })
            })?
            .collect::<rusqlite::Result<_>>()?)
    }
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct TeamMember {
    team_id: i64,
    user_id: i64,
    position: i64,
    name: String,
    email: String,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct TeamProject {
    project_id: String,
    name: String,
}

#[derive(Serialize)]
struct Listed {
    #[serde(flatten)]
    summary: Summary,
    members: Vec<TeamMember>,
    projects: Vec<TeamProject>,
}

fn list(State(app): State<Arc<App>>, Path(org): Path<i64>) -> Result<Json<Value>> {
    let db = app.read()?;
    let mut members = db.prepare(
        "SELECT u.id,m.position,u.name,u.email FROM team_members m JOIN users u ON u.id=m.user_id
        WHERE m.team_id=? ORDER BY m.position",
    )?;
    let mut projects = db.prepare(
        "SELECT p.id,p.name FROM project_teams t JOIN projects p ON p.id=t.project_id
        WHERE t.team_id=? ORDER BY p.name",
    )?;
    let mut teams = vec![];
    for summary in Summary::all(&db, org)? {
        let id = summary.team.id;
        let members = members
            .query_map([id], |row| {
                Ok(TeamMember {
                    team_id: id,
                    user_id: row.get(0)?,
                    position: row.get(1)?,
                    name: row.get(2)?,
                    email: row.get(3)?,
                })
            })?
            .collect::<rusqlite::Result<_>>()?;
        let projects = projects
            .query_map([id], |row| {
                Ok(TeamProject {
                    project_id: row.get(0)?,
                    name: row.get(1)?,
                })
            })?
            .collect::<rusqlite::Result<_>>()?;
        teams.push(Listed {
            summary,
            members,
            projects,
        });
    }
    Ok(Json(json!({"teams": teams})))
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Edit {
    #[serde(default)]
    name: String,
    #[serde(default)]
    description: String,
    /// Left alone when missing.
    member_user_ids: Option<Vec<i64>>,
    project_ids: Option<Vec<Uuid>>,
}

fn check_members(db: &Connection, org: i64, users: &[i64]) -> Result<()> {
    let mut seen = BTreeSet::new();
    for user in users {
        if !is_member(db, org, *user)? {
            return Err(validation(
                "Every team member must be a member of the organization.",
            ));
        }
        if !seen.insert(user) {
            return Err(validation("The same member is listed twice."));
        }
    }
    Ok(())
}

fn check_projects(db: &Connection, org: i64, team: Option<i64>, projects: &[Uuid]) -> Result<()> {
    let mut seen = BTreeSet::new();
    for project in projects {
        if !seen.insert(project) {
            return Err(validation("The same project is listed twice."));
        }
        let found: Option<(String, Option<i64>)> = db
            .query_row(
                "SELECT p.name,t.team_id FROM projects p LEFT JOIN project_teams t ON t.project_id=p.id
                WHERE p.id=? AND p.organization_id=?",
                params![project.to_string(), org],
                |row| Ok((row.get(0)?, row.get(1)?)),
            )
            .optional()?;
        let Some((name, owner)) = found else {
            return Err(validation(
                "Every project must belong to this organization.",
            ));
        };
        if owner.is_some() && owner != team {
            return Err(validation(&format!(
                "The project {name:?} is already owned by another team."
            )));
        }
    }
    Ok(())
}

fn set_members(db: &Connection, team: i64, users: &[i64]) -> Result<()> {
    db.execute("DELETE FROM team_members WHERE team_id=?", [team])?;
    for (position, user) in users.iter().enumerate() {
        db.execute(
            "INSERT INTO team_members(team_id,user_id,position,created_at) VALUES(?,?,?,?)",
            params![team, user, position, now()],
        )?;
    }
    Ok(())
}

fn set_projects(db: &Connection, team: i64, projects: &[Uuid]) -> Result<()> {
    db.execute("DELETE FROM project_teams WHERE team_id=?", [team])?;
    for project in projects {
        db.execute(
            "INSERT INTO project_teams(project_id,team_id,created_at) VALUES(?,?,?)",
            params![project.to_string(), team, now()],
        )?;
    }
    Ok(())
}

impl Edit {
    fn check(&self, db: &Connection, org: i64, team: Option<i64>) -> Result<()> {
        Named::Team.check(db, org, team, &self.name)?;
        check_members(db, org, self.member_user_ids.as_deref().unwrap_or_default())?;
        check_projects(
            db,
            org,
            team,
            self.project_ids.as_deref().unwrap_or_default(),
        )
    }

    fn assign(&self, db: &Connection, team: i64) -> Result<()> {
        if let Some(users) = &self.member_user_ids {
            set_members(db, team, users)?;
        }
        if let Some(projects) = &self.project_ids {
            set_projects(db, team, projects)?;
        }
        Ok(())
    }
}

fn create(
    State(app): State<Arc<App>>,
    Path(org): Path<i64>,
    Body(input): Body<Edit>,
) -> Result<(StatusCode, Json<Team>)> {
    let mut db = app.db()?;
    let tx = db.transaction()?;
    input.check(&tx, org, None)?;
    let id = tx.query_row(
        "INSERT INTO teams(organization_id,name,description,created_at,updated_at)
        VALUES(?,?,?,?,?4) RETURNING id",
        params![org, input.name, input.description, now()],
        |row| row.get(0),
    )?;
    input.assign(&tx, id)?;
    let team = Team::find(&tx, org, id)?;
    tx.commit()?;
    Ok((StatusCode::CREATED, Json(team)))
}

fn update(
    State(app): State<Arc<App>>,
    Path((org, id)): Path<(i64, i64)>,
    Body(input): Body<Edit>,
) -> Result<Json<Team>> {
    let mut db = app.db()?;
    let tx = db.transaction()?;
    Team::find(&tx, org, id)?;
    input.check(&tx, org, Some(id))?;
    tx.execute(
        "UPDATE teams SET name=?,description=?,updated_at=? WHERE id=?",
        params![input.name, input.description, now(), id],
    )?;
    input.assign(&tx, id)?;
    let team = Team::find(&tx, org, id)?;
    tx.commit()?;
    Ok(Json(team))
}

fn delete(State(app): State<Arc<App>>, Path((org, id)): Path<(i64, i64)>) -> Result<Json<Value>> {
    let mut db = app.db()?;
    let tx = db.transaction()?;
    Team::find(&tx, org, id)?;
    escalation_policies::check_unused(&tx, org, "team", &[id], "This team is used by")?;
    let schedules = tx
        .prepare("SELECT id FROM oncall_schedules WHERE team_id=? AND organization_id=?")?
        .query_map([id, org], |row| row.get(0))?
        .collect::<rusqlite::Result<Vec<i64>>>()?;
    escalation_policies::check_unused(
        &tx,
        org,
        "schedule",
        &schedules,
        "Deleting this team would delete schedules used by",
    )?;
    tx.execute("DELETE FROM teams WHERE id=?", [id])?;
    tx.commit()?;
    Ok(Json(json!({"message": "Team deleted"})))
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Members {
    #[serde(default)]
    user_ids: Vec<i64>,
}

fn replace_members(
    State(app): State<Arc<App>>,
    Path((org, id)): Path<(i64, i64)>,
    Body(input): Body<Members>,
) -> Result<Json<Value>> {
    let mut db = app.db()?;
    let tx = db.transaction()?;
    Team::find(&tx, org, id)?;
    check_members(&tx, org, &input.user_ids)?;
    set_members(&tx, id, &input.user_ids)?;
    tx.commit()?;
    Ok(Json(json!({"message": "Members updated"})))
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Projects {
    #[serde(default)]
    project_ids: Vec<Uuid>,
}

fn replace_projects(
    State(app): State<Arc<App>>,
    Path((org, id)): Path<(i64, i64)>,
    Body(input): Body<Projects>,
) -> Result<Json<Value>> {
    let mut db = app.db()?;
    let tx = db.transaction()?;
    Team::find(&tx, org, id)?;
    check_projects(&tx, org, Some(id), &input.project_ids)?;
    set_projects(&tx, id, &input.project_ids)?;
    tx.commit()?;
    Ok(Json(json!({"message": "Projects updated"})))
}
