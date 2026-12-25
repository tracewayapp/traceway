//! What a finished run means for its monitor: its state, its incident and who is told.

use std::sync::atomic::Ordering;

use rusqlite::{OptionalExtension, params};

use super::{probe::Measurement, queue::Claim};
use crate::{
    Connection,
    app::App,
    controllers::checks::Check,
    db::telemetry,
    error::{Error, Result},
    models::{
        message::{self, Email, Message, Severity},
        notification_rule::{Kind, Rule},
    },
    monitoring,
    notifications::delivery::PageHistory,
    repositories::transactional::notification_rules,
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
    /// Stores the result. Returns `false` when the run was given to somebody else meanwhile, or its
    /// monitor is gone.
    pub fn finish(&self, app: &App) -> Result<bool> {
        let run = self.run;
        let at = now();
        let mut db = app.db()?;
        let tx = db.transaction()?;
        let check = match Check::lock(&tx, &run.project, run.check) {
            Err(error) if error.status() == 404 => return Ok(false),
            check => check?,
        };
        let held = tx.execute(
            "DELETE FROM check_runs WHERE id=? AND claimed_by=? AND claimed_by<>''",
            params![run.id, run.owner],
        )?;
        if held == 0 {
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
        self.record(app, &check, &at)?;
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
        tx.execute(
            "UPDATE synthetic_checks SET last_run_at=?,consecutive_failures=?,current_status=?,
                last_state_change_at=coalesce(?,last_state_change_at)
            WHERE id=?",
            params![at, failures, new, (new != old).then_some(at), check.id],
        )?;
        if old == new || (old != "down" && new != "down") {
            return Ok(vec![]);
        }
        self.change_incident(tx, check, at)?;
        self.alert(tx, app, check, failures)
    }

    fn change_incident(&self, tx: &Connection, check: &Check, at: &str) -> Result<()> {
        let open: Option<i64> = tx
            .query_row(
                "SELECT id FROM check_incidents WHERE check_id=? AND resolved_at IS NULL
                ORDER BY id DESC LIMIT 1",
                [check.id],
                |row| row.get(0),
            )
            .optional()?;
        let (incident, status) = match (self.passed(), open) {
            (true, Some(open)) => {
                tx.execute(
                    "UPDATE check_incidents SET resolved_at=? WHERE id=?",
                    params![at, open],
                )?;
                (open, "resolved")
            }
            (false, None) => {
                let opened = tx.query_row(
                    "INSERT INTO check_incidents(project_id,check_id,started_at,error_message)
                    VALUES(?,?,?,?) RETURNING id",
                    params![check.project_id, check.id, at, self.error()],
                    |row| row.get(0),
                )?;
                (opened, "investigating")
            }
            _ => return Ok(()),
        };
        tx.execute(
            "INSERT INTO incident_updates(incident_id,status,created_at) VALUES(?,?,?)",
            params![incident, status, at],
        )?;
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
        app.store()?.execute(
            "INSERT INTO check_results(project_id,check_id,run_id,check_type,recorded_at,executed_at,status,
            latency_ms,status_code,error_message,executed_by,tls_days_remaining,screenshot_key,output_key)
            VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
            telemetry::params![
                check.project_id,
                check.id,
                self.run.id,
                check.check_type.as_str(),
                self.run.scheduled_for,
                at,
                if self.passed() { "up" } else { "down" },
                measured.latency_ms,
                measured.status_code,
                self.error(),
                self.executor,
                measured.tls_days.unwrap_or(-1),
                self.screenshot,
                self.output
            ],
        )?;
        Ok(())
    }
}
