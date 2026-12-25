//! Rules that compare a client metric of the newest release with the release before it.

use std::{
    cmp::Ordering,
    collections::{BTreeMap, BTreeSet},
};

use chrono::TimeDelta;
use rusqlite::{OptionalExtension, params};
use serde::{Deserialize, Serialize};

use super::{
    Rule, Window, critical_if,
    metric::{LAG, MAX_SERIES, SEPARATOR, has_tags, is_percentile, labels, quantile},
};
use crate::{
    app::App,
    error::{Result, internal, validation},
    json,
    models::histogram::{Dims, Histogram},
    notifications::message::{Alert, window},
    repositories::telemetry::metric_histograms,
    sdk,
    time::now,
};

const VERSION: &str = "service.version";
/// What a rollout usually differs in from the release before it, whatever its code does.
const MIX: [&str; 2] = ["device.form_factor", "os.name"];
const MAX_GROUPS: usize = 2;
/// How far back a release is looked for.
const HISTORY: TimeDelta = TimeDelta::days(7);
const HOUR: i64 = 3600;
const MAX_ALERTS: usize = 50;
const MAX_REMEMBERED: usize = 1000;

#[derive(Default, Deserialize)]
#[serde(default, rename_all = "camelCase")]
pub struct Settings {
    metric_name: String,
    aggregation: String,
    threshold_percent: f64,
    lookback_minutes: i64,
    min_count: i64,
    #[serde(deserialize_with = "json::or_default")]
    tags: BTreeMap<String, String>,
    #[serde(deserialize_with = "json::or_default")]
    group_by: Vec<String>,
}

impl Settings {
    pub fn validate(&self) -> Result<()> {
        if self.metric_name.trim().is_empty() {
            return Err(validation("Choose the metric to compare between releases."));
        }
        let aggregation = self.aggregation.as_str();
        if !is_percentile(aggregation) && !matches!(aggregation, "" | "avg") {
            return Err(validation(
                "A release comparison uses a percentile or the average.",
            ));
        }
        if !(0.0..=1000.).contains(&self.threshold_percent) {
            return Err(validation(
                "The allowed regression must be between 0 and 1000 percent.",
            ));
        }
        if self.group_by.len() > MAX_GROUPS {
            return Err(validation(
                "A release comparison can be split by at most 2 dimensions.",
            ));
        }
        let useless = |key: &String| key.trim().is_empty() || key == VERSION;
        if self.group_by.iter().any(useless) {
            return Err(validation(
                "Split a release comparison by a dimension other than the release.",
            ));
        }
        Ok(())
    }

    fn comparison(&self) -> Comparison<'_> {
        Comparison {
            aggregation: match self.aggregation.as_str() {
                "" => "p75",
                aggregation => aggregation,
            },
            least: if self.min_count > 0 {
                self.min_count as f64
            } else {
                100.
            },
            allowed: if self.threshold_percent > 0. {
                self.threshold_percent
            } else {
                20.
            },
        }
    }
}

struct Comparison<'a> {
    aggregation: &'a str,
    /// The observations each release needs.
    least: f64,
    /// By how many percent the new release may be worse.
    allowed: f64,
}

#[derive(Clone, Copy)]
struct Regression {
    current: f64,
    baseline: f64,
}

impl Regression {
    fn percent(self) -> f64 {
        100. * (self.current - self.baseline) / self.baseline
    }
}

impl Comparison<'_> {
    fn enough(&self, histogram: &Histogram) -> bool {
        histogram.effective() >= self.least
    }

    /// Worse by more than the rule allows and, for a percentile, by more than chance explains.
    fn regression(&self, new: &Histogram, old: &Histogram) -> Option<Regression> {
        if !self.enough(new) || !self.enough(old) {
            return None;
        }
        let value = |histogram: &Histogram| histogram.aggregate(self.aggregation, 0.);
        let (current, baseline) = (value(new), value(old));
        if baseline <= 0. || current <= baseline * (1. + self.allowed / 100.) {
            return None;
        }
        if let Some(quantile) = quantile(self.aggregation)
            && new.interval(quantile).0 <= old.interval(quantile).1
        {
            return None;
        }
        Some(Regression { current, baseline })
    }
}

struct Release {
    version: String,
    first_seen: i64,
    /// What it reported lately, by segment: the rule's groups, or the mix of devices.
    recent: BTreeMap<String, Histogram>,
}

impl Release {
    fn total(&self) -> Histogram {
        merged(self.recent.values())
    }

