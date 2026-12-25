//! Counts the good and the total events of an indicator, slice by slice, in the telemetry.

use std::{
    collections::BTreeMap,
    ops::{Add, AddAssign},
    time::Instant,
};

use chrono::{DateTime, Duration, Utc};
use serde_json::{Value, json};

use super::sli::{Aggregation, Language, Metric, Monitor, Sli};
use crate::{
    app::App,
    db::telemetry::{self, params_from_iter},
    error::{Error, Result, err, internal, invalid, validation},
    models::histogram,
    query,
    repositories::{
        telemetry::{metric_histograms, spans},
        transactional::metric_registry,
    },
    services::metric_query,
    time::{date, stamp},
};

#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub struct Count {
    pub good: i64,
    pub total: i64,
}

impl Count {
    fn one(good: bool) -> Self {
        Self {
            good: good.into(),
            total: 1,
        }
    }

    pub fn ratio(self) -> Option<f64> {
        (self.total > 0).then(|| self.good as f64 / self.total as f64)
    }
}

impl Add for Count {
    type Output = Self;
    fn add(self, other: Self) -> Self {
        Self {
            good: self.good + other.good,
            total: self.total + other.total,
        }
    }
}

impl AddAssign for Count {
    fn add_assign(&mut self, other: Self) {
        *self = *self + other;
    }
}

/// Counts by the Unix time their slice starts at.
pub type Slices = BTreeMap<i64, Count>;

pub fn sum(slices: &Slices, from: i64) -> Count {
    slices
        .range(from..)
        .fold(Count::default(), |sum, (_, count)| sum + *count)
}

pub fn instant(seconds: i64) -> DateTime<Utc> {
    DateTime::from_timestamp(seconds, 0).expect("a time within the window of an objective")
}

pub fn align(at: i64, step: i64) -> i64 {
    at.div_euclid(step) * step
}

/// How many slices of a metric are read at once.
const SLICES_AT_ONCE: i64 = 1440;

/// The slices of `step` seconds that start in `from..to`.
pub struct Window<'a> {
    pub project: &'a str,
    pub sli: &'a Sli,
    pub step: i64,
    pub from: i64,
    pub to: i64,
    /// When the indicator was defined: a slice before it that has no value is not a bad one.
    pub since: i64,
    pub until: Option<Instant>,
}

/// Rows of one telemetry table, and what makes one of them good.
struct Events {
    table: &'static str,
    time: &'static str,
    scope: String,
    args: Vec<String>,
    good: String,
    good_args: Vec<String>,
    counting: Counting,
}

enum Counting {
    Rows,
    /// A row can be stored more than once.
    Distinct,
    /// A run that never happened is neither good nor bad.
    Performed,
}

impl Events {
    fn new(window: &Window, table: &'static str, time: &'static str, good: &str) -> Self {
        Self {
            table,
            time,
            scope: format!("project_id=? AND {time} BETWEEN ? AND ?"),
            args: vec![
                window.project.to_owned(),
                stamp(instant(window.from)),
                stamp(instant(window.to)),
            ],
            good: good.to_owned(),
            good_args: vec![],
            counting: Counting::Rows,
        }
    }

    fn and(&mut self, condition: &str) {
        self.scope.push_str(" AND ");
        self.scope.push_str(condition);
    }

    /// Keeps the rows whose `column` is `value`, unless that is empty.
    fn only(&mut self, column: &str, value: &str) {
        if !value.is_empty() {
            self.and(&format!("{column}=?"));
            self.args.push(value.to_owned());
        }
    }

    /// Makes a row good unless one of these exceptions names it by `key`, up to `hours` after the
    /// last slice.
    fn unless_failed(&mut self, window: &Window, key: &str, exceptions: &str, hours: i64) {
        self.good = format!(
            "{key} NOT IN (SELECT {exceptions} AND project_id=? AND recorded_at BETWEEN ? AND ?)"
        );
        self.good_args = vec![
            window.project.to_owned(),
            stamp(instant(window.from)),
            stamp(instant(window.to + hours * 3600)),
        ];
    }

    fn sql(&self, step: i64) -> String {
        let good = &self.good;
        let counts = match self.counting {
            Counting::Distinct => {
                format!("COUNT(DISTINCT CASE WHEN {good} THEN id END),COUNT(DISTINCT id)")
            }
            Counting::Performed => format!(
                "CAST(SUM(CASE WHEN {good} THEN 1 ELSE 0 END) AS BIGINT),\
                CAST(SUM(CASE WHEN status!='missed' THEN 1 ELSE 0 END) AS BIGINT)"
            ),
            Counting::Rows => {
                format!("CAST(SUM(CASE WHEN {good} THEN 1 ELSE 0 END) AS BIGINT),COUNT(*)")
            }
        };
        let source = if self.table == "spans_v2" {
            spans::winning(&self.scope)
        } else {
            format!("{} WHERE {}", self.table, self.scope)
        };
        let slot = telemetry::bucket_of(self.time, step);
        format!("SELECT {slot} AS slot,{counts} FROM {source} GROUP BY slot")
    }
}

