//! On-call: who gets a page, in which order, and how it reaches them.

pub mod contact;
mod escalate;
mod page;
mod policy;
pub mod rotation;
mod schedule;
pub mod verification;

use crate::{
    Connection,
    error::{Result, validation},
    repositories::transactional::{named, organizations},
};

pub use crate::repositories::transactional::named::Named;
pub use escalate::{
    EscalationChannel, PageOutcome, page_key, recover, test_page, tick, trigger, wake,
};
pub use page::{acknowledge, resolve, resolve_by};
pub use policy::{SCHEMA_VERSION, check_unused};

impl Named {
    /// Checks a new name. Two of a kind cannot share one.
    pub fn check(self, db: &Connection, org: i64, id: Option<i64>, name: &str) -> Result<()> {
        let (kind, article) = match self {
            Self::Policy => ("policy", "An escalation policy"),
            Self::Schedule => ("schedule", "A schedule"),
            Self::Team => ("team", "A team"),
        };
        if name.is_empty() {
            return Err(validation(&format!("A {kind} name is required.")));
        }
        if name.len() > 100 {
            return Err(validation(&format!(
                "The {kind} name can be at most 100 characters."
            )));
        }
        let taken = named::taken(db, self, org, name, id)?;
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