    /// Releases are dated by the hour, so two of the same hour are told apart by their versions.
    fn by_age(&self, other: &Self) -> Ordering {
        let versions = || sdk::compare_versions(&self.version, &other.version);
        self.first_seen
            .cmp(&other.first_seen)
            .then_with(|| versions().unwrap_or(Ordering::Equal))
            .then_with(|| other.version.cmp(&self.version))
    }

    /// Its recent observations next to those of an older release, and whether the older ones were
    /// weighted. Each segment of the old release then weighs what it weighs in the new one, so a
    /// rollout that reached phones first is compared with the old release on phones. Segments that
    /// cover less than half of the new release say little about it, and both are taken as they are.
    fn beside(&self, old: &Self) -> (Histogram, Histogram, bool) {
        let (mut new, mut weighted) = (Histogram::default(), Histogram::default());
        for (segment, recent) in &self.recent {
            if let Some(before) = old.recent.get(segment) {
                let mut before = before.clone();
                before.scale(recent.count / before.count);
                new.merge(recent.clone());
                weighted.merge(before);
            }
        }
        let total = self.total();
        if new.count >= total.count * 0.5 && self.recent.len() > 1 {
            return (new, weighted, true);
        }
        let shared = old.recent.iter();
        let shared = shared.filter(|(segment, _)| self.recent.contains_key(*segment));
        (total, merged(shared.map(|(_, before)| before)), false)
    }
}

fn merged<'a>(histograms: impl Iterator<Item = &'a Histogram>) -> Histogram {
    histograms.fold(Histogram::default(), |mut all, histogram| {
        all.merge(histogram.clone());
        all
    })
}

fn releases(app: &App, rule: &Rule, settings: &Settings, window: &Window) -> Result<Vec<Release>> {
    let to = window.to - LAG;
    let mix = MIX.map(str::to_owned);
    let keys = match settings.group_by.as_slice() {
        [] => &mix[..],
        keys => keys,
    };
    let (series, _) = metric_histograms::groups(
        &*app.view(None)?,
        &rule.project,
        &settings.metric_name,
        (to - HISTORY, to),
        HOUR,
        MAX_SERIES,
        |dims: &Dims| {
            let value = |key: &str| dims.get(key).cloned().unwrap_or_default();
            let segment = || keys.iter().map(|key| value(key)).collect::<Vec<_>>();
            Ok(has_tags(dims, &settings.tags).then(|| (value(VERSION), segment().join(SEPARATOR))))
        },
    )?;
    let recent = (window.from - LAG).timestamp().div_euclid(HOUR) * HOUR;
    let mut releases = BTreeMap::<String, Release>::new();
    for ((version, segment), points) in series {
        // Past a number of versions the rest is stored as `other`.
        if matches!(version.as_str(), "" | "other") {
            continue;
        }
        let Some((&first_seen, _)) = points.first_key_value() else {
            continue;
        };
        let release = releases.entry(version.clone()).or_insert(Release {
            version,
            first_seen,
            recent: BTreeMap::new(),
        });
        release.first_seen = release.first_seen.min(first_seen);
        for (_, (histogram, _)) in points.into_iter().filter(|(at, _)| *at >= recent) {
            let known = release.recent.entry(segment.clone()).or_default();
            known.merge(histogram);
        }
    }
    Ok(releases.into_values().collect())
}

pub fn evaluate(app: &App, rule: &Rule) -> Result<()> {
    let settings: Settings = rule.settings()?;
    let window = Window::last(settings.lookback_minutes, 180);
    let comparison = settings.comparison();
    let releases = releases(app, rule, &settings, &window)?;
    let enough = |release: &&Release| comparison.enough(&release.total());
    let newest = releases.iter().max_by(|a, b| a.by_age(b));
    let Some(new) = newest.filter(enough) else {
        return Ok(());
    };
    let older = releases.iter().filter(|old| old.version != new.version);
    let busiest = older.filter(enough).max_by(|a, b| {
        let busier = a.total().count.total_cmp(&b.total().count);
        busier.then_with(|| a.by_age(b))
    });
    let Some(old) = busiest else {
        return Ok(());
    };
    let mut weighted = false;
    let mut found = vec![];
    if settings.group_by.is_empty() {
        let (current, before, mixed) = new.beside(old);
        weighted = mixed;
        let regression = comparison.regression(&current, &before);
        found.extend(regression.map(|regression| (String::new(), regression)));
    } else {
        for (segment, current) in &new.recent {
            let before = old.recent.get(segment);
            let regression = before.and_then(|before| comparison.regression(current, before));
            found.extend(regression.map(|regression| (segment.clone(), regression)));
        }
    }
    let mut found = unreported(app, rule.id, &new.version, found)?;
    found.sort_by(|a, b| b.1.percent().total_cmp(&a.1.percent()));
    for (segment, regression) in found.into_iter().take(MAX_ALERTS) {
        let segment = if settings.group_by.is_empty() {
            String::new()
        } else {
            let keys = settings.group_by.iter().map(String::as_str);
            labels(keys.zip(segment.split(SEPARATOR).map(str::to_owned)))
        };
        let pair = (new.version.as_str(), old.version.as_str());
        report(
            app, rule, &settings, &window, pair, &segment, regression, weighted,
        )?;
    }
    Ok(())
}

