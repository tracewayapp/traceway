//! What a TraceQL query says.

use std::collections::HashMap;

use regex::Regex;

use super::{
    operators::{Arithmetic, Comparison},
    value::Value,
};

/// A search, or a metrics query when it has `metrics`.
#[derive(Debug)]
pub struct Query {
    pub pipeline: Pipeline,
    pub metrics: Option<Metrics>,
    pub rank: Option<Rank>,
    /// The tags every span must have, such as those of a dashboard.
    pub tags: HashMap<String, String>,
}

/// The first stage selects spans, and each of the others acts on what is left.
#[derive(Debug, Default)]
pub struct Pipeline {
    pub stages: Vec<Stage>,
}

#[derive(Debug)]
pub enum Stage {
    Spanset(Spanset),
    /// Keeps the spansets the comparison holds for.
    Compare(Comparison, Scalar, Scalar),
    Group(Expr),
    /// Asks for attributes to be shown, which changes nothing here.
    Select,
    Coalesce,
}

#[derive(Debug)]
pub enum Spanset {
    Filter(Filter),
    And(Box<Self>, Box<Self>),
    Or(Box<Self>, Box<Self>),
    Related {
        relation: Relation,
        keep: Keep,
        from: Box<Self>,
        to: Box<Self>,
    },
    Pipeline(Pipeline),
}

/// How a span on the right of an operator stands to one on its left.
#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum Relation {
    Child,
    Descendant,
    Parent,
    Ancestor,
    Sibling,
}

impl Relation {
    /// The relation read from the other side.
    pub fn reversed(self) -> Self {
        match self {
            Self::Child => Self::Parent,
            Self::Descendant => Self::Ancestor,
            Self::Parent => Self::Child,
            Self::Ancestor => Self::Descendant,
            Self::Sibling => Self::Sibling,
        }
    }
}

/// Which spans a relation selects.
#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum Keep {
    /// Those on the right that stand in the relation.
    Related,
    /// Those on the right that do not.
    Unrelated,
    /// Those on both sides that take part in it.
    Both,
}

/// `{ condition }`, which without a condition is every span.
#[derive(Debug, Default)]
pub struct Filter {
    pub condition: Option<Expr>,
    /// Whether the condition reads the events or the links of a span, and so is tried on each.
    pub events: bool,
    pub links: bool,
}

/// An expression over one span.
#[derive(Debug)]
pub enum Expr {
    Literal(Value),
    Attribute(Attribute),
    And(Box<Self>, Box<Self>),
    Or(Box<Self>, Box<Self>),
    Not(Box<Self>),
    Negate(Box<Self>),
    Compare(Comparison, Box<Self>, Box<Self>),
    Match {
        value: Box<Self>,
        pattern: Regex,
        /// Whether it holds for what the pattern does not match.
        negate: bool,
    },
    Compute(Arithmetic, Box<Self>, Box<Self>),
}

impl Expr {
    pub fn visit_attributes(&self, visit: &mut impl FnMut(&Attribute)) {
        match self {
            Self::Literal(_) => {}
            Self::Attribute(attribute) => visit(attribute),
            Self::Not(inner) | Self::Negate(inner) | Self::Match { value: inner, .. } => {
                inner.visit_attributes(visit);
            }
            Self::And(left, right)
            | Self::Or(left, right)
            | Self::Compare(_, left, right)
            | Self::Compute(_, left, right) => {
                left.visit_attributes(visit);
                right.visit_attributes(visit);
            }
        }
    }
}

/// An expression over a spanset.
#[derive(Debug)]
pub enum Scalar {
    Literal(Value),
    Count,
    Aggregate(Aggregate, Expr),
    Negate(Box<Self>),
    Compute(Arithmetic, Box<Self>, Box<Self>),
}

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum Aggregate {
    Average,
    Minimum,
    Maximum,
    Sum,
}

#[derive(Clone, PartialEq, Debug)]
pub struct Attribute {
    pub source: Source,
    /// The attribute as the query writes it.
    pub text: String,
}

#[derive(Clone, PartialEq, Debug)]
pub enum Source {
    Intrinsic(Intrinsic),
    Tag(Scope, String),
}

/// Where an attribute is looked for.
#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum Scope {
    /// The span, then the resource.
    Any,
    Span,
    Resource,
    Event,
    Link,
    Instrumentation,
}

impl Scope {
    pub fn named(name: &str) -> Option<Self> {
        Some(match name {
            "span" => Self::Span,
            "resource" => Self::Resource,
            "event" => Self::Event,
            "link" => Self::Link,
            "instrumentation" => Self::Instrumentation,
            _ => return None,
        })
    }
}

