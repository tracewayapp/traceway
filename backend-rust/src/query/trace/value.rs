use super::*;
use crate::{
    ingest::{self, float_text},
    json,
    query::units::duration_text,
};
use base64::{Engine, engine::general_purpose::STANDARD};
use opentelemetry_proto::tonic::common::v1::{AnyValue, any_value::Value as Field};

#[derive(Clone, Copy, PartialEq, Eq, Debug, Default, Hash)]
#[allow(clippy::enum_variant_names)]
pub enum Kind {
    #[default]
    Nil,
    String,
    Int,
    Float,
    Bool,
    Duration,
    Status,
    SpanKind,
    Array,
}

/// A typed TraceQL value. A duration holds nanoseconds in `i`, a status or a span
/// kind its number.
#[derive(Clone, Debug, Default, PartialEq)]
pub struct Value {
    pub k: Kind,
    pub s: String,
    pub i: i64,
    pub f: f64,
    pub b: bool,
    pub arr: Vec<Value>,
}

pub(super) const STATUS_NAMES: [&str; 3] = ["unset", "ok", "error"];
pub(super) const KIND_NAMES: [&str; 6] = [
    "unspecified",
    "internal",
    "server",
    "client",
    "producer",
    "consumer",
];

impl Value {
    pub fn string(s: impl Into<String>) -> Value {
        Value {
            k: Kind::String,
            s: s.into(),
            ..Value::default()
        }
    }

    pub fn int(i: i64) -> Value {
        Value {
            k: Kind::Int,
            i,
            ..Value::default()
        }
    }

    pub fn float(f: f64) -> Value {
        Value {
            k: Kind::Float,
            f,
            ..Value::default()
        }
    }

    pub fn bool(b: bool) -> Value {
        Value {
            k: Kind::Bool,
            b,
            ..Value::default()
        }
    }

    pub fn duration(ns: i64) -> Value {
        Value::of(Kind::Duration, ns)
    }

    pub(super) fn of(k: Kind, i: i64) -> Value {
        Value {
            k,
            i,
            ..Value::default()
        }
    }

    pub fn array(arr: Vec<Value>) -> Value {
        Value {
            k: Kind::Array,
            arr,
            ..Value::default()
        }
    }

    pub fn is_nil(&self) -> bool {
        self.k == Kind::Nil
    }

    pub(super) fn numeric(&self) -> bool {
        matches!(self.k, Kind::Int | Kind::Float | Kind::Duration)
    }

    pub(super) fn as_float(&self) -> f64 {
        if self.k == Kind::Float {
            self.f
        } else {
            self.i as f64
        }
    }

    /// The value as a sample: a duration in seconds, as Tempo reports it.
    pub fn number(&self) -> Option<f64> {
        match self.k {
            Kind::Int => Some(self.i as f64),
            Kind::Float => Some(self.f),
            Kind::Duration => {
                Some((self.i / 1_000_000_000) as f64 + (self.i % 1_000_000_000) as f64 / 1e9)
            }
            _ => None,
        }
    }

    /// The value as a label value or a tag value.
    pub fn text(&self) -> String {
        let name = |names: &[&str]| {
            usize::try_from(self.i)
                .ok()
                .and_then(|i| names.get(i))
                .map(|name| name.to_string())
                .unwrap_or_else(|| self.i.to_string())
        };
        match self.k {
            Kind::String => self.s.clone(),
            Kind::Int => self.i.to_string(),
            Kind::Float => float_text(self.f),
            Kind::Bool => self.b.to_string(),
            Kind::Duration => duration_text(self.i),
            Kind::Status => name(&STATUS_NAMES),
            Kind::SpanKind => name(&KIND_NAMES),
            Kind::Array => json::canonical(&self.json()).unwrap_or_default(),
            Kind::Nil => "nil".into(),
        }
    }

    fn json(&self) -> serde_json::Value {
        match self.k {
            Kind::Nil => serde_json::Value::Null,
            Kind::Array => self.arr.iter().map(Value::json).collect(),
            Kind::Int => self.i.into(),
            Kind::Float if self.f.is_finite() => self.f.into(),
            Kind::Bool => self.b.into(),
            _ => self.text().into(),
        }
    }

    /// Distinguishes numeric and boolean grouping keys from strings.
    pub fn type_name(&self) -> &'static str {
        match self.k {
            Kind::Int => "int",
            Kind::Float => "float",
            Kind::Bool => "bool",
            Kind::Duration => "duration",
            Kind::Status | Kind::SpanKind => "keyword",
            _ => "string",
        }
    }

    /// Identifies the value within its type, for grouping.
    pub(super) fn key(&self) -> String {
        let mut out = String::from((b'a' + self.k as u8) as char);
        if self.k != Kind::Array {
            return out + &self.text();
        }
        for item in &self.arr {
            let key = item.key();
            out.push_str(&format!("{}:{key}", key.len()));
        }
        out
    }

    pub(super) fn from_any(value: Option<&AnyValue>) -> Value {
        match value.and_then(|v| v.value.as_ref()) {
            Some(Field::StringValue(s)) => Value::string(s.as_str()),
            Some(Field::IntValue(i)) => Value::int(*i),
            Some(Field::DoubleValue(f)) => Value::float(*f),
            Some(Field::BoolValue(b)) => Value::bool(*b),
            Some(Field::BytesValue(b)) => Value::string(STANDARD.encode(b)),
            Some(Field::ArrayValue(a)) => {
                Value::array(a.values.iter().map(|v| Value::from_any(Some(v))).collect())
            }
            Some(Field::KvlistValue(list)) => Value::string(
                json::canonical(&ingest::json_object(&list.values)).unwrap_or_default(),
            ),
            Some(Field::StringValueStrindex(_)) | None => Value::default(),
        }
    }
}