#[allow(clippy::too_many_arguments)]
fn report(
    app: &App,
    rule: &Rule,
    settings: &Settings,
    period: &Window,
    (new, old): (&str, &str),
    segment: &str,
    regression: Regression,
    weighted: bool,
) -> Result<()> {
    let Comparison {
        aggregation,
        allowed,
        ..
    } = settings.comparison();
    let name = &settings.metric_name;
    let Regression { current, baseline } = regression;
    let change = regression.percent();
    let (place, scope) = match segment {
        "" => (String::new(), new.to_owned()),
        segment => (format!(" for {segment}"), format!("{new} {segment}")),
    };
    let mut headline = format!(
        "Release {new} has a {name} {aggregation} of {current:.2}{place}, {change:.0}% worse than release {old} ({baseline:.2}) over the last {}.",
        window(period.minutes)
    );
    if weighted {
        headline +=
            " The older release is weighted to the same mix of devices and operating systems.";
    }
    let alert = Alert {
        headline,
        scope_label: "Release".into(),
        scope,
        observed: format!("{aggregation} {current:.2}"),
        threshold: format!("at most {allowed:.0}% above {baseline:.2} (release {old})"),
        window_mins: period.minutes,
        ..Alert::default()
    };
    let subject = format!("Release {new} regressed {name}{place} by {change:.0}%");
    let token = format!("{name}:release:{new}:{segment}");
    let severity = critical_if(change > 2. * allowed);
    let page = "/dashboards?preset=24h";
    rule.fire(app, rule.alert(severity, subject, page, &token, alert))
}

/// Which segments of a release a rule has reported.
#[derive(Default, Serialize, Deserialize)]
#[serde(default)]
struct Reported {
    release: String,
    segments: BTreeSet<String>,
}

/// Leaves out what was reported before and records the rest as reported. The next look compares the
/// same two releases, so this record is what makes a rule notify once per release and segment, also
/// after a restart, and of several servers only the one whose write applies.
fn unreported(
    app: &App,
    rule: i64,
    release: &str,
    mut found: Vec<(String, Regression)>,
) -> Result<Vec<(String, Regression)>> {
    if found.is_empty() {
        return Ok(found);
    }
    let mut db = app.db()?;
    let tx = db.transaction()?;
    let before: String = tx
        .query_row(
            "SELECT detail FROM notification_rule_states WHERE rule_id=?",
            [rule],
            |row| row.get(0),
        )
        .optional()?
        .unwrap_or_default();
    let mut reported: Reported = serde_json::from_str(&before).unwrap_or_default();
    if reported.release != release {
        reported = Reported {
            release: release.into(),
            ..Reported::default()
        };
    }
    found.retain(|(segment, _)| !reported.segments.contains(segment));
    if found.is_empty() {
        return Ok(found);
    }
    let segments = found.iter().map(|(segment, _)| segment.clone());
    reported.segments.extend(segments);
    while reported.segments.len() > MAX_REMEMBERED {
        reported.segments.pop_last();
    }
    let detail = serde_json::to_string(&reported).map_err(internal)?;
    let mut written = tx.execute(
        "UPDATE notification_rule_states SET detail=?,updated_at=? WHERE rule_id=? AND detail=?",
        params![detail, now(), rule, before],
    )?;
    if written == 0 && before.is_empty() {
        written = tx.execute(
            "INSERT INTO notification_rule_states(rule_id,firing,updated_at,detail)
            VALUES(?,false,?,?) ON CONFLICT(rule_id) DO NOTHING",
            params![rule, now(), detail],
        )?;
    }
    tx.commit()?;
    if written == 0 {
        found.clear();
    }
    Ok(found)
}
