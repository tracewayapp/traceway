//! The spans under an endpoint request, a task run or an AI call, within what one page may cost.

#[cfg(not(feature = "pgch"))]
use std::time::{Duration, Instant};
use std::{
    collections::{HashMap, HashSet},
    fmt,
};

use chrono::{DateTime, TimeDelta, Utc};
use serde::Serialize;
use serde_json::value::RawValue;

#[cfg(not(feature = "pgch"))]
use crate::db::views;
use crate::{
    controllers::spans::{START, SpanRow, winning},
    db::telemetry::{self, params_from_iter},
    error::{Result, internal, interrupted, invalid},
    middleware::scope::abandoned,
    monitoring,
    time::stamp,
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

/// What one trace read may cost on ClickHouse. Past it the read stops, and the graph answers
/// without what it could not read.
pub const SETTINGS: &str = if cfg!(feature = "pgch") {
    " SETTINGS max_execution_time=10,max_rows_to_read=1000000,max_bytes_to_read=268435456,max_memory_usage=268435456,read_overflow_mode='throw',timeout_overflow_mode='throw'"
} else {
    ""
};

/// Whether the store ended a read for what it cost, or an embedded one for how long it took.
pub fn over_limit(message: &str) -> bool {
    const CODES: [&str; 6] = ["158", "159", "160", "241", "307", "396"];
    let code = message
        .split_once("code: ")
        .and_then(|(_, rest)| rest.split_once(','));
    interrupted(message)
        || cfg!(feature = "pgch") && code.is_some_and(|(code, _)| CODES.contains(&code))
}

/// `over_limit`, reported to self-monitoring unless the reader left.
pub fn limited(error: &impl fmt::Display) -> bool {
    let message = error.to_string();
    let limited = over_limit(&message);
    if limited && !abandoned() {
        monitoring::capture_error("otel span graph read hit a limit", &message);
    }
    limited
}

/// The ten seconds the reads of one trace share where the store has no settings to end them.
#[cfg(not(feature = "pgch"))]
pub type Clock = views::Limit;
#[cfg(feature = "pgch")]
pub struct Clock;

#[cfg(not(feature = "pgch"))]
pub fn clock(db: &telemetry::Connection) -> Clock {
    Clock::new(Instant::now() + Duration::from_secs(10), db)
}
#[cfg(feature = "pgch")]
pub fn clock(_: &telemetry::Connection) -> Clock {
    Clock
}

/// One trace in one project, within the hours around a time. The tables are partitioned by day, so
/// no trace is read without one.
pub struct Lookup<'a> {
    project: &'a str,
    trace: &'a str,
    from: String,
    to: String,
}

impl<'a> Lookup<'a> {
    pub const TEST: &'static str = "project_id=? AND trace_id=? AND recorded_at BETWEEN ? AND ?";

    pub fn around(
        project: &'a str,
        trace: &'a str,
        at: DateTime<Utc>,
        margin: TimeDelta,
    ) -> Result<Self> {
        Ok(Self {
            project,
            trace,
            from: stamp(at.checked_sub_signed(margin).ok_or_else(invalid)?),
            to: stamp(at.checked_add_signed(margin).ok_or_else(invalid)?),
        })
    }

    /// What `TEST` binds.
    pub fn args(&self) -> [&str; 4] {
        [self.project, self.trace, &self.from, &self.to]
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize)]
#[serde(rename_all = "snake_case")]
pub enum State {
    Complete,
    Partial,
    Unavailable,
}

/// Why a graph is not complete.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Serialize)]
#[serde(rename_all = "snake_case")]
pub enum Reason {
    ReadLimit,
    RowLimit,
    MostImportant,
    AttributesUnavailable,
    AttributeBudget,
    AttributeSize,
}

#[derive(Debug, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Status {
    pub state: State,
    #[serde(skip_serializing_if = "Vec::is_empty")]
    pub reasons: Vec<Reason>,
    #[serde(skip_serializing_if = "none_omitted")]
    omitted_attributes: usize,
}

fn none_omitted(omitted: &usize) -> bool {
    *omitted == 0
}

impl Status {
    pub fn unavailable() -> Self {
        Self {
            state: State::Unavailable,
            ..Self::of(vec![Reason::ReadLimit])
        }
    }

    /// Partial for any of `reasons`, else complete.
    pub fn of(reasons: Vec<Reason>) -> Self {
        let state = if reasons.is_empty() {
            State::Complete
        } else {
            State::Partial
        };
        Self {
            state,
            reasons,
            omitted_attributes: 0,
        }
    }

    fn omit(&mut self, span: &mut SpanRow, reason: Reason) {
        span.attributes_omitted = true;
        self.state = State::Partial;
        self.omitted_attributes += 1;
        if !self.reasons.contains(&reason) {
            self.reasons.push(reason);
        }
    }
}

#[derive(Debug, Serialize)]
pub struct Graph {
    #[serde(rename = "spanGraphStatus")]
    pub status: Status,
    pub spans: Vec<SpanRow>,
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
    fn describe(
        &mut self,
        lookup: &Lookup,
        spans: &mut [SpanRow],
        status: &mut Status,
    ) -> Result<()> {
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
    ) -> telemetry::Result<(Vec<SpanRow>, bool)> {
        let mut scope = winning(Lookup::TEST);
        if let Some(from) = from {
            let nanos = from.timestamp_nanos_opt().unwrap_or_default().max(0);
            scope += &format!(" AND {START}>={nanos}");
        }
        let mut spans = self
            .db
            .prepare(&format!(
                "SELECT {} FROM {scope} ORDER BY {START},span_id LIMIT {LIMIT}{SETTINGS}",
                SpanRow::COLUMNS
            ))?
            .query_map(params_from_iter(lookup.args()), SpanRow::read)?
            .collect::<telemetry::Result<Vec<_>>>()?;
        let truncated = spans.len() > MAX_ROWS;
        spans.truncate(MAX_ROWS);
        let mut below = under(&spans, root).into_iter();
        spans.retain(|_| below.next().unwrap_or_default());
        Ok((spans, truncated))
    }
}

/// Which of `spans` are below `root`.
fn under(spans: &[SpanRow], root: &str) -> Vec<bool> {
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
    let (encoded, bytes) = if cfg!(feature = "pgch") {
        ("toJSONString(span_attributes)", "length(encoded)")
    } else if cfg!(feature = "duckdb") {
        ("span_attributes", "octet_length(encode(encoded))")
    } else {
        ("span_attributes", "length(CAST(encoded AS BLOB))")
    };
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
        assert!(!limited(&"no such table: spans_v2"));
    }
}
