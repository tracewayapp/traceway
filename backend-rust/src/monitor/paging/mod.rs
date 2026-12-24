//! On-call: who gets a page, in which order, and how it reaches them.

mod contacts;
mod escalate;
mod links;
mod lists;
mod pages;
mod policies;
mod rotation;
mod schedules;
mod teams;
mod verification;

use std::sync::Arc;

use axum::Router;
use rusqlite::params;

use crate::{
    Connection,
    app::App,
    error::{Result, validation},
    members,
};

pub use escalate::{
    EscalationChannel, PageOutcome, page_key, recover, test_page, tick, trigger, wake,
};
pub use lists::open_in_organization;
pub use pages::resolve;
pub use policies::belongs_to as policy_belongs_to;

pub fn routes() -> Router<Arc<App>> {
    Router::new()
        .merge(contacts::routes())
        .merge(links::routes())
        .merge(lists::routes())
        .merge(pages::routes())
        .merge(policies::routes())
        .merge(schedules::routes())
        .merge(teams::routes())
}

/// The kinds of things an organization names itself. Two of a kind cannot share a name.
#[derive(Clone, Copy)]
enum Named {
    Policy,
    Schedule,
    Team,
}

impl Named {
    fn check(self, db: &Connection, org: i64, id: Option<i64>, name: &str) -> Result<()> {
        let (kind, article, table) = match self {
            Self::Policy => ("policy", "An escalation policy", "escalation_policies"),
            Self::Schedule => ("schedule", "A schedule", "oncall_schedules"),
            Self::Team => ("team", "A team", "teams"),
        };
        if name.is_empty() {
            return Err(validation(&format!("A {kind} name is required.")));
        }
        if name.len() > 100 {
            return Err(validation(&format!(
                "The {kind} name can be at most 100 characters."
            )));
        }
        let taken = db
            .prepare(&format!(
                "SELECT 1 FROM {table} WHERE organization_id=? AND lower(name)=lower(?) AND id<>?"
            ))?
            .exists(params![org, name, id.unwrap_or_default()])?;
        if taken {
            return Err(validation(&format!(
                "{article} with this name already exists."
            )));
        }
        Ok(())
    }
}

fn is_member(db: &Connection, org: i64, user: i64) -> Result<bool> {
    Ok(members::role(db, org, user)?.is_some())
}
