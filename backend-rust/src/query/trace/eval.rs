//! What expressions say of one span.

use opentelemetry_proto::tonic::trace::v1::span::{Event, Link};
use regex::Regex;

use super::{
    Deadline,
    ast::{Attribute, Expr, Filter, Intrinsic, Scope, Source},
    operators::{Arithmetic, Comparison},
    tree::{Span, Trace, find},
    value::Value,
};
use crate::error::Result;

/// A selected span of a trace, with the event and the link its filter held for.
#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub struct Selected {
    pub span: usize,
    pub event: Option<usize>,
    pub link: Option<usize>,
}

impl Selected {
    pub fn new(span: usize) -> Self {
        Self {
            span,
            event: None,
            link: None,
        }
    }
}

/// What an expression can read.
pub struct View<'a> {
    trace: &'a Trace,
    pub span: &'a Span,
    event: Option<&'a Event>,
    link: Option<&'a Link>,
}

impl<'a> View<'a> {
    pub fn new(trace: &'a Trace, selected: Selected) -> Self {
        let span = &trace.spans[selected.span];
        Self {
            trace,
            span,
            event: selected.event.map(|event| &span.otlp.events[event]),
            link: selected.link.map(|link| &span.otlp.links[link]),
        }
    }

    pub fn attribute(&self, attribute: &Attribute) -> Value {
        match &attribute.source {
            Source::Intrinsic(intrinsic) => self.intrinsic(*intrinsic),
            Source::Tag(scope, name) => self.tag(*scope, name).unwrap_or_default(),
        }
    }

    fn tag(&self, scope: Scope, name: &str) -> Option<Value> {
        let span = self.span;
        match scope {
            Scope::Any => self
                .tag(Scope::Span, name)
                .or_else(|| self.tag(Scope::Resource, name)),
            Scope::Span => find(&span.otlp.attributes, name),
            Scope::Resource => span.resource_attribute(name),
            Scope::Event => find(&self.event?.attributes, name),
            Scope::Link => find(&self.link?.attributes, name),
            Scope::Instrumentation => find(&span.scope.as_ref()?.attributes, name),
        }
    }

    pub fn intrinsic(&self, intrinsic: Intrinsic) -> Value {
        let (span, trace) = (self.span, self.trace);
        let (scope, status) = (span.scope.as_ref(), span.otlp.status.as_ref());
        let of_root = |text: &str| trace.root.map(|_| text.into());
        let value = match intrinsic {
            Intrinsic::Name => Some(span.otlp.name.as_str().into()),
            Intrinsic::Status => Some(Value::Status(status.map_or(0, |s| s.code.into()))),
            Intrinsic::StatusMessage => Some(status.map_or("", |s| &s.message).into()),
            Intrinsic::Kind => Some(Value::Kind(span.otlp.kind.into())),
            Intrinsic::Duration => Some(Value::Duration(span.duration())),
            Intrinsic::SpanId => Some(span.id.as_str().into()),
            Intrinsic::ParentId => Some(span.parent_id.as_str().into()),
            Intrinsic::ChildCount => Some(Value::Integer(span.children)),
            Intrinsic::TraceId => Some(Value::Text(hex::encode(&span.otlp.trace_id))),
            Intrinsic::TraceDuration => Some(Value::Duration(trace.duration())),
            Intrinsic::RootName => of_root(trace.root_name()),
            Intrinsic::RootService => of_root(trace.root_service()),
            Intrinsic::EventName => self.event.map(|event| event.name.as_str().into()),
            Intrinsic::EventTimeSinceStart => self.event.map(|event| {
                Value::Duration((event.time_unix_nano as i64).wrapping_sub(span.start()))
            }),
            Intrinsic::LinkTraceId => {
                let link = self.link;
                link.map(|link| Value::Text(hex::encode(&link.trace_id)))
            }
            Intrinsic::LinkSpanId => {
                let link = self.link;
                link.map(|link| Value::Text(hex::encode(&link.span_id)))
            }
            Intrinsic::ScopeName => Some(scope.map_or("", |scope| &scope.name).into()),
            Intrinsic::ScopeVersion => Some(scope.map_or("", |scope| &scope.version).into()),
            Intrinsic::NestedSetLeft => Some(Value::Integer(span.left)),
            Intrinsic::NestedSetRight => Some(Value::Integer(span.right)),
            Intrinsic::NestedSetParent => {
                let left = span.parent.map_or(-1, |parent| trace.spans[parent].left);
                Some(Value::Integer(left))
            }
        };
        value.unwrap_or_default()
    }

