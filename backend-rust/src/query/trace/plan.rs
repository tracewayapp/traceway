use super::*;

/// Span attributes whose stored copy differs from the payload, so SQL cannot
/// test them.
const UNSTORED_ATTRIBUTES: [&str; 5] = [
    DEBUG_IDS_ATTRIBUTE,
    "session.id",
    "exception.stacktrace",
    "traceway.native.span_id",
    "traceway.native.parent_span_id",
];

/// What a condition SQL can test reads of a stored span.
#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum Column {
    Name,
    Service,
    Status,
    Kind,
    Duration,
    TraceId,
    Attribute,
}

impl Column {
    pub fn as_str(self) -> &'static str {
        match self {
            Column::Name => "name",
            Column::Service => "service",
            Column::Status => "status",
            Column::Kind => "kind",
            Column::Duration => "duration",
            Column::TraceId => "trace_id",
            Column::Attribute => "attribute",
        }
    }
}

/// A string, or an integer for status, kind, duration in nanoseconds and
/// numeric attributes.
#[derive(Clone, PartialEq, Eq, Debug)]
pub enum Operand {
    Text(String),
    Int(i64),
}

impl std::fmt::Display for Operand {
    fn fmt(&self, f: &mut std::fmt::Formatter) -> std::fmt::Result {
        match self {
            Operand::Text(s) => f.write_str(s),
            Operand::Int(i) => write!(f, "{i}"),
        }
    }
}

/// One comparison a stored span must meet. An attribute condition is always an
/// equality on the span's own attributes.
#[derive(Clone, PartialEq, Eq, Debug)]
pub struct Condition {
    pub field: Column,
    pub key: String,
    pub op: String,
    pub value: Operand,
}

/// A tree of conditions. The empty predicate is true.
#[derive(Clone, PartialEq, Eq, Debug, Default)]
pub struct Predicate {
    pub leaf: Option<Condition>,
    pub and: Vec<Predicate>,
    pub or: Vec<Predicate>,
}

impl Predicate {
    pub fn is_true(&self) -> bool {
        self.leaf.is_none() && self.and.is_empty() && self.or.is_empty()
    }

    fn leaf(field: Column, key: &str, op: &str, value: Operand) -> Predicate {
        Predicate {
            leaf: Some(Condition {
                field,
                key: key.into(),
                op: op.into(),
                value,
            }),
            ..Predicate::default()
        }
    }
}

/// The spans a query reads: those of a project that started after `after` and
/// no later than `until` and meet `filter`, or every span of the traces such a
/// span belongs to, looked for within `margin` either side of the range.
#[derive(Clone, Debug)]
pub struct Select {
    pub project_id: uuid::Uuid,
    pub after: chrono::DateTime<chrono::Utc>,
    pub until: chrono::DateTime<chrono::Utc>,
    pub filter: Predicate,
    pub whole_traces: bool,
    pub margin: Duration,
}

impl Query {
    /// A condition every span the query selects first must meet, for SQL to find
    /// the traces that may match. Only a trace that holds such a span can come
    /// through the pipeline, since every spanset is drawn from its first stage.
    pub fn predicate(&self) -> Predicate {
        let p = self.pipeline.predicate();
        let Some(name) = self.filters.get("server_name") else {
            return p;
        };
        let service = Predicate::leaf(Column::Service, "", "=", Operand::Text(name.clone()));
        if p.is_true() {
            return service;
        }
        Predicate {
            and: vec![service, p],
            ..Predicate::default()
        }
    }

    /// Reports whether every value the query reads belongs to the span itself,
    /// so that it can be answered from the matching spans alone, without reading
    /// their traces.
    pub fn span_local(&self) -> bool {
        let [Stage::Spanset(Spanset::Filter(f))] = self.pipeline.stages.as_slice() else {
            return false;
        };
        let mut local = true;
        let mut check = |a: &Attribute| {
            if a.trace_level() {
                local = false;
            }
        };
        if let Some(cond) = &f.cond {
            walk_attributes(cond, &mut check);
        }
        if let Some(m) = &self.metrics {
            if let Some(a) = &m.attr {
                check(a);
            }
            for a in &m.by {
                check(a);
            }
            if let Some(cond) = m.selection.as_ref().and_then(|s| s.cond.as_ref()) {
                walk_attributes(cond, &mut check);
            }
        }
        local
    }

