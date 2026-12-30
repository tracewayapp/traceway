//! Rules about an objective: how fast its error budget goes, and how much of it is gone.

use serde::Deserialize;

use super::{Note, critical_if, memory::WHOLE_RULE};
use crate::{
    Connection,
    app::App,
    error::{Result, validation},
    models::{
        message::{Alert, Message, Severity},
        notification_rule::Rule,
        slo::Slo,
    },
    repositories::transactional::slos,
    slo,
};

#[derive(Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub struct BurnRate {
    slo_id: i64,
    long_window_minutes: i64,
    short_window_minutes: i64,
    burn_rate_threshold: f64,
}

impl BurnRate {
    pub fn validate(&self, db: &Connection, project: &str) -> Result<()> {
        let long = self.long_window_minutes;
        if !(5..=10080).contains(&long) {
            return Err(validation(
                "Long window must be between 5 minutes and 7 days.",
            ));
        }
        if !(1..long).contains(&self.short_window_minutes) {
            return Err(validation(
                "Short window must be at least 1 minute and shorter than the long window.",
            ));
        }
        if self.burn_rate_threshold <= 0. {
            return Err(validation("Burn rate threshold must be above 0."));
        }
        exists(db, project, self.slo_id)
    }
}

#[derive(Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub struct Budget {
    slo_id: i64,
    consumed_percent: f64,
}

impl Budget {
    pub fn validate(&self, db: &Connection, project: &str) -> Result<()> {
        if !(self.consumed_percent > 0. && self.consumed_percent <= 100.) {
            return Err(validation(
                "Budget consumed must be between 1 and 100 percent.",
            ));
        }
        exists(db, project, self.slo_id)
    }
}

fn exists(db: &Connection, project: &str, slo: i64) -> Result<()> {
    if slo < 1 {
        return Err(validation("Select an SLO."));
    }
    if slos::exists(db, project, slo)? {
        Ok(())
    } else {
        Err(validation("SLO not found in this project."))
    }
}

/// The token of every rule that watches an objective.
pub fn token(slo: i64) -> String {
    format!("slo:{slo}")
}

enum Verdict {
    /// With what a recovery says about it.
    Fine(String),
    Breached {
        severity: Severity,
        subject: String,
        alert: Alert,
    },
}

/// Judges an objective, unless it is gone or not computed yet.
fn watch(
    app: &App,
    rule: &Rule,
    slo: i64,
    judge: impl FnOnce(&Slo) -> Result<Verdict>,
) -> Result<()> {
    let state = rule.state(app)?;
    let firing = state.as_ref().is_some_and(|state| state.firing);
    let Some(slo) = slo::watched(app, &rule.project, slo)? else {
        return Ok(());
    };
    let verdict = if !slo.enabled {
        Verdict::Fine("The SLO was disabled.".into())
    } else if slo.last_bucket_at.is_none() {
        return Ok(());
    } else {
        judge(&slo)?
    };
    // Each change is told of once, and a new alert waits for the cooldown.
    let changed = match verdict {
        Verdict::Fine(_) => firing,
        Verdict::Breached { .. } => !firing && !app.rules.cooling(rule.id, WHOLE_RULE),
    };
    if !changed {
        return Ok(());
    }
    let name = &slo.name;
    let page = format!("/slos/{}", slo.id);
    let (recovered, severity, subject, alert) = match verdict {
        Verdict::Breached {
            severity,
            subject,
            alert,
        } => (false, severity, subject, alert),
        Verdict::Fine(detail) => {
            let alert = Alert {
                headline: format!("The SLO {name:?} recovered. {detail}"),
                ..Alert::default()
            };
            let subject = format!("SLO {name:?} recovered");
            (true, Severity::Info, subject, alert)
        }
    };
    let alert = Alert {
        scope_label: "SLO".into(),
        scope: name.clone(),
        ..alert
    };
    let message = rule.alert(severity, subject, &page, &token(slo.id), alert);
    let message = Message {
        recovered,
        ..message
    };
    let note = Note::Firing(state.as_ref(), !recovered);
    rule.report(app, vec![message], note)
}

pub fn burn_rate(app: &App, rule: &Rule) -> Result<()> {
    let settings: BurnRate = rule.settings()?;
    let positive = |minutes: i64, default| if minutes > 0 { minutes } else { default };
    let long = positive(settings.long_window_minutes, 60);
    let short = positive(settings.short_window_minutes, 5);
    let limit = settings.burn_rate_threshold;
    watch(app, rule, settings.slo_id, |slo| {
        let (long, minutes) = slo.burn_rate(app, long)?;
        let (short, short_minutes) = slo.burn_rate(app, short)?;
        let (long_window, short_window) = (short_name(minutes), short_name(short_minutes));
        let rates = format!(
            "{long:.1}x over the last {long_window} and {short:.1}x over the last {short_window} (threshold {limit:.1}x)."
        );
        if long.min(short) < limit {
            return Ok(Verdict::Fine(format!("The burn rate is back to {rates}")));
        }
        let name = &slo.name;
        Ok(Verdict::Breached {
            severity: critical_if(long >= limit * 2.),
            subject: format!("SLO {name:?} burn rate {long:.1}x"),
            alert: Alert {
                headline: format!("The SLO {name:?} is burning its error budget at {rates}"),
                observed: format!("{long:.1}x over {long_window}, {short:.1}x over {short_window}"),
                threshold: format!("{limit:.1}x"),
                window_mins: minutes,
                ..Alert::default()
            },
        })
    })
}

pub fn budget(app: &App, rule: &Rule) -> Result<()> {
    let settings: Budget = rule.settings()?;
    let limit = settings.consumed_percent;
    watch(app, rule, settings.slo_id, |slo| {
        let (name, days) = (&slo.name, slo.window_days);
        let Some(remaining) = slo.budget_remaining else {
            let detail = format!("The SLO has no data in its {days}-day window.");
            return Ok(Verdict::Fine(detail));
        };
        let consumed = 100. - remaining;
        if consumed < limit {
            return Ok(Verdict::Fine(format!(
                "{consumed:.1}% of the {days}-day error budget is consumed, below the {limit:.0}% line again."
            )));
        }
        let exhausted = consumed >= 100.;
        let (subject, headline) = if exhausted {
            (
                format!("SLO {name:?} error budget exhausted"),
                format!(
                    "The SLO {name:?} has exhausted its {days}-day error budget: {consumed:.0}% consumed against a threshold of {limit:.0}%."
                ),
            )
        } else {
            (
                format!("SLO {name:?} budget {consumed:.0}% consumed"),
                format!(
                    "The SLO {name:?} has consumed {consumed:.1}% of its {days}-day error budget (threshold {limit:.0}%)."
                ),
            )
        };
        Ok(Verdict::Breached {
            severity: critical_if(exhausted),
            subject,
            alert: Alert {
                headline,
                observed: format!("{consumed:.1}% consumed"),
                threshold: format!("{limit:.0}%"),
                window_mins: days * 1440,
                ..Alert::default()
            },
        })
    })
}

/// `90m`, `6h` or `3d`.
fn short_name(minutes: i64) -> String {
    match minutes {
        _ if minutes % 1440 == 0 => format!("{}d", minutes / 1440),
        _ if minutes % 60 == 0 => format!("{}h", minutes / 60),
        _ => format!("{minutes}m"),
    }
}
