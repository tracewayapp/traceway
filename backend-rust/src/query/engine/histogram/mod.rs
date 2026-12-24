//! Native histograms: the stored distributions as Prometheus sees them.

mod classic;

use std::collections::BTreeMap;

use promql_parser::parser::Expr;
use serde_json::{Value, json};

use super::{
    eval::{Eval, unnamed},
    growth::Growth,
    statistics::outside,
};
use crate::{
    error::{Result, invalid, validation},
    ingest::float_text,
    metrics::histogram::Histogram,
    query::{Labels, Vector, number, seconds, units},
};

/// The histograms of each series, with times in milliseconds.
pub type Histograms = BTreeMap<Labels, Vec<(i64, Histogram)>>;
/// The histogram of each series at one time.
pub type Values = BTreeMap<Labels, Histogram>;

/// Observations at or under this are in the zero bucket.
const ZERO: f64 = 1e-6;
/// Prometheus' bucket boundaries of schema 3 in [0.5, 1).
#[allow(clippy::approx_constant)]
const BOUNDS: [f64; 8] = [
    0.5,
    0.5452538663326288,
    0.5946035575013605,
    0.6484197773255048,
    0.7071067811865475,
    0.7711054127039704,
    0.8408964152537144,
    0.9170040432046711,
];

/// The observations above `lower` up to `upper`.
#[derive(Clone, Copy, Default)]
struct Bucket {
    lower: f64,
    upper: f64,
    count: f64,
}

impl Bucket {
    /// Where the bucket is reached after a part of its observations. They are spread evenly over
    /// the logarithm of the value, except around zero, which has none.
    fn at(&self, part: f64) -> f64 {
        if self.lower <= 0. {
            return self.lower + (self.upper - self.lower) * part;
        }
        let (lower, upper) = (self.lower.log2(), self.upper.log2());
        (lower + (upper - lower) * part).exp2()
    }

    /// The part of its observations below a value inside the bucket.
    fn below(&self, value: f64) -> f64 {
        if self.lower <= 0. {
            return (value - self.lower) / (self.upper - self.lower);
        }
        let lower = self.lower.log2();
        (value.log2() - lower) / (self.upper.log2() - lower)
    }
}

/// The lower boundary of a stored bucket.
fn bound(index: i32) -> f64 {
    BOUNDS[(index & 7) as usize] * 2f64.powi((index >> 3) + 1)
}

/// The populated buckets in ascending order.
fn buckets(histogram: &Histogram) -> Vec<Bucket> {
    let zero = Bucket {
        lower: -ZERO,
        upper: ZERO,
        count: histogram.zero,
    };
    let others = histogram.buckets.iter().map(|(&index, &count)| Bucket {
        lower: bound(index),
        upper: bound(index + 1),
        count,
    });
    let zero = (zero.count > 0.).then_some(zero).into_iter();
    zero.chain(others.filter(|bucket| bucket.count != 0.))
        .collect()
}

/// The same, with the zero bucket starting at 0 when there are only positive ones beside it.
fn ranked(histogram: &Histogram) -> Vec<Bucket> {
    let mut buckets = buckets(histogram);
    if let [first, _, ..] = &mut buckets[..] {
        first.lower = first.lower.max(0.);
    }
    buckets
}

/// A histogram as the Prometheus API writes it.
pub fn sample(time: i64, histogram: &Histogram) -> Value {
    let buckets = buckets(histogram).into_iter().map(|bucket| {
        // Which of its boundaries belong to a bucket: both, or only the upper one.
        let boundaries = if bucket.lower < 0. { 3 } else { 0 };
        json!([
            boundaries,
            number(bucket.lower),
            number(bucket.upper),
            number(bucket.count)
        ])
    });
    let buckets: Vec<_> = buckets.collect();
    let mut value = json!({
        "count": number(histogram.count),
        "sum": number(histogram.total),
    });
    if !buckets.is_empty() {
        value["buckets"] = json!(buckets);
    }
    json!([seconds(time), value])
}

/// The label value `count_values` gives a histogram.
pub fn text(histogram: &Histogram) -> String {
    let mut text = format!(
        "{{count:{}, sum:{}",
        float_text(histogram.count),
        float_text(histogram.total)
    );
    for bucket in buckets(histogram) {
        text += &format!(
            ", {}{},{}]:{}",
            if bucket.lower < 0. { '[' } else { '(' },
            float_text(bucket.lower),
            float_text(bucket.upper),
            float_text(bucket.count)
        );
    }
    text + "}"
}

