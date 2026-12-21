use super::*;

#[derive(Clone, Copy, PartialEq, Eq, Debug, Default, Hash)]
pub enum Intrinsic {
    #[default]
    None,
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

/// The intrinsics written without a scope.
pub(super) fn bare_intrinsic(name: &str) -> Intrinsic {
    match name {
        "name" => Intrinsic::Name,
        "status" => Intrinsic::Status,
        "statusMessage" => Intrinsic::StatusMessage,
        "kind" => Intrinsic::Kind,
        "duration" => Intrinsic::Duration,
        "childCount" => Intrinsic::ChildCount,
        "rootName" => Intrinsic::RootName,
        "rootServiceName" => Intrinsic::RootService,
        "traceDuration" => Intrinsic::TraceDuration,
        "nestedSetLeft" => Intrinsic::NestedSetLeft,
        "nestedSetRight" => Intrinsic::NestedSetRight,
        "nestedSetParent" => Intrinsic::NestedSetParent,
        _ => Intrinsic::None,
    }
}

/// The intrinsics written scope:name.
pub(super) fn scoped_intrinsic(scope: &str, name: &str) -> Intrinsic {
    match (scope, name) {
        ("span", "name") => Intrinsic::Name,
        ("span", "status") => Intrinsic::Status,
        ("span", "statusMessage") => Intrinsic::StatusMessage,
        ("span", "kind") => Intrinsic::Kind,
        ("span", "duration") => Intrinsic::Duration,
        ("span", "id") => Intrinsic::SpanId,
        ("span", "parentID") => Intrinsic::ParentId,
        ("span", "childCount") => Intrinsic::ChildCount,
        ("trace", "id") => Intrinsic::TraceId,
        ("trace", "duration") => Intrinsic::TraceDuration,
        ("trace", "rootName") => Intrinsic::RootName,
        ("trace", "rootService") => Intrinsic::RootService,
        ("event", "name") => Intrinsic::EventName,
        ("event", "timeSinceStart") => Intrinsic::EventTimeSinceStart,
        ("link", "traceID") => Intrinsic::LinkTraceId,
        ("link", "spanID") => Intrinsic::LinkSpanId,
        ("instrumentation", "name") => Intrinsic::ScopeName,
        ("instrumentation", "version") => Intrinsic::ScopeVersion,
        _ => Intrinsic::None,
    }
}

/// A value of a span: an attribute in a scope ("span", "resource", "event",
/// "link", "instrumentation", or "" for span then resource), or an intrinsic.
#[derive(Clone, Debug, Default, PartialEq, Eq, Hash)]
pub struct Attribute {
    pub scope: String,
    pub name: String,
    pub intrinsic: Intrinsic,
    /// The attribute as the query wrote it.
    pub text: String,
}

impl Attribute {
    /// Whether the attribute is a property of the whole trace.
    pub fn trace_level(&self) -> bool {
        matches!(
            self.intrinsic,
            Intrinsic::TraceDuration
                | Intrinsic::RootName
                | Intrinsic::RootService
                | Intrinsic::ChildCount
                | Intrinsic::NestedSetLeft
                | Intrinsic::NestedSetRight
                | Intrinsic::NestedSetParent
        )
    }

    pub fn event(&self) -> bool {
        self.scope == "event"
            || matches!(
                self.intrinsic,
                Intrinsic::EventName | Intrinsic::EventTimeSinceStart
            )
    }

    pub fn link(&self) -> bool {
        self.scope == "link"
            || matches!(
                self.intrinsic,
                Intrinsic::LinkTraceId | Intrinsic::LinkSpanId
            )
    }
}

#[derive(Clone, Debug)]
pub enum Expr {
    Binary(Box<Binary>),
    Unary {
        op: String,
        e: Box<Expr>,
    },
    Static(Value),
    Attr(Attribute),
    /// A spanset aggregate; count() has no operand.
    Aggregate {
        func: String,
        e: Option<Box<Expr>>,
    },
}

#[derive(Clone, Debug)]
pub struct Binary {
    pub op: String,
    pub l: Expr,
    pub r: Expr,
    pub re: Option<Regex>,
}

impl Binary {
    pub(super) fn expr(op: &str, l: Expr, r: Expr) -> Expr {
        Expr::Binary(Box::new(Binary {
            op: op.into(),
            l,
            r,
            re: None,
        }))
    }

    /// The attribute, the literal and the operator of a comparison, read with the
    /// attribute on the left.
    pub fn attribute_literal(&self) -> (Option<&Attribute>, Option<&Value>, &str) {
        let (mut left, mut right, mut op) = (&self.l, &self.r, self.op.as_str());
        if matches!(left, Expr::Static(_)) {
            (left, right, op) = (right, left, mirror(op));
        }
        let a = match left {
            Expr::Attr(a) => Some(a),
            _ => None,
        };
        let v = match right {
            Expr::Static(v) => Some(v),
            _ => None,
        };
        (a, v, op)
    }
}

pub(super) fn mirror(op: &str) -> &str {
    match op {
        "<" => ">",
        "<=" => ">=",
        ">" => "<",
        ">=" => "<=",
        _ => op,
    }
}

/// The relation read from the other side, "" when the operator is no relation.
pub(super) fn reverse_relation(op: &str) -> &'static str {
    match op {
        ">" => "<",
        "<" => ">",
        ">>" => "<<",
        "<<" => ">>",
        "~" => "~",
        _ => "",
    }
}

pub(super) fn relation_base(op: &str) -> &str {
    op.strip_prefix(['!', '&']).unwrap_or(op)
}

#[derive(Clone, Debug)]
pub enum Spanset {
    Filter(Filter),
    Op {
        op: String,
        l: Box<Spanset>,
        r: Box<Spanset>,
    },
    Pipeline(Pipeline),
}

/// `{ cond }`; no cond matches every span. `events` and `links` say whether cond
/// reads an event's or a link's values, so that it is checked against each of the
/// span's events or links.
#[derive(Clone, Debug, Default)]
pub struct Filter {
    pub cond: Option<Expr>,
    pub events: bool,
    pub links: bool,
}

#[derive(Clone, Debug)]
pub enum Stage {
    Spanset(Spanset),
    ScalarFilter { op: String, l: Expr, r: Expr },
    Group(Expr),
    Select,
    Coalesce,
}

/// A spanset expression followed by the stages that act on its spansets.
#[derive(Clone, Debug, Default)]
pub struct Pipeline {
    pub stages: Vec<Stage>,
}

/// Turns the spans a pipeline selects into time series.
#[derive(Clone, Debug, Default)]
pub struct MetricsAggregate {
    pub func: String,
    pub attr: Option<Attribute>,
    pub quantiles: Vec<f64>,
    pub by: Vec<Attribute>,
    /// compare() splits the spans into those its filter selects, within its
    /// window when it has one, and the rest, the baseline.
    pub selection: Option<Filter>,
    pub top_n: usize,
    pub has_window: bool,
    pub selection_start: i64,
    pub selection_end: i64,
}

#[derive(Clone, Debug)]
pub struct SecondStage {
    pub func: String,
    pub n: usize,
}

/// A parsed TraceQL query: a search, or a metrics query when `metrics` is set.
#[derive(Clone, Debug, Default)]
pub struct Query {
    pub pipeline: Pipeline,
    pub metrics: Option<MetricsAggregate>,
    pub second: Option<SecondStage>,
    pub filters: HashMap<String, String>,
}
