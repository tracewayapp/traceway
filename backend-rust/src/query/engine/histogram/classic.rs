//! Histograms stored as one series for each bucket, by their `le` label.

use crate::query::engine::{notes::Correction, statistics::outside};

/// The upper boundary of each bucket and how many observations are at or below it.
pub type Buckets = Vec<(f64, f64)>;

/// The buckets sorted, with one count for each boundary. `None` without the one that ends at
/// +Inf.
fn tidy(mut buckets: Buckets) -> Option<Buckets> {
    buckets.sort_by(|a, b| a.0.total_cmp(&b.0));
    buckets.last().filter(|last| last.0 == f64::INFINITY)?;
    let mut tidy = Buckets::new();
    for (bound, count) in buckets {
        match tidy.last_mut() {
            Some(last) if last.0 == bound => last.1 += count,
            _ => tidy.push((bound, count)),
        }
    }
    Some(tidy)
}

/// Whether two counts differ by no more than rounding.
fn close(a: f64, b: f64) -> bool {
    const TOLERANCE: f64 = 1e-12;
    let sum = a.abs() + b.abs();
    let difference = (a - b).abs();
    if a == 0. || b == 0. || sum < f64::MIN_POSITIVE {
        return difference < TOLERANCE * f64::MIN_POSITIVE;
    }
    difference / sum.min(f64::MAX) < TOLERANCE
}

/// Raises each count that is below the one before it, and tells about those that are so by more
/// than rounding.
fn correct(buckets: &mut Buckets) -> Option<Correction> {
    let mut correction: Option<Correction> = None;
    let mut before = buckets[0].1;
    for (bound, count) in &mut buckets[1..] {
        if *count == before {
            continue;
        }
        if close(before, *count) {
            *count = before;
        } else if *count < before {
            let seen = correction.get_or_insert(Correction {
                lowest: *bound,
                highest: *bound,
                most: 0.,
            });
            seen.highest = *bound;
            seen.most = seen.most.max(before - *count);
            *count = before;
        } else {
            before = *count;
        }
    }
    correction
}

pub fn quantile(quantile: f64, buckets: Buckets) -> (f64, Option<Correction>) {
    if let Some(bound) = outside(quantile) {
        return (bound, None);
    }
    let Some(mut buckets) = tidy(buckets).filter(|_| !quantile.is_nan()) else {
        return (f64::NAN, None);
    };
    let correction = correct(&mut buckets);
    let (last, finite) = buckets.split_last().expect("there is a bucket up to +Inf");
    let total = last.1;
    if finite.is_empty() || total == 0. {
        return (f64::NAN, correction);
    }
    let rank = quantile * total;
    let found = finite.partition_point(|(_, count)| *count < rank || count.is_nan());
    let value = if found == finite.len() {
        finite[found - 1].0
    } else {
        let (upper, count) = finite[found];
        let below = found.checked_sub(1).map(|before| finite[before]);
        match below {
            None if upper <= 0. => upper,
            None => upper * (rank / count),
            Some((lower, below)) => lower + (upper - lower) * ((rank - below) / (count - below)),
        }
    };
    (value, correction)
}

pub fn fraction(lower: f64, upper: f64, buckets: Buckets) -> f64 {
    let Some(buckets) = tidy(buckets) else {
        return f64::NAN;
    };
    let total = buckets[buckets.len() - 1].1;
    if total == 0. || lower.is_nan() || upper.is_nan() {
        return f64::NAN;
    }
    if lower >= upper {
        return 0.;
    }
    (rank(&buckets, upper).min(total) - rank(&buckets, lower).min(total)) / total
}

/// How many observations are at or below a value.
fn rank(buckets: &Buckets, value: f64) -> f64 {
    let mut rank = 0.;
    // The first bucket starts at 0, unless it ends there or below.
    let mut lower = if buckets[0].0 <= 0. {
        f64::NEG_INFINITY
    } else {
        0.
    };
    for &(upper, count) in buckets {
        if lower >= value {
            return rank;
        }
        if upper > value {
            return if lower == f64::NEG_INFINITY {
                count
            } else {
                rank + (count - rank) * (value - lower) / (upper - lower)
            };
        }
        (lower, rank) = (upper, count);
    }
    rank
}
