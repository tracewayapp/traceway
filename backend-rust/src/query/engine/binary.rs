//! Operators between two expressions.

use std::{
    collections::{BTreeMap, BTreeSet, btree_map::Entry},
    mem,
};

use promql_parser::parser::{
    BinaryExpr, LabelModifier, VectorMatchCardinality,
    token::{
        T_ADD, T_ATAN2, T_DIV, T_EQLC, T_GTE, T_GTR, T_LAND, T_LOR, T_LSS, T_LTE, T_LUNLESS, T_MOD,
        T_MUL, T_NEQ, T_POW, T_SUB, TokenType,
    },
    value::ValueType,
};

use super::{
    eval::{Eval, Found},
    histogram::same,
};
use crate::{
    error::{Result, validation},
    metrics::histogram::Histogram,
    query::{Labels, display_labels},
};

#[derive(Clone)]
enum Operand {
    Number(f64),
    Histogram(Box<Histogram>),
}

impl Operand {
    fn kind(&self) -> &'static str {
        match self {
            Self::Number(_) => "float",
            Self::Histogram(_) => "histogram",
        }
    }
}

type Operands = Vec<(Labels, Operand)>;

impl From<Found> for Operands {
    fn from(found: Found) -> Self {
        let numbers = found.numbers.into_iter();
        let histograms = found.histograms.into_iter();
        numbers
            .map(|(m, number)| (m, Operand::Number(number)))
            .chain(histograms.map(|(m, h)| (m, Operand::Histogram(h.into()))))
            .collect()
    }
}

impl Eval<'_> {
    pub fn binary(&mut self, binary: &BinaryExpr, time: i64) -> Result<Found> {
        let left = self.at(&binary.lhs, time)?.into();
        let right = self.at(&binary.rhs, time)?.into();
        let mut found = Found::default();
        let results = match binary.op.id() {
            T_LAND | T_LOR | T_LUNLESS => combined(binary, left, right),
            _ => self.matched(binary, left, right)?,
        };
        for (labels, result) in results {
            match result {
                Operand::Number(number) => found.numbers.push((labels, number)),
                Operand::Histogram(histogram) => {
                    found.histograms.insert(labels, *histogram);
                }
            }
        }
        Ok(found)
    }

    /// Applies an operator to each pair of series with the same labels.
    fn matched(
        &mut self,
        binary: &BinaryExpr,
        mut left: Operands,
        mut right: Operands,
    ) -> Result<Operands> {
        if left.is_empty() || right.is_empty() {
            return Ok(vec![]);
        }
        let pairing = Pairing::of(binary);
        if pairing.many_on_right {
            mem::swap(&mut left, &mut right);
        }
        let (many, one) = (left, pairing.index(right)?);
        let mut seen = BTreeSet::new();
        let mut results = vec![];
        for (labels, operand) in many {
            let key = if pairing.scalar {
                Labels::new()
            } else {
                signature(&labels, pairing.matching)
            };
            let Some((other_labels, other)) = one.get(&key) else {
                continue;
            };
            let (left, right) = if pairing.many_on_right {
                (other, &operand)
            } else {
                (&operand, other)
            };
            let Some(outcome) = apply(binary.op, left, right)? else {
                self.notes.inform(format_args!(
                    "incompatible sample types encountered for binary operator \"{0}\": {1} {0} {2}",
                    binary.op,
                    left.kind(),
                    right.kind()
                ));
                continue;
            };
            let is_comparison = matches!(outcome, Applied::Compared(_));
            let result = match outcome {
                Applied::Result(result) => Some(result),
                Applied::Compared(holds) if pairing.as_number => {
                    Some(Operand::Number(f64::from(u8::from(holds))))
                }
                // A comparison keeps the value of the side that is not a scalar.
                Applied::Compared(true) if pairing.left_scalar => Some(operand),
                Applied::Compared(true) => Some(left.clone()),
                Applied::Compared(false) => None,
            };
            let mut labels = labels;
            if !is_comparison || pairing.as_number {
                labels.remove("__name__");
            }
            if !pairing.scalar {
                pairing.relabel(&mut labels, &key, other_labels);
                let group = if pairing.one_to_one() {
                    Labels::new()
                } else {
                    labels.clone()
                };
                if !seen.insert((key, group)) {
                    return Err(validation(if pairing.one_to_one() {
                        "multiple matches for labels: many-to-one matching must be explicit (group_left/group_right)"
                    } else {
                        "multiple matches for labels: grouping labels must ensure unique matches"
                    }));
                }
            }
            results.extend(result.map(|result| (labels, result)));
        }
        Ok(results)
    }
}

/// `and`, `or` and `unless`, which choose series by whether the other side has their labels.
fn combined(binary: &BinaryExpr, mut left: Operands, right: Operands) -> Operands {
    let modifier = binary.modifier.as_ref();
    let matching = modifier.and_then(|modifier| modifier.matching.as_ref());
    let signatures = |side: &Operands| -> BTreeSet<Labels> {
        side.iter().map(|(m, _)| signature(m, matching)).collect()
    };
    if binary.op.id() == T_LOR {
        let known = signatures(&left);
        let others = right.into_iter();
        left.extend(others.filter(|(m, _)| !known.contains(&signature(m, matching))));
    } else {
        let others = signatures(&right);
        let kept = binary.op.id() == T_LAND;
        left.retain(|(m, _)| others.contains(&signature(m, matching)) == kept);
    }
    left
}

/// The labels two series must have in common to be a pair.
fn signature(labels: &Labels, matching: Option<&LabelModifier>) -> Labels {
    let common = labels.iter().filter(|(name, _)| match matching {
        None => *name != "__name__",
        Some(LabelModifier::Include(on)) => on.labels.contains(name),
        Some(LabelModifier::Exclude(ignored)) => {
            *name != "__name__" && !ignored.labels.contains(name)
        }
    });
    common
        .map(|(name, value)| (name.clone(), value.clone()))
        .collect()
}

