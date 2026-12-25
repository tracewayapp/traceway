//! The functions of a template. They have the names and the argument order Loki gives them.

mod numbers;
mod text;
mod time;

use std::fmt;

use chrono::{DateTime, FixedOffset};

use crate::query::{loki::line::Line, number};

#[derive(Clone, Debug, PartialEq)]
pub enum Value {
    Text(String),
    Integer(i64),
    Float(f64),
    Bool(bool),
    Time(DateTime<FixedOffset>),
}

impl fmt::Display for Value {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::Text(text) => f.write_str(text),
            Self::Integer(value) => value.fmt(f),
            Self::Float(value) => f.write_str(&number(*value)),
            Self::Bool(value) => value.fmt(f),
            Self::Time(time) => f.write_str(&time.to_rfc3339()),
        }
    }
}

impl Value {
    /// How many bytes of text the value holds.
    pub fn len(&self) -> usize {
        match self {
            Self::Text(text) => text.len(),
            _ => 0,
        }
    }

    pub fn is_truthy(&self) -> bool {
        match self {
            Self::Text(text) => !text.is_empty(),
            Self::Integer(value) => *value != 0,
            Self::Float(value) => *value != 0.,
            Self::Bool(value) => *value,
            Self::Time(_) => true,
        }
    }

    fn integer(&self) -> i64 {
        match self {
            Self::Integer(value) => *value,
            Self::Text(text) => {
                let text = text.trim();
                text.parse().unwrap_or_else(|_| self.float() as i64)
            }
            _ => self.float() as i64,
        }
    }

    /// The value as a number, 0 when it is none.
    fn float(&self) -> f64 {
        match self {
            Self::Text(text) => text.trim().parse().unwrap_or_default(),
            Self::Integer(value) => *value as f64,
            Self::Float(value) => *value,
            Self::Bool(_) | Self::Time(_) => 0.,
        }
    }
}

impl From<String> for Value {
    fn from(text: String) -> Self {
        Self::Text(text)
    }
}

impl From<&str> for Value {
    fn from(text: &str) -> Self {
        Self::Text(text.to_owned())
    }
}

impl From<i64> for Value {
    fn from(value: i64) -> Self {
        Self::Integer(value)
    }
}

impl From<f64> for Value {
    fn from(value: f64) -> Self {
        Self::Float(value)
    }
}

impl From<bool> for Value {
    fn from(value: bool) -> Self {
        Self::Bool(value)
    }
}

impl<Tz: chrono::TimeZone> From<DateTime<Tz>> for Value {
    fn from(time: DateTime<Tz>) -> Self {
        Self::Time(time.fixed_offset())
    }
}

pub type Function = fn(&Line, &[Value]) -> Result<Value, String>;

pub fn named(name: &str) -> Option<Function> {
    own(name)
        .or_else(|| text::named(name))
        .or_else(|| numbers::named(name))
        .or_else(|| time::named(name))
}

/// The functions that read the line, compare values or choose between them.
fn own(name: &str) -> Option<Function> {
    let function: Function = match name {
        "__line__" => |line, _| Ok(line.body.as_str().into()),
        "__timestamp__" => |line, _| Ok(DateTime::from_timestamp_nanos(line.at).into()),
        "and" => |_, args| first(args, |value| !value.is_truthy()),
        "or" => |_, args| first(args, Value::is_truthy),
        "not" => |_, args| Ok((!get(args, 0)?.is_truthy()).into()),
        "default" => |_, args| {
            let given = args.get(1).filter(|value| **value != Value::from(""));
            given.map_or_else(|| get(args, 0).cloned(), |value| Ok(value.clone()))
        },
        "eq" => |_, args| {
            let first = get(args, 0)?;
            get(args, 1)?;
            let mut others = args[1..].iter();
            Ok(others.any(|other| compare(first, other).is_eq()).into())
        },
        "ne" => |_, args| Ok(order(args)?.is_ne().into()),
        "lt" => |_, args| Ok(order(args)?.is_lt().into()),
        "le" => |_, args| Ok(order(args)?.is_le().into()),
        "gt" => |_, args| Ok(order(args)?.is_gt().into()),
        "ge" => |_, args| Ok(order(args)?.is_ge().into()),
        _ => return None,
    };
    Some(function)
}

/// The first argument the test holds for, or else the last one.
fn first(args: &[Value], test: fn(&Value) -> bool) -> Result<Value, String> {
    let found = args.iter().find(|value| test(value)).or(args.last());
    found.cloned().ok_or_else(|| "a value is missing".into())
}

fn order(args: &[Value]) -> Result<std::cmp::Ordering, String> {
    Ok(compare(get(args, 0)?, get(args, 1)?))
}

/// Compares as numbers when either value is one, since every label is text.
fn compare(left: &Value, right: &Value) -> std::cmp::Ordering {
    let is_number = |value: &Value| matches!(value, Value::Integer(_) | Value::Float(_));
    if is_number(left) || is_number(right) {
        let number = |value: &Value| value.to_string().trim().parse::<f64>().ok();
        if let (Some(left), Some(right)) = (number(left), number(right)) {
            return left.total_cmp(&right);
        }
    }
    left.to_string().cmp(&right.to_string())
}

fn get(args: &[Value], index: usize) -> Result<&Value, String> {
    args.get(index)
        .ok_or_else(|| format!("it needs {} arguments", index + 1))
}

fn text(args: &[Value], index: usize) -> Result<String, String> {
    get(args, index).map(Value::to_string)
}

fn integer(args: &[Value], index: usize) -> Result<i64, String> {
    get(args, index).map(Value::integer)
}

fn float(args: &[Value], index: usize) -> Result<f64, String> {
    get(args, index).map(Value::float)
}
