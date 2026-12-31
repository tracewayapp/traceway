//! Numbers that stand for many others.

use promql_parser::parser::token::{
    T_AVG, T_COUNT, T_GROUP, T_MAX, T_MIN, T_STDDEV, T_STDVAR, T_SUM, TokenType,
};

#[derive(Clone, Copy)]
pub enum Statistic {
    Sum,
    Count,
    Average,
    /// 1, whatever the values are.
    One,
    First,
    Last,
    Minimum,
    Maximum,
    Variance,
    Deviation,
}

impl Statistic {
    pub fn of_operator(operator: TokenType) -> Option<Self> {
        Some(match operator.id() {
            T_SUM => Self::Sum,
            T_COUNT => Self::Count,
            T_AVG => Self::Average,
            T_GROUP => Self::One,
            T_MIN => Self::Minimum,
            T_MAX => Self::Maximum,
            T_STDVAR => Self::Variance,
            T_STDDEV => Self::Deviation,
            _ => return None,
        })
    }

    /// What one of the `…_over_time` functions computes.
    pub fn of_function(name: &str) -> Option<Self> {
        Some(match name.strip_suffix("_over_time")? {
            "sum" => Self::Sum,
            "count" => Self::Count,
            "avg" => Self::Average,
            "present" => Self::One,
            "first" => Self::First,
            "last" => Self::Last,
            "min" => Self::Minimum,
            "max" => Self::Maximum,
            "stdvar" => Self::Variance,
            "stddev" => Self::Deviation,
            _ => return None,
        })
    }

    /// The statistic of at least one value.
    pub fn of(self, values: &[f64]) -> f64 {
        let count = values.len() as f64;
        let sum = || values.iter().sum::<f64>();
        let variance = || {
            let mean = sum() / count;
            values.iter().map(|x| (x - mean).powi(2)).sum::<f64>() / count
        };
        match self {
            Self::Sum => sum(),
            Self::Count => count,
            Self::Average => sum() / count,
            Self::One => 1.,
            Self::First => values[0],
            Self::Last => values[values.len() - 1],
            // f64::min and f64::max pass over a NaN beside a number.
            Self::Minimum => values.iter().copied().fold(f64::NAN, f64::min),
            Self::Maximum => values.iter().copied().fold(f64::NAN, f64::max),
            Self::Variance => variance(),
            Self::Deviation => variance().sqrt(),
        }
    }
}

pub fn quantile(rank: f64, mut values: Vec<f64>) -> f64 {
    if rank.is_nan() || values.is_empty() {
        return f64::NAN;
    }
    if let Some(bound) = outside(rank) {
        return bound;
    }
    values.sort_by(f64::total_cmp);
    let position = rank * (values.len() - 1) as f64;
    let part = position.fract();
    values[position.floor() as usize] * (1. - part) + values[position.ceil() as usize] * part
}

/// What Prometheus answers for a rank that is not between 0 and 1.
pub fn outside(rank: f64) -> Option<f64> {
    if rank < 0. {
        Some(f64::NEG_INFINITY)
    } else if rank > 1. {
        Some(f64::INFINITY)
    } else {
        None
    }
}

/// The line closest to points in time, by least squares.
pub struct Trend {
    pub slope: f64,
    mean: (f64, f64),
}

impl Trend {
    /// The seconds of the line are counted from `origin`. `None` with fewer than two points.
    pub fn of(points: &[(i64, f64)], origin: i64) -> Option<Self> {
        if points.len() < 2 {
            return None;
        }
        let count = points.len() as f64;
        let x = |time: i64| (time - origin) as f64 / 1000.;
        let mean_x = points.iter().map(|p| x(p.0)).sum::<f64>() / count;
        let mean_y = points.iter().map(|p| p.1).sum::<f64>() / count;
        let products = points.iter().map(|p| (x(p.0) - mean_x) * (p.1 - mean_y));
        let squares = points.iter().map(|p| (x(p.0) - mean_x).powi(2));
        Some(Self {
            slope: products.sum::<f64>() / squares.sum::<f64>(),
            mean: (mean_x, mean_y),
        })
    }

    pub fn at(&self, seconds: f64) -> f64 {
        self.mean.1 + self.slope * (seconds - self.mean.0)
    }
}
