//! Describes the logs of a range: their labels, streams and fields, and how much there is of them.

use std::{
    collections::{BTreeMap, BTreeSet},
    ops::ControlFlow,
};

use serde::Serialize;

use super::{
    ast::LogQuery,
    extract,
    limits::{Budget, MAX_LINES},
    line::{Kind, Line, is_reserved},
    plan::Plan,
    read::Reader,
};
use crate::{
    error::{Result, err},
    models::logql::{Count, Field, Filter, Order, Scan},
    query::{Labels, units},
    repositories::telemetry::log_record_logql::MAX_GROUPS,
};

/// The labels come from a sample of the lines: the newest ones of each of a few slices of the range,
/// so that a label only seen early in it is still found.
const SLICES: i64 = 8;
const LINES_PER_SLICE: usize = 500;
/// How many lines to read for those of a slice.
const MAX_READS: usize = 50_000;

pub struct Metadata<'a> {
    pub reader: Reader<'a>,
    /// Queries without stages. A line belongs here when it fits any of them.
    pub selectors: Vec<LogQuery>,
    /// Both in nanoseconds.
    pub start: i64,
    pub end: i64,
}

#[derive(Serialize)]
pub struct Fields {
    fields: Vec<FoundField>,
    limit: usize,
}

#[derive(Serialize)]
struct FoundField {
    label: String,
    #[serde(rename = "type")]
    kind: &'static str,
    cardinality: usize,
}

#[derive(Default, Serialize)]
pub struct IndexStats {
    streams: usize,
    chunks: usize,
    bytes: usize,
    entries: usize,
}

impl Metadata<'_> {
    /// Shows the sample to `each`, with labels for the fields of the text too if `detect` is set.
    fn sample(&self, detect: bool, mut each: impl FnMut(Line)) -> Result<()> {
        let mut budget = Budget::new();
        let slice = (self.end - self.start) / SLICES;
        for selector in &self.selectors {
            let plan = Plan::new(selector);
            for i in 0..SLICES {
                let end = self.end - i * slice;
                let start = if i == SLICES - 1 {
                    self.start
                } else {
                    end - slice
                };
                if start >= end {
                    continue;
                }
                let scan = Scan {
                    filter: &plan.filter,
                    after: start - 1,
                    until: end - 1,
                    order: Order::NewestFirst,
                    limit: Some(if plan.exact {
                        LINES_PER_SLICE
                    } else {
                        MAX_READS
                    }),
                };
                let mut found = 0;
                self.reader.scan(&scan, |record| {
                    let mut line = record.into_line();
                    if line.fits(&selector.selector) {
                        if detect {
                            detect_fields(&mut line);
                        }
                        budget.take_labels(&line)?;
                        each(line);
                        found += 1;
                    }
                    Ok(if found < LINES_PER_SLICE {
                        ControlFlow::Continue(())
                    } else {
                        ControlFlow::Break(())
                    })
                })?;
            }
        }
        Ok(())
    }

    pub fn streams(&self) -> Result<BTreeSet<Labels>> {
        let mut streams = BTreeSet::new();
        self.sample(false, |line| {
            streams.insert(line.labels_of(Kind::Stream));
        })?;
        Ok(streams)
    }

    pub fn labels(&self) -> Result<BTreeSet<String>> {
        let mut names = BTreeSet::new();
        self.sample(false, |line| {
            let shown = |name: &str, kind| kind == Kind::Stream || name == "detected_level";
            names.extend(line.labels(shown).into_keys());
        })?;
        Ok(names)
    }

    pub fn values(&self, label: &str) -> Result<BTreeSet<String>> {
        let mut values = BTreeSet::new();
        self.sample(false, |mut line| {
            values.extend(line.labels.remove(label).map(|label| label.value))
        })?;
        Ok(values)
    }

    /// The labels that are not those of a stream, and the fields of JSON and logfmt lines.
    pub fn fields(&self) -> Result<Fields> {
        let mut fields = BTreeMap::<String, BTreeSet<String>>::new();
        self.sample(true, |line| {
            let found = line.labels(|name, kind| kind != Kind::Stream && !is_reserved(name));
            for (name, value) in found {
                fields.entry(name).or_default().insert(value);
            }
        })?;
        let fields: Vec<FoundField> = fields
            .into_iter()
            .map(|(label, values)| FoundField {
                label,
                kind: type_of(&values),
                cardinality: values.len(),
            })
            .collect();
        Ok(Fields {
            limit: fields.len(),
            fields,
        })
    }

    /// Estimates what a query with the selectors reads: the lines and bytes of each service. It is
    /// too much where SQL cannot tell what a matcher matches.
    pub fn stats(&self) -> Result<IndexStats> {
        let range = self.end - self.start;
        if range == 0 {
            return Ok(IndexStats::default());
        }
        let selectors = self.selectors.iter();
        let filter = Filter {
            any: selectors
                .map(|selector| Plan::new(selector).filter.conditions)
                .collect(),
            ..Filter::default()
        };
        let count = Count {
            filter: &filter,
            origin: self.start - 1,
            until: self.end - 1,
            width: range,
            by: &[Field::Service],
            limit: MAX_LINES + 1,
        };
        let groups = self.reader.count(&count)?.ok_or_else(|| {
            err(
                400,
                &format!(
                    "index stats exceed {MAX_GROUPS} services or their size budget; narrow the selector"
                ),
            )
        })?;
        let services: BTreeSet<&Vec<String>> = groups.iter().map(|group| &group.values).collect();
        let entries = groups.iter().map(|group| group.lines).sum();
        if entries > MAX_LINES {
            return Err(err(
                400,
                &format!(
                    "index stats exceed {MAX_LINES} log lines; narrow the selector or shorten the range"
                ),
            ));
        }
        Ok(IndexStats {
            streams: services.len(),
            chunks: services.len(),
            bytes: groups.iter().map(|group| group.bytes).sum(),
            entries,
        })
    }
}

fn detect_fields(line: &mut Line) {
    if line.body.trim_start().starts_with('{') {
        extract::json(line, &[]);
    } else if line.body.contains('=') {
        extract::logfmt(line, false, false, &[]);
    }
}

fn type_of(values: &BTreeSet<String>) -> &'static str {
    let all = |test: fn(&str) -> bool| values.iter().all(|value| test(value));
    let is_flag = |value: &str| {
        matches!(value, "1" | "0" | "t" | "T" | "f" | "F")
            || matches!(
                value,
                "true" | "True" | "TRUE" | "false" | "False" | "FALSE"
            )
    };
    if all(|value| value.parse::<i64>().is_ok()) {
        "int"
    } else if all(|value| units::number(value).is_some()) {
        "float"
    } else if all(is_flag) {
        "boolean"
    } else if all(|value| units::duration(value).is_some()) {
        "duration"
    } else {
        "string"
    }
}
