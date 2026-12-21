use std::collections::HashMap;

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
struct Stats(HashMap<usize, Summary>);

impl Stats {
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

/// Evaluates a range aggregation over one series' samples (nanoseconds, sorted)
/// at every evaluation time (milliseconds) whose window holds any.
pub(super) fn evaluate(
    func: &str,
    param: f64,
    range: i64,
    offset: i64,
    times: &[i64],
    samples: &[(i64, f64)],
) -> Vec<(i64, f64)> {
    let values: Vec<f64> = samples.iter().map(|s| s.1).collect();
    let seconds = range as f64 / 1e9;
    let mut stats = Stats::default();
    let mut ranks = (func == "quantile_over_time").then(|| Ranks::new(&values));
    let mut points = vec![];
    let (mut lo, mut hi) = (0, 0);
    let Some(first_ts) = samples.first().map(|s| s.0) else {
        return points;
    };
    let first = times.partition_point(|t| t * 1_000_000 - offset < first_ts);
    for &t in &times[first..] {
        let end = t * 1_000_000 - offset;
        let start = end - range;
        while lo < samples.len() && samples[lo].0 <= start {
            lo += 1
        }
        hi = hi.max(lo);
        while hi < samples.len() && samples[hi].0 <= end {
            hi += 1
        }
        if lo == samples.len() {
            break;
        }
        if hi <= lo {
            continue;
        }
        let v = match func {
            "first_over_time" => values[lo],
            "last_over_time" => values[hi - 1],
            "quantile_over_time" => ranks.as_mut().unwrap().quantile(&values, lo, hi, param),
            _ => {
                let w = stats.get(&values, lo, hi, 1);
                match func {
                    "min_over_time" => w.min,
                    "max_over_time" => w.max,
                    "avg_over_time" => w.mean,
                    "stdvar_over_time" => w.variance,
                    "stddev_over_time" => w.variance.sqrt(),
                    "rate" | "bytes_rate" => w.sum / seconds,
                    _ => w.sum,
                }
            }
        };
        points.push((t, v));
    }
    points
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn signed_zeros_and_nans_have_their_own_ranks() {
        for values in [[0., -0.], [f64::NAN, -f64::NAN]] {
            let samples: Vec<(i64, f64)> = values.iter().map(|v| (1_000_000_000, *v)).collect();
            evaluate(
                "quantile_over_time",
                0.5,
                60_000_000_000,
                0,
                &[1000],
                &samples,
            );
        }
    }

    #[test]
    fn values_and_durations_read_like_go() {
        use super::super::{blank_comments, parse::go_float, parse_duration};
        for (text, read) in [
            ("1.5", Some(1.5)),
            ("-0", Some(-0.)),
            ("+Inf", Some(f64::INFINITY)),
        ] {
            assert_eq!(go_float(text), read);
        }
        for text in ["-NaN", "+nan", "1e400", "-1e309", "1_0"] {
            assert_eq!(go_float(text), None, "{text}");
        }
        assert!(go_float("NaN").is_some_and(f64::is_nan));
        for text in [
            "-1",
            "nan",
            "inf",
            "1e20",
            "1e400",
            "9223372037",
            "18446744073709552",
            "1152921504606846976",
            "293y",
        ] {
            assert!(parse_duration(text).is_err(), "{text}");
        }
        assert!(parse_duration("292y").is_ok());
        assert_eq!(
            blank_comments("a # [x] €\n{b=\"#\"}[5m]"),
            "a          \n{b=\"#\"}[5m]"
        );
    }

    #[test]
    fn windows_match_direct_computation() {
        let samples: Vec<(i64, f64)> = (0..1000)
            .map(|i| (i * 1_000_000_000, (i % 37) as f64))
            .collect();
        let times: Vec<i64> = (0..100).map(|i| i * 10_000).collect();
        let range = 60_000_000_000;
        for func in [
            "sum_over_time",
            "max_over_time",
            "min_over_time",
            "quantile_over_time",
        ] {
            for (t, v) in evaluate(func, 0.5, range, 0, &times, &samples) {
                let end = t * 1_000_000;
                let mut window: Vec<f64> = samples
                    .iter()
                    .filter(|s| s.0 > end - range && s.0 <= end)
                    .map(|s| s.1)
                    .collect();
                window.sort_by(f64::total_cmp);
                let expected = match func {
                    "sum_over_time" => window.iter().sum(),
                    "max_over_time" => *window.last().unwrap(),
                    "min_over_time" => window[0],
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
                assert_eq!(v, expected, "{func} at {t}");
            }
        }
    }
}
