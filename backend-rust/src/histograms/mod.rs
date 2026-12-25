//! The distributions of uploads: read from what OpenTelemetry sends, and made ready to store.

mod batch;

use opentelemetry_proto::tonic::metrics::v1::{ExponentialHistogramDataPoint, HistogramDataPoint};

pub use batch::{Batch, Cache, Sample};

use crate::models::histogram::{Histogram, bound};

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
}

#[cfg(test)]
mod tests {
    use super::*;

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