/// How many observations are at or below a value.
fn rank(histogram: &Histogram, value: f64) -> f64 {
    let mut rank = 0.;
    for bucket in ranked(histogram) {
        if bucket.lower >= value {
            return rank;
        }
        if bucket.upper > value {
            return rank + bucket.count * bucket.below(value);
        }
        rank += bucket.count;
    }
    histogram.count
}

fn fraction(histogram: &Histogram, lower: f64, upper: f64) -> f64 {
    if histogram.count == 0. || lower.is_nan() || upper.is_nan() {
        return f64::NAN;
    }
    if lower >= upper {
        return 0.;
    }
    (rank(histogram, upper) - rank(histogram, lower)) / histogram.count
}

fn quantile(histogram: &Histogram, quantile: f64) -> f64 {
    if let Some(bound) = outside(quantile) {
        return bound;
    }
    if histogram.count == 0. || quantile.is_nan() {
        return f64::NAN;
    }
    // Prometheus counts from the nearer end, which decides between two buckets at their boundary.
    let forward = histogram.total.is_nan() || quantile < 0.5;
    let mut buckets = ranked(histogram);
    if !forward {
        buckets.reverse();
    }
    let rank = if forward { quantile } else { 1. - quantile } * histogram.count;
    let mut counted = 0.;
    let mut found = Bucket::default();
    for bucket in buckets {
        found = bucket;
        counted += bucket.count;
        if counted >= rank {
            break;
        }
    }
    counted = counted.min(histogram.count);
    if counted < rank {
        return if histogram.total.is_nan() {
            f64::NAN
        } else {
            found.upper
        };
    }
    let inside = if forward {
        rank - (counted - found.count)
    } else {
        counted - rank
    };
    found.at(inside / found.count)
}

fn variance(histogram: &Histogram) -> f64 {
    let mean = histogram.total / histogram.count;
    let squares = buckets(histogram).into_iter().map(|bucket| {
        let middle = if bucket.lower < 0. {
            0.
        } else {
            (bucket.lower * bucket.upper).sqrt()
        };
        bucket.count * (middle - mean).powi(2)
    });
    squares.sum::<f64>() / histogram.count
}

pub fn same(a: &Histogram, b: &Histogram) -> bool {
    (a.count, a.total, a.zero) == (b.count, b.total, b.zero) && a.buckets == b.buckets
}

/// Whether the counter restarted between two samples.
fn restarted(before: &Histogram, after: &Histogram) -> bool {
    let mut buckets = before.buckets.iter();
    after.count < before.count
        || after.zero < before.zero
        || buckets.any(|(i, count)| after.buckets.get(i).copied().unwrap_or_default() < *count)
}

/// What a function makes of the histograms of a range.
pub enum Reduced {
    Histogram(Histogram),
    Number(f64),
}

/// `None` when there are not enough samples or the function is not one for histograms.
pub fn reduce(
    function: &str,
    points: &[(i64, Histogram)],
    (end, width): (i64, i64),
) -> Option<Reduced> {
    let (_, first) = points.first()?;
    let (_, last) = points.last()?;
    if let Some(growth) = Growth::of_function(function) {
        return growth_of(growth, points, (end, width)).map(Reduced::Histogram);
    }
    let count = |differ: fn(&Histogram, &Histogram) -> bool| {
        let pairs = points.windows(2);
        Reduced::Number(pairs.filter(|pair| differ(&pair[0].1, &pair[1].1)).count() as f64)
    };
    let sum = || {
        let mut sum = Histogram::default();
        for (_, histogram) in points {
            sum.merge(histogram.clone());
        }
        sum
    };
    Some(match function {
        "sum_over_time" => Reduced::Histogram(sum()),
        "avg_over_time" => {
            let mut average = sum();
            average.divide(points.len() as f64);
            Reduced::Histogram(average)
        }
        "first_over_time" => Reduced::Histogram(first.clone()),
        "last_over_time" => Reduced::Histogram(last.clone()),
        "changes" => count(|before, after| !same(before, after)),
        "resets" => count(restarted),
        _ => return None,
    })
}

fn growth_of(
    growth: Growth,
    points: &[(i64, Histogram)],
    (end, width): (i64, i64),
) -> Option<Histogram> {
    let counts: Vec<_> = points.iter().map(|(t, h)| (*t, h.count)).collect();
    let (factor, divisor) = growth.scale(&counts, end, width)?;
    let points = growth.compared(points);
    let mut grown = points.last()?.1.clone();
    let mut start = points.first()?.1.clone();
    start.scale(-1.);
    grown.merge(start);
    if growth.is_of_counter() {
        for pair in points.windows(2) {
            if restarted(&pair[0].1, &pair[1].1) {
                grown.merge(pair[0].1.clone());
            }
        }
    }
    grown.scale(factor);
    grown.divide(divisor);
    Some(grown)
}

