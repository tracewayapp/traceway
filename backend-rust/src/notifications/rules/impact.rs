//! Rules about the impact score of endpoints: one alerts when an endpoint reaches its level.

use std::{
    collections::{BTreeSet, HashMap, hash_map::Entry},
    sync::Mutex,
    time::{Duration, Instant},
};

use chrono::{DateTime, TimeDelta, Utc};
use serde::Deserialize;

use super::endpoints_page;
use crate::{
    app::App,
    error::Result,
    models::{
        message::{Alert, Severity},
        notification_rule::Rule,
    },
    repositories::telemetry::run_groups,
    unwind::Lock,
};

/// The three levels of a project are looked at together and share one read.
const FRESH: Duration = Duration::from_secs(30);
const FORGOTTEN: Duration = Duration::from_secs(300);

#[derive(Clone, Copy)]
pub enum Level {
    Critical,
    High,
    Medium,
}

impl Level {
    fn name(self) -> &'static str {
        match self {
            Self::Critical => "critical",
            Self::High => "high",
            Self::Medium => "medium",
        }
    }

    fn least(self) -> f64 {
        match self {
            Self::Critical => 0.75,
            Self::High => 0.5,
            Self::Medium => 0.25,
        }
    }

    fn severity(self) -> Severity {
        match self {
            Self::Critical => Severity::Critical,
            Self::High => Severity::Warning,
            Self::Medium => Severity::Info,
        }
    }
}

#[derive(Clone)]
struct Impact {
    endpoint: String,
    score: f64,
    reason: String,
}

/// When the impacts were read, and what they were.
type Reading = (Instant, Vec<Impact>);

#[derive(Default)]
pub struct Memory {
    /// The endpoints that had a rule's level when it last looked.
    known: Mutex<HashMap<i64, BTreeSet<String>>>,
    /// By project and least number of requests.
    read: Mutex<HashMap<(String, usize), Reading>>,
}

impl Memory {
    pub fn forget(&self, rule: i64) {
        self.known.guard().remove(&rule);
    }

    fn impacts(
        &self,
        app: &App,
        project: &str,
        requests: usize,
        now: DateTime<Utc>,
    ) -> Result<Vec<Impact>> {
        let key = (project.to_owned(), requests);
        if let Some((at, impacts)) = self.read.guard().get(&key)
            && at.elapsed() < FRESH
        {
            return Ok(impacts.clone());
        }
        let impacts: Vec<_> =
            run_groups::impacts(&*app.view(None)?, project, now - TimeDelta::hours(24), now)?
                .into_iter()
                .filter(|(_, count, score, _)| {
                    *count >= requests && *score >= Level::Medium.least()
                })
                .map(|(endpoint, _, score, reason)| Impact {
                    endpoint,
                    score,
                    reason,
                })
                .collect();
        let mut read = self.read.guard();
        read.retain(|_, (at, _)| at.elapsed() < FORGOTTEN);
        read.insert(key, (Instant::now(), impacts.clone()));
        Ok(impacts)
    }
}

#[derive(Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
struct Settings {
    min_requests: i64,
}

pub fn evaluate(app: &App, rule: &Rule, level: Level) -> Result<()> {
    let settings: Settings = rule.settings()?;
    let requests = usize::try_from(settings.min_requests).unwrap_or_default();
    let requests = if requests == 0 { 50 } else { requests };
    let now = Utc::now();
    let memory = &app.rules.impact;
    let mut reached = memory.impacts(app, &rule.project, requests, now)?;
    reached.retain(|impact| impact.score >= level.least());
    let endpoints: BTreeSet<_> = reached
        .iter()
        .map(|impact| impact.endpoint.clone())
        .collect();
    let known = match memory.known.guard().entry(rule.id) {
        // The first look only learns which endpoints are there already.
        Entry::Vacant(rule) => {
            rule.insert(endpoints);
            return Ok(());
        }
        Entry::Occupied(rule) => {
            let known = rule.into_mut();
            known.retain(|endpoint| endpoints.contains(endpoint));
            known.clone()
        }
    };
    let name = level.name();
    for impact in reached {
        let Impact {
            endpoint,
            score,
            reason,
        } = impact;
        if known.contains(&endpoint) {
            continue;
        }
        let became = match level {
            Level::Critical => name.to_owned(),
            Level::High | Level::Medium => format!("{name} impact"),
        };
        let alert = Alert {
            headline: format!(
                "The endpoint {endpoint} has become {became} (impact score: {score:.2}). Reason: {reason}"
            ),
            scope_label: "Endpoint".into(),
            scope: endpoint.clone(),
            observed: format!("impact score {score:.2}"),
            threshold: reason,
            ..Alert::default()
        };
        let subject = format!("Endpoint {endpoint} impact became {name}");
        let page = endpoints_page(now, 15);
        rule.fire(
            app,
            rule.alert(level.severity(), subject, &page, &endpoint, alert),
        )?;
        // Only now, so that an alert that could not be queued is tried again.
        if let Some(known) = memory.known.guard().get_mut(&rule.id) {
            known.insert(endpoint);
        }
    }
    Ok(())
}
