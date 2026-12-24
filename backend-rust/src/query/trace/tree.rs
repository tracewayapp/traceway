//! A trace in memory: its spans in the order they started, and how they hang together.

use std::collections::HashMap;

use opentelemetry_proto::tonic::{
    common::v1::{InstrumentationScope, KeyValue, any_value},
    trace::v1 as pb,
};
use prost::Message;

use super::{Deadline, value::Value};
use crate::error::{Result, internal};

const ROOT_MISSING: &str = "<root span not yet received>";
/// Ingest adds it to look up source maps, and stores it in the payload only.
pub const DEBUG_IDS: &str = "traceway.debug_ids";

/// A span as storage has it.
#[derive(Clone, Debug, Default)]
pub struct SpanRow {
    pub trace_id: String,
    pub span_id: String,
    pub parent_span_id: String,
    pub duration: i64,
    /// Orders rows of one span that took equally long.
    pub version: Vec<u8>,
    /// The `ResourceSpans` that holds the span alone.
    pub payload: Vec<u8>,
}

#[derive(Debug, Default)]
pub struct Span {
    pub resource: Vec<KeyValue>,
    pub scope: Option<InstrumentationScope>,
    pub otlp: pb::Span,
    pub id: String,
    pub parent_id: String,
    pub parent: Option<usize>,
    pub children: i64,
    /// The numbers a walk down the tree gives the span on its way in and on its way out.
    pub left: i64,
    pub right: i64,
}

impl Span {
    fn read(row: &SpanRow) -> Result<Self> {
        let refused = |reason: String| {
            internal(format!(
                "span {} of trace {}: {reason}",
                row.span_id, row.trace_id
            ))
        };
        let sent = pb::ResourceSpans::decode(row.payload.as_slice())
            .map_err(|e| refused(e.to_string()))?;
        let mut scopes = sent.scope_spans.into_iter();
        let mut spans = scopes.next().unwrap_or_default();
        let (Some(otlp), true, None) = (spans.spans.pop(), spans.spans.is_empty(), scopes.next())
        else {
            return Err(refused("the stored payload does not hold one span".into()));
        };
        Ok(Self {
            resource: sent.resource.unwrap_or_default().attributes,
            scope: spans.scope,
            otlp,
            id: row.span_id.clone(),
            parent_id: row.parent_span_id.clone(),
            ..Self::default()
        })
    }

    pub fn start(&self) -> i64 {
        self.otlp.start_time_unix_nano as i64
    }

    pub fn duration(&self) -> i64 {
        between(self.otlp.start_time_unix_nano, self.otlp.end_time_unix_nano)
    }

    /// The first `service.name` that is a string, which is what ingest stores as the service.
    fn service(&self) -> Option<&str> {
        let mut names = self.resource.iter().filter(|kv| kv.key == "service.name");
        names.find_map(text)
    }

    pub fn resource_attribute(&self, key: &str) -> Option<Value> {
        if key == "service.name" {
            return self.service().map(Value::from);
        }
        find(&self.resource, key)
    }

    /// Whether every tag is on the span or its resource, and with no other value beside it.
    pub fn has_tags(&self, tags: &HashMap<String, String>) -> bool {
        tags.iter().all(|(name, value)| {
            let (name, own): (_, &[KeyValue]) = match name.as_str() {
                "server_name" => ("service.name", &[]),
                name => (name, &self.otlp.attributes),
            };
            let tagged = self.resource.iter().chain(own);
            let mut found = tagged.filter(|kv| kv.key == name).peekable();
            found.peek().is_some() && found.all(|kv| text(kv) == Some(value))
        })
    }
}

fn text(kv: &KeyValue) -> Option<&str> {
    match kv.value.as_ref()?.value.as_ref()? {
        any_value::Value::StringValue(text) => Some(text),
        _ => None,
    }
}

/// The last attribute of the name, which is the one ingest stores.
pub fn find(attributes: &[KeyValue], key: &str) -> Option<Value> {
    if key == DEBUG_IDS {
        return None;
    }
    let mut found = attributes.iter().rev().filter(|kv| kv.key == key);
    found.next().map(|kv| kv.value.as_ref().into())
}

fn between(start: u64, end: u64) -> i64 {
    i64::try_from(end.saturating_sub(start)).unwrap_or(i64::MAX)
}

#[derive(Debug, Default)]
pub struct Trace {
    pub spans: Vec<Span>,
    pub root: Option<usize>,
    /// The spans, each after its parent.
    pub downwards: Vec<usize>,
    start: u64,
    end: u64,
}

impl Trace {
    pub fn duration(&self) -> i64 {
        between(self.start, self.end)
    }

    pub fn root_name(&self) -> &str {
        self.root.map_or("", |root| &self.spans[root].otlp.name)
    }

    pub fn root_service(&self) -> &str {
        self.root.map_or(ROOT_MISSING, |root| {
            self.spans[root].service().unwrap_or_default()
        })
    }

