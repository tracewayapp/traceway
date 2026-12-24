//! Runs a pipeline on the spans of one trace.

#[cfg(test)]
mod tests;

use std::collections::{BTreeMap, HashMap};

use super::{
    Deadline,
    ast::{Aggregate, Pipeline, Scalar, Spanset, Stage},
    eval::{Selected, View},
    operators::{Arithmetic, Comparison, mean},
    relate::relate,
    tree::Trace,
    value::Value,
};
use crate::error::Result;

/// Spans of a trace, in its order.
pub type Set = Vec<Selected>;

impl Pipeline {
    /// The spansets that all the spans of a trace end up in.
    pub fn select(&self, deadline: Deadline, trace: &Trace) -> Result<Vec<Set>> {
        let all = (0..trace.spans.len()).map(Selected::new).collect();
        self.run(deadline, trace, all)
    }

    fn run(&self, deadline: Deadline, trace: &Trace, input: Set) -> Result<Vec<Set>> {
        self.stages
            .iter()
            .try_fold(vec![input], |sets, stage| stage.run(deadline, trace, sets))
    }
}

impl Stage {
    fn run(&self, deadline: Deadline, trace: &Trace, sets: Vec<Set>) -> Result<Vec<Set>> {
        let mut out = vec![];
        match self {
            Self::Spanset(spanset) => {
                for set in &sets {
                    let selected = spanset.select(deadline, trace, set)?;
                    if !selected.is_empty() {
                        out.push(selected);
                    }
                }
            }
            Self::Compare(comparison, left, right) => {
                for set in sets {
                    let left = left.eval(deadline, trace, &set)?;
                    if comparison.holds(&left, &right.eval(deadline, trace, &set)?) {
                        out.push(set);
                    }
                }
            }
            Self::Group(key) => {
                for set in sets {
                    let mut groups: HashMap<String, usize> = HashMap::new();
                    for selected in set {
                        deadline.check()?;
                        let key = View::new(trace, selected).eval(key).key();
                        let group = *groups.entry(key).or_insert_with(|| {
                            out.push(vec![]);
                            out.len() - 1
                        });
                        out[group].push(selected);
                    }
                }
            }
            Self::Select => return Ok(sets),
            Self::Coalesce if sets.is_empty() => {}
            Self::Coalesce => out.push(union(sets)),
        }
        Ok(out)
    }
}

impl Spanset {
    fn select(&self, deadline: Deadline, trace: &Trace, set: &Set) -> Result<Set> {
        let select = |spanset: &Self| spanset.select(deadline, trace, set);
        match self {
            Self::Filter(filter) => set
                .iter()
                .filter_map(|span| filter.select(deadline, trace, *span).transpose())
                .collect(),
            Self::Pipeline(pipeline) => Ok(union(pipeline.run(deadline, trace, set.clone())?)),
            Self::And(left, right) => {
                let (left, right) = (select(left)?, select(right)?);
                if left.is_empty() || right.is_empty() {
                    return Ok(vec![]);
                }
                Ok(union(vec![left, right]))
            }
            Self::Or(left, right) => Ok(union(vec![select(left)?, select(right)?])),
            Self::Related {
                relation,
                keep,
                from,
                to,
            } => Ok(relate(trace, *relation, *keep, select(from)?, select(to)?)),
        }
    }
}

/// The spans of several sets, each once, with the first event and link any of the sets has for it.
pub fn union(sets: Vec<Set>) -> Set {
    let mut spans = BTreeMap::new();
    for selected in sets.into_iter().flatten() {
        let kept = spans.entry(selected.span).or_insert(selected);
        kept.event = kept.event.or(selected.event);
        kept.link = kept.link.or(selected.link);
    }
    spans.into_values().collect()
}

impl Scalar {
    fn eval(&self, deadline: Deadline, trace: &Trace, set: &Set) -> Result<Value> {
        let eval = |scalar: &Self| scalar.eval(deadline, trace, set);
        Ok(match self {
            Self::Literal(value) => value.clone(),
            Self::Count => Value::Integer(set.len() as i64),
            Self::Negate(inner) => Arithmetic::Multiply.apply(&eval(inner)?, &Value::Integer(-1)),
            Self::Compute(sign, left, right) => sign.apply(&eval(left)?, &eval(right)?),
            Self::Aggregate(aggregate, expr) => {
                let mut values = vec![];
                for selected in set {
                    deadline.check()?;
                    let value = View::new(trace, *selected).eval(expr);
                    if value.number().is_some() {
                        values.push(value);
                    }
                }
                aggregate.of(values)
            }
        })
    }
}

impl Aggregate {
    fn of(self, values: Vec<Value>) -> Value {
        let best = |comparison: Comparison, values: Vec<Value>| {
            let better = |best, value| match comparison.holds(&value, &best) {
                true => value,
                false => best,
            };
            values.into_iter().reduce(better).unwrap_or_default()
        };
        match self {
            Self::Minimum => best(Comparison::Less, values),
            Self::Maximum => best(Comparison::Greater, values),
            Self::Sum => sum(&values),
            Self::Average => average(&values),
        }
    }
}

fn numbers(values: &[Value]) -> impl Iterator<Item = f64> {
    values.iter().filter_map(Value::number)
}

/// Integers, and durations, add up exactly, or to nothing when the total does not fit.
fn sum(values: &[Value]) -> Value {
    let total = |of: fn(&Value) -> Option<i64>| {
        let values: Option<Vec<i64>> = values.iter().map(of).collect();
        values.map(|values| i64::try_from(values.into_iter().map(i128::from).sum::<i128>()))
    };
    if values.is_empty() {
        return Value::Nil;
    }
    if let Some(total) = total(integer) {
        return total.map_or(Value::Nil, Value::Integer);
    }
    if let Some(total) = total(duration) {
        return total.map_or(Value::Nil, Value::Duration);
    }
    Value::Float(numbers(values).sum())
}

fn average(values: &[Value]) -> Value {
    let average = numbers(values)
        .zip(1..)
        .reduce(|(before, _), (value, count)| (mean(before, value, count), count));
    match average {
        None => Value::Nil,
        Some((average, _)) if values.iter().all(|value| duration(value).is_some()) => {
            Value::Duration(average as i64)
        }
        Some((average, _)) => Value::Float(average),
    }
}

fn integer(value: &Value) -> Option<i64> {
    match value {
        Value::Integer(number) => Some(*number),
        _ => None,
    }
}

fn duration(value: &Value) -> Option<i64> {
    match value {
        Value::Duration(duration) => Some(*duration),
        _ => None,
    }
}
