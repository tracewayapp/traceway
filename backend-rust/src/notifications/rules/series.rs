//! What a metric rule does with the series it looked at. Each one that breaches the threshold alerts
//! on its own, and its alert stays open until it recovers or falls silent.

use std::{
    cell::RefCell,
    collections::{BTreeMap, BTreeSet},
};

use chrono::{DateTime, TimeDelta, Utc};

use super::metric::Settings;
use crate::{
    Connection,
    app::App,
    error::Result,
    models::{
        message::{Alert, Message, Severity, window},
        notification_rule::{Firing, Rule},
    },
    notifications::delivery::PageHistory,
    oncall,
    repositories::transactional::{notification_rule_firings as firings, notification_rules},
    time::stamp,
};

/// The most alerts one look opens, and the most it closes.
const LIMIT: usize = 50;
/// After this long without data the alert of a series is closed.
const SILENCE: TimeDelta = TimeDelta::hours(1);
const PAGE: &str = "/dashboards?preset=60m";

pub struct Observation {
    pub label: String,
    /// `None` when there is too little data to tell.
    pub sample: Option<f64>,
    pub breached: bool,
}

enum Notice {
    Breached(f64),
    Recovered(f64),
    Silent,
    /// So many more series breach than get an alert of their own.
    More(usize),
    NoMore,
}

impl Notice {
    fn message(self, rule: &Rule, settings: &Settings, token: &str) -> Message {
        let name = &settings.metric_name;
        let minutes = settings.window().minutes;
        let span = window(minutes);
        let threshold = settings.threshold_value;
        let limit = format!("{} {threshold:.2}", settings.operator.name());
        let aggregation = settings.aggregation();
        let recovered = matches!(self, Self::Recovered(_) | Self::Silent | Self::NoMore);
        let far = |value: f64| (value - threshold).abs() > threshold * 0.2;
        let severity = match self {
            _ if recovered => Severity::Info,
            Self::Breached(value) if far(value) => Severity::Critical,
            _ => Severity::Warning,
        };
        let base = Alert {
            scope_label: "Metric".into(),
            scope: token.into(),
            threshold: limit.clone(),
            window_mins: minutes,
            ..Alert::default()
        };
        let (subject, alert) = match self {
            Self::Breached(value) => (
                format!("Metric {token} is {value:.2} (threshold: {limit})"),
                Alert {
                    headline: format!(
                        "The metric {token} has a {aggregation} of {value:.2} over the last {span} which violates the threshold {limit}."
                    ),
                    observed: format!("{aggregation} {value:.2}"),
                    ..base
                },
            ),
            Self::Recovered(value) => (
                format!("Metric {token} recovered: {value:.2} (threshold: {limit})"),
                Alert {
                    headline: format!(
                        "The metric {token} has a {aggregation} of {value:.2} over the last {span} which no longer violates the threshold {limit}."
                    ),
                    observed: format!("{aggregation} {value:.2}"),
                    ..base
                },
            ),
            Self::Silent => (
                format!("Metric {token} stopped reporting, alert closed"),
                Alert {
                    headline: format!(
                        "The metric {token} has reported no data for over an hour while the metric's other series still report, so its alert is closed."
                    ),
                    threshold: String::new(),
                    window_mins: 0,
                    ..base
                },
            ),
            Self::More(count) => (
                format!("Metric {name}: {count} more series breach the threshold ({limit})"),
                Alert {
                    headline: format!(
                        "{count} more series of the metric {name} violate the threshold {limit} over the last {span}. Group the metric on the metrics page to see them."
                    ),
                    scope: name.clone(),
                    observed: format!("{count} more series"),
                    ..base
                },
            ),
            Self::NoMore => (
                format!("Metric {name} recovered: no series breaches the threshold ({limit})"),
                Alert {
                    headline: format!(
                        "No series of the metric {name} violates the threshold {limit} over the last {span}."
                    ),
                    scope: name.clone(),
                    ..base
                },
            ),
        };
        let mut message = rule.alert(severity, subject, PAGE, token, alert);
        if recovered {
            message.severity = Severity::Info;
            message.recovered = true;
        }
        message
    }
}

