//! What the operators of TraceQL do with values.

use std::cmp::Ordering;

use super::value::Value;

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum Comparison {
    Equal,
    NotEqual,
    Less,
    LessOrEqual,
    Greater,
    GreaterOrEqual,
}

impl Comparison {
    pub fn of(sign: &str) -> Option<Self> {
        Some(match sign {
            "=" => Self::Equal,
            "!=" => Self::NotEqual,
            "<" => Self::Less,
            "<=" => Self::LessOrEqual,
            ">" => Self::Greater,
            ">=" => Self::GreaterOrEqual,
            _ => return None,
        })
    }

    pub fn sign(self) -> &'static str {
        match self {
            Self::Equal => "=",
            Self::NotEqual => "!=",
            Self::Less => "<",
            Self::LessOrEqual => "<=",
            Self::Greater => ">",
            Self::GreaterOrEqual => ">=",
        }
    }

    /// The same comparison with its sides swapped.
    pub fn mirrored(self) -> Self {
        match self {
            Self::Less => Self::Greater,
            Self::LessOrEqual => Self::GreaterOrEqual,
            Self::Greater => Self::Less,
            Self::GreaterOrEqual => Self::LessOrEqual,
            Self::Equal | Self::NotEqual => self,
        }
    }

    pub fn is_equality(self) -> bool {
        matches!(self, Self::Equal | Self::NotEqual)
    }

    fn accepts(self, order: Ordering) -> bool {
        match self {
            Self::Equal => order.is_eq(),
            Self::NotEqual => order.is_ne(),
            Self::Less => order.is_lt(),
            Self::LessOrEqual => order.is_le(),
            Self::Greater => order.is_gt(),
            Self::GreaterOrEqual => order.is_ge(),
        }
    }

    /// Compares two values. Nothing holds for a missing one or for values of unrelated types. An
    /// array fits when one of its items does, or for `!=` when none is equal.
    pub fn holds(self, left: &Value, right: &Value) -> bool {
        if left.is_nil() || right.is_nil() {
            return false;
        }
        match (left, right) {
            (Value::Array(items), _) if self == Self::NotEqual => {
                !items.iter().any(|item| Self::Equal.holds(item, right))
            }
            (Value::Array(items), _) => items.iter().any(|item| self.holds(item, right)),
            (_, Value::Array(_)) => false,
            (Value::Text(left), Value::Text(right)) => self.accepts(left.cmp(right)),
            (Value::Boolean(_), Value::Boolean(_))
            | (Value::Status(_), Value::Status(_))
            | (Value::Kind(_), Value::Kind(_)) => {
                self.is_equality() && (left == right) == (self == Self::Equal)
            }
            _ if left.number().is_none() || right.number().is_none() => false,
            // NaN has no order.
            _ => numeric_order(left, right).map_or(self == Self::NotEqual, |o| self.accepts(o)),
        }
    }
}

/// Compares integers and floats exactly, which converting the integer would not.
fn numeric_order(left: &Value, right: &Value) -> Option<Ordering> {
    use Value::{Duration, Float, Integer};
    match (left, right) {
        (Float(left), Float(right)) => left.partial_cmp(right),
        (Integer(left) | Duration(left), Float(right)) => integer_order(*left, *right),
        (Float(left), Integer(right) | Duration(right)) => {
            integer_order(*right, *left).map(Ordering::reverse)
        }
        (Integer(left) | Duration(left), Integer(right) | Duration(right)) => Some(left.cmp(right)),
        _ => None,
    }
}

fn integer_order(integer: i64, float: f64) -> Option<Ordering> {
    const LIMIT: f64 = 9_223_372_036_854_775_808.;
    if float >= LIMIT {
        return Some(Ordering::Less);
    }
    if float < -LIMIT {
        return Some(Ordering::Greater);
    }
    let fraction = 0f64.partial_cmp(&float.fract())?;
    Some(integer.cmp(&(float as i64)).then(fraction))
}

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum Arithmetic {
    Add,
    Subtract,
    Multiply,
    Divide,
    Remainder,
    Power,
}