/// What a span has besides attributes.
#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum Intrinsic {
    Name,
    Status,
    StatusMessage,
    Kind,
    Duration,
    SpanId,
    ParentId,
    ChildCount,
    TraceId,
    TraceDuration,
    RootName,
    RootService,
    EventName,
    EventTimeSinceStart,
    LinkTraceId,
    LinkSpanId,
    ScopeName,
    ScopeVersion,
    NestedSetLeft,
    NestedSetRight,
    NestedSetParent,
}

impl Intrinsic {
    /// The intrinsic written as `name`, or as `scope:name`.
    pub fn named(scope: Option<&str>, name: &str) -> Option<Self> {
        Some(match (scope, name) {
            (None | Some("span"), "name") => Self::Name,
            (None | Some("span"), "status") => Self::Status,
            (None | Some("span"), "statusMessage") => Self::StatusMessage,
            (None | Some("span"), "kind") => Self::Kind,
            (None | Some("span"), "duration") => Self::Duration,
            (None | Some("span"), "childCount") => Self::ChildCount,
            (Some("span"), "id") => Self::SpanId,
            (Some("span"), "parentID") => Self::ParentId,
            (Some("trace"), "id") => Self::TraceId,
            (Some("trace"), "duration") | (None, "traceDuration") => Self::TraceDuration,
            (Some("trace"), "rootName") | (None, "rootName") => Self::RootName,
            (Some("trace"), "rootService") | (None, "rootServiceName") => Self::RootService,
            (Some("event"), "name") => Self::EventName,
            (Some("event"), "timeSinceStart") => Self::EventTimeSinceStart,
            (Some("link"), "traceID") => Self::LinkTraceId,
            (Some("link"), "spanID") => Self::LinkSpanId,
            (Some("instrumentation"), "name") => Self::ScopeName,
            (Some("instrumentation"), "version") => Self::ScopeVersion,
            (None, "nestedSetLeft") => Self::NestedSetLeft,
            (None, "nestedSetRight") => Self::NestedSetRight,
            (None, "nestedSetParent") => Self::NestedSetParent,
            _ => return None,
        })
    }
}

impl Attribute {
    /// Whether only the whole trace tells the value.
    pub fn is_of_trace(&self) -> bool {
        matches!(
            self.source,
            Source::Intrinsic(
                Intrinsic::TraceDuration
                    | Intrinsic::RootName
                    | Intrinsic::RootService
                    | Intrinsic::ChildCount
                    | Intrinsic::NestedSetLeft
                    | Intrinsic::NestedSetRight
                    | Intrinsic::NestedSetParent
            )
        )
    }

    pub fn is_of_event(&self) -> bool {
        matches!(
            self.source,
            Source::Tag(Scope::Event, _)
                | Source::Intrinsic(Intrinsic::EventName | Intrinsic::EventTimeSinceStart)
        )
    }

    pub fn is_of_link(&self) -> bool {
        matches!(
            self.source,
            Source::Tag(Scope::Link, _)
                | Source::Intrinsic(Intrinsic::LinkTraceId | Intrinsic::LinkSpanId)
        )
    }
}

/// Makes series of the spans a pipeline selects.
#[derive(Debug)]
pub struct Metrics {
    pub function: Function,
    pub by: Vec<Attribute>,
}

#[derive(Debug)]
pub enum Function {
    Rate,
    Count,
    Minimum(Attribute),
    Maximum(Attribute),
    Sum(Attribute),
    Average(Attribute),
    Quantiles(Attribute, Vec<f64>),
    Histogram(Attribute),
    Compare(Selection),
}

impl Function {
    /// The attribute it measures.
    pub fn measured(&self) -> Option<&Attribute> {
        match self {
            Self::Rate | Self::Count | Self::Compare(_) => None,
            Self::Minimum(attribute)
            | Self::Maximum(attribute)
            | Self::Sum(attribute)
            | Self::Average(attribute)
            | Self::Quantiles(attribute, _)
            | Self::Histogram(attribute) => Some(attribute),
        }
    }
}

/// The spans `compare` sets against the others, which are the baseline.
#[derive(Debug)]
pub struct Selection {
    pub filter: Filter,
    /// How many values to keep of each attribute.
    pub top: usize,
    /// The nanoseconds a selected span starts after and by, when they are not those of the query.
    pub window: Option<(i64, i64)>,
}

/// Keeps the series with the highest or the lowest values at each time.
#[derive(Debug)]
pub struct Rank {
    pub highest: bool,
    pub count: usize,
}
