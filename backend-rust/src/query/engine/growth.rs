//! How much a series grew within a range.

/// The functions that compare the samples of a range.
#[derive(Clone, Copy, PartialEq)]
pub enum Growth {
    Rate,
    Increase,
    Delta,
    InstantRate,
    InstantDelta,
}

impl Growth {
    pub fn of_function(name: &str) -> Option<Self> {
        Some(match name {
            "rate" => Self::Rate,
            "increase" => Self::Increase,
            "delta" => Self::Delta,
            "irate" => Self::InstantRate,
            "idelta" => Self::InstantDelta,
            _ => return None,
        })
    }

    /// Whether the function takes a lower value for a restart of the counter.
    pub fn is_of_counter(self) -> bool {
        matches!(self, Self::Rate | Self::Increase | Self::InstantRate)
    }

    fn is_instant(self) -> bool {
        matches!(self, Self::InstantRate | Self::InstantDelta)
    }

    /// The samples the function compares: all of them, or only the last two.
    pub fn compared<T>(self, points: &[(i64, T)]) -> &[(i64, T)] {
        if self.is_instant() {
            &points[points.len().saturating_sub(2)..]
        } else {
            points
        }
    }

    /// The growth over the `width` milliseconds up to `end`. `None` without two samples.
    pub fn of(self, points: &[(i64, f64)], end: i64, width: i64) -> Option<f64> {
        let (factor, divisor) = self.scale(points, end, width)?;
        let points = self.compared(points);
        let mut growth = points.last()?.1 - points.first()?.1;
        if self.is_of_counter() {
            for (before, _) in restarts(points) {
                growth += before;
            }
        }
        Some(growth * factor / divisor)
    }

    /// What to multiply and to divide the difference of the samples by: a rate covers the whole
    /// range, also where it has no samples.
    pub fn scale(self, points: &[(i64, f64)], end: i64, width: i64) -> Option<(f64, f64)> {
        let points = self.compared(points);
        let (&(first, start), &(last, stop)) = (points.first()?, points.last()?);
        if first == last {
            return None;
        }
        let span = (last - first) as f64 / 1000.;
        match self {
            Self::InstantRate => return Some((1., span)),
            Self::InstantDelta => return Some((1., 1.)),
            Self::Rate | Self::Increase | Self::Delta => {}
        }
        let interval = span / (points.len() - 1) as f64;
        // Prometheus extrapolates only half a sample interval across a long gap.
        let extend = |gap: f64| {
            if gap >= interval * 1.1 {
                interval / 2.
            } else {
                gap
            }
        };
        let mut before = extend((first - end + width) as f64 / 1000.);
        if self.is_of_counter() && start >= 0. {
            // A counter was not below zero before its first sample.
            let lost: f64 = restarts(points).map(|(before, _)| before).sum();
            let growth = stop - start + lost;
            if growth > 0. {
                before = before.min(span * (start / growth));
            }
        }
        let after = extend((end - last) as f64 / 1000.);
        let factor = (span + before + after) / span;
        if self == Self::Rate {
            Some((factor / (width as f64 / 1000.), 1.))
        } else {
            Some((factor, 1.))
        }
    }
}

/// The values before and after each restart of a counter.
fn restarts(points: &[(i64, f64)]) -> impl Iterator<Item = (f64, f64)> {
    let pairs = points.windows(2).map(|pair| (pair[0].1, pair[1].1));
    pairs.filter(|(before, after)| before > after)
}