    /// Scopes the spans before trace construction so that even trace-level
    /// attributes and tree relations stay within the dashboard filters.
    pub fn with_tag_filters(mut self, filters: &HashMap<String, String>) -> Query {
        if !filters.is_empty() {
            self.filters = filters.clone();
        }
        self
    }
}

impl Pipeline {
    fn predicate(&self) -> Predicate {
        match self.stages.first() {
            Some(Stage::Spanset(e)) => spanset_predicate(e),
            _ => Predicate::default(),
        }
    }
}

fn spanset_predicate(e: &Spanset) -> Predicate {
    match e {
        Spanset::Filter(f) => f.cond.as_ref().map(field_predicate).unwrap_or_default(),
        Spanset::Pipeline(p) => p.predicate(),
        // Only the returned span has to be in the requested time range. A
        // required partner can fall outside it, on either side of a union.
        Spanset::Op { op, l, r } => {
            let r = spanset_predicate(r);
            match op.as_str() {
                "||" | "&&" | "&>" | "&>>" | "&<" | "&<<" | "&~" => or(spanset_predicate(l), r),
                _ => r,
            }
        }
    }
}

fn or(l: Predicate, r: Predicate) -> Predicate {
    if l.is_true() || r.is_true() {
        return Predicate::default();
    }
    Predicate {
        or: vec![l, r],
        ..Predicate::default()
    }
}

fn field_predicate(e: &Expr) -> Predicate {
    let Expr::Binary(b) = e else {
        return Predicate::default();
    };
    match b.op.as_str() {
        "&&" => {
            let mut parts: Vec<Predicate> = [field_predicate(&b.l), field_predicate(&b.r)]
                .into_iter()
                .filter(|part| !part.is_true())
                .collect();
            return match parts.len() {
                0 => Predicate::default(),
                1 => parts.remove(0),
                _ => Predicate {
                    and: parts,
                    ..Predicate::default()
                },
            };
        }
        "||" => return or(field_predicate(&b.l), field_predicate(&b.r)),
        _ => {}
    }
    match b.attribute_literal() {
        (Some(a), Some(v), op) => leaf_condition(a, op, v).unwrap_or_default(),
        _ => Predicate::default(),
    }
}

fn leaf_condition(a: &Attribute, op: &str, v: &Value) -> Option<Predicate> {
    let equality = op == "=" || op == "!=";
    let text = || Operand::Text(v.s.clone());
    let leaf = |field, value| Some(Predicate::leaf(field, "", op, value));
    match a.intrinsic {
        Intrinsic::Name if equality && v.k == Kind::String => leaf(Column::Name, text()),
        Intrinsic::Status if equality && v.k == Kind::Status => {
            leaf(Column::Status, Operand::Int(v.i))
        }
        Intrinsic::Kind if equality && v.k == Kind::SpanKind => {
            leaf(Column::Kind, Operand::Int(v.i))
        }
        Intrinsic::Duration if v.k == Kind::Duration && op != "=~" && op != "!~" => {
            leaf(Column::Duration, Operand::Int(v.i))
        }
        Intrinsic::TraceId if op == "=" && v.k == Kind::String => leaf(Column::TraceId, text()),
        Intrinsic::None => {
            if a.scope == "resource" && a.name == "service.name" && equality && v.k == Kind::String
            {
                return leaf(Column::Service, text());
            }
            if a.scope != "span"
                || op != "="
                || UNSTORED_ATTRIBUTES.contains(&a.name.as_str())
                || a.name.contains(['\0', '"', '\\'])
            {
                return None;
            }
            // An integer, or a float with the same value, is stored as its digits.
            let value = match v.k {
                Kind::String => text(),
                Kind::Int if v.i > -1_000_000_000_000_000 && v.i < 1_000_000_000_000_000 => {
                    Operand::Int(v.i)
                }
                _ => return None,
            };
            Some(Predicate::leaf(Column::Attribute, &a.name, op, value))
        }
        _ => None,
    }
}

impl Attribute {
    /// Reads an attribute of a span, as a filter does.
    pub fn value(&self, t: &Trace, b: Bound) -> Value {
        Scope::bound(t, b).attribute(self)
    }
}
