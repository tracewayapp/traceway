//! What people hand out to act for them: personal access tokens, and the access of programs they
//! signed in to.

use rusqlite::{
    ToSql,
    types::{FromSql, FromSqlError, FromSqlResult, ToSqlOutput, ValueRef},
};
use serde::Serialize;

/// What an agent's credential may do.
#[derive(Clone, Copy, PartialEq, Eq, Debug, Serialize)]
pub enum Scope {
    #[serde(rename = "traceway:read")]
    Read,
    #[serde(rename = "traceway:write")]
    Write,
}

impl Scope {
    pub fn as_str(self) -> &'static str {
        match self {
            Self::Read => "traceway:read",
            Self::Write => "traceway:write",
        }
    }

    pub fn parse(name: &str) -> Option<Self> {
        [Self::Read, Self::Write]
            .into_iter()
            .find(|scope| scope.as_str() == name)
    }
}

impl FromSql for Scope {
    fn column_result(value: ValueRef<'_>) -> FromSqlResult<Self> {
        let name = value.as_str()?;
        Self::parse(name)
            .ok_or_else(|| FromSqlError::Other(format!("unknown scope {name:?}").into()))
    }
}

impl ToSql for Scope {
    fn to_sql(&self) -> rusqlite::Result<ToSqlOutput<'_>> {
        Ok(self.as_str().into())
    }
}

/// A personal access token as its owner sees it.
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct PersonalToken {
    pub id: String,
    pub prefix: String,
    pub name: String,
    pub scope: Scope,
    pub last_used_at: Option<String>,
    pub expires_at: Option<String>,
    pub created_at: String,
}

/// Whose personal access token came with a request.
pub struct Bearer {
    pub user: i64,
    pub email: String,
    pub token: String,
    pub scope: String,
    pub last_used_at: Option<String>,
}

/// A program that can still refresh its access.
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Connection {
    /// The family of its refresh tokens.
    pub id: String,
    pub client_id: String,
    pub client_name: String,
    pub scope: Scope,
    pub last_active_at: String,
}
