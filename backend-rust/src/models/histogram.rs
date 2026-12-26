//! Distributions: how often each magnitude of value was seen, in buckets that merge.

use std::collections::BTreeMap;

#[derive(Default, Clone)]
pub struct Histogram {
    pub count: f64,
    pub total: f64,
    pub min: f64,
    pub max: f64,
    pub zero: f64,
    /// The sum of the squared sample weights, which says how much evidence the count is.
    pub squares: f64,
    pub buckets: BTreeMap<i32, f64>,
}

/// Where the bucket begins.
pub fn bound(i: i32) -> f64 {
    (i as f64 / 8.).exp2()
}

/// The dimensions of a series.
pub type Dims = BTreeMap<String, String>;

pub fn matches(dims: &Dims, key: &str, value: &str) -> bool {
    dims.get(key).map_or("", String::as_str) == value
}

/// The histogram of each step, with the seconds the coarsest row in it covers.
pub type Points = BTreeMap<i64, (Histogram, i64)>;

impl Histogram {
    pub fn subtract(&mut self, old: &Self) {
        if self.count < old.count
            || self.zero < old.zero
            || self
                .buckets
                .iter()
                .any(|(i, n)| old.buckets.get(i).is_some_and(|prev| prev > n))
        {
            return;
        }
        self.count -= old.count;
        self.total -= old.total;
        self.zero -= old.zero;
        self.squares = (self.squares - old.squares).max(0.);
        self.buckets.retain(|i, n| {
            *n -= old.buckets.get(i).copied().unwrap_or_default();
            *n > 0.
        });
    }

    pub fn merge(&mut self, row: Self) {
        if self.count == 0. {
            *self = row;
            return;
        }
        self.count += row.count;
        self.total += row.total;
        self.zero += row.zero;
        self.squares += row.squares;
        self.min = self.min.min(row.min);
        self.max = self.max.max(row.max);
        for (i, n) in row.buckets {
            *self.buckets.entry(i).or_default() += n;
        }
    }

    pub fn scale(&mut self, k: f64) {
        self.count *= k;
        self.total *= k;
        self.zero *= k;
        self.squares *= k * k;
        for n in self.buckets.values_mut() {
            *n *= k
        }
    }

    /// Division by zero leaves no buckets, as in Prometheus.
    pub fn divide(&mut self, k: f64) {
        self.count /= k;
        self.total /= k;
        self.zero /= k;
        self.squares /= k * k;
        if k == 0. {
            self.buckets.clear()
        }
        for n in self.buckets.values_mut() {
            *n /= k
        }
    }

    /// How many unweighted samples are as much evidence: weighting must not manufacture any.
    pub fn effective(&self) -> f64 {
        if self.squares > 0. {
            self.count * self.count / self.squares
        } else {
            self.count
        }
    }

    /// Where the percentile of the whole population lies with about 95% confidence.
    pub fn interval(&self, q: f64) -> (f64, f64) {
        let spread = 1.96 * (q * (1. - q) / self.effective()).sqrt();
        (
            self.percentile((q - spread).max(0.)),
            self.percentile((q + spread).min(1.)),
        )
    }

    pub fn aggregate(&self, agg: &str, threshold: f64) -> f64 {
        match agg {
            "count" => self.count,
            "sum" => self.total,
            "min" => self.min,
            "max" => self.max,
            "good_ratio" => self.ratio(threshold),
            "" | "avg" => self.total / self.count,
            _ => self.percentile(
                agg.strip_prefix('p')
                    .and_then(|s| s.parse::<f64>().ok())
                    .unwrap_or_default()
                    / 100.,
            ),
        }
    }

    pub fn percentile(&self, q: f64) -> f64 {
        if self.count <= 0. {
            return 0.;
        }
        let rank = q * self.count;
        let mut seen = self.zero;
        if rank <= seen {
            return self.min.min(self.max).max(0.);
        }
        let mut value = self.max;
        for (&i, &n) in &self.buckets {
            if seen + n >= rank {
                value = bound(i) * (bound(i + 1) / bound(i)).powf((rank - seen) / n);
                break;
            }
            seen += n;
        }
        value.max(self.min).min(self.max)
    }

    pub fn ratio(&self, threshold: f64) -> f64 {
        if threshold < self.min {
            return 0.;
        }
        if threshold >= self.max {
            return 1.;
        }
        let mut good = self.zero;
        for (&i, &n) in &self.buckets {
            if threshold <= bound(i) {
                break;
            }
            good += n * ((threshold / bound(i)).log2() * 8.).min(1.);
        }
        (good / self.count).min(1.)
    }
}

/// Divides what covers more than a step evenly over the steps it covers inside the range, or an
/// hour would stand in the :00 bucket of a 15 minute chart. Only for charts and PromQL's running
/// totals: what counts events (SLOs, alerts) reads the points as stored.
pub fn spread(points: Points, step: i64, from: i64, to: i64) -> BTreeMap<i64, Histogram> {
    let mut out = BTreeMap::<i64, Histogram>::new();
    let range = from.div_euclid(step) * step..=to;
    for (at, (mut h, grain)) in points {
        let mut steps = vec![at];
        if grain > step {
            steps = (at..at + grain).step_by(step as usize).collect();
            steps.retain(|t| range.contains(t));
            if steps.is_empty() {
                steps.push(at)
            }
            h.scale(1. / steps.len() as f64);
        }
        for t in steps {
            out.entry(t).or_default().merge(h.clone())
        }
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn percentiles_stay_within_the_observed_range() {
        let mut h = Histogram {
            count: 4.,
            total: 10.,
            min: 2.1,
            max: 2.15,
            buckets: BTreeMap::from([(8, 4.)]),
            ..Default::default()
        };
        assert_eq!(h.percentile(0.01), 2.1);
        assert_eq!(h.percentile(0.99), 2.15);
        assert_eq!(Histogram::default().percentile(0.5), 0.);
        h.zero = 4.;
        h.count = 8.;
        h.min = 3.;
        h.max = 1.;
        assert_eq!(h.percentile(0.25), 1.);
    }
}
