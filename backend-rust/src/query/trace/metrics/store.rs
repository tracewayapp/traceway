//! What a metrics query has counted.

use std::collections::{BTreeMap, HashMap};

use super::series::{Label, series_key};
use crate::{
    error::{Result, validation},
    query::trace::{ast::Function, operators::mean},
};

const MAX_SERIES: usize = 10_000;
const MAX_POINTS: usize = 1_000_000;
const MAX_LABEL_BYTES: usize = 32 << 20;

/// The spans of one step in one group.
#[derive(Debug, Default)]
pub struct Cell {
    pub count: i64,
    /// The least, the most, the sum or the mean of what was measured.
    pub value: f64,
    /// All that was measured, for quantiles.
    pub values: Vec<f64>,
}

impl Cell {
    pub fn add(&mut self, function: &Function, measure: f64) {
        self.count += 1;
        let first = self.count == 1;
        match function {
            Function::Minimum(_) if first || measure < self.value => self.value = measure,
            Function::Maximum(_) if first || measure > self.value => self.value = measure,
            Function::Sum(_) => self.value += measure,
            Function::Average(_) if first => self.value = measure,
            Function::Average(_) => self.value = mean(self.value, measure, self.count),
            Function::Quantiles(..) => self.values.push(measure),
            _ => {}
        }
    }
}

/// The spans with the same labels.
#[derive(Debug)]
pub struct Group {
    pub labels: Vec<Label>,
    /// By the number of the step.
    pub cells: HashMap<usize, Cell>,
}

#[derive(Debug)]
pub struct Store {
    pub groups: BTreeMap<String, Group>,
    /// The samples of a series.
    steps: usize,
    /// The series each group becomes.
    lines: usize,
    label_bytes: usize,
    pub max_series: usize,
    pub max_points: usize,
}

impl Store {
    pub fn new(steps: usize, lines: usize) -> Self {
        Self {
            groups: BTreeMap::new(),
            steps,
            lines,
            label_bytes: 0,
            max_series: MAX_SERIES,
            max_points: MAX_POINTS,
        }
    }

    pub fn cell(&mut self, labels: Vec<Label>, step: usize) -> Result<&mut Cell> {
        let key = series_key(&labels);
        if !self.groups.contains_key(&key) {
            self.check_room(&key)?;
        }
        let group = self.groups.entry(key).or_insert_with(|| Group {
            labels,
            cells: HashMap::new(),
        });
        Ok(group.cells.entry(step).or_default())
    }

    fn check_room(&mut self, key: &str) -> Result<()> {
        let series = (self.groups.len() + 1) * self.lines;
        if series > self.max_series {
            return Err(validation(&format!(
                "the query produced more than {} series; group by fewer attributes",
                self.max_series
            )));
        }
        if series * self.steps > self.max_points {
            return Err(validation(&format!(
                "the query exceeds {} total points; increase the step or group by fewer attributes",
                self.max_points
            )));
        }
        self.label_bytes += key.len() * self.lines;
        if self.label_bytes > MAX_LABEL_BYTES {
            return Err(validation(&format!(
                "the labels of the series exceed {MAX_LABEL_BYTES} bytes; group by fewer attributes"
            )));
        }
        Ok(())
    }
}
