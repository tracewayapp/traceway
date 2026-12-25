//! Runs log queries.

use std::ops::ControlFlow;

use indexmap::IndexMap;
use serde::Serialize;

use super::{
    ast::LogQuery,
    limits::{Budget, Stats},
    line::{Kind, Line},
    pipeline::Pipeline,
    plan::Plan,
    read::Reader,
};
use crate::{
    error::Result,
    models::logql::{Order, Scan},
    query::Labels,
};

/// The first stretch of the range that is read. Each one after it is four times as long, so a recent
/// page of a long range reads little.
const FIRST_WINDOW: i64 = 300 * 1_000_000_000;

/// Which lines of a log query to return, with times in nanoseconds.
pub struct Request {
    pub start: i64,
    pub end: i64,
    pub limit: usize,
    pub oldest_first: bool,
    /// How far apart two lines must be.
    pub interval: i64,
}

/// The first lines of the range that pass the query, from its end unless the oldest come first.
pub fn run(
    reader: &Reader<'_>,
    query: &LogQuery,
    request: &Request,
    stats: &mut Stats,
) -> Result<Vec<Line>> {
    let plan = Plan::new(query);
    plan.check_text_search(request.end - request.start)?;
    let mut pipeline = Pipeline::new(&query.stages);
    let mut budget = Budget::new();
    let mut lines: Vec<Line> = vec![];
    let (mut start, mut end) = (request.start, request.end);
    let mut window = FIRST_WINDOW;
    while lines.len() < request.limit && start < end {
        let (from, to) = if request.oldest_first {
            (start, end.min(start.saturating_add(window)))
        } else {
            (start.max(end.saturating_sub(window)), end)
        };
        let scan = Scan {
            filter: &plan.filter,
            after: from - 1,
            until: to - 1,
            order: if request.oldest_first {
                Order::OldestFirst
            } else {
                Order::NewestFirst
            },
            limit: (plan.exact && request.interval == 0).then(|| request.limit - lines.len()),
        };
        reader.scan(&scan, |record| {
            stats.add(1, record.body.len())?;
            let last = lines.last();
            if last.is_some_and(|last| (record.at - last.at).abs() < request.interval) {
                return Ok(ControlFlow::Continue(()));
            }
            let mut line = record.into_line();
            if line.fits(&query.selector) && pipeline.run(&mut line)? {
                budget.take(&line)?;
                lines.push(line);
            }
            Ok(if lines.len() < request.limit {
                ControlFlow::Continue(())
            } else {
                ControlFlow::Break(())
            })
        })?;
        if request.oldest_first {
            start = to;
        } else {
            end = from;
        }
        window = window.saturating_mul(4);
    }
    Ok(lines)
}

/// Lines with the same labels.
#[derive(Serialize)]
pub struct Stream {
    stream: Labels,
    values: Vec<Entry>,
}

/// The time and the text of a line.
#[derive(Serialize)]
#[serde(untagged)]
enum Entry {
    Plain(String, String),
    Categorized(String, String, Categories),
}

/// The labels of a line that are not those of its stream.
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct Categories {
    #[serde(skip_serializing_if = "Labels::is_empty")]
    structured_metadata: Labels,
    #[serde(skip_serializing_if = "Labels::is_empty")]
    parsed: Labels,
}

/// Puts lines into streams: by all their labels, or by those of the stream alone with the others
/// beside each line.
pub fn streams(lines: Vec<Line>, categorize: bool) -> Vec<Stream> {
    let mut streams = IndexMap::<Labels, Vec<Entry>>::new();
    for line in lines {
        let at = line.at.to_string();
        let (labels, entry) = if categorize {
            let categories = Categories {
                structured_metadata: line.labels_of(Kind::Metadata),
                parsed: line.labels_of(Kind::Parsed),
            };
            let stream = line.labels_of(Kind::Stream);
            (stream, Entry::Categorized(at, line.body, categories))
        } else {
            (line.labels(|_, _| true), Entry::Plain(at, line.body))
        };
        streams.entry(labels).or_default().push(entry);
    }
    let streams = streams.into_iter();
    streams
        .map(|(stream, values)| Stream { stream, values })
        .collect()
}
