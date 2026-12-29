//! Which spans are also stored as an endpoint request, a task run or an AI call.

use std::{borrow::Cow, cell::OnceCell};

use hashbrown::{HashMap, HashSet};
use opentelemetry_proto::tonic::trace::v1::span::SpanKind::{
    Client, Consumer, Internal, Producer, Server,
};

use crate::{
    ingest::{ai, native, otel_id, string_attr},
    models::otlp::{KeyValue, ResourceSpans, Span, TracesRequest, Value as Field},
};

/// The most spans between a request and the server span above it.
const MAX_DEPTH: usize = 64;
/// The flags of a span whose parent is known to be in another process.
const REMOTE_PARENT: u32 = 0x300;

/// Trace and span ID.
pub type Key<'a> = (&'a [u8], &'a [u8]);

/// The usable spans of one resource by their IDs.
pub struct Index<'a> {
    resource: &'a ResourceSpans<'a>,
    /// Many uploads have no span whose parent is asked for.
    spans: OnceCell<HashMap<Key<'a>, &'a Span<'a>>>,
}

impl<'a> Index<'a> {
    pub fn of(resource: &'a ResourceSpans<'a>) -> Self {
        Self {
            resource,
            spans: OnceCell::new(),
        }
    }

    fn get(&self, key: Key) -> Option<&'a Span<'a>> {
        let spans = self.spans.get_or_init(|| {
            let groups = self.resource.scope_spans.iter();
            groups
                .flat_map(|group| &group.spans)
                .filter(|span| valid_ids(span))
                .map(|span| (self::key(span), span))
                .collect()
        });
        spans.get(&key).copied()
    }
}

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum Promoted {
    Endpoint,
    Task,
    AiTrace,
}

impl Promoted {
    /// The type of trace an exception on such a span is stored with.
    pub fn trace_type(self) -> &'static str {
        match self {
            Self::Endpoint => "endpoint",
            Self::Task => "task",
            Self::AiTrace => "ai_trace",
        }
    }
}

pub fn key<'a>(span: &Span<'a>) -> Key<'a> {
    (span.trace_id, span.span_id)
}

pub fn valid_ids(span: &Span) -> bool {
    !otel_id(span.trace_id, 16).is_empty()
        && !otel_id(span.span_id, 8).is_empty()
        && matches!(span.parent_span_id.len(), 0 | 8)
}

/// Whether the browser SDK sent it, whose spans are never an endpoint or a task.
pub fn from_browser_sdk(resource: &[KeyValue]) -> bool {
    string_attr(resource, "traceway.sdk.name") == "@tracewayapp/frontend"
}

/// What `span` of a backend is stored as.
pub fn promoted(span: &Span, index: &Index) -> Option<Promoted> {
    let attributes = &span.attributes;
    if string_attr(attributes, "traceway.collection.source") == "diagnostic" {
        return None;
    }
    let root = span.parent_span_id.is_empty();
    let (kind, internal) = (span.kind, span.kind == Internal as i32);
    if internal && has_exception(attributes) {
        None
    } else if is_http(span)
        && ((kind == Server as i32 && is_entry(span, index)) || (internal && root))
    {
        Some(Promoted::Endpoint)
    } else if kind == Consumer as i32
        || (internal && root && !string_attr(attributes, "console.command").is_empty())
    {
        Some(Promoted::Task)
    } else {
        ai::is_model(span).then_some(Promoted::AiTrace)
    }
}

fn is_http(span: &Span) -> bool {
    span.attributes.iter().any(|attribute| {
        matches!(
            attribute.key,
            "http.request.method" | "http.method" | "http.route" | "url.path"
        )
    })
}

/// Whether a request came in with `span`: a framework may add server spans of its own below the
/// one of the HTTP server.
fn is_entry(span: &Span, index: &Index) -> bool {
    let mut span = span;
    for _ in 0..MAX_DEPTH {
        if span.parent_span_id.is_empty() || span.flags & REMOTE_PARENT == REMOTE_PARENT {
            return true;
        }
        let Some(parent) = index.get((span.trace_id, span.parent_span_id)) else {
            return true;
        };
        if parent.kind == Client as i32 || parent.kind == Producer as i32 {
            return true;
        }
        if parent.kind == Server as i32 && is_http(parent) {
            return false;
        }
        span = parent;
    }
    true
}

pub fn has_exception(attributes: &[KeyValue]) -> bool {
    [
        "exception.type",
        "exception.message",
        "exception.stacktrace",
    ]
    .iter()
    .any(|key| !string_attr(attributes, key).is_empty())
}

pub fn carries_exception(span: &Span) -> bool {
    span.events.iter().any(|event| event.name == "exception") || has_exception(&span.attributes)
}

pub fn int_attr(attributes: &[KeyValue], key: &str) -> Option<i64> {
    attributes
        .iter()
        .filter(|attribute| attribute.key == key)
        .find_map(
            |attribute| match attribute.value.as_ref()?.value.as_ref()? {
                Field::IntValue(number) => Some(*number),
                _ => None,
            },
        )
}

