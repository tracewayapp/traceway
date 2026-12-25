//! The spans under an endpoint request, a task run or an AI call, within what one page may cost.

use std::collections::{HashMap, HashSet};

use chrono::{DateTime, TimeDelta, Utc};
use serde_json::value::RawValue;

pub use super::store::span_graph::{Clock, SETTINGS, clock};
use super::{
    spans::{self, Lookup, PREVIEW, START, winning},
    store::span_graph::{BYTES, ENCODED},
};
use crate::{
    db::telemetry::{self, over_limit, params_from_iter},
    error::{Result, internal},
    models::span::{Graph, Reason, Span, Status},
    monitoring,
    scope::abandoned,
};

pub const MAX_ROWS: usize = 20_000;
/// Reads one row more than `MAX_ROWS`, to tell a full page from a cut one.
pub const LIMIT: usize = MAX_ROWS + 1;
/// How many bytes of attributes one span may have, and all spans of an answer together.
const PER_SPAN: usize = 256 << 10;
pub const BUDGET: usize = 32 << 20;
const SPANS_PER_READ: usize = 4000;
/// How many graphs of one answer may be read a second time from their first span on.
const ANCHORED_READS: usize = 8;

/// `over_limit`, reported to self-monitoring unless the reader left.
pub fn limited(error: &telemetry::Error) -> bool {
    let limited = over_limit(error);
    if limited && !abandoned() {
        monitoring::capture_error("otel span graph read hit a limit", error.to_string());
    }
    limited
}

/// Reads the graphs of one answer, which share a budget.
pub struct Graphs<'a> {
    db: &'a telemetry::Connection,
    /// The bytes of attributes the answer still has room for.
    remaining: usize,
    anchored_reads: usize,
    _clock: Clock,
}

impl<'a> Graphs<'a> {
    pub fn new(db: &'a telemetry::Connection) -> Self {
        Self {
            db,
            remaining: BUDGET,
            anchored_reads: ANCHORED_READS,
            _clock: clock(db),
        }
    }

    /// Every span under `root`, which started at `at`.
    pub fn read(
        &mut self,
        project: &str,
        trace: &str,
        root: &str,
        at: DateTime<Utc>,
    ) -> Result<Graph> {
        let lookup = Lookup::around(project, trace, at, TimeDelta::hours(24))?;
        let (mut spans, truncated) = match self.subtree(&lookup, root, None) {
            Err(error) if limited(&error) => {
                return Ok(Graph {
                    status: Status::unavailable(),
                    spans: vec![],
                });
            }
            read => read?,
        };
        let mut status = Status::of(vec![]);
        if truncated {
            status = Status::of(vec![Reason::RowLimit]);
            if self.anchored_reads > 0 {
                self.anchored_reads -= 1;
                match self.subtree(&lookup, root, Some(at)) {
                    Err(error) if limited(&error) => {}
                    read => {
                        let (anchored, _) = read?;
                        if anchored.len() > spans.len() {
                            spans = anchored;
                        }
                    }
                }
            }
        }
        for spans in spans.chunks_mut(SPANS_PER_READ) {
            self.describe(&lookup, spans, &mut status)?;
        }
        Ok(Graph { status, spans })
    }

    /// Adds the attributes of `spans`, as far as the budget goes.
    fn describe(&mut self, lookup: &Lookup, spans: &mut [Span], status: &mut Status) -> Result<()> {
        let mut found = HashMap::new();
        if self.remaining > 0 {
            let ids = spans.iter().map(|span| span.span_id.as_str());
            match attributes(self.db, lookup, ids, self.remaining) {
                Err(error) if limited(&error) => {
                    for span in spans {
                        status.omit(span, Reason::AttributesUnavailable);
                    }
                    return Ok(());
                }
                read => found = read?,
            }
        }
        for span in spans {
            match found.remove(&span.span_id) {
                None if self.remaining == 0 => status.omit(span, Reason::AttributeBudget),
                None => {}
                Some(Attributes { json: None, bytes }) => {
                    let too_large = bytes > PER_SPAN;
                    let reason = if too_large {
                        Reason::AttributeSize
                    } else {
                        Reason::AttributeBudget
                    };
                    status.omit(span, reason);
                }
                Some(Attributes {
                    json: Some(json),
                    bytes,
                }) => {
                    self.remaining = self.remaining.saturating_sub(bytes);
                    if !matches!(json.as_str(), "{}" | "null") {
                        span.attributes = Some(RawValue::from_string(json).map_err(internal)?);
                    }
                }
            }
        }
        Ok(())
    }

    /// The spans under `root`, and whether the trace has more spans than were read.
    fn subtree(
        &self,
        lookup: &Lookup,
        root: &str,
        from: Option<DateTime<Utc>>,
    ) -> telemetry::Result<(Vec<Span>, bool)> {
        let mut scope = winning(Lookup::TEST);
        if let Some(from) = from {
            let nanos = from.timestamp_nanos_opt().unwrap_or_default().max(0);
            scope += &format!(" AND {START}>={nanos}");
        }
        let mut spans = self
            .db
            .prepare(&format!(
                "SELECT {} FROM {scope} ORDER BY {START},span_id LIMIT {LIMIT}{SETTINGS}",
                spans::COLUMNS
            ))?
            .query_map(params_from_iter(lookup.args()), spans::read)?
            .collect::<telemetry::Result<Vec<_>>>()?;
        let truncated = spans.len() > MAX_ROWS;
        spans.truncate(MAX_ROWS);
        let mut below = under(&spans, root).into_iter();
        spans.retain(|_| below.next().unwrap_or_default());
        Ok((spans, truncated))
    }
}

