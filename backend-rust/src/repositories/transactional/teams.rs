//! Teams: who works together, and which projects are theirs.

use rusqlite::{OptionalExtension, Result, params};
use uuid::Uuid;

use crate::{
    Connection, Row,
    db::dialect::time_column,
    models::team::{ListedTeam, Team, TeamMember, TeamProject, TeamSummary},
    time::{display_date, now},
};

fn read(row: &Row) -> Result<Team> {
    Ok(Team {
        id: row.get("id")?,
        organization_id: row.get("organization_id")?,
        name: row.get("name")?,
        description: row.get("description")?,
        created_at: display_date(row.get("created_at")?),
        updated_at: display_date(row.get("updated_at")?),
    })
}

pub fn find(db: &Connection, org: i64, id: i64) -> Result<Option<Team>> {
    db.query_row(
        "SELECT * FROM teams WHERE organization_id=? AND id=?",
        [org, id],
        read,
    )
    .optional()
}

pub fn exists(db: &Connection, org: i64, id: i64) -> Result<bool> {
    db.prepare("SELECT 1 FROM teams WHERE id=? AND organization_id=?")?
        .exists([id, org])
}

/// The team a project belongs to.
pub fn owning(db: &Connection, project: &str) -> Result<Option<Team>> {
    db.query_row(
        "SELECT t.* FROM teams t JOIN project_teams p ON p.team_id=t.id WHERE p.project_id=?",
        [project],
        read,
    )
    .optional()
}

pub fn summaries(db: &Connection, org: i64) -> Result<Vec<TeamSummary>> {
    db.prepare(
        "SELECT t.*,
            (SELECT count(*) FROM team_members m WHERE m.team_id=t.id) AS members,
            (SELECT count(*) FROM project_teams p WHERE p.team_id=t.id) AS projects,
            (SELECT count(*) FROM oncall_schedules s WHERE s.team_id=t.id) AS schedules
        FROM teams t WHERE t.organization_id=? ORDER BY t.name,t.id",
    )?
    .query_map([org], |row| {
        Ok(TeamSummary {
            team: read(row)?,
            member_count: row.get("members")?,
            project_count: row.get("projects")?,
            schedule_count: row.get("schedules")?,
        })
    })?
    .collect()
}

/// The teams of an organization with their members and projects.
pub fn list(db: &Connection, org: i64) -> Result<Vec<ListedTeam>> {
    let mut members = db.prepare(
        "SELECT u.id,m.position,u.name,u.email FROM team_members m JOIN users u ON u.id=m.user_id
        WHERE m.team_id=? ORDER BY m.position",
    )?;
    let mut projects = db.prepare(
        "SELECT p.id,p.name FROM project_teams t JOIN projects p ON p.id=t.project_id
        WHERE t.team_id=? ORDER BY p.name",
    )?;
    let mut teams = vec![];
    for summary in summaries(db, org)? {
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
            .collect::<Result<_>>()?;
        let projects = projects
            .query_map([id], |row| {
                Ok(TeamProject {
                    project_id: row.get(0)?,
                    name: row.get(1)?,
                })
            })?
            .collect::<Result<_>>()?;
        teams.push(ListedTeam {
            summary,
            members,
            projects,
        });
    }
    Ok(teams)
}

pub fn member_ids(db: &Connection, org: i64, id: i64) -> Result<Vec<i64>> {
    db.prepare(
        "SELECT m.user_id FROM team_members m JOIN teams t ON t.id=m.team_id
        WHERE t.organization_id=? AND t.id=?",
    )?
    .query_map([org, id], |row| row.get(0))?
    .collect()
}

/// The name of a project of the organization, and the team that owns it.
pub fn project(db: &Connection, org: i64, project: Uuid) -> Result<Option<(String, Option<i64>)>> {
    db.query_row(
        "SELECT p.name,t.team_id FROM projects p LEFT JOIN project_teams t ON t.project_id=p.id
        WHERE p.id=? AND p.organization_id=?",
        params![project.to_string(), org],
        |row| Ok((row.get(0)?, row.get(1)?)),
    )
    .optional()
}

/// Makes these people the members of a team, in this order.
pub fn set_members(db: &Connection, team: i64, users: &[i64]) -> Result<()> {
    db.execute("DELETE FROM team_members WHERE team_id=?", [team])?;
    for (position, user) in users.iter().enumerate() {
        db.execute(
            "INSERT INTO team_members(team_id,user_id,position,created_at) VALUES(?,?,?,?)",
            params![team, user, position, time_column(&now())],
        )?;
    }
    Ok(())
}

pub fn set_projects(db: &Connection, team: i64, projects: &[Uuid]) -> Result<()> {
    db.execute("DELETE FROM project_teams WHERE team_id=?", [team])?;
    for project in projects {
        db.execute(
            "INSERT INTO project_teams(project_id,team_id,created_at) VALUES(?,?,?)",
            params![project.to_string(), team, time_column(&now())],
        )?;
    }
    Ok(())
}

/// Stores a team and returns its id.
pub fn insert(db: &Connection, org: i64, name: &str, description: &str, at: &str) -> Result<i64> {
    db.query_row(
        "INSERT INTO teams(organization_id,name,description,created_at,updated_at)
        VALUES(?,?,?,?,?4) RETURNING id",
        params![org, name, description, time_column(at)],
        |row| row.get(0),
    )
}

pub fn update(db: &Connection, id: i64, name: &str, description: &str, at: &str) -> Result<()> {
    db.execute(
        "UPDATE teams SET name=?,description=?,updated_at=? WHERE id=?",
        params![name, description, time_column(at), id],
    )?;
    Ok(())
}

pub fn delete(db: &Connection, id: i64) -> Result<()> {
    db.execute("DELETE FROM teams WHERE id=?", [id])?;
    Ok(())
}