/// A request as its span tells.
pub struct Endpoint<'a> {
    method: &'a str,
    /// Its route or path, or all of the name when there is no method.
    path: &'a str,
    pub status: i16,
}

impl<'a> Endpoint<'a> {
    pub fn of(span: &Span<'a>) -> Self {
        let text = |key| Some(string_attr(&span.attributes, key)).filter(|text| !text.is_empty());
        let status = int_attr(&span.attributes, "http.response.status_code")
            .or_else(|| int_attr(&span.attributes, "http.status_code"))
            .unwrap_or_default() as i16;
        let method = text("http.request.method").or_else(|| text("http.method"));
        let route = text("http.route").filter(|route| route.starts_with('/'));
        let matched = route.is_some_and(|route| !route.trim_matches(['/', '*']).is_empty());
        let (method, path) = if status == 404 && !matched {
            ("", "UNMATCHED")
        } else if let Some(method) = method {
            let path = route.or_else(|| text("url.path")).unwrap_or(span.name);
            (method, path)
        } else {
            ("", span.name)
        };
        Self {
            method,
            path,
            status,
        }
    }

    pub fn name(&self) -> Cow<'a, str> {
        match self.method {
            "" => self.path.into(),
            method => [method, " ", self.path].concat().into(),
        }
    }

    fn is_healthcheck(&self, patterns: &[String]) -> bool {
        match self.method {
            "GET" | "HEAD" => native::is_healthcheck_path(self.path, patterns),
            _ => native::is_healthcheck(&self.name(), patterns),
        }
    }
}

/// Whether the response is one that stays open, whose duration says nothing.
pub fn is_streaming(attributes: &[KeyValue], status: i16) -> bool {
    let is_event_stream = |text: &str| {
        let content_type = text.trim().to_lowercase();
        content_type.starts_with("text/event-stream")
    };
    status == 101
        || attributes.iter().any(|attribute| {
            let value = attribute
                .value
                .as_ref()
                .and_then(|value| value.value.as_ref());
            match (attribute.key, value) {
                ("traceway.is_stream", Some(Field::BoolValue(stream))) => *stream,
                ("http.response.header.content-type", Some(Field::StringValue(text))) => {
                    is_event_stream(text)
                }
                ("http.response.header.content-type", Some(Field::ArrayValue(list))) => {
                    list.values.iter().any(|item| match &item.value {
                        Some(Field::StringValue(text)) => is_event_stream(text),
                        _ => false,
                    })
                }
                _ => false,
            }
        })
}

/// What a project leaves out of storage.
pub struct Healthchecks {
    /// Its own healthcheck paths, besides the usual ones.
    pub paths: Vec<String>,
}