/// How the series of the two sides find each other.
struct Pairing<'a> {
    matching: Option<&'a LabelModifier>,
    cardinality: &'a VectorMatchCardinality,
    /// Whether one side is a single number.
    scalar: bool,
    left_scalar: bool,
    /// Whether the right side is the one that may have several series for one of the other.
    many_on_right: bool,
    /// Whether a comparison answers with 0 or 1.
    as_number: bool,
}

impl<'a> Pairing<'a> {
    fn of(binary: &'a BinaryExpr) -> Self {
        let modifier = binary.modifier.as_ref();
        let cardinality =
            modifier.map_or(&VectorMatchCardinality::OneToOne, |modifier| &modifier.card);
        let left_scalar = binary.lhs.value_type() == ValueType::Scalar;
        Self {
            matching: modifier.and_then(|modifier| modifier.matching.as_ref()),
            cardinality,
            scalar: left_scalar || binary.rhs.value_type() == ValueType::Scalar,
            left_scalar,
            many_on_right: left_scalar
                || matches!(cardinality, VectorMatchCardinality::OneToMany(_)),
            as_number: modifier.is_some_and(|modifier| modifier.return_bool),
        }
    }

    fn one_to_one(&self) -> bool {
        matches!(self.cardinality, VectorMatchCardinality::OneToOne)
    }

    /// The series of the side that has one for each set of labels.
    fn index(&self, side: Operands) -> Result<BTreeMap<Labels, (Labels, Operand)>> {
        let mut index = BTreeMap::new();
        for (labels, operand) in side {
            match index.entry(signature(&labels, self.matching)) {
                Entry::Vacant(entry) => {
                    entry.insert((labels, operand));
                }
                Entry::Occupied(entry) => {
                    return Err(self.ambiguous(entry.key(), &labels, &entry.get().0));
                }
            }
        }
        Ok(index)
    }

    fn ambiguous(&self, key: &Labels, a: &Labels, b: &Labels) -> crate::error::Error {
        let mut series = [display_labels(a), display_labels(b)];
        series.sort();
        let side = match self.cardinality {
            VectorMatchCardinality::OneToMany(_) => "left",
            _ => "right",
        };
        validation(&format!(
            "found duplicate series for the match group {} on the {side} hand-side of the operation: [{}];many-to-many matching not allowed: matching labels must be unique on one side",
            display_labels(key),
            series.join(", ")
        ))
    }

    /// Gives a result the labels of its pair.
    fn relabel(&self, labels: &mut Labels, key: &Labels, other: &Labels) {
        if self.one_to_one() {
            match self.matching {
                None => {}
                Some(LabelModifier::Include(_)) => labels.retain(|name, _| key.contains_key(name)),
                Some(LabelModifier::Exclude(ignored)) => {
                    labels.retain(|name, _| !ignored.labels.contains(name));
                }
            }
        }
        let copied = self.cardinality.labels();
        for name in copied.into_iter().flat_map(|copied| &copied.labels) {
            match other.get(name) {
                Some(value) => labels.insert(name.clone(), value.clone()),
                None => labels.remove(name),
            };
        }
    }
}

enum Applied {
    Result(Operand),
    /// Whether the comparison holds.
    Compared(bool),
}

/// `None` when the operator does not take such a pair of types.
fn apply(operator: TokenType, left: &Operand, right: &Operand) -> Result<Option<Applied>> {
    use Operand::{Histogram as Hist, Number};
    let changed = |histogram: &Histogram, change: &dyn Fn(&mut Histogram)| {
        let mut histogram = Box::new(histogram.clone());
        change(&mut histogram);
        Some(Applied::Result(Hist(histogram)))
    };
    Ok(match (operator.id(), left, right) {
        (_, Number(left), Number(right)) => Some(apply_to_numbers(operator, *left, *right)?),
        (T_MUL, Hist(histogram), Number(by)) | (T_MUL, Number(by), Hist(histogram)) => {
            changed(histogram, &|histogram| histogram.scale(*by))
        }
        (T_DIV, Hist(histogram), Number(by)) => {
            changed(histogram, &|histogram| histogram.divide(*by))
        }
        (T_ADD, Hist(left), Hist(right)) => {
            changed(left, &|sum| sum.merge(Histogram::clone(right)))
        }
        (T_SUB, Hist(left), Hist(right)) => changed(left, &|difference| {
            let mut right = Histogram::clone(right);
            right.scale(-1.);
            difference.merge(right);
        }),
        (T_EQLC, Hist(left), Hist(right)) => Some(Applied::Compared(same(left, right))),
        (T_NEQ, Hist(left), Hist(right)) => Some(Applied::Compared(!same(left, right))),
        _ => None,
    })
}

fn apply_to_numbers(operator: TokenType, left: f64, right: f64) -> Result<Applied> {
    let number = |number| Applied::Result(Operand::Number(number));
    Ok(match operator.id() {
        T_EQLC => Applied::Compared(left == right),
        T_NEQ => Applied::Compared(left != right),
        T_GTR => Applied::Compared(left > right),
        T_LSS => Applied::Compared(left < right),
        T_GTE => Applied::Compared(left >= right),
        T_LTE => Applied::Compared(left <= right),
        T_ADD => number(left + right),
        T_SUB => number(left - right),
        T_MUL => number(left * right),
        T_DIV => number(left / right),
        T_MOD => number(left % right),
        T_POW => number(left.powf(right)),
        T_ATAN2 => number(left.atan2(right)),
        _ => return Err(validation("unsupported binary operator")),
    })
}
