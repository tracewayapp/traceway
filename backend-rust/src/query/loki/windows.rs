//! Range aggregations over the samples of one series.

use std::collections::HashMap;

use super::ast::RangeFunction;

#[derive(Clone, Copy)]
struct Summary {
    n: f64,
    sum: f64,
    min: f64,
    max: f64,
    mean: f64,
    variance: f64,
}

impl Summary {
    fn single(v: f64) -> Self {
        Self {
            n: 1.,
            sum: v,
            min: v,
            max: v,
            mean: v,
            variance: if v.is_finite() { 0. } else { f64::NAN },
        }
    }
    // Combine population variances directly, weighting each factor before
    // multiplying so large finite values need neither a finite sum nor squares.
    fn merge(mut self, b: Self) -> Self {
        let n = self.n + b.n;
        let (p, q) = (self.n / n, b.n / n);
        let delta = b.mean - self.mean;
        let mut mean = self.mean + delta * q;
        if delta.is_infinite() || delta.is_nan() {
            mean = self.mean * p + b.mean * q;
        }
        if self.min.is_nan() || b.min < self.min {
            self.min = b.min
        }
        if self.max.is_nan() || b.max > self.max {
            self.max = b.max
        }
        Self {
            n,
            sum: self.sum + b.sum,
            min: self.min,
            max: self.max,
            mean,
            variance: self.variance * p + b.variance * q + (delta * p) * (delta * q),
        }
    }
}

/// Caches complete subtrees only: subtracting a prefix would let an expired
/// large value round away a small one still inside the window.
#[derive(Default)]
struct Summaries(HashMap<usize, Summary>);

impl Summaries {
    fn get(&mut self, values: &[f64], lo: usize, hi: usize, node: usize) -> Summary {
        if hi - lo <= 128 {
            return values[lo + 1..hi]
                .iter()
                .fold(Summary::single(values[lo]), |w, v| {
                    w.merge(Summary::single(*v))
                });
        }
        if lo == 0
            && hi == values.len()
            && let Some(w) = self.0.get(&node)
        {
            return *w;
        }
        let mid = values.len() / 2;
        if hi <= mid {
            return self.get(&values[..mid], lo, hi, node * 2);
        }
        if lo >= mid {
            return self.get(&values[mid..], lo - mid, hi - mid, node * 2 + 1);
        }
        let a = self.get(&values[..mid], lo, mid, node * 2);
        let b = self.get(&values[mid..], 0, hi - mid, node * 2 + 1);
        let w = a.merge(b);
        if lo == 0 && hi == values.len() {
            self.0.insert(node, w);
        }
        w
    }
}

/// Counts the active samples of each value in a tree, so that a rank lookup
/// takes logarithmic time.
struct Ranks {
    values: Vec<f64>,
    counts: Vec<i32>,
    lo: usize,
    hi: usize,
}

impl Ranks {
    fn new(samples: &[f64]) -> Self {
        let mut values = samples.to_vec();
        values.sort_by(f64::total_cmp);
        // The same order as the lookups in `update`: -0 and 0 are separate leaves.
        values.dedup_by(|a, b| a.total_cmp(b).is_eq());
        let leaves = values.len().max(1).next_power_of_two();
        Self {
            values,
            counts: vec![0; 2 * leaves],
            lo: 0,
            hi: 0,
        }
    }
    fn update(&mut self, value: f64, delta: i32) {
        let i = self.values.partition_point(|v| v.total_cmp(&value).is_lt());
        let mut node = self.counts.len() / 2 + i;
        while node > 0 {
            self.counts[node] += delta;
            node /= 2;
        }
    }
    fn at(&self, mut rank: i64) -> f64 {
        let mut node = 1;
        while node < self.counts.len() / 2 {
            node *= 2;
            let left = self.counts[node] as i64;
            if rank >= left {
                rank -= left;
                node += 1;
            }
        }
        self.values[node - self.counts.len() / 2]
    }
    fn quantile(&mut self, samples: &[f64], lo: usize, hi: usize, q: f64) -> f64 {
        while self.lo < lo.min(self.hi) {
            self.update(samples[self.lo], -1);
            self.lo += 1;
        }
        self.lo = lo;
        self.hi = self.hi.max(lo);
        while self.hi < hi {
            self.update(samples[self.hi], 1);
            self.hi += 1;
        }
        let rank = q * (hi - lo - 1) as f64;
        let lower = rank as i64;
        let weight = rank - lower as f64;
        if weight == 0. {
            return self.at(lower);
        }
        self.at(lower) * (1. - weight) + self.at(lower + 1) * weight
    }
}

