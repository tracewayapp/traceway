//! What SQL can tell of the spans a query selects. It only narrows what is read: every span is
//! checked again against its payload.

use std::fmt;

use super::{
    ast::{
        Attribute, Expr, Filter, Function, Intrinsic, Keep, Pipeline, Query, Scope, Source,
        Spanset, Stage,
    },
    operators::Comparison,
    tree::DEBUG_IDS,
    value::Value,
};

/// Span attributes that are stored otherwise than they were sent.
const REWRITTEN: [&str; 5] = [
    DEBUG_IDS,
    "session.id",
    "exception.stacktrace",
    "traceway.native.span_id",
    "traceway.native.parent_span_id",
];

/// A column of the stored spans.
#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum Column {
    Name,
    Service,
    Status,
    Kind,
    Duration,
    TraceId,
}

impl Column {
    pub fn name(self) -> &'static str {
        match self {
            Self::Name => "name",
            Self::Service => "service_name",
            Self::Status => "status_code",
            Self::Kind => "span_kind",
            Self::Duration => "duration",
            Self::TraceId => "trace_id",
        }
    }
}

#[derive(Clone, PartialEq, Eq, Debug)]
pub enum Operand {
    Text(String),
    Integer(i64),
}

impl fmt::Display for Operand {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::Text(text) => f.write_str(text),
            Self::Integer(number) => write!(f, "{number}"),
        }
    }
}

#[derive(Clone, PartialEq, Eq, Debug)]
pub enum Predicate {
    /// Holds for every span.
    Any,
    Compare(Column, Comparison, Operand),
    /// Whether an attribute of the span itself has the value.
    Attribute(String, Operand),
    And(Box<Self>, Box<Self>),
    Or(Box<Self>, Box<Self>),
}

impl Predicate {
    fn and(self, other: Self) -> Self {
        match (self, other) {
            (Self::Any, only) | (only, Self::Any) => only,
            (left, right) => Self::And(left.into(), right.into()),
        }
    }

    fn or(self, other: Self) -> Self {
        match (self, other) {
            (Self::Any, _) | (_, Self::Any) => Self::Any,
            (left, right) => Self::Or(left.into(), right.into()),
        }
    }
}

impl Query {
    /// What is true of a span of every trace the query selects any of: each spanset is drawn from
    /// the first stage.
    pub fn predicate(&self) -> Predicate {
        let service = self.tags.get("server_name").map_or(Predicate::Any, |name| {
            let name = Operand::Text(name.clone());
            Predicate::Compare(Column::Service, Comparison::Equal, name)
        });
        service.and(self.pipeline.predicate())
    }

    /// Whether the spans that match tell everything the query asks, without the rest of their
    /// traces.
    pub fn reads_single_spans(&self) -> bool {
        let [Stage::Spanset(Spanset::Filter(filter))] = self.pipeline.stages.as_slice() else {
            return false;
        };
        let mut single = true;
        let mut visit = |attribute: &Attribute| single &= !attribute.is_of_trace();
        let mut visit_filter = |filter: &Filter| {
            if let Some(condition) = &filter.condition {
                condition.visit_attributes(&mut visit);
            }
        };
        visit_filter(filter);
        if let Some(metrics) = &self.metrics {
            if let Function::Compare(selection) = &metrics.function {
                visit_filter(&selection.filter);
            }
            metrics.function.measured().into_iter().for_each(&mut visit);
            metrics.by.iter().for_each(&mut visit);
        }
        single
    }
}

impl Pipeline {
    fn predicate(&self) -> Predicate {
        match self.stages.first() {
            Some(Stage::Spanset(spanset)) => spanset.predicate(),
            _ => Predicate::Any,
        }
    }
}

impl Spanset {
    fn predicate(&self) -> Predicate {
        match self {
            Self::Filter(filter) => filter
                .condition
                .as_ref()
                .map_or(Predicate::Any, Expr::predicate),
            Self::Pipeline(pipeline) => pipeline.predicate(),
            // The spans of one side can lie outside the time range, so either side has to do.
            Self::And(left, right) | Self::Or(left, right) => {
                left.predicate().or(right.predicate())
            }
            Self::Related {
                keep: Keep::Both,
                from,
                to,
                ..
            } => from.predicate().or(to.predicate()),
            Self::Related { to, .. } => to.predicate(),
        }
    }
}

impl Expr {
    fn predicate(&self) -> Predicate {
        match self {
            Self::And(left, right) => left.predicate().and(right.predicate()),
            Self::Or(left, right) => left.predicate().or(right.predicate()),
            Self::Compare(comparison, left, right) => match (&**left, &**right) {
                (Self::Attribute(attribute), Self::Literal(value)) => {
                    compare(attribute, *comparison, value)
                }
                (Self::Literal(value), Self::Attribute(attribute)) => {
                    compare(attribute, comparison.mirrored(), value)
                }
                _ => None,
            }
            .unwrap_or(Predicate::Any),
            _ => Predicate::Any,
        }
    }
}

