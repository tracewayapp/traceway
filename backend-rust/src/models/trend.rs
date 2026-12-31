//! Numbers over time.

use std::collections::BTreeMap;

use chrono::{DateTime, Utc};
use serde::Serialize;

/// A mean of values, some of which may stand for several.
#[derive(Clone, Copy, Default)]
pub struct Average {
    pub sum: f64,
    pub count: i64,
}

impl Average {
    pub fn of(value: f64) -> Self {
        Self {
            sum: value,
            count: 1,
        }
    }

    pub fn add(&mut self, value: f64, count: i64) {
        self.sum += value * count as f64;
        self.count += count;
    }

    pub fn get(&self) -> f64 {
        self.sum / self.count.max(1) as f64
    }
}

/// Averages by the second their interval starts at.
pub type Points = BTreeMap<i64, Average>;

#[derive(Serialize)]
pub struct Point {
    pub timestamp: Option<DateTime<Utc>>,
    pub value: f64,
}

pub fn trend(points: &Points) -> Vec<Point> {
    let points = points.iter().map(|(&at, average)| Point {
        timestamp: DateTime::from_timestamp(at, 0),
        value: average.get(),
    });
    points.collect()
}