pub fn evaluate(
    app: &App,
    rule: &Rule,
    settings: &Settings,
    series: Vec<Observation>,
    truncated: bool,
) -> Result<()> {
    if settings.group_by.is_empty() {
        let breached = series.iter().find(|series| series.breached);
        if let Some((series, value)) = breached.and_then(|s| Some((s, s.sample?))) {
            let message = Notice::Breached(value).message(rule, settings, &series.label);
            rule.fire(app, message)?;
        }
        return Ok(());
    }
    // Silence means something only while other series of the metric report.
    if series.is_empty() {
        return Ok(());
    }
    let held = app.rules.held(rule.id);
    let mut db = app.db()?;
    let tx = db.transaction()?;
    let Some(current) = notification_rules::relock(&tx, rule.id)? else {
        return Ok(());
    };
    if !rule.same_condition(&current) {
        return Ok(());
    }
    let look = Look {
        tx: &tx,
        rule: &current,
        settings,
        at: Utc::now(),
        history: RefCell::default(),
    };
    let open = firings::list(&tx, rule.id)?;
    let cooldown = current.cooldown();
    let cooling: BTreeSet<&str> = open
        .iter()
        .filter(|alert| (look.at - alert.notified_at).num_seconds() < cooldown.saturating_mul(60))
        .map(|alert| alert.token.as_str())
        .collect();
    let mut due: Vec<(&str, f64)> = series
        .iter()
        .filter(|series| series.breached)
        .filter_map(|series| Some((series.label.as_str(), series.sample?)))
        .filter(|(label, _)| !cooling.contains(label) && !held.contains(*label))
        .collect();
    let distance = |value: f64| (value - settings.threshold_value).abs();
    due.sort_by(|a, b| distance(b.1).total_cmp(&distance(a.1)));
    for (label, value) in due.iter().take(LIMIT) {
        look.open(label, Notice::Breached(*value))?;
    }
    let overflow = format!("{}:overflow", settings.metric_name);
    if due.len() > LIMIT && !cooling.contains(overflow.as_str()) {
        look.open(&overflow, Notice::More(due.len() - LIMIT))?;
    }
    look.close(&open, &series, &overflow, truncated)?;
    let mut history = look.history.into_inner();
    // A page that cannot be opened undoes the whole look, so the next one tries again.
    if let Some(failed) = history.iter().position(|page| page.failure().is_some()) {
        drop(tx);
        drop(db);
        return history.swap_remove(failed).record(app);
    }
    tx.commit()?;
    drop(db);
    crate::notifications::wake();
    for (label, _) in due {
        app.rules.hold(rule.id, label, cooldown);
    }
    history.into_iter().try_for_each(|page| page.record(app))
}

struct Look<'a> {
    tx: &'a Connection,
    rule: &'a Rule,
    settings: &'a Settings,
    at: DateTime<Utc>,
    history: RefCell<Vec<PageHistory>>,
}

impl Look<'_> {
    fn tell(&self, token: &str, notice: Notice) -> Result<()> {
        let message = notice.message(self.rule, self.settings, token);
        let page = self.rule.dispatch(self.tx, &message)?;
        self.history.borrow_mut().extend(page);
        Ok(())
    }

    fn open(&self, token: &str, notice: Notice) -> Result<()> {
        let key = oncall::page_key(self.rule.id, token);
        firings::open(self.tx, self.rule.id, token, &key, &stamp(self.at))?;
        self.tell(token, notice)
    }

    /// Closes the alerts whose series is fine again, or gone.
    fn close(
        &self,
        open: &[Firing],
        series: &[Observation],
        overflow: &str,
        truncated: bool,
    ) -> Result<()> {
        // Series whose tags read the same share a label. One that breaches keeps the alert open.
        let mut reported = BTreeMap::<&str, Option<f64>>::new();
        for one in series {
            let fine = one.sample.filter(|_| !one.breached);
            let known = reported.entry(&one.label).or_insert(fine);
            if fine.is_none() {
                *known = None;
            }
        }
        let all_fine = !truncated && reported.values().all(Option::is_some);
        let mut closed = 0;
        for alert in open {
            let token = alert.token.as_str();
            let notice = if token == overflow {
                if !all_fine {
                    continue;
                }
                Notice::NoMore
            } else {
                match reported.get(token) {
                    Some(Some(value)) if closed < LIMIT => Notice::Recovered(*value),
                    Some(_) => {
                        if alert.silent_since.is_some() {
                            firings::set_silent(self.tx, self.rule.id, token, None)?;
                        }
                        continue;
                    }
                    None if truncated => continue,
                    None => match alert.silent_since {
                        Some(since) if self.at - since >= SILENCE && closed < LIMIT => {
                            Notice::Silent
                        }
                        Some(_) => continue,
                        None => {
                            firings::set_silent(
                                self.tx,
                                self.rule.id,
                                token,
                                Some(&stamp(self.at)),
                            )?;
                            continue;
                        }
                    },
                }
            };
            if firings::close(self.tx, self.rule.id, token)? {
                self.tell(token, notice)?;
                closed += usize::from(token != overflow);
            }
        }
        Ok(())
    }
}
