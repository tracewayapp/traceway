//! What changing or removing a rule takes along: the pages it opened and what it was firing about.

use super::slo;
use crate::{
    Connection,
    error::Result,
    models::notification_rule::{Kind, NotificationRule},
    oncall,
    repositories::transactional::{notification_rule_firings, notification_rules},
};

/// The rules that watch an objective.
pub fn watching(db: &Connection, project: &str, slo: i64) -> Result<Vec<NotificationRule>> {
    let mut rules = notification_rules::list(db, project)?;
    rules.retain(|rule| objective(rule) == Some(slo));
    Ok(rules)
}

fn objective(rule: &NotificationRule) -> Option<i64> {
    Kind::parse(&rule.rule_type).filter(|kind| kind.has_state())?;
    rule.config["sloId"].as_i64()
}

/// Resolves the pages the rule opened, and forgets what it was firing about.
pub fn reset(tx: &Connection, rule: &NotificationRule) -> Result<()> {
    let mut tokens = notification_rule_firings::tokens(tx, rule.id)?;
    tokens.extend(objective(rule).map(slo::token));
    for token in tokens {
        oncall::recover(tx, &rule.project_id, rule.id, &token)?;
    }
    notification_rules::clear_state(tx, rule.id)?;
    Ok(())
}

/// Removes a rule and resolves its pages.
pub fn remove(tx: &Connection, rule: &NotificationRule) -> Result<()> {
    reset(tx, rule)?;
    notification_rules::delete(tx, rule.id)?;
    Ok(())
}
