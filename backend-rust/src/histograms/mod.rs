//! Distributions: how often each magnitude of value was seen, in buckets that merge.

mod batch;
mod store;

use std::collections::BTreeMap;

use opentelemetry_proto::tonic::metrics::v1::{ExponentialHistogramDataPoint, HistogramDataPoint};

pub use batch::{Batch, Cache, Sample};
pub(crate) use store::{
    DIMENSIONS, Dims, Points, Writer, busy, discovery, groups, matches, spread,
};

#[derive(Default, Clone)]
pub struct Histogram {
    pub(crate) count: f64,
    pub(crate) total: f64,
    pub(crate) min: f64,
    pub(crate) max: f64,
    pub(crate) zero: f64,
    /// The sum of the squared sample weights, which says how much evidence the count is.
    pub(crate) squares: f64,
    pub(crate) buckets: BTreeMap<i32, f64>,
}

fn bound(i: i32) -> f64 {
    (i as f64 / 8.).exp2()
}

impl Histogram {
    fn finish(&mut self, sum: Option<f64>, min: Option<f64>, max: Option<f64>) {
        self.count = self.zero + self.buckets.values().sum::<f64>();
        self.squares = self.count;
        // A sum or an extreme that is no number would spoil every distribution merged with this one.
        let sum = sum.filter(|v| v.is_finite());
        self.total = sum.unwrap_or_else(|| {
            self.buckets
                .iter()
                .map(|(&i, n)| n * (bound(i) * bound(i + 1)).sqrt())
                .sum()
        });
        let range = min.zip(max);
        let range = range.filter(|(l, h)| l <= h && l.is_finite() && h.is_finite());
        (self.min, self.max) = range.unwrap_or_else(|| {
            (
                if self.zero > 0. {
                    0.
                } else {
                    self.buckets.keys().next().map_or(0., |&i| bound(i))
                },
                self.buckets
                    .keys()
                    .next_back()
                    .map_or(0., |&i| bound(i + 1)),
            )
        });
    }

    pub fn explicit(p: &HistogramDataPoint) -> Self {
        let mut h = Self::default();
        let bounds = &p.explicit_bounds;
        let range = p.min.zip(p.max);
        for (i, &n) in p.bucket_counts.iter().enumerate() {
            if n == 0 {
                continue;
            }
            let x = if bounds.is_empty() {
                0.
            } else if i == 0 {
                let b = bounds[0];
                range
                    .filter(|&(l, _)| l > 0. && l < b)
                    .map_or(b, |(l, _)| (l * b).sqrt())
            } else if i >= bounds.len() {
                let b = bounds[bounds.len() - 1];
                range
                    .filter(|&(_, u)| u > b)
                    .map_or(b, |(_, u)| (u * b).sqrt())
            } else if bounds[i - 1] > 0. {
                (bounds[i - 1] * bounds[i]).sqrt()
            } else {
                bounds[i] / 2.
            };
            if x < 1e-6 || x.is_nan() {
                h.zero += n as f64
            } else {
                let index = (x.min(1e12).log2() * 8.).ceil() as i32 - 1;
                *h.buckets.entry(index).or_default() += n as f64;
            }
        }
        h.finish(p.sum, p.min, p.max);
        h
    }

    pub fn exponential(p: &ExponentialHistogramDataPoint) -> Self {
        let mut h = Self {
            zero: p.zero_count as f64,
            ..Self::default()
        };
        if let Some(b) = &p.positive {
            let shift = p.scale.saturating_sub(3);
            for (i, &n) in b.bucket_counts.iter().enumerate() {
                if n == 0 || shift < -20 {
                    continue;
                }
                let index = b.offset as i64 + i as i64;
                let k = if shift >= 0 {
                    index >> shift.min(31)
                } else {
                    (index << (-shift)) + ((1i64 << (-shift)) - 1) / 2
                };
                if (-8192..8191).contains(&k) {
                    *h.buckets.entry(k as i32).or_default() += n as f64
                }
            }
        }
        h.finish(p.sum, p.min, p.max);
        h
    }

    fn subtract(&mut self, old: &Self) {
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

    pub(crate) fn merge(&mut self, row: Self) {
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

    pub(crate) fn scale(&mut self, k: f64) {
        self.count *= k;
        self.total *= k;
        self.zero *= k;
        self.squares *= k * k;
        for n in self.buckets.values_mut() {
            *n *= k
        }
    }

    /// Division by zero leaves no buckets, as in Prometheus.
    pub(crate) fn divide(&mut self, k: f64) {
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
    pub(crate) fn effective(&self) -> f64 {
        if self.squares > 0. {
            self.count * self.count / self.squares
        } else {
            self.count
        }
    }

    /// Where the percentile of the whole population lies with about 95% confidence.
    pub(crate) fn interval(&self, q: f64) -> (f64, f64) {
        let spread = 1.96 * (q * (1. - q) / self.effective()).sqrt();
        (
            self.percentile((q - spread).max(0.)),
            self.percentile((q + spread).min(1.)),
        )
    }

    pub(crate) fn aggregate(&self, agg: &str, threshold: f64) -> f64 {
        match agg {
            "count" => self.count,
            "sum" => self.total,
            "min" => self.min,
            "max" => self.max,
            "good_ratio" => self.ratio(threshold),
            "" | "avg" => self.total / self.count,
            _ => self.percentile(agg[1..].parse::<f64>().unwrap_or_default() / 100.),
        }
    }

    pub(crate) fn percentile(&self, q: f64) -> f64 {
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

    pub(crate) fn ratio(&self, threshold: f64) -> f64 {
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

    #[test]
    fn what_is_no_number_leaves_a_distribution_readable() {
        let point = |sum, max, bounds: &[f64]| {
            Histogram::explicit(&HistogramDataPoint {
                sum: Some(sum),
                min: Some(1.),
                max: Some(max),
                explicit_bounds: bounds.into(),
                bucket_counts: vec![1, 2],
                ..Default::default()
            })
        };
        let usual = point(9., 8., &[4.]);
        assert_eq!((usual.total, usual.min, usual.max), (9., 1., 8.));
        for odd in [
            point(f64::NAN, 8., &[4.]),
            point(f64::INFINITY, f64::INFINITY, &[4.]),
        ] {
            assert_eq!(odd.count, 3.);
            assert!(odd.total.is_finite() && odd.max.is_finite());
        }
        assert_eq!(point(9., 8., &[f64::INFINITY]).zero, 0.);
    }
}
