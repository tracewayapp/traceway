//! The bins of a distribution, with edges that read well.

use super::finite;
use crate::db::telemetry::{self, params_from_iter};

/// Logarithmic bins start here at the lowest, since zero has no logarithm.
pub const LOWEST_LOG: f64 = 0.001;

/// Equal steps from `start`, of the values or of their logarithms.
pub struct Bins {
    start: f64,
    width: f64,
    count: usize,
    log: bool,
}

impl Bins {
    /// About `target` bins for values from `low` to `high`; at least 1 wide when they are all
    /// whole numbers.
    pub fn linear(low: f64, high: f64, integral: bool, target: usize) -> Self {
        let bins = |start, width, count| Self {
            start,
            width,
            count,
            log: false,
        };
        if high <= low {
            return bins(if integral { low } else { low - 0.5 }, 1., 1);
        }
        let share = |edge: f64| edge / target as f64;
        if (high - low).is_infinite() {
            return bins(low, share(high) - share(low), target);
        }
        let exact = share(high - low);
        let magnitude = 10f64.powf(exact.log10().floor());
        let mut width = [1., 2., 2.5, 5., 10.]
            .into_iter()
            .map(|step| step * magnitude)
            .find(|width| *width > 0. && exact <= *width * (1. + 1e-9))
            .unwrap_or(1.);
        if integral {
            width = width.max(1.);
        }
        let start = (low / width).floor() * width;
        let count = (((high - start) / width).floor() as usize).min(1000) + 1;
        bins(start, width, count)
    }

    /// At most `target` bins that grow by one factor, unless a tenfold each is still too many.
    pub fn logarithmic(low: f64, high: f64, target: usize) -> Self {
        let low = low.max(LOWEST_LOG).log10();
        let split = |per_tenfold: f64| {
            let start = (low * per_tenfold).floor() / per_tenfold;
            Self {
                start,
                width: 1. / per_tenfold,
                count: ((high.log10() - start) * per_tenfold + 1e-9).floor() as usize + 1,
                log: true,
            }
        };
        [20., 10., 5., 4., 2.]
            .into_iter()
            .map(split)
            .find(|bins| bins.count <= target)
            .unwrap_or_else(|| split(1.))
    }

    pub fn width(&self) -> f64 {
        self.width
    }

    pub fn edge(&self, at: usize) -> f64 {
        let edge = finite(self.start + at as f64 * self.width);
        if self.log { 10f64.powf(edge) } else { edge }
    }

    /// How many of the values fall into each bin; those outside count in the nearest.
    #[cfg(any(feature = "duckdb", feature = "pgch"))]
    pub fn counts(
        &self,
        db: &telemetry::Connection,
        values: &str,
        args: &[String],
        settings: &str,
    ) -> telemetry::Result<Vec<i64>> {
        // An exponent makes a literal a double everywhere.
        let value = if self.log {
            format!("log10(greatest(v,{:e}))", self.edge(0))
        } else {
            "v".into()
        };
        let at = format!("floor(({value}-({:e}))/{:e})", self.start, self.width);
        let last = self.count - 1;
        let at = if cfg!(feature = "pgch") {
            format!("toInt64(greatest(0,least({at},{last})))")
        } else {
            format!("CAST(greatest(0,least({at},{last})) AS BIGINT)")
        };
        let mut counts = vec![0; self.count];
        let mut statement = db.prepare(&format!(
            "SELECT {at} AS bin,CAST(count(*) AS BIGINT) FROM ({values}) AS x WHERE v IS NOT NULL GROUP BY bin{settings}"
        ))?;
        let mut rows = statement.query(params_from_iter(args))?;
        while let Some(row) = rows.next()? {
            counts[row.get::<_, i64>(0)? as usize] = row.get(1)?;
        }
        Ok(counts)
    }

    /// How many of the values fall into each bin; those outside count in the nearest. SQLite is
    /// built without floor() and log10().
    #[cfg(not(any(feature = "duckdb", feature = "pgch")))]
    pub fn counts(
        &self,
        db: &telemetry::Connection,
        values: &str,
        args: &[String],
        _: &str,
    ) -> telemetry::Result<Vec<i64>> {
        let mut counts = vec![0; self.count];
        let mut statement = db.prepare(&format!("SELECT v FROM ({values}) WHERE v IS NOT NULL"))?;
        let mut rows = statement.query(params_from_iter(args))?;
        while let Some(row) = rows.next()? {
            let value: f64 = row.get(0)?;
            let value = if self.log {
                value.max(self.edge(0)).log10()
            } else {
                value
            };
            let at = ((value - self.start) / self.width).floor() as usize;
            counts[at.min(self.count - 1)] += 1;
        }
        Ok(counts)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn edges(bins: &Bins) -> Vec<f64> {
        (0..=bins.count).map(|at| bins.edge(at)).collect()
    }

    #[test]
    fn linear_bins_have_round_edges() {
        assert_eq!(edges(&Bins::linear(3., 3., true, 10)), [3., 4.]);
        assert_eq!(edges(&Bins::linear(3., 3., false, 10)), [2.5, 3.5]);
        assert_eq!(edges(&Bins::linear(1., 3., true, 40)), [1., 2., 3., 4.]);
        let bins = Bins::linear(12., 88., false, 5);
        assert_eq!(edges(&bins), [0., 20., 40., 60., 80., 100.]);
        let bins = Bins::linear(-f64::MAX, f64::MAX, false, 5);
        assert!(edges(&bins).iter().all(|edge| edge.is_finite()));
    }

    #[test]
    fn logarithmic_bins_grow_by_one_factor() {
        let bins = Bins::logarithmic(0., 10., 6);
        let edges = edges(&bins);
        assert_eq!(edges.len(), 6);
        assert!((edges[0] - 0.001).abs() < 1e-9 && edges[5] > 10.);
        assert!(Bins::logarithmic(1., 1000., 40).count <= 40);
    }
}