/// The spans of a trace, failed ones first, then those at the edges of services and the longest.
pub fn most_important(
    db: &telemetry::Connection,
    projects: &[&str],
    lookup: &Lookup,
) -> telemetry::Result<Vec<Span>> {
    let marks = vec!["?"; projects.len()].join(",");
    let scope = winning(&format!(
        "project_id IN ({marks}) AND trace_id=? AND recorded_at BETWEEN ? AND ?"
    ));
    let [_, trace, from, to] = lookup.args();
    db.prepare(&format!(
        "SELECT {},{PREVIEW} FROM {scope}
        ORDER BY (status_code=2) DESC,(parent_span_id='' OR span_kind IN (2,5)) DESC,duration DESC,span_id LIMIT {LIMIT}{SETTINGS}",
        spans::COLUMNS
    ))?
    .query_map(
        params_from_iter(projects.iter().copied().chain([trace, from, to])),
        spans::read_with_preview,
    )?
    .collect()
}

/// Which of `spans` are below `root`.
fn under(spans: &[Span], root: &str) -> Vec<bool> {
    let ids: HashSet<_> = spans.iter().map(|span| span.span_id.as_str()).collect();
    let is_root = spans
        .iter()
        .any(|span| span.span_id == root && span.parent_span_id.is_empty());
    let mut children = HashMap::<&str, Vec<usize>>::new();
    let mut pending = vec![root];
    for (at, span) in spans.iter().enumerate() {
        let parent = span.parent_span_id.as_str();
        if parent.is_empty() || parent == span.span_id {
            continue;
        }
        // Only a stored root can take subtrees stranded by a dropped parent.
        if is_root && !ids.contains(parent) {
            pending.push(parent);
        }
        children.entry(parent).or_default().push(at);
    }
    let mut below = vec![false; spans.len()];
    while let Some(parent) = pending.pop() {
        for at in children.remove(parent).unwrap_or_default() {
            let id = spans[at].span_id.as_str();
            if id != root {
                below[at] = true;
                pending.push(id);
            }
        }
    }
    below
}

/// The parent of every span of a trace, or of none when the read is too large.
pub fn parents(
    db: &telemetry::Connection,
    lookup: &Lookup,
) -> telemetry::Result<HashMap<String, String>> {
    let _clock = clock(db);
    let read = || {
        db.prepare(&format!(
            "SELECT span_id,parent_span_id FROM {} ORDER BY {START},span_id LIMIT {LIMIT}{SETTINGS}",
            winning(Lookup::TEST)
        ))?
        .query_map(params_from_iter(lookup.args()), |row| {
            Ok((row.get(0)?, row.get(1)?))
        })?
        .collect()
    };
    match read() {
        Err(error) if limited(&error) => Ok(HashMap::new()),
        read => read,
    }
}

/// The stored attributes of a span.
pub struct Attributes {
    bytes: usize,
    /// Missing when they are too large.
    pub json: Option<String>,
}

/// The attributes of the spans `ids`, until they fill `budget`.
pub fn attributes<'a>(
    db: &telemetry::Connection,
    lookup: &'a Lookup,
    ids: impl Iterator<Item = &'a str>,
    budget: usize,
) -> telemetry::Result<HashMap<String, Attributes>> {
    let mut args = lookup.args().to_vec();
    let bound = args.len();
    args.extend(ids);
    let marks = vec!["?"; args.len() - bound].join(",");
    let scope = winning(&format!("{} AND span_id IN ({marks})", Lookup::TEST));
    let (encoded, bytes) = (ENCODED, BYTES);
    // Bound the bytes before they leave the database, including on a remote store.
    let sql = format!(
        "SELECT span_id,nbytes,CASE WHEN nbytes>{PER_SPAN} OR running>{budget} THEN '' ELSE encoded END
        FROM (SELECT span_id,encoded,nbytes,sum(CASE WHEN nbytes>{PER_SPAN} THEN 0 ELSE nbytes END)
        OVER (ORDER BY start_ns,span_id ROWS BETWEEN UNBOUNDED PRECEDING AND CURRENT ROW) AS running
        FROM (SELECT span_id,start_ns,encoded,{bytes} AS nbytes
        FROM (SELECT span_id,{START} AS start_ns,{encoded} AS encoded FROM {scope}) AS fields) AS sized) AS limited{SETTINGS}"
    );
    db.prepare(&sql)?
        .query_map(params_from_iter(args), |row| {
            let json: String = row.get(2)?;
            let attributes = Attributes {
                bytes: row.get(1)?,
                json: Some(json).filter(|json| !json.is_empty()),
            };
            Ok((row.get(0)?, attributes))
        })?
        .collect()
}

#[cfg(all(test, not(feature = "pgch")))]
mod tests {
    use super::*;
    use crate::models::span::State;
    use std::time::Instant;

    #[test]
    fn a_graph_past_its_time_is_unavailable() {
        let dir = tempfile::tempdir().unwrap();
        let db = telemetry::open(dir.path().join("t.db").to_str().unwrap()).unwrap();
        let mut graphs = Graphs::new(&db);
        let graph = graphs.read("p", "t", "r", Utc::now()).unwrap();
        assert!(graph.spans.is_empty());
        assert_eq!(graph.status.state, State::Complete);
        let limit = Clock::new(Instant::now(), &db);
        let error = loop {
            let slow = "WITH RECURSIVE n(i) AS (SELECT 1 UNION ALL SELECT i+1 FROM n WHERE i<20000000) SELECT count(*) FROM n";
            if let Err(error) = db.query_row(slow, [], |row| row.get::<_, i64>(0)) {
                break error;
            }
        };
        drop(limit);
        assert!(limited(&error));
        let missing = db.prepare("SELECT interrupted FROM t").err().unwrap();
        assert!(!limited(&missing));
    }
}