fn compare(attribute: &Attribute, comparison: Comparison, value: &Value) -> Option<Predicate> {
    let (equality, equal) = (comparison.is_equality(), comparison == Comparison::Equal);
    let (column, operand) = match (&attribute.source, value) {
        (Source::Intrinsic(Intrinsic::Duration), Value::Duration(duration)) => {
            (Column::Duration, Operand::Integer(*duration))
        }
        (Source::Intrinsic(Intrinsic::Name), Value::Text(name)) if equality => {
            (Column::Name, Operand::Text(name.clone()))
        }
        (Source::Intrinsic(Intrinsic::Status), Value::Status(status)) if equality => {
            (Column::Status, Operand::Integer(*status))
        }
        (Source::Intrinsic(Intrinsic::Kind), Value::Kind(kind)) if equality => {
            (Column::Kind, Operand::Integer(*kind))
        }
        (Source::Intrinsic(Intrinsic::TraceId), Value::Text(id)) if equal => {
            (Column::TraceId, Operand::Text(id.clone()))
        }
        (Source::Tag(Scope::Resource, tag), Value::Text(name))
            if equality && tag == "service.name" =>
        {
            (Column::Service, Operand::Text(name.clone()))
        }
        (Source::Tag(Scope::Span, tag), _) if equal => return has_attribute(tag, value),
        _ => return None,
    };
    Some(Predicate::Compare(column, comparison, operand))
}

fn has_attribute(tag: &str, value: &Value) -> Option<Predicate> {
    if REWRITTEN.contains(&tag) || tag.contains(['\0', '"', '\\']) {
        return None;
    }
    let operand = match value {
        Value::Text(text) => Operand::Text(text.clone()),
        // A float as long as this may be stored with an exponent, and would equal the integer.
        Value::Integer(number) if number.unsigned_abs() < 1_000_000_000_000_000 => {
            Operand::Integer(*number)
        }
        _ => return None,
    };
    Some(Predicate::Attribute(tag.to_owned(), operand))
}

#[cfg(test)]
mod tests {
    use super::Predicate;
    use crate::query::trace::parse;

    fn text(predicate: &Predicate) -> String {
        match predicate {
            Predicate::Any => "any".into(),
            Predicate::Compare(column, comparison, value) => {
                format!("{}{}{value}", column.name(), comparison.sign())
            }
            Predicate::Attribute(key, value) => format!("{key}={value}"),
            Predicate::And(left, right) => format!("({} and {})", text(left), text(right)),
            Predicate::Or(left, right) => format!("({} or {})", text(left), text(right)),
        }
    }

    #[test]
    fn what_sql_can_tell() {
        for (query, want) in [
            (
                r#"{ resource.service.name = "api" && span.http.status_code = 500 }"#,
                "(service_name=api and http.status_code=500)",
            ),
            (
                r#"{ name = "a" || status = error }"#,
                "(name=a or status_code=2)",
            ),
            (r#"{ name = "a" || .x = 1 }"#, "any"),
            (r#"{ duration > 1s }"#, "duration>1000000000"),
            (r#"{ name = "a" } > { status = error }"#, "status_code=2"),
            (r#"{ name = "a" } && { }"#, "any"),
            (r#"{ name = "a" } !> { kind = client }"#, "span_kind=3"),
            (r#"{ .x = "y" && span.session.id = "S" }"#, "any"),
            (r#"{ !(name = "a") }"#, "any"),
            (r#"{ trace:id = "ABCDEF" }"#, "trace_id=abcdef"),
        ] {
            let predicate = parse(query).unwrap().predicate();
            assert_eq!(text(&predicate), want, "{query}");
        }
    }

    #[test]
    fn the_service_of_a_dashboard_narrows_the_read() {
        let mut query = parse("{ status = error } | rate()").unwrap();
        query.tags.insert("server_name".into(), "api".into());
        let predicate = query.predicate();
        assert_eq!(text(&predicate), "(service_name=api and status_code=2)");
    }

    #[test]
    fn queries_that_need_whole_traces() {
        for (query, single) in [
            ("{ status = error } | rate() by (name)", true),
            ("{ status = error } | rate() by (rootName)", false),
            ("{ traceDuration > 1s } | rate()", false),
            ("{ } | max_over_time(span:childCount)", false),
            ("{ } | compare({ rootName = \"a\" })", false),
            ("{ } > { } | rate()", false),
            ("{ } | count() > 1 | rate()", false),
        ] {
            assert_eq!(
                parse(query).unwrap().reads_single_spans(),
                single,
                "{query}"
            );
        }
    }
}
