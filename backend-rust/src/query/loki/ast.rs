//! What a LogQL query says.

use promql_parser::{label::Matcher, parser::Expr};
use regex::Regex;

use super::{pattern::Pattern, template::Template};
use crate::query::units;

/// A stream selector and the stages its lines go through. The default reads every line.
#[derive(Default)]
pub struct LogQuery {
    pub selector: Vec<Matcher>,
    pub stages: Vec<Stage>,
}

impl LogQuery {
    /// The label whose value the query reads its samples from.
    pub fn unwrapped(&self) -> Option<&str> {
        self.stages.iter().find_map(|stage| match stage {
            Stage::Unwrap { label, .. } => Some(label.as_str()),
            _ => None,
        })
    }
}

pub enum Stage {
    Line(LineFilter),
    Labels(LabelFilter),
    /// Reads the named fields of a JSON line, or all of them when none is named.
    Json(Vec<(String, Vec<Key>)>),
    Logfmt {
        /// Whether the first malformed pair ends the line.
        strict: bool,
        keep_empty: bool,
        fields: Vec<(String, String)>,
    },
    Unpack,
    Regexp(Regex),
    Pattern(Pattern),
    Decolorize,
    LineFormat(Template),
    LabelFormat(Vec<(String, LabelSource)>),
    Drop(Vec<LabelItem>),
    Keep(Vec<LabelItem>),
    Unwrap {
        label: String,
        unit: Unit,
    },
}

/// Keeps the lines any of the tests holds for, or the ones none does.
pub struct LineFilter {
    pub keep: bool,
    pub any: Vec<LineTest>,
}

pub enum LineTest {
    Contains(String),
    Regex(Regex),
    Pattern(Pattern),
}

/// A step into a JSON value.
#[derive(Debug, PartialEq)]
pub enum Key {
    Field(String),
    Item(usize),
}

pub enum LabelFilter {
    Text(Matcher),
    Number {
        label: String,
        comparison: Comparison,
        unit: Unit,
        value: f64,
    },
    All(Vec<Self>),
    Any(Vec<Self>),
}

#[derive(Clone, Copy)]
pub enum Comparison {
    Equal,
    NotEqual,
    Less,
    LessOrEqual,
    Greater,
    GreaterOrEqual,
}

impl Comparison {
    pub fn holds(self, left: f64, right: f64) -> bool {
        match self {
            Self::Equal => left == right,
            Self::NotEqual => left != right,
            Self::Less => left < right,
            Self::LessOrEqual => left <= right,
            Self::Greater => left > right,
            Self::GreaterOrEqual => left >= right,
        }
    }
}

/// What the text of a label counts.
#[derive(Clone, Copy)]
pub enum Unit {
    Number,
    /// Durations are compared and summed in seconds.
    Duration,
    Bytes,
}

impl Unit {
    /// The number `text` stands for, or why it is none.
    pub fn read(self, text: &str) -> Result<f64, String> {
        let trimmed = text.trim();
        let (number, name) = match self {
            Self::Number => (units::number(trimmed), "number"),
            Self::Duration => (
                units::duration(trimmed).map(|ns| ns as f64 / 1e9),
                "duration",
            ),
            Self::Bytes => (units::bytes(trimmed), "size"),
        };
        number.ok_or_else(|| format!("{text:?} is not a {name}"))
    }
}

pub enum LabelSource {
    Label(String),
    Template(Template),
}

/// A label `drop` and `keep` name, with the values they mean.
pub struct LabelItem {
    pub name: String,
    pub matcher: Option<Matcher>,
}

impl LabelItem {
    pub fn covers(&self, name: &str, value: &str) -> bool {
        self.name == name && self.matcher.as_ref().is_none_or(|m| m.is_match(value))
    }
}

/// Range aggregations over logs, and the PromQL around them, in which each stands as the selector
/// `placeholder` names.
pub struct MetricQuery {
    pub expr: Expr,
    pub ranges: Vec<RangeAggregation>,
}

/// The metric name that stands for a range aggregation.
pub fn placeholder(index: usize) -> String {
    format!("__logql_{index}__")
}

/// The range aggregation a metric name stands for.
pub fn placeholder_index(name: &str) -> Option<usize> {
    let digits = name.strip_prefix("__logql_")?.strip_suffix("__")?;
    digits.bytes().all(|b| b.is_ascii_digit()).then_some(())?;
    digits.parse().ok()
}

pub struct RangeAggregation {
    pub function: RangeFunction,
    pub query: LogQuery,
    /// In nanoseconds, like the offset.
    pub range: i64,
    pub offset: i64,
    pub grouping: Option<Grouping>,
}

pub enum Grouping {
    By(Vec<String>),
    Without(Vec<String>),
}

#[derive(Clone, Copy, Debug, PartialEq)]
pub enum RangeFunction {
    Count,
    Rate,
    Bytes,
    BytesRate,
    Absent,
    Sum,
    Avg,
    Min,
    Max,
    Variance,
    Deviation,
    Quantile(f64),
    First,
    Last,
}

impl RangeFunction {
    /// The function of a name. A quantile gets its rank later.
    pub fn named(name: &str) -> Option<Self> {
        Some(match name {
            "count_over_time" => Self::Count,
            "rate" => Self::Rate,
            "bytes_over_time" => Self::Bytes,
            "bytes_rate" => Self::BytesRate,
            "absent_over_time" => Self::Absent,
            "sum_over_time" => Self::Sum,
            "avg_over_time" => Self::Avg,
            "min_over_time" => Self::Min,
            "max_over_time" => Self::Max,
            "stdvar_over_time" => Self::Variance,
            "stddev_over_time" => Self::Deviation,
            "quantile_over_time" => Self::Quantile(f64::NAN),
            "first_over_time" => Self::First,
            "last_over_time" => Self::Last,
            _ => return None,
        })
    }

    /// Whether the function needs unwrapped values or cannot take them. `None` when both do.
    pub fn unwraps(self) -> Option<bool> {
        match self {
            Self::Count | Self::Bytes | Self::BytesRate => Some(false),
            Self::Rate | Self::Absent => None,
            _ => Some(true),
        }
    }

    pub fn counts_bytes(self) -> bool {
        matches!(self, Self::Bytes | Self::BytesRate)
    }

    /// Whether SQL can count what the function adds up.
    pub fn counts_lines(self) -> bool {
        matches!(
            self,
            Self::Count | Self::Rate | Self::Bytes | Self::BytesRate
        )
    }

    /// Whether a sum over series is the same as the function over all their samples.
    pub fn is_additive(self) -> bool {
        self.counts_lines() || self == Self::Sum
    }
}
