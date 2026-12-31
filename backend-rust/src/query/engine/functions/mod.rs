//! Functions of instant vectors and scalars.

mod calendar;
mod labels;
mod over_time;

use std::cmp::Ordering;

use promql_parser::{
    label::MatchOp,
    parser::{Call, Expr, value::ValueType},
};

use super::eval::{Eval, Found, bare, unnamed};
use crate::{
    error::{Result, invalid, validation},
    query::{Labels, Vector, promql::selector_of},
};

pub use labels::check_label;

/// What a function does to each number.
type Change = Box<dyn Fn(f64) -> f64>;

pub fn string(expr: &Expr) -> Result<&str> {
    match bare(expr) {
        Expr::StringLiteral(literal) => Ok(&literal.val),
        _ => Err(validation("expected string argument")),
    }
}

/// Sorts by value, with NaN always at the end.
pub fn order(vector: &mut Vector, descending: bool) {
    vector.sort_by(|(_, a), (_, b)| match (a.is_nan(), b.is_nan()) {
        (true, false) => Ordering::Greater,
        (false, true) => Ordering::Less,
        _ if descending => b.total_cmp(a),
        _ => a.total_cmp(b),
    });
}

/// What `absent` answers: 1, with the labels the selector asks for.
fn absent(expr: &Expr) -> Found {
    let mut labels = Labels::new();
    let mut asked = vec![];
    let selector = match expr {
        Expr::VectorSelector(_) | Expr::MatrixSelector(_) => selector_of(expr),
        _ => None,
    };
    for matcher in selector.iter().flat_map(|s| &s.matchers.matchers) {
        let is_value = matcher.op == MatchOp::Equal && !matcher.value.is_empty();
        if is_value && matcher.name != "__name__" && !asked.contains(&&matcher.name) {
            asked.push(&matcher.name);
            labels.insert(matcher.name.clone(), matcher.value.clone());
        } else {
            labels.remove(&matcher.name);
        }
    }
    vec![(labels, 1.)].into()
}

impl Eval<'_> {
    /// The number of an expression with exactly one, and NaN of any other.
    pub fn scalar(&mut self, expr: &Expr, time: i64) -> Result<f64> {
        Ok(only(&self.at(expr, time)?.numbers))
    }

    pub fn call(&mut self, call: &Call, time: i64) -> Result<Found> {
        let name = call.func.name;
        let seconds = time as f64 / 1000.;
        let args: Vec<&Expr> = call.args.args.iter().map(|arg| bare(arg)).collect();
        if name.starts_with("histogram_") {
            return Ok(self.histogram_function(name, &args, time)?.into());
        }
        let Some(&first) = args.first() else {
            return Ok(match name {
                "time" => seconds,
                "pi" => std::f64::consts::PI,
                _ => calendar::function(name).ok_or_else(|| unsupported(name))?(seconds),
            }
            .into());
        };
        if let Some(range) = args
            .iter()
            .find(|arg| arg.value_type() == ValueType::Matrix)
        {
            return self.over_time(name, &args, range, time);
        }
        if let ("timestamp", Expr::VectorSelector(selector)) = (name, first) {
            let (series, histograms) = self.last(selector, time)?;
            let series = series.into_iter().map(|(m, points)| (m, points[0].0));
            let histograms = histograms.into_iter().map(|(m, points)| (m, points[0].0));
            let times = series.chain(histograms);
            let times = times.map(|(m, at)| (unnamed(m), at as f64 / 1000.));
            return Ok(times.collect::<Vector>().into());
        }
        let mut found = self.at(first, time)?;
        Ok(match name {
            "absent" if found.numbers.is_empty() && found.histograms.is_empty() => absent(first),
            "absent" => Found::default(),
            "scalar" => only(&found.numbers).into(),
            "sort" | "sort_desc" => {
                if !self.window.instant {
                    self.notes.warn("sort is ineffective for range queries since results are always ordered by labels");
                }
                order(&mut found.numbers, name == "sort_desc");
                found.numbers.into()
            }
            "label_join" | "label_replace" => labels::change(name, &args, found)?,
            _ => {
                let Some(function) = self.number_function(name, &args, time)? else {
                    return Ok(Found::default());
                };
                let numbers = found.numbers.into_iter();
                let changed = numbers.map(|(m, number)| (unnamed(m), function(number)));
                changed.collect::<Vector>().into()
            }
        })
    }

    /// A function that changes each number on its own. `None` when it keeps none of them.
    fn number_function(&mut self, name: &str, args: &[&Expr], time: i64) -> Result<Option<Change>> {
        let mut argument = |index: usize| match args.get(index) {
            Some(arg) => self.scalar(arg, time).map(Some),
            None => Ok(None),
        };
        Ok(Some(match name {
            "clamp" | "clamp_min" | "clamp_max" => {
                let (least, most) = match name {
                    "clamp" => (argument(1)?, argument(2)?),
                    "clamp_min" => (argument(1)?, Some(f64::INFINITY)),
                    _ => (Some(f64::NEG_INFINITY), argument(1)?),
                };
                let (Some(least), Some(most)) = (least, most) else {
                    return Err(invalid());
                };
                if least > most {
                    return Ok(None);
                }
                Box::new(move |x| {
                    if least.is_nan() || most.is_nan() {
                        f64::NAN
                    } else {
                        x.clamp(least, most)
                    }
                })
            }
            "round" => {
                let scale = argument(1)?.map_or(1., |to| 1. / to);
                Box::new(move |x| (x * scale + 0.5).floor() / scale)
            }
            "timestamp" => Box::new(move |_| time as f64 / 1000.),
            _ => {
                let function = math(name).or_else(|| calendar::function(name));
                Box::new(function.ok_or_else(|| unsupported(name))?)
            }
        }))
    }
}

fn only(vector: &Vector) -> f64 {
    match vector[..] {
        [(_, number)] => number,
        _ => f64::NAN,
    }
}

fn unsupported(name: &str) -> crate::error::Error {
    validation(&format!("unsupported function {name}"))
}

fn math(name: &str) -> Option<fn(f64) -> f64> {
    Some(match name {
        "vector" => |x| x,
        "abs" => f64::abs,
        "ceil" => f64::ceil,
        "floor" => f64::floor,
        "sqrt" => f64::sqrt,
        "exp" => f64::exp,
        "ln" => f64::ln,
        "log2" => f64::log2,
        "log10" => f64::log10,
        "sgn" => |x| if x == 0. { 0. } else { x.signum() },
        "sin" => f64::sin,
        "sinh" => f64::sinh,
        "asin" => f64::asin,
        "asinh" => f64::asinh,
        "cos" => f64::cos,
        "cosh" => f64::cosh,
        "acos" => f64::acos,
        "acosh" => f64::acosh,
        "tan" => f64::tan,
        "tanh" => f64::tanh,
        "atan" => f64::atan,
        "atanh" => f64::atanh,
        "rad" => f64::to_radians,
        "deg" => f64::to_degrees,
        _ => return None,
    })
}
