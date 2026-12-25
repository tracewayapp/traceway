//! The stored metrics as the series a query selects.

mod histograms;
mod names;
mod points;

use std::{
    cell::{Cell, RefCell},
    collections::{BTreeSet, HashMap},
    rc::Rc,
};

use promql_parser::label::{MatchOp, Matcher};

pub use names::{Names, escape_metric};

use names::matches_metric;

use crate::{
    db::telemetry::{Connection, params},
    error::{Error, Result, validation},
    models::histogram::Histogram,
    query::{Labels, Registry, timestamp},
    repositories::telemetry::metric_histograms,
    time::date,
};

const MAX_METRICS: usize = 200;
const MAX_SERIES: usize = 10_000;
const MAX_SAMPLES: usize = 5_000_000;
pub const MAX_METADATA_SERIES: usize = 100_000;

/// Which value of a rollup bucket is the sample.
#[derive(Clone, Copy, PartialEq, Eq, Hash)]
pub enum Pick {
    Average,
    Minimum,
    Maximum,
}

impl Pick {
    pub fn of_function(name: &str) -> Self {
        match name {
            "min_over_time" => Self::Minimum,
            "max_over_time" => Self::Maximum,
            _ => Self::Average,
        }
    }
}

/// What a store is read for.
pub struct Reading {
    /// In milliseconds, like `to` and `step`.
    pub from: i64,
    pub to: i64,
    /// How wide the rollup buckets are, or 0 for the samples as they were sent.
    pub step: i64,
    pub names: Names,
    /// Whether to read which series there are, without samples.
    pub series_only: bool,
}

/// The histograms of one series, with times in milliseconds.
type HistogramSeries = (Labels, Vec<(i64, Histogram)>);

#[derive(Default)]
pub struct Selected {
    pub series: Vec<(Labels, Vec<(i64, f64)>)>,
    pub histograms: Vec<HistogramSeries>,
    pub warnings: Vec<String>,
}

/// Reads the series of one selector at a time and keeps them for the next time it is evaluated.
pub struct Store<'a> {
    db: &'a Connection,
    project: &'a str,
    reading: Reading,
    counters: BTreeSet<&'a str>,
    /// The metrics with samples and with distributions.
    points: Vec<String>,
    histograms: Vec<String>,
    /// How many samples may still be read.
    left: Cell<usize>,
    warnings: RefCell<BTreeSet<String>>,
    read: RefCell<HashMap<(String, Pick), Rc<Selected>>>,
}

impl<'a> Store<'a> {
    pub fn new(
        db: &'a Connection,
        project: &'a str,
        registry: &'a Registry,
        reading: Reading,
    ) -> Result<Self> {
        const DAY: i64 = 86_400_000;
        let Reading { from, to, step, .. } = reading;
        let points_from = if reading.series_only {
            from
        } else {
            from - step
        };
        let (points_table, points_from) = if cfg!(feature = "pgch") {
            ("metric_points_1d", points_from - DAY)
        } else {
            ("metric_points", points_from)
        };
        // Distributions are stored by the minute they start in.
        let before = date(&timestamp(from - 60_000)?)?;
        let (histograms_table, histograms_from) = metric_histograms::discovery(before);
        let names = |table, from| metric_names(db, table, project, (from, to));
        let counters = registry.iter().filter(|(_, (kind, _))| kind == "counter");
        Ok(Self {
            db,
            project,
            points: names(points_table, points_from)?,
            histograms: names(histograms_table, histograms_from.timestamp_millis())?,
            reading,
            counters: counters.map(|(name, _)| name.as_str()).collect(),
            left: Cell::new(MAX_SAMPLES),
            warnings: RefCell::default(),
            read: RefCell::default(),
        })
    }

    pub fn into_warnings(self) -> BTreeSet<String> {
        self.warnings.into_inner()
    }

    pub fn select(&self, matchers: &[Matcher], pick: Pick) -> Result<Rc<Selected>> {
        let key = (selector_text(matchers), pick);
        if let Some(selected) = self.read.borrow().get(&key) {
            return Ok(selected.clone());
        }
        let selected = self.read(matchers, pick).map_err(|e| match e.status() {
            422 if !self.reading.series_only => {
                validation(&format!("expanding series: {}", e.message()))
            }
            _ => e,
        });
        let selected = Rc::new(selected?);
        self.read.borrow_mut().insert(key, selected.clone());
        Ok(selected)
    }

