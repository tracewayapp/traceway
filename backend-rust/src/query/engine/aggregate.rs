//! Aggregation operators such as `sum by (job) (…)`.

use std::collections::BTreeMap;

use promql_parser::parser::{
    AggregateExpr, LabelModifier,
    token::{T_AVG, T_BOTTOMK, T_COUNT, T_COUNT_VALUES, T_GROUP, T_QUANTILE, T_SUM, T_TOPK},
};

use super::{
    eval::{Eval, Found},
    functions::{check_label, order, string},
    histogram::{self, Values},
    statistics::{Statistic, quantile},
};
use crate::{
    error::{Result, invalid, validation},
    query::{Labels, Vector, number},
};

impl Eval<'_> {
    pub fn aggregate(&mut self, aggregate: &AggregateExpr, time: i64) -> Result<Found> {
        let Found {
            mut numbers,
            histograms,
        } = self.at(&aggregate.expr, time)?;
        let operator = aggregate.op.id();
        if operator == T_COUNT_VALUES {
            return count_values(aggregate, numbers, histograms);
        }
        let parameter = match aggregate.param.as_deref() {
            Some(param) => self.scalar(param, time)?,
            None => 0.,
        };
        if operator == T_QUANTILE && !(numbers.is_empty() && histograms.is_empty()) {
            self.notes.check_quantile(parameter);
        }
        match operator {
            T_COUNT | T_GROUP => numbers.extend(histograms.keys().map(|m| (m.clone(), 0.))),
            T_SUM | T_AVG => {}
            _ if histograms.is_empty() => {}
            _ => self.notes.inform(format_args!(
                "ignored histogram in {} aggregation",
                aggregate.op
            )),
        }
        let groups = groups(aggregate, numbers).into_iter();
        let numbers = match operator {
            T_TOPK | T_BOTTOMK => {
                let taken = groups.flat_map(|(_, mut members)| {
                    order(&mut members, operator == T_TOPK);
                    members.into_iter().take(parameter as usize)
                });
                taken.collect()
            }
            _ => {
                let statistic = Statistic::of_operator(aggregate.op);
                if statistic.is_none() && operator != T_QUANTILE {
                    return Err(validation(&format!(
                        "unsupported aggregation {}",
                        aggregate.op
                    )));
                }
                let reduced = groups.map(|(labels, members)| {
                    let values: Vec<_> = members.into_iter().map(|(_, number)| number).collect();
                    let number = match statistic {
                        Some(statistic) => statistic.of(&values),
                        None => quantile(parameter, values),
                    };
                    (labels, number)
                });
                reduced.collect()
            }
        };
        let histograms = match operator {
            T_SUM | T_AVG => merged(aggregate, histograms),
            _ => Values::new(),
        };
        Ok(Found {
            numbers,
            histograms,
        })
    }
}

fn count_values(aggregate: &AggregateExpr, numbers: Vector, histograms: Values) -> Result<Found> {
    let label = string(aggregate.param.as_deref().ok_or_else(invalid)?)?;
    check_label(label)?;
    let numbers = numbers.into_iter().map(|(m, x)| (m, number(x)));
    let histograms = histograms.into_iter();
    let texts = histograms
        .map(|(m, histogram)| (m, histogram::text(&histogram)))
        .chain(numbers);
    let mut counts = BTreeMap::<Labels, usize>::new();
    for (labels, text) in texts {
        let mut group = group_of(aggregate, labels);
        group.insert(label.to_owned(), text);
        *counts.entry(group).or_default() += 1;
    }
    let counts = counts.into_iter().map(|(m, count)| (m, count as f64));
    Ok(counts.collect::<Vector>().into())
}

/// Leaves the labels an aggregation groups by.
fn group_of(aggregate: &AggregateExpr, mut labels: Labels) -> Labels {
    labels.retain(|name, _| match &aggregate.modifier {
        None => false,
        Some(LabelModifier::Include(kept)) => kept.labels.contains(name),
        Some(LabelModifier::Exclude(dropped)) => {
            name != "__name__" && !dropped.labels.contains(name)
        }
    });
    labels
}

fn groups(aggregate: &AggregateExpr, numbers: Vector) -> BTreeMap<Labels, Vector> {
    let mut groups = BTreeMap::<Labels, Vector>::new();
    for (labels, number) in numbers {
        let group = group_of(aggregate, labels.clone());
        groups.entry(group).or_default().push((labels, number));
    }
    groups
}

fn merged(aggregate: &AggregateExpr, histograms: Values) -> Values {
    let mut merged = Values::new();
    let mut counts = BTreeMap::<Labels, usize>::new();
    for (labels, histogram) in histograms {
        let group = group_of(aggregate, labels);
        *counts.entry(group.clone()).or_default() += 1;
        merged.entry(group).or_default().merge(histogram);
    }
    if aggregate.op.id() == T_AVG {
        for (group, histogram) in &mut merged {
            histogram.divide(counts[group] as f64);
        }
    }
    merged
}
