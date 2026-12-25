//! Rules about the value of a metric, as a whole or for every group of its tags.

use std::collections::{BTreeMap, BTreeSet};

use chrono::TimeDelta;
use serde::Deserialize;

use super::{
    Window,
    series::{self, Observation},
};
use crate::{
    app::App,
    client_metrics,
    db::telemetry,
    error::{Result, validation},
    json,
    models::{
        histogram::{self, Dims, Histogram},
        notification_rule::Rule,
    },
    repositories::telemetry::metric_histograms,
    time::stamp,
};

/// A client uploads when its page is hidden or every few minutes, so the last minutes of a
/// distribution are still filling.
pub const LAG: TimeDelta = TimeDelta::minutes(2);
/// The most series a rule looks at.
pub const MAX_SERIES: usize = 5000;
/// Between the tag values of a series, none of which contains it.
pub const SEPARATOR: &str = "\u{1f}";

const MAX_TAGS: usize = 20;
const MAX_GROUPS: usize = 5;
/// What a percentile or an average needs at least, unless the rule says otherwise.
const MIN_COUNT: i64 = 10;

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum Operator {
    Gt,
    Gte,
    Lt,
    Lte,
    Eq,
    #[default]
    #[serde(other)]
    Unknown,
}

impl Operator {
    fn holds(self, value: f64, threshold: f64) -> bool {
        match self {
            Self::Gt => value > threshold,
            Self::Gte => value >= threshold,
            Self::Lt => value < threshold,
            Self::Lte => value <= threshold,
            Self::Eq => value == threshold,
            Self::Unknown => false,
        }
    }

    pub fn name(self) -> &'static str {
        match self {
            Self::Gt => "gt",
            Self::Gte => "gte",
            Self::Lt => "lt",
            Self::Lte => "lte",
            Self::Eq => "eq",
            Self::Unknown => "",
        }
    }
}

#[derive(Clone, Debug, Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub struct Settings {
    pub metric_name: String,
    aggregation: String,
    pub operator: Operator,
    pub threshold_value: f64,
    lookback_minutes: i64,
    #[serde(deserialize_with = "json::or_default")]
    pub tags: BTreeMap<String, String>,
    #[serde(deserialize_with = "json::or_default")]
    pub group_by: Vec<String>,
    min_count: i64,
    good_threshold: f64,
}

pub fn is_percentile(aggregation: &str) -> bool {
    matches!(aggregation, "p50" | "p75" | "p90" | "p95" | "p99")
}

/// The quantile of `p75`.
pub fn quantile(aggregation: &str) -> Option<f64> {
    let percent: f64 = aggregation.strip_prefix('p')?.parse().ok()?;
    Some(percent / 100.)
}

impl Settings {
    pub fn aggregation(&self) -> &str {
        match self.aggregation.as_str() {
            "" => "avg",
            aggregation => aggregation,
        }
    }

    pub fn window(&self) -> Window {
        Window::last(self.lookback_minutes, 5)
    }

    pub fn validate(&self) -> Result<()> {
        let aggregation = self.aggregation();
        let plain = matches!(
            aggregation,
            "avg" | "max" | "min" | "sum" | "count" | "last" | "good_ratio"
        );
        if !plain && !is_percentile(aggregation) {
            return Err(validation(&format!("Unknown aggregation {aggregation:?}.")));
        }
        if self.tags.len() > MAX_TAGS {
            return Err(validation("A metric rule can filter on at most 20 tags."));
        }
        let blank = |text: &String| text.trim().is_empty();
        if self
            .tags
            .iter()
            .any(|(key, value)| blank(key) || blank(value))
        {
            return Err(validation("Every tag filter needs a key and a value."));
        }
        if self.group_by.len() > MAX_GROUPS {
            return Err(validation("A metric rule can group by at most 5 tags."));
        }
        let mut keys = BTreeSet::new();
        for key in &self.group_by {
            if blank(key) {
                return Err(validation("Group by tag keys cannot be empty."));
            }
            if !keys.insert(key) {
                return Err(validation(&format!(
                    "The tag {key:?} is listed twice in group by."
                )));
            }
        }
        Ok(())
    }