/// What the function makes of the samples, in order of time, in the window that ends at each of
/// `times`. Those are in milliseconds, everything else is in nanoseconds. A window without samples
/// has no value.
pub fn evaluate(
    function: RangeFunction,
    range: i64,
    offset: i64,
    times: &[i64],
    samples: &[(i64, f64)],
) -> Vec<(i64, f64)> {
    let values: Vec<f64> = samples.iter().map(|s| s.1).collect();
    let seconds = range as f64 / 1e9;
    let mut summaries = Summaries::default();
    let mut ranks = matches!(function, RangeFunction::Quantile(_)).then(|| Ranks::new(&values));
    let mut points = vec![];
    let (mut lo, mut hi) = (0, 0);
    for &t in times {
        let end = t * 1_000_000 - offset;
        let start = end - range;
        lo += samples[lo..].partition_point(|sample| sample.0 <= start);
        hi = hi.max(lo);
        hi += samples[hi..].partition_point(|sample| sample.0 <= end);
        if lo == samples.len() {
            break;
        }
        if hi == lo {
            continue;
        }
        let mut summary = || summaries.get(&values, lo, hi, 1);
        let value = match function {
            RangeFunction::First => values[lo],
            RangeFunction::Last => values[hi - 1],
            RangeFunction::Quantile(rank) => match &mut ranks {
                Some(ranks) => ranks.quantile(&values, lo, hi, rank),
                None => continue,
            },
            RangeFunction::Min => summary().min,
            RangeFunction::Max => summary().max,
            RangeFunction::Avg => summary().mean,
            RangeFunction::Variance => summary().variance,
            RangeFunction::Deviation => summary().variance.sqrt(),
            RangeFunction::Rate | RangeFunction::BytesRate => summary().sum / seconds,
            RangeFunction::Count | RangeFunction::Bytes | RangeFunction::Sum => summary().sum,
            RangeFunction::Absent => 1.,
        };
        points.push((t, value));
    }
    points
}

/// The times whose window holds none of the samples at `at`, in order.
pub fn empty(range: i64, offset: i64, times: &[i64], at: &[i64]) -> Vec<i64> {
    let empty = times.iter().filter(|&&t| {
        let end = t * 1_000_000 - offset;
        let first = at.partition_point(|at| *at <= end - range);
        at.get(first).is_none_or(|at| *at > end)
    });
    empty.copied().collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn signed_zeros_and_nans_have_their_own_ranks() {
        for values in [[0., -0.], [f64::NAN, -f64::NAN]] {
            let samples: Vec<(i64, f64)> = values.iter().map(|v| (1_000_000_000, *v)).collect();
            let median = RangeFunction::Quantile(0.5);
            assert_eq!(
                evaluate(median, 60_000_000_000, 0, &[1000], &samples).len(),
                1
            );
        }
    }

    #[test]
    fn windows_match_direct_computation() {
        let samples: Vec<(i64, f64)> = (0..1000)
            .map(|i| (i * 1_000_000_000, (i % 37) as f64))
            .collect();
        let times: Vec<i64> = (0..100).map(|i| i * 10_000).collect();
        let range = 60_000_000_000;
        for func in [
            RangeFunction::Sum,
            RangeFunction::Max,
            RangeFunction::Min,
            RangeFunction::Quantile(0.5),
        ] {
            for (t, v) in evaluate(func, range, 0, &times, &samples) {
                let end = t * 1_000_000;
                let mut window: Vec<f64> = samples
                    .iter()
                    .filter(|s| s.0 > end - range && s.0 <= end)
                    .map(|s| s.1)
                    .collect();
                window.sort_by(f64::total_cmp);
                let expected = match func {
                    RangeFunction::Sum => window.iter().sum(),
                    RangeFunction::Max => *window.last().unwrap(),
                    RangeFunction::Min => window[0],
                    _ => {
                        let rank = 0.5 * (window.len() - 1) as f64;
                        let (l, w) = (rank as usize, rank.fract());
                        if w == 0. {
                            window[l]
                        } else {
                            window[l] * (1. - w) + window[l + 1] * w
                        }
                    }
                };
                assert_eq!(v, expected, "{func:?} at {t}");
            }
        }
    }

    #[test]
    fn a_window_is_open_below_and_closed_above() {
        let at = [1_000_000_000, 5_000_000_000];
        let times = [1_000, 2_000, 3_000, 5_000];
        assert_eq!(empty(1_000_000_000, 0, &times, &at), [2_000, 3_000]);
        assert_eq!(
            empty(1_000_000_000, 1_000_000_000, &times, &at),
            [1_000, 3_000, 5_000]
        );
    }
}
