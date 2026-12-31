//! Teams: who works together, and which projects are theirs.

use serde::Serialize;

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Team {
    pub id: i64,
    pub organization_id: i64,
    pub name: String,
    pub description: String,
    pub created_at: String,
    pub updated_at: String,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct TeamSummary {
    #[serde(flatten)]
    pub team: Team,
    pub member_count: i64,
    pub project_count: i64,
    pub schedule_count: i64,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct TeamMember {
    pub team_id: i64,
    pub user_id: i64,
    pub position: i64,
    pub name: String,
    pub email: String,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct TeamProject {
    pub project_id: String,
    pub name: String,
}

/// A team with everybody and everything in it.
#[derive(Serialize)]
pub struct ListedTeam {
    #[serde(flatten)]
    pub summary: TeamSummary,
    pub members: Vec<TeamMember>,
    pub projects: Vec<TeamProject>,
}
