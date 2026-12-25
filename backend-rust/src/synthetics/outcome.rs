//! What a finished run means for its monitor: its state, its incident and who is told.

use std::sync::atomic::Ordering;

use super::probe::Measurement;
use crate::{
    Connection,
    app::App,
    error::{Error, Result},
    models::{
        check_run::Claim,
        message::{self, Email, Message, Severity},
        notification_rule::{Kind, Rule},
        synthetic_check::Check,
    },
    monitoring,
    notifications::delivery::PageHistory,
    repositories::{
        telemetry::check_results::{self, NewResult},
        transactional::{
            check_incidents, check_runs, incident_updates, notification_rules, synthetic_checks,
        },
    },
    time::now,
};

pub struct Outcome<'a> {
    pub run: &'a Claim,
    pub measured: &'a Measurement,
    /// Who executed the run, for its history.
    pub executor: &'a str,
    /// Where the files of a failed browser script are, or empty.
    pub screenshot: &'a str,
    pub output: &'a str,
}

impl Outcome<'_> {
    /// Stores the result, and fails only when the main database cannot. Returns `false` when the run was given to somebody else meanwhile, or its
    /// monitor is gone.
    pub fn finish(&self, app: &App) -> Result<bool> {
        let run = self.run;
        let at = now();
        let mut db = app.db()?;
        let tx = db.transaction()?;
        let Some(check) = synthetic_checks::lock(&tx, &run.project, run.check)? else {
            return Ok(false);
        };
        if !check_runs::finish(&tx, run)? {
            return Ok(false);
        }
        let history = self.advance(&tx, app, &check, &at)?;
        tx.commit()?;
        drop(db);
        crate::notifications::wake();
        for page in history {
            if let Err(error) = page.record(app) {
                monitoring::capture_error("failed to record fired notification", &error);
            }
        }
        app.health.executed.fetch_add(1, Ordering::Relaxed);
        // The run is done, so whoever ran it must not send this result again.
        if let Err(error) = self.record(app, &check, &at) {
            monitoring::capture_error("failed to record check result", &error);
        }
        Ok(true)
    }

    fn error(&self) -> &str {
        self.measured.error.as_deref().unwrap_or_default()
    }

    fn passed(&self) -> bool {
        self.measured.error.is_none()
    }

    /// Moves the monitor on. On the way down or back up there is an incident and there are alerts.
    fn advance(
        &self,
        tx: &Connection,
        app: &App,
        check: &Check,
        at: &str,
    ) -> Result<Vec<PageHistory>> {
        let old = check.current_status.as_str();
        let failures = if self.passed() {
            0
        } else {
            check.consecutive_failures + 1
        };
        let new = if self.passed() {
            "up"
        } else if failures >= check.failure_threshold {
            "down"
        } else {
            old
        };
        let changed = (new != old).then_some(at);
        synthetic_checks::set_state(tx, check.id, at, failures, new, changed)?;
        if old == new || (old != "down" && new != "down") {
            return Ok(vec![]);
        }
        self.change_incident(tx, check, at)?;
        self.alert(tx, app, check, failures)
    }

    fn change_incident(&self, tx: &Connection, check: &Check, at: &str) -> Result<()> {
        let open = check_incidents::open(tx, check.id)?;
        let (incident, status) = match (self.passed(), open) {
            (true, Some(open)) => {
                check_incidents::resolve(tx, open, at)?;
                (open, "resolved")
            }
            (false, None) => {
                let (project, error) = (&check.project_id, self.error());
                let opened = check_incidents::insert_found(tx, project, check.id, at, error)?;
                (opened, "investigating")
            }
            _ => return Ok(()),
        };
        incident_updates::insert_found(tx, incident, status, at)?;
        Ok(())
    }

    fn alert(
        &self,
        tx: &Connection,
        app: &App,
        check: &Check,
        failures: i64,
    ) -> Result<Vec<PageHistory>> {
        let project = &check.project_id;
        let rules = if self.passed() {
            notification_rules::told_of_recovery(tx, project)?
        } else {
            notification_rules::waiting_for(tx, project, &[Kind::CheckDown])?
        };
        let mut history = vec![];
        for rule in rules {
            let message = self.message(app, &rule, check, failures);
            history.extend(rule.dispatch(tx, &message)?);
        }
        Ok(history)
    }

    fn message(&self, app: &App, rule: &Rule, check: &Check, failures: i64) -> Message {
        let recovered = self.passed();
        let (name, error, id) = (&check.name, self.error(), check.id);
        let (state, body) = if recovered {
            (
                "recovered",
                format!("The synthetic check {name:?} is passing again."),
            )
        } else {
            (
                "is down",
                format!(
                    "The synthetic check {name:?} is failing ({failures} consecutive failures).\n\nLast error: {error}"
                ),
            )
        };
        let email = message::Check {
            project_name: rule.project_name.clone(),
            check_name: name.clone(),
            consecutive_failures: failures,
            last_error: error.into(),
        };
        let template = if recovered {
            "check_recovered"
        } else {
            "check_down"
        };
        Message {
            subject: format!("[{}] Check {name:?} {state}", rule.project_name),
            body,
            severity: if recovered {
                Severity::Info
            } else {
                rule.severity.or(Severity::Critical)
            },
            rule_type: rule.kind.to_string(),
            rule_name: rule.name.clone(),
            url: format!("{}/monitors/{id}?projectId={}", app.url, check.project_id),
            email: Some(Email {
                template: template.into(),
                check: Some(email),
                ..Email::default()
            }),
            recovered,
            dedup_token: Check::token(id),
        }
    }

    fn record(&self, app: &App, check: &Check, at: &str) -> Result<(), Error> {
        let measured = self.measured;
        let new = NewResult {
            project: &check.project_id,
            check: check.id,
            run: self.run.id,
            check_type: check.check_type.as_str(),
            recorded_at: &self.run.scheduled_for,
            executed_at: at,
            status: if self.passed() { "up" } else { "down" },
            latency_ms: measured.latency_ms,
            status_code: measured.status_code,
            error_message: self.error(),
            executed_by: self.executor,
            tls_days_remaining: measured.tls_days.unwrap_or(-1),
            screenshot_key: self.screenshot,
            output_key: self.output,
        };
        check_results::insert(&*app.store()?, &new)
    }
}