/// Applies a comparison operator. A missing value matches nothing, an array
/// matches when one of its elements does (!= and !~ when none of them is equal or
/// matches), and values of unrelated types never match.
pub(super) fn compare(op: &str, l: &Value, r: &Value, re: Option<&Regex>) -> bool {
    if l.is_nil() || r.is_nil() {
        return false;
    }
    if l.k == Kind::Array {
        let negated = op == "!=" || op == "!~";
        let positive = match op {
            "!=" => "=",
            "!~" => "=~",
            _ => op,
        };
        return l.arr.iter().any(|item| compare(positive, item, r, re)) != negated;
    }
    if op == "=~" || op == "!~" {
        return match re {
            Some(re) if l.k == Kind::String => re.is_match(&l.s) == (op == "=~"),
            _ => false,
        };
    }
    let c = if l.numeric() && r.numeric() {
        match (l.k == Kind::Float, r.k == Kind::Float) {
            _ if (l.k == Kind::Float && l.f.is_nan()) || (r.k == Kind::Float && r.f.is_nan()) => {
                return op == "!=";
            }
            (true, true) => l.f.partial_cmp(&r.f).unwrap_or(Ordering::Equal),
            (true, false) => cmp_int_float(r.i, l.f).reverse(),
            (false, true) => cmp_int_float(l.i, r.f),
            (false, false) => l.i.cmp(&r.i),
        }
    } else if l.k != r.k {
        return false;
    } else {
        match l.k {
            Kind::String => l.s.cmp(&r.s),
            Kind::Bool | Kind::Status | Kind::SpanKind => {
                if op != "=" && op != "!=" {
                    return false;
                }
                let equal = if l.k == Kind::Bool {
                    l.b == r.b
                } else {
                    l.i == r.i
                };
                if equal {
                    Ordering::Equal
                } else {
                    Ordering::Greater
                }
            }
            _ => return false,
        }
    };
    match op {
        "=" => c.is_eq(),
        "!=" => c.is_ne(),
        "<" => c.is_lt(),
        "<=" => c.is_le(),
        ">" => c.is_gt(),
        ">=" => c.is_ge(),
        _ => false,
    }
}

fn cmp_int_float(i: i64, f: f64) -> Ordering {
    const LIMIT: f64 = 9_223_372_036_854_775_808.0;
    if f >= LIMIT {
        return Ordering::Less;
    }
    if f < -LIMIT {
        return Ordering::Greater;
    }
    // Only the fractional part can differ once the whole parts are equal.
    i.cmp(&(f as i64))
        .then_with(|| (i as f64).partial_cmp(&f).unwrap_or(Ordering::Equal))
}

/// Keeps the mean finite even when the sum or the difference would overflow.
pub(super) fn update_mean(mean: f64, value: f64, count: i64) -> f64 {
    let n = count as f64;
    if value.is_sign_negative() != mean.is_sign_negative() {
        return mean - mean / n + value / n;
    }
    mean + (value - mean) / n
}

/// Applies + - * / % ^ to numbers. Two integers stay an integer except in a
/// division and a power; a duration stays a duration when added to or subtracted
/// from one, or scaled by a number.
pub(super) fn arithmetic(op: &str, l: &Value, r: &Value) -> Value {
    if !l.numeric() || !r.numeric() {
        return Value::default();
    }
    if l.k == Kind::Int && r.k == Kind::Int {
        match op {
            "+" => return Value::int(l.i.wrapping_add(r.i)),
            "-" => return Value::int(l.i.wrapping_sub(r.i)),
            "*" => return Value::int(l.i.wrapping_mul(r.i)),
            "%" if r.i == 0 => return Value::default(),
            "%" => return Value::int(l.i.wrapping_rem(r.i)),
            _ => {}
        }
    }
    let (lf, rf) = (l.as_float(), r.as_float());
    let f = match op {
        "+" => lf + rf,
        "-" => lf - rf,
        "*" => lf * rf,
        "/" => lf / rf,
        "%" => lf % rf,
        "^" => lf.powf(rf),
        _ => 0.0,
    };
    let (ld, rd) = (l.k == Kind::Duration, r.k == Kind::Duration);
    let duration = match op {
        "+" | "-" => ld || rd,
        "*" => ld != rd,
        "/" => ld && !rd,
        _ => false,
    };
    if duration && !f.is_nan() && f.abs() < i64::MAX as f64 {
        return Value::duration(f as i64);
    }
    Value::float(f)
}
