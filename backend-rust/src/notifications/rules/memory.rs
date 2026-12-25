//! What this process remembers of the rules between two looks at them.

use std::{
    collections::{BTreeMap, BTreeSet, HashMap, hash_map::Entry},
    sync::Mutex,
    time::{Duration, Instant},
};

use chrono::{DateTime, TimeDelta, Utc};

use super::impact;
use crate::{
    app::App,
    db::telemetry,
    error::Result,
    time::{date, display_date},
    unwind::Lock,
};

/// The token of a rule that watches one thing. No name of a series or an exception starts this way.
pub const WHOLE_RULE: &str = "\0rule";

#[derive(Default)]
pub struct Memory {
    /// Until when a rule stays silent about what it has just reported.
    cooldowns: Mutex<HashMap<(i64, String), Instant>>,
    pub impact: impact::Memory,
}

impl Memory {
    pub fn cooling(&self, rule: i64, token: &str) -> bool {
        self.active(|cooldowns| cooldowns.contains_key(&(rule, token.to_owned())))
    }

    /// What a rule is silent about.
    pub fn held(&self, rule: i64) -> BTreeSet<String> {
        self.active(|cooldowns| {
            let of_rule = cooldowns.keys().filter(|(id, _)| *id == rule);
            of_rule.map(|(_, token)| token.clone()).collect()
        })
    }

    fn active<T>(&self, read: impl FnOnce(&HashMap<(i64, String), Instant>) -> T) -> T {
        let mut cooldowns = self.cooldowns.guard();
        cooldowns.retain(|_, until| *until > Instant::now());
        read(&cooldowns)
    }

    pub fn hold(&self, rule: i64, token: &str, minutes: i64) {
        if let Some(until) = in_minutes(minutes) {
            self.cooldowns.guard().insert((rule, token.into()), until);
        }
    }

    /// Starts a cooldown unless there is one. Of two threads that ask, one gets `true`.
    pub fn claim(&self, rule: i64, token: &str, minutes: i64) -> bool {
        let Some(until) = in_minutes(minutes) else {
            return true;
        };
        match self.cooldowns.guard().entry((rule, token.into())) {
            Entry::Occupied(held) if *held.get() > Instant::now() => false,
            entry => {
                entry.insert_entry(until);
                true
            }
        }
    }

    pub fn release(&self, rule: i64, token: &str) {
        self.cooldowns.guard().remove(&(rule, token.into()));
    }

    /// Starts over with a rule that was changed or removed.
    pub fn forget(&self, rule: i64) {
        self.cooldowns.guard().retain(|(id, _), _| *id != rule);
        self.impact.forget(rule);
    }

    /// Restores the cooldowns a restart interrupted, from the last notification of each rule.
    pub fn restore(&self, app: &App) -> Result<()> {
        let mut fired = BTreeMap::<i64, DateTime<Utc>>::new();
        let mut note = |rule: i64, at: String| {
            if let Ok(at) = date(&display_date(at)) {
                let last = fired.entry(rule).or_insert(at);
                *last = (*last).max(at);
            }
        };
        app.view(None)?
            .prepare(
                "SELECT rule_id,max(fired_at) FROM fired_notifications
                WHERE status='sent' GROUP BY rule_id",
            )?
            .query_map(telemetry::params![], |r| Ok((r.get(0)?, r.get(1)?)))?
            .collect::<telemetry::Result<Vec<(i64, String)>>>()?
            .into_iter()
            .for_each(|(rule, at)| note(rule, at));
        let db = app.read()?;
        db.prepare(
            "SELECT rule_id,created_at FROM notification_outbox
            WHERE rule_id IS NOT NULL AND kind='rule'",
        )?
        .query_map([], |r| Ok((r.get(0)?, r.get(1)?)))?
        .collect::<rusqlite::Result<Vec<(i64, String)>>>()?
        .into_iter()
        .for_each(|(rule, at)| note(rule, at));
        let rules = db
            .prepare("SELECT id,cooldown_minutes FROM notification_rules")?
            .query_map([], |r| Ok((r.get(0)?, r.get(1)?)))?
            .collect::<rusqlite::Result<Vec<(i64, i64)>>>()?;
        let mut cooldowns = self.cooldowns.guard();
        for (rule, minutes) in rules {
            if let Some(until) = fired.get(&rule).and_then(|at| left_since(*at, minutes)) {
                cooldowns.insert((rule, WHOLE_RULE.into()), until);
            }
        }
        Ok(())
    }
}

/// `None` when the cooldown is longer than time can tell.
fn in_minutes(minutes: i64) -> Option<Instant> {
    let seconds = u64::try_from(minutes)
        .unwrap_or_default()
        .saturating_mul(60);
    Instant::now().checked_add(Duration::from_secs(seconds))
}

/// The end of a cooldown that started at `start`, unless it is over.
fn left_since(start: DateTime<Utc>, minutes: i64) -> Option<Instant> {
    let end = start.checked_add_signed(TimeDelta::try_minutes(minutes.max(0))?)?;
    Instant::now().checked_add((end - Utc::now()).to_std().ok()?)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_restored_cooldown_runs_from_the_last_notification() {
        let ago = |minutes| Utc::now() - TimeDelta::minutes(minutes);
        assert!(left_since(ago(20), 15).is_none());
        assert!(left_since(Utc::now(), 0).is_none());
        let left = left_since(ago(5), 15).unwrap() - Instant::now();
        assert!((590..=600).contains(&left.as_secs()));
    }

    #[test]
    fn a_cooldown_is_claimed_once() {
        let memory = Memory::default();
        assert!(memory.claim(1, "a", 5));
        assert!(!memory.claim(1, "a", 5));
        assert!(memory.claim(1, "b", 5));
        assert!(memory.cooling(1, "a") && !memory.cooling(2, "a"));
        memory.release(1, "a");
        assert_eq!(memory.held(1), BTreeSet::from(["b".into()]));
        memory.forget(1);
        assert!(memory.held(1).is_empty());
        assert!(memory.claim(1, "a", 0) && memory.claim(1, "a", 0));
    }
}