impl Arithmetic {
    pub fn of(sign: &str) -> Option<Self> {
        Some(match sign {
            "+" => Self::Add,
            "-" => Self::Subtract,
            "*" => Self::Multiply,
            "/" => Self::Divide,
            "%" => Self::Remainder,
            "^" => Self::Power,
            _ => return None,
        })
    }

    /// Computes with two numbers. Integers stay integers except in a division and a power. A
    /// duration stays one when another number is added or taken away, or scales it.
    pub fn apply(self, left: &Value, right: &Value) -> Value {
        if let (Value::Integer(left), Value::Integer(right)) = (left, right) {
            match self {
                Self::Add => return Value::Integer(left.wrapping_add(*right)),
                Self::Subtract => return Value::Integer(left.wrapping_sub(*right)),
                Self::Multiply => return Value::Integer(left.wrapping_mul(*right)),
                Self::Remainder if *right == 0 => return Value::Nil,
                Self::Remainder => return Value::Integer(left.wrapping_rem(*right)),
                Self::Divide | Self::Power => {}
            }
        }
        let (Some(a), Some(b)) = (left.number(), right.number()) else {
            return Value::Nil;
        };
        let result = match self {
            Self::Add => a + b,
            Self::Subtract => a - b,
            Self::Multiply => a * b,
            Self::Divide => a / b,
            Self::Remainder => a % b,
            Self::Power => a.powf(b),
        };
        let is_duration = |value: &Value| matches!(value, Value::Duration(_));
        let (left, right) = (is_duration(left), is_duration(right));
        let duration = match self {
            Self::Add | Self::Subtract => left || right,
            Self::Multiply => left != right,
            Self::Divide => left && !right,
            Self::Remainder | Self::Power => false,
        };
        if duration && result.abs() < i64::MAX as f64 {
            Value::Duration(result as i64)
        } else {
            Value::Float(result)
        }
    }
}

/// The mean of `count` values, the last of which is `value`, from the mean of those before. It
/// stays finite where a sum or a difference would not.
pub fn mean(before: f64, value: f64, count: i64) -> f64 {
    let count = count as f64;
    if value.is_sign_negative() == before.is_sign_negative() {
        before + (value - before) / count
    } else {
        before - before / count + value / count
    }
}

#[cfg(test)]
mod tests {
    use super::{Comparison, Value};

    #[test]
    fn arrays_and_types() {
        let array = Value::Array(vec![Value::Integer(1), Value::Integer(5)]);
        for (sign, left, right, want) in [
            ("=", array.clone(), Value::Integer(5), true),
            ("!=", array.clone(), Value::Integer(5), false),
            (">", array.clone(), Value::Integer(4), true),
            ("<", array.clone(), Value::Integer(1), false),
            ("!=", array, Value::Nil, false),
            ("=", Value::Integer(3), Value::Float(3.), true),
            ("=", "3".into(), Value::Integer(3), false),
            ("!=", "3".into(), Value::Integer(3), false),
            ("=", Value::Boolean(true), Value::Boolean(true), true),
            ("<", Value::Boolean(false), Value::Boolean(true), false),
            (
                "=",
                Value::Duration(1_000_000_000),
                Value::Integer(1_000_000_000),
                true,
            ),
            ("=", Value::Nil, Value::Nil, false),
            ("!=", Value::Float(f64::NAN), Value::Integer(1), true),
            ("<", Value::Float(f64::NAN), Value::Integer(1), false),
        ] {
            let holds = Comparison::of(sign).unwrap().holds(&left, &right);
            assert_eq!(holds, want, "{left:?} {sign} {right:?}");
        }
    }

    #[test]
    fn integers_and_floats_compare_exactly() {
        for (greater, less) in [
            (
                Value::Integer(9_007_199_254_740_993),
                Value::Float(9_007_199_254_740_992.),
            ),
            (
                Value::Float(9_223_372_036_854_775_808.),
                Value::Integer(i64::MAX),
            ),
            (Value::Integer(-3), Value::Float(-3.5)),
            (Value::Float(3.5), Value::Integer(3)),
        ] {
            assert!(!Comparison::Equal.holds(&greater, &less));
            assert!(Comparison::Greater.holds(&greater, &less));
            assert!(Comparison::Less.holds(&less, &greater));
        }
    }
}
