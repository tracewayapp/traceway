//! On-call: who gets a page, in which order, and how it reaches them.

mod escalate;
pub mod rotation;
pub mod verification;

use std::sync::Arc;

use axum::Router;
use rusqlite::params;

use crate::{
    Connection,
    app::App,
    error::{Result, validation},
    repositories::transactional::organizations,
};

pub use crate::controllers::escalation_policies::belongs_to as policy_belongs_to;
pub use crate::controllers::page_lists::open_in_organization;
pub use crate::controllers::pages::resolve;
pub use escalate::{
    EscalationChannel, PageOutcome, page_key, recover, test_page, tick, trigger, wake,
};

pub fn routes() -> Router<Arc<App>> {
    Router::new()
        .merge(crate::controllers::contact_methods::routes())
        .merge(crate::controllers::ack::routes())
        .merge(crate::controllers::page_lists::routes())
        .merge(crate::controllers::pages::routes())
        .merge(crate::controllers::escalation_policies::routes())
        .merge(crate::controllers::schedules::routes())
        .merge(crate::controllers::teams::routes())
}

/// The kinds of things an organization names itself. Two of a kind cannot share a name.
#[derive(Clone, Copy)]
pub enum Named {
    Policy,
    Schedule,
    Team,
}

impl Named {
    pub fn check(self, db: &Connection, org: i64, id: Option<i64>, name: &str) -> Result<()> {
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

pub fn is_member(db: &Connection, org: i64, user: i64) -> Result<bool> {
    Ok(organizations::role(db, org, user)?.is_some())
}