    fn observe(&self, label: String, sample: Option<f64>) -> Observation {
        let breached = |value| self.operator.holds(value, self.threshold_value);
        Observation {
            label,
            sample,
            breached: sample.is_some_and(breached),
        }
    }

    /// `metric{key=value}`, or the metric's name when the rule watches it as a whole.
    fn label(&self, value: impl Fn(usize, &str) -> String) -> String {
        let name = &self.metric_name;
        if self.group_by.is_empty() {
            return name.clone();
        }
        let values = self.group_by.iter().enumerate();
        let values = values.map(|(position, key)| (key.as_str(), value(position, key)));
        format!("{name}{}", labels(values))
    }

    /// The value of a distribution, unless there is too little of it to tell.
    fn judge(&self, histogram: &Histogram) -> Option<f64> {
        let aggregation = self.aggregation();
        let exact = match aggregation {
            "count" | "sum" => true,
            "min" | "max" => self.min_count <= 0,
            _ => false,
        };
        let least = if self.min_count > 0 {
            self.min_count
        } else {
            MIN_COUNT
        };
        if !exact && histogram.effective() < least as f64 {
            return None;
        }
        if aggregation == "good_ratio" {
            let good = Some(self.good_threshold).filter(|good| *good > 0.);
            let good = good.or_else(|| client_metrics::good(&self.metric_name))?;
            // A percentage, because that is how the threshold is typed into the rule's form.
            return Some(100. * histogram.ratio(good));
        }
        Some(histogram.aggregate(aggregation, 0.))
    }
}

/// `{key=value, other=(empty)}`
pub fn labels<'a>(pairs: impl Iterator<Item = (&'a str, String)>) -> String {
    let pairs = pairs.map(|(key, value)| match value.as_str() {
        "" => format!("{key}=(empty)"),
        value => format!("{key}={value}"),
    });
    format!("{{{}}}", pairs.collect::<Vec<_>>().join(", "))
}

pub fn has_tags(dims: &Dims, tags: &BTreeMap<String, String>) -> bool {
    tags.iter()
        .all(|(key, value)| histogram::matches(dims, key, value))
}

pub fn evaluate(app: &App, rule: &Rule) -> Result<()> {
    let settings: Settings = rule.settings()?;
    let window = settings.window();
    let (series, truncated) = match distributions(app, rule, &settings, &window)? {
        Some(found) => found,
        None => points(app, rule, &settings, &window)?,
    };
    series::evaluate(app, rule, &settings, series, truncated)
}

/// The metric read as a distribution, unless it is one of points. The second value tells that there
/// are more series than were read.
fn distributions(
    app: &App,
    rule: &Rule,
    settings: &Settings,
    window: &Window,
) -> Result<Option<(Vec<Observation>, bool)>> {
    let aggregation = settings.aggregation();
    if aggregation == "last" {
        return Ok(None);
    }
    let whole = (window.to - window.from).num_seconds() + 60;
    let (series, truncated) = metric_histograms::groups(
        &*app.view(None)?,
        &rule.project,
        &settings.metric_name,
        (window.from - LAG, window.to - LAG),
        whole,
        MAX_SERIES,
        |dims| {
            let value = |_, key: &str| dims.get(key).cloned().unwrap_or_default();
            Ok(has_tags(dims, &settings.tags).then(|| settings.label(value)))
        },
    )?;
    // Without a single row it is a distribution nobody reported to, or a metric of points.
    if series.is_empty()
        && aggregation != "good_ratio"
        && !client_metrics::distribution(&settings.metric_name)
    {
        return Ok(None);
    }
    let series = series.into_iter().map(|(label, points)| {
        let mut all = Histogram::default();
        points
            .into_values()
            .for_each(|(histogram, _)| all.merge(histogram));
        settings.observe(label, settings.judge(&all))
    });
    Ok(Some((series.collect(), truncated)))
}