/// The histograms at the bounds of an anchored or smoothed range, and for `changes` and `resets`
/// all that are in between.
pub fn bounded(
    points: &[(i64, Histogram)],
    (start, end): (i64, i64),
    smooth: bool,
    function: &str,
) -> Vec<(i64, Histogram)> {
    let mut last = points.len() - 1;
    let first = points[..last]
        .partition_point(|point| point.0 <= start)
        .saturating_sub(1);
    if smooth {
        last = points[..last].partition_point(|point| point.0 < end);
    }
    if points[last].0 <= start || smooth && points[first].0 > end {
        return vec![];
    }
    if matches!(function, "changes" | "resets") {
        return points[first..].to_vec();
    }
    let between = |before: usize, time: i64| {
        let ((from, a), (to, b)) = (&points[before], &points[before + 1]);
        let part = (time - from) as f64 / (to - from) as f64;
        let (mut a, mut b) = (a.clone(), b.clone());
        a.scale(1. - part);
        b.scale(part);
        a.merge(b);
        a
    };
    let left = if smooth && points[first].0 < start {
        between(first, start)
    } else {
        points[first].1.clone()
    };
    let right = if smooth && last > 0 && points[last].0 > end {
        between(last - 1, end)
    } else {
        points[last].1.clone()
    };
    vec![(start, left), (end, right)]
}

impl Eval<'_> {
    /// One of the `histogram_…` functions, whose last argument has the histograms.
    pub fn histogram_function(&mut self, name: &str, args: &[&Expr], time: i64) -> Result<Vector> {
        let (expr, scalars) = args.split_last().ok_or_else(invalid)?;
        let mut parameters = vec![];
        for scalar in scalars {
            parameters.push(self.scalar(scalar, time)?);
        }
        let function = match (name, &parameters[..]) {
            ("histogram_quantile", [rank]) => Function::Quantile(*rank),
            ("histogram_fraction", [lower, upper]) => Function::Fraction(*lower, *upper),
            ("histogram_count", _) => Function::Count,
            ("histogram_sum", _) => Function::Sum,
            ("histogram_avg", _) => Function::Average,
            ("histogram_stdvar", _) => Function::Variance,
            ("histogram_stddev", _) => Function::Deviation,
            _ => return Err(validation("unsupported histogram function")),
        };
        let mut found = self.at(expr, time)?;
        if let Function::Quantile(rank) = function {
            self.notes.check_quantile(rank);
        }
        let mut result = vec![];
        if matches!(function, Function::Quantile(_) | Function::Fraction(..)) {
            let mut series = self.classic(found.numbers);
            found.histograms.retain(|labels, _| {
                let twice = series.remove(labels).is_some();
                if twice {
                    self.notes
                        .warn("vector contains a mix of classic and native histograms");
                }
                !twice
            });
            for (labels, buckets) in series {
                let number = match function {
                    Function::Fraction(lower, upper) => classic::fraction(lower, upper, buckets),
                    Function::Quantile(rank) => {
                        let (number, corrected) = classic::quantile(rank, buckets);
                        if let Some(corrected) = corrected {
                            self.notes.corrected(corrected, time);
                        }
                        number
                    }
                    _ => continue,
                };
                result.push((unnamed(labels), number));
            }
        }
        for (labels, histogram) in found.histograms {
            result.push((unnamed(labels), function.of(&histogram)));
        }
        Ok(result)
    }

    /// The buckets of each histogram whose buckets are series of their own.
    fn classic(&mut self, numbers: Vector) -> BTreeMap<Labels, classic::Buckets> {
        let mut histograms = BTreeMap::<Labels, classic::Buckets>::new();
        for (mut labels, count) in numbers {
            let bound = labels.remove("le").unwrap_or_default();
            match units::number(&bound).filter(|bound| !bound.is_nan()) {
                Some(bound) => histograms.entry(labels).or_default().push((bound, count)),
                None => self.notes.warn(format_args!(
                    "bucket label \"le\" is missing or has a malformed value of {bound:?}"
                )),
            }
        }
        histograms
    }
}

#[derive(Clone, Copy)]
enum Function {
    Quantile(f64),
    Fraction(f64, f64),
    Count,
    Sum,
    Average,
    Variance,
    Deviation,
}

impl Function {
    fn of(self, histogram: &Histogram) -> f64 {
        match self {
            Self::Quantile(rank) => quantile(histogram, rank),
            Self::Fraction(lower, upper) => fraction(histogram, lower, upper),
            Self::Count => histogram.count,
            Self::Sum => histogram.total,
            Self::Average => histogram.total / histogram.count,
            Self::Variance => variance(histogram),
            Self::Deviation => variance(histogram).sqrt(),
        }
    }
}
