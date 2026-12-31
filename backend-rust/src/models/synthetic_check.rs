//! Monitors: what they probe, how often, and how it went last.

use serde::Serialize;
use serde_json::Value;

#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize)]
#[serde(rename_all = "lowercase")]
pub enum Kind {
    Http,
    Tcp,
    Browser,
}

impl Kind {
    pub fn parse(name: &str) -> Option<Self> {
        [Self::Http, Self::Tcp, Self::Browser]
            .into_iter()
            .find(|kind| kind.as_str() == name)
    }

    pub fn as_str(self) -> &'static str {
        match self {
            Self::Http => "http",
            Self::Tcp => "tcp",
            Self::Browser => "browser",
        }
    }
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Check {
    pub id: i64,
    pub project_id: String,
    pub name: String,
    pub check_type: Kind,
    pub enabled: bool,
    pub interval_seconds: i64,
    pub timeout_seconds: i64,
    pub config: Value,
    pub failure_threshold: i64,
    /// `up`, `down` or `unknown`.
    pub current_status: String,
    pub consecutive_failures: i64,
    pub last_run_at: Option<String>,
    pub last_state_change_at: Option<String>,
    pub next_run_at: Option<String>,
    pub created_at: String,
    pub updated_at: String,
}

impl Check {
    /// What tells the pages of one monitor from those of another.
    pub fn token(id: i64) -> String {
        format!("check:{id}")
    }
}
