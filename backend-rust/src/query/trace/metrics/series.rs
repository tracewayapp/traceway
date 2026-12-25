//! The series a metrics query answers with.

use std::collections::{HashMap, HashSet};

use chrono::{DateTime, Utc};

use super::{BUCKET, QUANTILE};
use crate::query::trace::{ast::Rank, value::Value};

#[derive(Clone, PartialEq, Debug)]
pub struct Label {
    pub key: String,
    pub value: Value,
}

#[derive(Clone, Copy, PartialEq, Debug)]
pub struct Sample {
    pub time: DateTime<Utc>,
    pub value: f64,
}

#[derive(Debug)]
pub struct Series {
    labels: Vec<Label>,
    pub samples: Vec<Sample>,
}

/// A text no other labels have.
pub fn series_key(labels: &[Label]) -> String {
    let pair = |label: &Label| format!("{:?}={:?},", label.key, label.value.key());
    labels.iter().map(pair).collect()
}

impl Series {
    pub fn new(labels: Vec<Label>, samples: Vec<Sample>) -> Self {
        Self { labels, samples }
    }

    /// The labels as text for a chart. Values that differ only in their type stay apart: all but
    /// ordinary strings begin with a `#`, and a string that does gets another one.
    pub fn labels(&self) -> impl Iterator<Item = (String, String)> {
        self.labels.iter().map(|label| {
            let is_number = [QUANTILE, BUCKET].contains(&label.key.as_str());
            let text = label.value.text();
            let text = match &label.value {
                _ if is_number => text,
                // A shared dashboard leaves out empty labels.
                Value::Text(value) if value.is_empty() => "#empty".into(),
                Value::Text(value) if value.starts_with('#') => format!("#{text}"),
                Value::Nil => "#nil".into(),
                Value::Array(_) => format!("#array:{}", label.value.key()),
                Value::Integer(_) => format!("#int:{text}"),
                Value::Float(_) => format!("#float:{text}"),
                Value::Boolean(_) => format!("#bool:{text}"),
                _ => text,
            };
            (label.key.clone(), text)
        })
    }
}

/// Keeps, at each time, the samples of the series with the highest or the lowest values.
pub fn ranked(rank: &Rank, mut series: Vec<Series>) -> Vec<Series> {
    let mut by_time: HashMap<DateTime<Utc>, Vec<(f64, usize)>> = HashMap::new();
    for (i, series) in series.iter().enumerate() {
        for sample in &series.samples {
            by_time
                .entry(sample.time)
                .or_default()
                .push((sample.value, i));
        }
    }
    let mut kept = HashSet::new();
    for (time, mut values) in by_time {
        values.sort_by(|(a, _), (b, _)| {
            let order = a.total_cmp(b);
            if rank.highest { order.reverse() } else { order }
        });
        let best = values.into_iter().take(rank.count);
        kept.extend(best.map(|(_, i)| (time, i)));
    }
    for (i, series) in series.iter_mut().enumerate() {
        series
            .samples
            .retain(|sample| kept.contains(&(sample.time, i)));
    }
    series.retain(|series| !series.samples.is_empty());
    series
}
