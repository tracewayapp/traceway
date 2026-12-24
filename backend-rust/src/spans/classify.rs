//! Which spans are also stored as an endpoint request, a task run or an AI call.

use std::collections::{HashMap, HashSet};

use opentelemetry_proto::tonic::{
    collector::trace::v1::ExportTraceServiceRequest,
    common::v1::{KeyValue, any_value::Value as Field},
    trace::v1::{
        ResourceSpans, Span,
        span::SpanKind::{Client, Consumer, Internal, Producer, Server},
    },
};

use crate::{
    ai,
    ingest::{otel_id, string_attr},
    native,
};

/// The most spans between a request and the server span above it.
const MAX_DEPTH: usize = 64;
/// The flags of a span whose parent is known to be in another process.
const REMOTE_PARENT: u32 = 0x300;

/// Trace and span ID.
pub type Key<'a> = (&'a [u8], &'a [u8]);
pub type Index<'a> = HashMap<Key<'a>, &'a Span>;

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

pub fn key(span: &Span) -> Key<'_> {
    (&span.trace_id, &span.span_id)
}

pub fn valid_ids(span: &Span) -> bool {
    !otel_id(&span.trace_id, 16).is_empty()
        && !otel_id(&span.span_id, 8).is_empty()
        && matches!(span.parent_span_id.len(), 0 | 8)
}

/// The usable spans of one resource by their IDs.
pub fn index(resource: &ResourceSpans) -> Index<'_> {
    let spans = resource.scope_spans.iter().flat_map(|group| &group.spans);
    spans
        .filter(|span| valid_ids(span))
        .map(|span| (key(span), span))
        .collect()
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
        ai::ingest::is_model(span).then_some(Promoted::AiTrace)
    }
}

fn is_http(span: &Span) -> bool {
    span.attributes.iter().any(|attribute| {
        matches!(
            attribute.key.as_str(),
            "http.request.method" | "http.method" | "http.route" | "url.path"
        )
    })
}

/// Whether a request came in with `span`: a framework may add server spans of its own below the
/// one of the HTTP server.
fn is_entry<'a>(mut span: &'a Span, index: &Index<'a>) -> bool {
    for _ in 0..MAX_DEPTH {
        if span.parent_span_id.is_empty() || span.flags & REMOTE_PARENT == REMOTE_PARENT {
            return true;
        }
        let parent = (span.trace_id.as_slice(), span.parent_span_id.as_slice());
        let Some(parent) = index.get(&parent) else {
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

pub struct Endpoint {
    pub name: String,
    pub status: i16,
}

impl Endpoint {
    pub fn of(span: &Span) -> Self {
        let text = |key| Some(string_attr(&span.attributes, key)).filter(|text| !text.is_empty());
        let status = int_attr(&span.attributes, "http.response.status_code")
            .or_else(|| int_attr(&span.attributes, "http.status_code"))
            .unwrap_or_default() as i16;
        let method = text("http.request.method").or_else(|| text("http.method"));
        let route = text("http.route").filter(|route| route.starts_with('/'));
        let matched = route.is_some_and(|route| !route.trim_matches(['/', '*']).is_empty());
        let name = if status == 404 && !matched {
            "UNMATCHED".into()
        } else if let Some(method) = method {
            let path = route.or_else(|| text("url.path")).unwrap_or(&span.name);
            format!("{method} {path}")
        } else {
            span.name.clone()
        };
        Self { name, status }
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
            match (attribute.key.as_str(), value) {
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
    pub fn healthy<'a>(&self, batch: &'a ExportTraceServiceRequest) -> (HashSet<Key<'a>>, usize) {
        let mut failing = HashSet::new();
        let mut healthy = vec![];
        let mut retained = HashSet::new();
        let mut children: HashMap<Key, Vec<Key>> = HashMap::new();
        for resource in &batch.resource_spans {
            let attributes = resource.resource.as_ref().map(|about| &*about.attributes);
            let browser = from_browser_sdk(attributes.unwrap_or_default());
            let index = index(resource);
            let spans = resource.scope_spans.iter().flat_map(|group| &group.spans);
            for span in spans.filter(|span| valid_ids(span)) {
                if !span.parent_span_id.is_empty() {
                    let parent = (span.trace_id.as_slice(), span.parent_span_id.as_slice());
                    children.entry(parent).or_default().push(key(span));
                }
                if carries_exception(span) {
                    failing.insert(span.trace_id.as_slice());
                }
                let Some(kind) = promoted(span, &index).filter(|_| !browser) else {
                    continue;
                };
                if kind == Promoted::Endpoint {
                    let endpoint = Endpoint::of(span);
                    if endpoint.status < 400 && native::is_healthcheck(&endpoint.name, &self.paths)
                    {
                        healthy.push(key(span));
                        continue;
                    }
                }
                retained.insert(key(span));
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
}

#[cfg(test)]
mod tests {
    use opentelemetry_proto::tonic::common::v1::AnyValue;

    use super::*;

    fn attribute(key: &str, value: Field) -> KeyValue {
        KeyValue {
            key: key.into(),
            value: Some(AnyValue { value: Some(value) }),
            ..Default::default()
        }
    }

    fn text(key: &str, value: &str) -> KeyValue {
        attribute(key, Field::StringValue(value.into()))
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
                name: "handler".into(),
                attributes,
                ..Default::default()
            };
            Endpoint::of(&span).name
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
    fn a_framework_span_below_the_server_span_is_not_a_request() {
        let span = |id: u8, parent: Option<u8>, kind| Span {
            trace_id: vec![1; 16],
            span_id: vec![id; 8],
            parent_span_id: parent.map(|id| vec![id; 8]).unwrap_or_default(),
            kind: kind as i32,
            attributes: vec![text("http.route", "/")],
            ..Default::default()
        };
        let spans = [
            span(1, None, Server),
            span(2, Some(1), Internal),
            span(3, Some(2), Server),
            span(4, Some(3), Client),
            span(5, Some(4), Server),
            span(6, Some(9), Server),
        ];
        let index: Index = spans.iter().map(|span| (key(span), span)).collect();
        let kinds = spans.iter().map(|span| promoted(span, &index).is_some());
        assert_eq!(
            kinds.collect::<Vec<_>>(),
            [true, false, false, false, true, true]
        );
    }
}