    pub fn eval(&self, expr: &Expr) -> Value {
        match expr {
            Expr::Literal(value) => value.clone(),
            Expr::Attribute(attribute) => self.attribute(attribute),
            Expr::And(left, right) => Value::Boolean(self.holds(left) && self.holds(right)),
            Expr::Or(left, right) => Value::Boolean(self.holds(left) || self.holds(right)),
            Expr::Not(inner) => match self.eval(inner) {
                Value::Boolean(value) => Value::Boolean(!value),
                _ => Value::Nil,
            },
            Expr::Negate(inner) => {
                Arithmetic::Multiply.apply(&self.eval(inner), &Value::Integer(-1))
            }
            Expr::Compare(comparison, left, right) => {
                Value::Boolean(self.compare(*comparison, left, right))
            }
            Expr::Match {
                value,
                pattern,
                negate,
            } => Value::Boolean(matches(pattern, *negate, &self.eval(value))),
            Expr::Compute(sign, left, right) => sign.apply(&self.eval(left), &self.eval(right)),
        }
    }

    fn holds(&self, condition: &Expr) -> bool {
        self.eval(condition).is_true()
    }

    fn compare(&self, comparison: Comparison, left: &Expr, right: &Expr) -> bool {
        let is_nil = |expr: &Expr| matches!(expr, Expr::Literal(Value::Nil));
        let (tested_left, tested_right) = (is_nil(right), is_nil(left));
        let (left, right) = (self.eval(left), self.eval(right));
        // Only the word nil asks whether a value is missing: no operator holds for a missing one.
        if comparison.is_equality() && (tested_left || tested_right) {
            let missing = if tested_left { &left } else { &right }.is_nil();
            return missing == (comparison == Comparison::Equal);
        }
        match (&left, &right) {
            (Value::Array(_), _) => comparison.holds(&left, &right),
            (_, Value::Array(_)) => comparison.mirrored().holds(&right, &left),
            _ => comparison.holds(&left, &right),
        }
    }
}

/// An array matches when one of its items does.
fn matches(pattern: &Regex, negate: bool, value: &Value) -> bool {
    match value {
        Value::Text(text) => pattern.is_match(text) != negate,
        Value::Array(items) => items.iter().any(|item| matches(pattern, false, item)) != negate,
        _ => false,
    }
}

impl Filter {
    /// The span when the condition holds for it, with the first event and link it holds for when it
    /// reads them.
    pub fn select(
        &self,
        deadline: Deadline,
        trace: &Trace,
        selected: Selected,
    ) -> Result<Option<Selected>> {
        let Some(condition) = &self.condition else {
            return Ok(Some(selected));
        };
        let span = &trace.spans[selected.span].otlp;
        for event in choices(self.events, span.events.len()) {
            for link in choices(self.links, span.links.len()) {
                deadline.check()?;
                let tried = Selected {
                    span: selected.span,
                    event,
                    link,
                };
                if View::new(trace, tried).holds(condition) {
                    return Ok(Some(Selected {
                        span: selected.span,
                        event: event.or(selected.event),
                        link: link.or(selected.link),
                    }));
                }
            }
        }
        Ok(None)
    }
}

/// Each index of a list the condition reads, or none at all when there is nothing to choose.
fn choices(read: bool, count: usize) -> impl Iterator<Item = Option<usize>> {
    let count = if read { count } else { 0 };
    (0..count).map(Some).chain((count == 0).then_some(None))
}