fn points(
    app: &App,
    rule: &Rule,
    settings: &Settings,
    window: &Window,
) -> Result<(Vec<Observation>, bool)> {
    let aggregation = settings.aggregation();
    let path = |key: &str| format!("$.{}", serde_json::Value::from(key));
    let tag = format!("coalesce({},'')", telemetry::json_value("tags"));
    // One column per tag of the rule, after a constant that keeps this a list when there is none.
    let mut group = "''".to_owned();
    let mut values = vec![];
    for key in &settings.group_by {
        group += &format!("||'{SEPARATOR}'||{tag}");
        values.push(path(key));
    }
    let mut rows =
        "metric_points WHERE project_id=? AND name=? AND recorded_at BETWEEN ? AND ?".to_owned();
    values.extend([
        rule.project.clone(),
        settings.metric_name.clone(),
        stamp(window.from),
        stamp(window.to),
    ]);
    for (key, value) in &settings.tags {
        rows += &format!(" AND {tag}=?");
        values.extend([path(key), value.clone()]);
    }
    let db = app.view(None)?;
    let read = |sql: &str| {
        db.prepare(sql)?
            .query_map(telemetry::params_from_iter(&values), |row| {
                Ok((row.get(0)?, row.get(1)?))
            })?
            .collect::<telemetry::Result<Vec<(String, Option<f64>)>>>()
    };
    let quantile = quantile(aggregation);
    let samples = match (aggregation, quantile) {
        #[cfg(not(any(feature = "duckdb", feature = "pgch")))]
        (_, Some(quantile)) => telemetry::quantiles::<String>(
            &db,
            &format!("SELECT {group} AS k,value AS v FROM {rows}"),
            &values,
            &[quantile],
        )?
        .into_iter()
        .take(MAX_SERIES)
        .map(|(key, quantiles)| (key, Some(quantiles[0])))
        .collect(),
        // SQLite takes the value from the row that holds the maximum.
        #[cfg(not(any(feature = "duckdb", feature = "pgch")))]
        ("last", _) => read(&format!(
            "SELECT k,value FROM (SELECT {group} AS k,value,max(recorded_at) FROM {rows}
            GROUP BY k ORDER BY k LIMIT {MAX_SERIES})"
        ))?,
        _ => {
            let sample = match aggregation {
                "count" => "CAST(count(*) AS DOUBLE)".into(),
                "sum" | "min" | "max" => format!("{aggregation}(value)"),
                "last" if cfg!(feature = "pgch") => "argMax(value,recorded_at)".into(),
                "last" => "arg_max(value,recorded_at)".into(),
                _ => quantile.map_or("avg(value)".into(), |q| telemetry::quantile("value", q)),
            };
            read(&format!(
                "SELECT {group} AS k,{sample} FROM {rows} GROUP BY k ORDER BY k LIMIT {MAX_SERIES}"
            ))?
        }
    };
    let truncated = samples.len() >= MAX_SERIES;
    let series = samples.into_iter().map(|(group, sample)| {
        let tags: Vec<_> = group.split(SEPARATOR).skip(1).collect();
        let value = |position: usize, _: &str| tags.get(position).copied().unwrap_or("").into();
        settings.observe(settings.label(value), sample)
    });
    Ok((series.collect(), truncated))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_series_is_named_by_its_tags() {
        let mut settings = Settings {
            metric_name: "cpu".into(),
            ..Settings::default()
        };
        let value = |position: usize, _: &str| ["a", ""][position].into();
        assert_eq!(settings.label(value), "cpu");
        settings.group_by = vec!["host".into(), "zone".into()];
        assert_eq!(settings.label(value), "cpu{host=a, zone=(empty)}");
    }

    #[test]
    fn a_rule_is_checked_before_it_is_saved() {
        let refused = |config| {
            let settings: Settings = json::object(&config).unwrap();
            settings.validate().unwrap_err().message().to_owned()
        };
        assert_eq!(
            refused(serde_json::json!({"aggregation": "p42"})),
            "Unknown aggregation \"p42\"."
        );
        assert_eq!(
            refused(serde_json::json!({"groupBy": ["a", "a"]})),
            "The tag \"a\" is listed twice in group by."
        );
        assert_eq!(
            refused(serde_json::json!({"tags": {"a": " "}})),
            "Every tag filter needs a key and a value."
        );
    }
}
