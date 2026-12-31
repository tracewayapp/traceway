//! Rules about the impact score of endpoints: one alerts when an endpoint reaches its level.

use std::{
    collections::{BTreeSet, HashMap},
    sync::Mutex,
};

use chrono::{DateTime, TimeDelta, Utc};
use serde::{Deserialize, Serialize};

use super::{Note, endpoints_page};
use crate::{
    app::App,
    error::{Result, internal},
    json::or_default,
    models::{
        message::{Alert, Severity},
        notification_rule::Rule,
    },
    repositories::telemetry::run_groups,
    time::{date, display_date},
    unwind::Lock,
};

/// The three levels of a project are looked at together and share one read.
const FRESH: TimeDelta = TimeDelta::seconds(30);
const FORGOTTEN: TimeDelta = TimeDelta::minutes(5);
/// How far the clocks of two servers may be apart.
const CLOCKS: TimeDelta = TimeDelta::seconds(10);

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
type Reading = (DateTime<Utc>, Vec<Impact>);

#[derive(Default)]
pub struct Memory {
    /// By project and least number of requests.
    read: Mutex<HashMap<(String, usize), Reading>>,
}

impl Memory {
    /// What the project's endpoints cost, read after `after`. Next to an older reading, what another
    /// server has reported since would look like it had recovered, and be reported again.
    fn impacts(
        &self,
        app: &App,
        project: &str,
        requests: usize,
        now: DateTime<Utc>,
        after: DateTime<Utc>,
    ) -> Result<Vec<Impact>> {
        let key = (project.to_owned(), requests);
        if let Some((at, impacts)) = self.read.guard().get(&key)
            && now - at < FRESH
            && *at > after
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
        read.retain(|_, (at, _)| now - *at < FORGOTTEN);
        read.insert(key, (now, impacts.clone()));
        Ok(impacts)
    }
}

#[derive(Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
struct Settings {
    min_requests: i64,
}

/// The endpoints at a rule's level when it last looked. Go keeps them in the same form.
#[derive(Default, Serialize, Deserialize)]
#[serde(default)]
struct Reached {
    #[serde(deserialize_with = "or_default")]
    endpoints: BTreeSet<String>,
}

pub fn evaluate(app: &App, rule: &Rule, level: Level) -> Result<()> {
    let settings: Settings = rule.settings()?;
    let requests = usize::try_from(settings.min_requests).unwrap_or_default();
    let requests = if requests == 0 { 50 } else { requests };
    let state = rule.state(app)?;
    let after = match &state {
        Some(state) => date(&display_date(state.revision.clone()))? + CLOCKS,
        None => DateTime::UNIX_EPOCH,
    };
    let now = Utc::now();
    let mut reached = app
        .rules
        .impact
        .impacts(app, &rule.project, requests, now, after)?;
    reached.retain(|impact| impact.score >= level.least());
    let endpoints = reached.iter().map(|impact| impact.endpoint.clone());
    let current = Reached {
        endpoints: endpoints.collect(),
    };
    let detail = serde_json::to_string(&current).map_err(internal)?;
    let known: Option<Reached> = state
        .as_ref()
        .and_then(|state| serde_json::from_str(&state.detail).ok());
    // The first look only learns which endpoints are there already.
    reached.retain(|impact| {
        let known = known.as_ref();
        known.is_some_and(|known| !known.endpoints.contains(&impact.endpoint))
    });
    if reached.is_empty() {
        if known.is_none_or(|known| known.endpoints != current.endpoints) {
            rule.note(app, Note::Detail(state.as_ref(), detail))?;
        }
        return Ok(());
    }
    reached.sort_by(|a, b| a.endpoint.cmp(&b.endpoint));
    let name = level.name();
    let messages = reached.into_iter().map(|impact| {
        let Impact {
            endpoint,
            score,
            reason,
        } = impact;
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
        rule.alert(level.severity(), subject, &page, &endpoint, alert)
    });
    rule.report(
        app,
        messages.collect(),
        Note::Detail(state.as_ref(), detail),
    )
}
