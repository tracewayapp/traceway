//! Service level objectives, and the counts they are judged by.

use std::{
    collections::BTreeMap,
    ops::{Add, AddAssign},
};

use chrono::{DateTime, Utc};
use serde::Serialize;
use serde_json::Value;

use super::sli::Sli;
use crate::{error::Result, time::date};

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Slo {
    pub id: i64,
    pub project_id: String,
    pub name: String,
    pub description: String,
    pub sli_kind: String,
    pub sli_config: Value,
    pub target_percent: f64,
    pub window_days: i64,
    pub bucket_minutes: i64,
    pub enabled: bool,
    pub status: String,
    pub current_sli: Option<f64>,
    pub budget_remaining: Option<f64>,
    pub burn_rate_1h: Option<f64>,
    pub burn_rate_6h: Option<f64>,
    pub computed_at: Option<String>,
    pub history_from: Option<String>,
    pub last_bucket_at: Option<String>,
    pub sli_since: Option<String>,
    pub revision: i64,
    pub created_by: Option<i64>,
    pub created_at: Option<String>,
    pub updated_at: Option<String>,
}

impl Slo {
    pub fn sli(&self) -> Result<Sli> {
        Sli::read(&self.sli_kind, &self.sli_config)
    }
}

/// What of an objective is edited.
pub struct Settings<'a> {
    pub name: &'a str,
    pub description: &'a str,
    pub sli_kind: &'static str,
    pub sli_config: String,
    pub target_percent: f64,
    pub window_days: i64,
    pub bucket_minutes: i64,
    pub enabled: bool,
}

/// An objective as the worker reads it.
pub struct Objective {
    pub slo: Slo,
    /// Slices before the newest ones that no pass has read yet.
    pub gap: Option<(i64, i64)>,
}

/// What the counted slices say about an objective.
pub struct Numbers {
    pub status: &'static str,
    pub sli: Option<f64>,
    pub budget_remaining: Option<f64>,
    pub burn_rate_1h: Option<f64>,
    pub burn_rate_6h: Option<f64>,
}

/// Which slices of an objective are counted.
pub struct Progress {
    /// How far back the history is complete.
    pub history: i64,
    pub to: i64,
    pub gap: Option<(i64, i64)>,
}

pub fn seconds(time: &Option<String>) -> Option<i64> {
    date(time.as_deref()?).ok().map(|time| time.timestamp())
}

#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub struct Count {
    pub good: i64,
    pub total: i64,
}

impl Count {
    pub fn one(good: bool) -> Self {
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
