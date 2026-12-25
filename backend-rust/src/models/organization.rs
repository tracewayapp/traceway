//! Organizations and what their members may do.

use rusqlite::{
    ToSql,
    types::{FromSql, FromSqlError, FromSqlResult, ToSqlOutput, ValueRef},
};
use serde::{Deserialize, Serialize};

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

/// A role in one project replaces the role in its organization, except that of its managers.
pub fn effective(role: OrgRole, in_project: Option<OrgRole>) -> OrgRole {
    if role.manages() {
        role
    } else {
        in_project.unwrap_or(role)
    }
}

/// An organization as one of its members sees it.
#[derive(Serialize)]
pub struct Membership {
    pub id: i64,
    pub name: String,
    pub role: OrgRole,
    pub timezone: String,
}

/// The settings of an organization.
pub struct Organization {
    pub id: i64,
    pub name: String,
    pub timezone: String,
    pub created_at: String,
    /// Whether agents may change anything in it.
    pub agent_write_enabled: bool,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Member {
    pub id: i64,
    pub email: String,
    pub name: String,
    pub role: OrgRole,
    pub created_at: String,
}

/// What a member may do in a project of the organization.
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct ProjectRole {
    pub project_id: String,
    pub name: String,
    pub framework: String,
    /// Missing when the role in the organization applies.
    pub role: Option<OrgRole>,
}

/// How to call and write to a member.
#[derive(Clone, Serialize)]
pub struct Person {
    pub name: String,
    pub email: String,
}

/// What a program could do in an organization for one of its members.
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Reach {
    pub id: i64,
    pub name: String,
    pub role: OrgRole,
    pub agent_write_enabled: bool,
    pub project_count: u64,
}
