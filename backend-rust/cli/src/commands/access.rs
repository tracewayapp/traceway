//! Who can use an organization: its members, and the personal access tokens of this account.
use super::Context;
use crate::{
    api::Api,
    error::{Result, usage},
};
use serde_json::json;

#[derive(clap::Subcommand)]
pub enum Members {
    List {
        #[arg(long, default_value = "")]
        organization: String,
    },
}

impl Members {
    pub fn run(&self, context: &Context) -> Result {
        let Self::List { organization } = self;
        if !organization.parse::<i64>().is_ok_and(|id| id > 0) {
            return Err(usage("--organization must be a positive integer"));
        }
        let mut session = context.session()?;
        let project = context.project_id(&session);
        session.get(
            &format!("organizations/{organization}/members"),
            &[("projectId", &project)],
        )
    }
}

#[derive(clap::Subcommand)]
pub enum Tokens {
    List,
    Create {
        #[arg(long, default_value = "")]
        name: String,
        #[arg(long)]
        expires_in_days: Option<i64>,
    },
}

impl Tokens {
    pub fn run(&self, context: &Context) -> Result {
        let (name, days) = match self {
            Self::List => return context.project()?.api.get("personal-access-tokens", &[]),
            Self::Create {
                name,
                expires_in_days,
            } => (name, *expires_in_days),
        };
        let body = read_token(name, days)?;
        let mut project = context.project()?;
        let validity = match days {
            Some(days) => format!("It expires in {days} days"),
            None => "It never expires".into(),
        };
        context.confirm(&[format!(
            "About to create the read-only personal access token {name:?} for your account. {validity}; only the dashboard can revoke it."
        )])?;
        project.post("personal-access-tokens", body)
    }
}

/// The request for a read-only token.
pub fn read_token(name: &str, days: Option<i64>) -> Result {
    let name = name.trim();
    if name.is_empty() {
        return Err(usage("a token name is required"));
    }
    if name.chars().count() > 100 {
        return Err(usage("the token name must be 100 characters or fewer"));
    }
    let mut body = json!({"name": name, "scope": "read"});
    if let Some(days) = days {
        if !(1..=3650).contains(&days) {
            return Err(usage("the expiry must be between 1 and 3650 days"));
        }
        body["expiresInDays"] = days.into();
    }
    Ok(body)
}