    /// Sets the parent of each span, and counts the children of each.
    fn link(&mut self) {
        let ids = self.spans.iter().enumerate();
        let by_id: HashMap<String, usize> = ids.map(|(i, span)| (span.id.clone(), i)).collect();
        for i in 0..self.spans.len() {
            let parent = by_id.get(&self.spans[i].parent_id).copied();
            if let Some(parent) = parent.filter(|parent| *parent != i) {
                self.spans[i].parent = Some(parent);
                self.spans[parent].children += 1;
            }
        }
    }

    /// Cuts each ring of spans that a malformed trace links, so that every walk up the tree ends.
    fn cut_rings(&mut self) {
        // The walk that came past a span first, counted from one.
        let mut walked = vec![0; self.spans.len()];
        for walk in 1..=self.spans.len() {
            let mut at = walk - 1;
            while walked[at] == 0 {
                walked[at] = walk;
                let Some(parent) = self.spans[at].parent else {
                    break;
                };
                if walked[parent] == walk {
                    self.spans[at].parent = None;
                    self.spans[parent].children -= 1;
                }
                at = parent;
            }
        }
    }

    /// Numbers the spans on a walk down the tree.
    fn number(&mut self) {
        let mut children = vec![vec![]; self.spans.len()];
        let mut open = vec![];
        for (i, span) in self.spans.iter().enumerate().rev() {
            match span.parent {
                Some(parent) => children[parent].push(i),
                None => open.push(i),
            }
        }
        let mut number = 0;
        while let Some(&at) = open.last() {
            number += 1;
            let span = &mut self.spans[at];
            if span.left == 0 {
                span.left = number;
                self.downwards.push(at);
                open.append(&mut children[at]);
                if open.last() != Some(&at) {
                    continue;
                }
                number += 1;
            }
            self.spans[at].right = number;
            open.pop();
        }
    }
}

/// Gathers the rows of a trace, one for each span.
#[derive(Default)]
pub struct TraceRows {
    pub id: String,
    rows: HashMap<String, SpanRow>,
    pub bytes: usize,
}

impl TraceRows {
    pub fn new(id: String) -> Self {
        Self {
            id,
            ..Self::default()
        }
    }

    pub fn len(&self) -> usize {
        self.rows.len()
    }

    /// Adds a row, unless there is a longer or newer one of the span.
    pub fn add(&mut self, row: SpanRow) {
        if let Some(kept) = self.rows.get(&row.span_id) {
            if (row.duration, &row.version) <= (kept.duration, &kept.version) {
                return;
            }
            self.bytes -= kept.payload.len();
        }
        self.bytes += row.payload.len();
        self.rows.insert(row.span_id.clone(), row);
    }

    /// The trace of the spans that have the tags.
    pub fn into_trace(self, deadline: Deadline, tags: &HashMap<String, String>) -> Result<Trace> {
        let mut spans = vec![];
        for row in self.rows.values() {
            deadline.check()?;
            let span = Span::read(row)?;
            if span.has_tags(tags) {
                spans.push(span);
            }
        }
        let start = |span: &Span| span.otlp.start_time_unix_nano;
        spans.sort_by(|a, b| (start(a), &a.id).cmp(&(start(b), &b.id)));
        let ends = spans.iter().map(|span| span.otlp.end_time_unix_nano);
        let mut trace = Trace {
            start: spans.first().map(start).unwrap_or_default(),
            end: ends.max().unwrap_or_default(),
            root: spans.iter().position(|span| span.parent_id.is_empty()),
            spans,
            downwards: vec![],
        };
        trace.link();
        trace.cut_rings();
        trace.number();
        Ok(trace)
    }
}

#[cfg(test)]
mod tests {
    use std::collections::HashMap;

    use opentelemetry_proto::tonic::common::v1::any_value::Value;

    use crate::query::trace::fixture::{TestSpan, attribute, text, trace};

    #[test]
    fn a_tag_must_be_a_string_and_have_no_other_value() {
        let trace = trace(&[
            TestSpan {
                name: "bytes",
                service: "api",
                attrs: vec![attribute("tenant", Value::BytesValue(b"abc".to_vec()))],
                ..Default::default()
            },
            TestSpan {
                name: "conflict",
                service: "api",
                attrs: vec![text("tenant", "YWJj")],
                resource: vec![text("service.name", "worker")],
                ..Default::default()
            },
            TestSpan {
                name: "valid",
                service: "api",
                attrs: vec![text("tenant", "YWJj")],
                ..Default::default()
            },
        ]);
        let with = |tags: &[(&str, &str)]| {
            let tags = tags.iter().map(|(k, v)| ((*k).to_owned(), (*v).to_owned()));
            let tags: HashMap<String, String> = tags.collect();
            let spans = trace.spans.iter().filter(|span| span.has_tags(&tags));
            spans
                .map(|span| span.otlp.name.as_str())
                .collect::<Vec<_>>()
        };
        assert_eq!(with(&[("server_name", "api")]), ["bytes", "valid"]);
        assert_eq!(with(&[("tenant", "YWJj")]), ["conflict", "valid"]);
        let both = [("server_name", "api"), ("tenant", "YWJj")];
        assert_eq!(with(&both), ["valid"]);
    }
}