impl Healthchecks {
    /// The healthy healthcheck requests of a batch and the spans under them, except in traces that
    /// failed, and how many requests that are.
    pub fn healthy<'a>(&self, batch: &'a TracesRequest<'a>) -> (HashSet<Key<'a>>, usize) {
        if !self.has_any(batch) {
            return Default::default();
        }
        let mut failing = HashSet::new();
        let mut healthy = vec![];
        let mut retained = HashSet::new();
        let mut children: HashMap<Key, Vec<Key>> = HashMap::new();
        for resource in &batch.resource_spans {
            let attributes = resource.resource.as_ref().map(|about| &*about.attributes);
            let browser = from_browser_sdk(attributes.unwrap_or_default());
            let index = Index::of(resource);
            let spans = resource.scope_spans.iter().flat_map(|group| &group.spans);
            for span in spans.filter(|span| valid_ids(span)) {
                if !span.parent_span_id.is_empty() {
                    let parent = (span.trace_id, span.parent_span_id);
                    children.entry(parent).or_default().push(key(span));
                }
                if carries_exception(span) {
                    failing.insert(span.trace_id);
                }
                let Some(kind) = promoted(span, &index).filter(|_| !browser) else {
                    continue;
                };
                if kind == Promoted::Endpoint && self.is_healthy(span) {
                    healthy.push(key(span));
                } else {
                    retained.insert(key(span));
                }
            }
        }
        healthy.retain(|(trace, _)| !failing.contains(trace));
        let count = healthy.len();
        let mut removed = HashSet::new();
        while let Some(key) = healthy.pop() {
            if !retained.contains(&key) && removed.insert(key) {
                healthy.extend(children.get(&key).into_iter().flatten());
            }
        }
        (removed, count)
    }

    /// Most uploads have none, and need no look at which span is under which.
    fn has_any(&self, batch: &TracesRequest) -> bool {
        let groups = batch.resource_spans.iter().flat_map(|r| &r.scope_spans);
        let mut spans = groups.flat_map(|group| &group.spans);
        spans.any(|span| is_http(span) && self.is_healthy(span))
    }

    fn is_healthy(&self, request: &Span) -> bool {
        let endpoint = Endpoint::of(request);
        endpoint.status < 400 && endpoint.is_healthcheck(&self.paths)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::models::otlp::{AnyValue, ScopeSpans};

    fn attribute<'a>(key: &'a str, value: Field<'a>) -> KeyValue<'a> {
        KeyValue {
            key,
            value: Some(AnyValue { value: Some(value) }),
            ..Default::default()
        }
    }

    fn text<'a>(key: &'a str, value: &'a str) -> KeyValue<'a> {
        attribute(key, Field::StringValue(value))
    }

    #[test]
    fn an_endpoint_is_named_by_its_route() {
        let name = |status, attributes: &[(&str, &str)]| {
            let mut attributes: Vec<_> = attributes.iter().map(|(k, v)| text(k, v)).collect();
            attributes.push(attribute(
                "http.response.status_code",
                Field::IntValue(status),
            ));
            let span = Span {
                name: "handler",
                attributes,
                ..Default::default()
            };
            Endpoint::of(&span).name().into_owned()
        };
        let get = ("http.request.method", "GET");
        let route = ("http.route", "/users/:id");
        let path = ("url.path", "/users/7");
        assert_eq!(name(200, &[get, route, path]), "GET /users/:id");
        assert_eq!(name(200, &[get, path]), "GET /users/7");
        assert_eq!(name(200, &[get]), "GET handler");
        assert_eq!(name(200, &[route]), "handler");
        assert_eq!(name(404, &[get, route]), "GET /users/:id");
        assert_eq!(name(404, &[get, path]), "UNMATCHED");
        assert_eq!(name(404, &[get, ("http.route", "/*")]), "UNMATCHED");
    }

    #[test]
    fn a_healthy_healthcheck_is_left_out_with_the_spans_under_it() {
        const TRACES: [&[u8]; 3] = [&[1; 16], &[2; 16], &[3; 16]];
        let span = |trace: usize, id: &'static [u8], parent: &'static [u8], path, status| Span {
            trace_id: TRACES[trace],
            span_id: id,
            parent_span_id: parent,
            kind: if status == 0 { Internal } else { Server } as i32,
            attributes: match status {
                0 => vec![],
                _ => vec![
                    text("http.route", path),
                    text("http.method", "GET"),
                    attribute("http.response.status_code", Field::IntValue(status)),
                ],
            },
            ..Default::default()
        };
        let left_out = |spans| {
            let batch = TracesRequest {
                resource_spans: vec![ResourceSpans {
                    scope_spans: vec![ScopeSpans {
                        spans,
                        ..Default::default()
                    }],
                    ..Default::default()
                }],
            };
            let paths = vec!["/alive".to_owned()];
            let (removed, count) = Healthchecks { paths }.healthy(&batch);
            let removed = removed.iter().map(|(trace, id)| (trace[0], id[0]));
            let mut removed: Vec<_> = removed.collect();
            removed.sort_unstable();
            (removed, count)
        };
        let users = |trace| span(trace, &[1; 8], &[], "/users", 200);
        assert_eq!(
            left_out(vec![users(0), span(0, &[2; 8], &[1; 8], "", 0)]).1,
            0
        );
        let spans = vec![
            users(0),
            span(1, &[1; 8], &[], "/alive", 200),
            span(1, &[2; 8], &[1; 8], "", 0),
            span(1, &[3; 8], &[2; 8], "", 0),
            span(2, &[1; 8], &[], "/alive", 500),
            span(2, &[2; 8], &[1; 8], "", 0),
        ];
        assert_eq!(left_out(spans), (vec![(2, 1), (2, 2), (2, 3)], 1));
    }

    #[test]
    fn a_framework_span_below_the_server_span_is_not_a_request() {
        const IDS: [&[u8]; 10] = [
            &[0; 8], &[1; 8], &[2; 8], &[3; 8], &[4; 8], &[5; 8], &[6; 8], &[7; 8], &[8; 8],
            &[9; 8],
        ];
        let span = |id: usize, parent: Option<usize>, kind| Span {
            trace_id: &[1; 16],
            span_id: IDS[id],
            parent_span_id: parent.map_or(&[], |id| IDS[id]),
            kind: kind as i32,
            attributes: vec![text("http.route", "/")],
            ..Default::default()
        };
        let spans = vec![
            span(1, None, Server),
            span(2, Some(1), Internal),
            span(3, Some(2), Server),
            span(4, Some(3), Client),
            span(5, Some(4), Server),
            span(6, Some(9), Server),
        ];
        let resource = ResourceSpans {
            scope_spans: vec![ScopeSpans {
                spans,
                ..Default::default()
            }],
            ..Default::default()
        };
        let index = Index::of(&resource);
        let spans = resource.scope_spans[0].spans.iter();
        let kinds = spans.map(|span| promoted(span, &index).is_some());
        assert_eq!(
            kinds.collect::<Vec<_>>(),
            [true, false, false, false, true, true]
        );
    }
}