    fn read(&self, matchers: &[Matcher], pick: Pick) -> Result<Selected> {
        let (by_name, by_label): (Vec<_>, Vec<_>) = matchers
            .iter()
            .cloned()
            .partition(|matcher| matcher.name == "__name__");
        let (points, histograms) = self.metrics(&by_name);
        let found = points.len() + histograms.len();
        if !self.reading.series_only && found > MAX_METRICS {
            return Err(validation(&format!(
                "the selector {} matches {found} metrics; select at most {MAX_METRICS} by naming the metric",
                selector_text(matchers)
            )));
        }
        if self.reading.series_only {
            return self.series(&points, &histograms, &by_label);
        }
        let mut selected = Selected::default();
        if !points.is_empty() {
            selected.series = self.points(&points, &by_label, pick)?;
        }
        for metric in histograms {
            selected
                .histograms
                .extend(self.histograms(metric, &by_label)?);
        }
        if selected.series.len() + selected.histograms.len() > MAX_SERIES {
            return Err(validation(&format!(
                "the selector {} matches more than {MAX_SERIES} series; add label matchers",
                selector_text(matchers)
            )));
        }
        Ok(selected)
    }

    /// The metrics with samples and those with distributions that all matchers mean.
    fn metrics(&self, matchers: &[Matcher]) -> (Vec<&str>, Vec<&str>) {
        let stored = |name: &String| self.points.contains(name) || self.histograms.contains(name);
        // A name stored exactly as it is written is the only one it selects.
        let mut exact = matchers
            .iter()
            .filter(|matcher| matcher.op == MatchOp::Equal);
        let exact = exact.rfind(|matcher| stored(&matcher.value));
        let meant = |name: &str| {
            exact.is_none_or(|matcher| matcher.value == name)
                && matchers.iter().all(|matcher| matches_metric(matcher, name))
        };
        let histograms = self.histograms.iter().map(String::as_str);
        let points = self
            .points
            .iter()
            .filter(|name| !self.histograms.contains(name));
        (
            points
                .map(String::as_str)
                .filter(|name| meant(name))
                .collect(),
            histograms.filter(|name| meant(name)).collect(),
        )
    }

    /// Which series there are.
    fn series(
        &self,
        points: &[&str],
        histograms: &[&str],
        matchers: &[Matcher],
    ) -> Result<Selected> {
        let mut selected = Selected::default();
        let mut cut = false;
        if !points.is_empty() {
            let (series, truncated) = self.point_series(points, matchers)?;
            selected.series = series.into_iter().map(|labels| (labels, vec![])).collect();
            cut = truncated;
        }
        if !histograms.is_empty() {
            let series = self.histogram_series(histograms, matchers)?;
            selected.histograms = series.into_iter().map(|labels| (labels, vec![])).collect();
        }
        if selected.series.len() + selected.histograms.len() > MAX_METADATA_SERIES {
            let histograms = selected.histograms.drain(..);
            selected
                .series
                .extend(histograms.map(|(labels, _)| (labels, vec![])));
            selected.series.sort_by(|a, b| a.0.cmp(&b.0));
            selected.series.truncate(MAX_METADATA_SERIES);
            selected.warnings.push(format!("PromQL warning: more than {MAX_METADATA_SERIES} series match; the answer covers the first {MAX_METADATA_SERIES}"));
        } else if cut {
            selected.warnings.push(format!("PromQL warning: the lookup stopped after {MAX_METADATA_SERIES} series, before every label matcher was applied; matching series past them may be missing"));
        }
        Ok(selected)
    }

    fn spend(&self, samples: usize) -> Result<()> {
        let left = self.left.get().checked_sub(samples);
        self.left.set(left.ok_or_else(too_many_samples)?);
        Ok(())
    }
}

fn metric_names(
    db: &Connection,
    table: &str,
    project: &str,
    (from, to): (i64, i64),
) -> Result<Vec<String>> {
    let mut statement = db.prepare(&format!(
        "SELECT DISTINCT name FROM {table} WHERE project_id=? AND recorded_at BETWEEN ? AND ?"
    ))?;
    let mut rows = statement.query(params![project, timestamp(from)?, timestamp(to)?])?;
    let mut names = vec![];
    while let Some(row) = rows.next()? {
        names.push(row.get(0)?);
    }
    Ok(names)
}

fn fits(matchers: &[Matcher], labels: &Labels) -> bool {
    let value = |name| labels.get(name).map_or("", String::as_str);
    matchers
        .iter()
        .all(|matcher| matcher.is_match(value(&matcher.name)))
}

fn selector_text(matchers: &[Matcher]) -> String {
    let matchers: Vec<_> = matchers.iter().map(Matcher::to_string).collect();
    format!("{{{}}}", matchers.join(", "))
}

fn too_many_samples() -> Error {
    validation(&format!(
        "the query reads more than {MAX_SAMPLES} samples; shorten the range, raise the step or add label matchers"
    ))
}

/// The placeholders of a list of values.
fn marks(values: &[&str]) -> String {
    vec!["?"; values.len()].join(",")
}