impl Window<'_> {
    pub fn count(&self, app: &App) -> Result<Slices> {
        match self.events() {
            Some(events) => self.count_events(app, &events),
            None => match self.sli {
                Sli::Metric(metric) => self.count_metric(app, metric),
                _ => Err(internal("an indicator without a source")),
            },
        }
    }

    fn events(&self) -> Option<Events> {
        Some(match self.sli {
            Sli::Metric(_) => return None,
            Sli::Endpoint(sli) => {
                let mut events =
                    Events::new(self, "endpoints_v2", "recorded_at", "status_code<500");
                events.counting = Counting::Distinct;
                events.only("endpoint", &sli.endpoint);
                if let Some(slowest) = sli.good.slowest() {
                    events.and("is_stream=0");
                    events.good = format!("duration<={slowest}");
                }
                events
            }
            Sli::Task(sli) => {
                let mut events = Events::new(self, "tasks_v2", "recorded_at", "");
                events.counting = Counting::Distinct;
                events.only("task_name", &sli.task_name);
                let failed = "trace_id,span_id FROM exceptions_v2 WHERE trace_type='task'";
                events.unless_failed(self, "(trace_id,span_id)", failed, 6);
                events
            }
            Sli::Session(sli) => {
                let table = if cfg!(feature = "pgch") {
                    "sessions FINAL"
                } else {
                    "sessions"
                };
                let mut events = Events::new(self, table, "started_at", "");
                events.only("app_version", &sli.app_version);
                let mut failed =
                    "session_id FROM exceptions_v2 WHERE session_id IS NOT NULL".to_owned();
                if !sli.include_messages {
                    failed.push_str(" AND is_message=0");
                }
                events.unless_failed(self, "id", &failed, 2);
                events
            }
            Sli::Monitor(Monitor { check_ids }) => {
                let mut events = Events::new(self, "check_results", "recorded_at", "status='up'");
                events.counting = Counting::Performed;
                let ids: Vec<_> = check_ids.iter().map(i64::to_string).collect();
                events.and(&format!("check_id IN ({})", ids.join(",")));
                events
            }
            Sli::Span(sli) => {
                let mut events = Events::new(self, "spans_v2", "recorded_at", "status_code!=2");
                events.only("name", &sli.name);
                events.only("service_name", &sli.service_name);
                if let Some(kind) = sli.kind {
                    events.and(&format!("span_kind={kind}"));
                }
                for attribute in &sli.attributes {
                    events.and(&format!("{}=?", telemetry::json_value("span_attributes")));
                    events.args.push(format!("$.\"{}\"", attribute.key));
                    events.args.push(attribute.value.clone());
                }
                if let Some(slowest) = sli.good.slowest() {
                    events.good = format!("duration<={slowest}");
                }
                events
            }
        })
    }

    fn count_events(&self, app: &App, events: &Events) -> Result<Slices> {
        let db = app.view(self.until)?;
        let mut statement = db.prepare(&events.sql(self.step))?;
        // What is good is selected, and so bound, before the scope.
        let args = events.good_args.iter().chain(&events.args);
        let mut rows = statement.query(params_from_iter(args))?;
        let mut slices = Slices::new();
        while let Some(row) = rows.next()? {
            let at = row.get(0)?;
            if (self.from..self.to).contains(&at) {
                let count = Count {
                    good: row.get(1)?,
                    total: row.get(2)?,
                };
                slices.insert(at, count);
            }
        }
        Ok(slices)
    }

    fn count_metric(&self, app: &App, metric: &Metric) -> Result<Slices> {
        if metric.aggregation == Some(Aggregation::Distribution) {
            return self.count_observations(app, metric);
        }
        let threshold = metric.threshold.ok_or_else(invalid)?;
        let values = match metric.language {
            Some(Language::Promql) => self.query(app, &metric.query, false)?,
            Some(Language::Logql) => self.query(app, &metric.query, true)?,
            _ => self.values(app, metric)?,
        };
        // A slice without a value is stored too, so that reading it again does not find a gap.
        let missing = |at| Count {
            good: 0,
            total: (metric.missing_is_bad && at >= self.since).into(),
        };
        Ok((self.from..self.to)
            .step_by(self.step as usize)
            .map(|at| {
                let count = values.get(&at).map_or_else(
                    || missing(at),
                    |value| Count::one(metric.operator.holds(*value, threshold)),
                );
                (at, count)
            })
            .collect())
    }

    /// The value of a named metric in each slice that has one.
    fn values(&self, app: &App, metric: &Metric) -> Result<BTreeMap<i64, f64>> {
        let mut values = BTreeMap::new();
        for (from, to) in self.parts() {
            let query = json!({
                "queries": [{
                    "name": metric.metric_name,
                    "tagFilters": metric.tags,
                    "aggregation": metric.aggregation,
                }],
                "intervalMinutes": self.step / 60,
                "from": instant(from),
                "to": instant(to) - Duration::nanoseconds(1),
            });
            let query = serde_json::to_vec(&query).map_err(internal)?;
            let answer = metric_query::execute(app, self.project, &query, false)?;
            let points = answer["results"]
                .as_array()
                .into_iter()
                .flatten()
                .filter_map(|result| result["series"].as_object())
                .flat_map(|series| series.values())
                .filter_map(Value::as_array)
                .flatten();
            for point in points {
                let at = date(point["timestamp"].as_str().unwrap_or_default())?.timestamp();
                if (from..to).contains(&at) {
                    values.insert(at, point["value"].as_f64().ok_or_else(invalid)?);
                }
            }
        }
        Ok(values)
    }

    /// The value of a query in each slice. It is evaluated at the end of a slice, which is stored
    /// under its start.
    fn query(&self, app: &App, text: &str, logs: bool) -> Result<BTreeMap<i64, f64>> {
        let registry = if logs {
            BTreeMap::new()
        } else {
            metric_registry::list(&*app.read()?, self.project)?
        };
        let mut values = BTreeMap::new();
        for (from, to) in self.parts() {
            let mut until = Instant::now() + query::TIMEOUT;
            if let Some(limit) = self.until {
                until = until.min(limit);
            }
            let series = query::slo(
                &*app.view(Some(until))?,
                self.project,
                text,
                logs,
                ((from + self.step) * 1000, to * 1000, self.step * 1000),
                &registry,
            )
            .map_err(|error| error.or_overdue(until, err(504, "the SLO query timed out")))
            .map_err(refusal)?;
            for (at, value) in series.into_iter().flatten() {
                let start = at.div_euclid(1000) - self.step;
                if values.insert(start, value).is_some() {
                    return Err(validation(
                        "the query returned multiple values in one slice; aggregate to one value with sum, avg, min or max",
                    ));
                }
            }
        }
        values.retain(|_, value: &mut f64| value.is_finite());
        Ok(values)
    }

    /// Counts the observations of a client metric that satisfy the threshold.
    fn count_observations(&self, app: &App, metric: &Metric) -> Result<Slices> {
        use super::sli::Operator::{Gt, Gte, Lt};
        let mut threshold = metric.threshold.ok_or_else(invalid)?;
        if matches!(metric.operator, Lt | Gte) {
            // A histogram knows what is at most a value.
            threshold = threshold.next_down();
        }
        let above = matches!(metric.operator, Gt | Gte);
        let (groups, _) = metric_histograms::groups(
            &*app.view(self.until)?,
            self.project,
            &metric.metric_name,
            (instant(self.from), instant(self.to)),
            self.step,
            1,
            |dims| {
                let matches = metric
                    .tags
                    .iter()
                    .all(|(key, value)| histogram::matches(dims, key, value));
                Ok(matches.then(String::new))
            },
        )?;
        Ok(groups
            .into_values()
            .flatten()
            .filter(|(at, _)| (self.from..self.to).contains(at))
            .map(|(at, (histogram, _))| {
                let below = histogram.ratio(threshold) * histogram.count;
                let good = if above {
                    histogram.count - below
                } else {
                    below
                };
                let count = Count {
                    good: good.round() as i64,
                    total: histogram.count.round() as i64,
                };
                (at, count)
            })
            .collect())
    }

    /// The window in parts small enough for one read.
    fn parts(&self) -> impl Iterator<Item = (i64, i64)> {
        let (to, part) = (self.to, SLICES_AT_ONCE * self.step);
        (self.from..to)
            .step_by(part as usize)
            .map(move |from| (from, to.min(from + part)))
    }
}

/// What a query cannot do is wrong with the objective, not with the request.
fn refusal(error: Error) -> Error {
    if error.status() == 400 {
        validation(error.message())
    } else {
        error
    }
}
