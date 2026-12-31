//! Escalation policies: what one may say, and who still needs it.

use super::{Named, is_member};
use crate::{
    Connection,
    error::{Result, validation},
    json::object,
    models::escalation_policy::{Definition, Target},
    repositories::transactional::{escalation_policies, named, notification_channels},
};

pub const SCHEMA_VERSION: i64 = 1;
const MAX_STEPS: usize = 10;
const MAX_TARGETS: usize = 10;

impl Definition {
    pub fn check(&self, db: &Connection, org: i64) -> Result<()> {
        let version = self.schema_version;
        if !matches!(version, 0 | SCHEMA_VERSION) {
            return Err(validation(&format!(
                "Unsupported escalation policy schemaVersion {version}, this server supports schemaVersion {SCHEMA_VERSION}."
            )));
        }
        if self.steps.is_empty() {
            return Err(validation("An escalation policy needs at least one step."));
        }
        if self.steps.len() > MAX_STEPS {
            return Err(validation(
                "An escalation policy can have at most 10 steps.",
            ));
        }
        if !(0..=5).contains(&self.repeat_count) {
            return Err(validation("The repeat count must be between 0 and 5."));
        }
        if !matches!(self.urgency.as_str(), "" | "auto" | "high" | "low") {
            return Err(validation("The urgency must be auto, high, or low."));
        }
        for (step, number) in self.steps.iter().zip(1..) {
            let problem = |what: &str| validation(&format!("Step {number} {what}"));
            if step.targets.is_empty() {
                return Err(problem("needs at least one target."));
            }
            if step.targets.len() > MAX_TARGETS {
                return Err(problem("can have at most 10 targets."));
            }
            if !(1..=1440).contains(&step.delay_minutes) {
                return Err(problem("needs a delay between 1 and 1440 minutes."));
            }
            for target in &step.targets {
                if let Some(what) = target.problem(db, org)? {
                    return Err(problem(&what));
                }
            }
        }
        Ok(())
    }
}

impl Target {
    /// What is wrong with it, after "Step 2 ".
    fn problem(&self, db: &Connection, org: i64) -> Result<Option<String>> {
        let owned = |kind: Named| named::exists(db, kind, org, self.id);
        let (found, problem) = match self.kind.as_str() {
            "schedule" => (
                owned(Named::Schedule)?,
                "references a schedule that does not exist in this organization.",
            ),
            "team" => (
                owned(Named::Team)?,
                "references a team that does not exist in this organization.",
            ),
            "user" => (
                is_member(db, org, self.id)?,
                "references a user who is not a member of this organization.",
            ),
            "channel" => {
                let channel = notification_channels::owner(db, self.id)?;
                match channel {
                    None => (
                        false,
                        "references a notification channel that does not exist.",
                    ),
                    // It would open a page for a page.
                    Some((kind, _)) if kind == "escalation" => {
                        (false, "cannot target an escalation channel.")
                    }
                    Some((_, owner)) => (
                        owner == Some(org),
                        "references a notification channel outside this organization.",
                    ),
                }
            }
            kind => return Ok(Some(format!("has an unknown target type {kind:?}."))),
        };
        Ok((!found).then(|| problem.into()))
    }
}

/// Refuses to remove teams or schedules that a policy still pages.
pub fn check_unused(
    db: &Connection,
    org: i64,
    kind: &str,
    ids: &[i64],
    reason: &str,
) -> Result<()> {
    let mut users = vec![];
    for policy in escalation_policies::list(db, org)? {
        // A definition that cannot be read may refer to anything.
        let used = object::<Definition>(&policy.definition)
            .map_or(true, |definition| definition.targets(kind, ids));
        if used && !ids.is_empty() {
            users.push(policy.name);
        }
    }
    if users.is_empty() {
        return Ok(());
    }
    Err(validation(&format!(
        "{reason} escalation policy(ies): {}. Remove those steps first.",
        users.join(", ")
    )))
}
